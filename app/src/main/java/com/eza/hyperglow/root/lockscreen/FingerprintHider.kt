package com.eza.hyperglow.root.lockscreen

import android.app.KeyguardManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import com.eza.hyperglow.root.symbols.SymbolResolver
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Hides the under-display fingerprint's print and ring on the lock screen only; the AOD keeps
 * its print, and an app's own fingerprint prompt is never touched. When hidden, the keyguard's
 * notification combine is also told not to avoid the sensor position.
 *
 * Ported from HyperMusicCover's `Fingerprint` (AGPL-3.0). Three painters have to be covered
 * because they are three different classes in three different windows: the frame animation that
 * plays the pulsing ring, the icon view that carries the static print, and the animation view
 * the frames are actually painted into. Hiding one leaves the others on screen.
 *
 * The distinction between the keyguard and an app's prompt is the OEM's own state, read off
 * `mDozing` / `mKeyguardAuthen` up the view's parents; a build without those fields falls back
 * to `KeyguardManager.isKeyguardLocked`.
 *
 * The hooks read the setting on every call, so the switch takes effect on the next draw. A
 * preference listener replays any frame that was suppressed and invalidates the tracked views
 * when the switch goes off, so the print comes back without a SystemUI restart.
 */
internal object FingerprintHider {

    private const val FEATURE_ID = "fingerprint-hide"
    private const val TAG = "FingerprintHide"

    private const val CLS_FOD_ANIM = "com.miui.keyguard.biometrics.fod.MiuiGxzwFrameAnimation"
    private const val CLS_FOD_ICON = "com.miui.keyguard.biometrics.fod.MiuiGxzwIconView"
    private const val CLS_FOD_ANIM_VIEW = "com.miui.keyguard.biometrics.fod.MiuiGxzwAnimationView"
    /** The touch halo over the sensor: a separate painter, reads as a print that never went. */
    private const val CLS_FOD_HIGHLIGHT = "com.miui.keyguard.biometrics.fod.MiuiGxzwHighlightView"
    private const val KG_PANEL = "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val AVOID_PREFIX = KG_PANEL + "\$nsslLockYPosition_delegate\$lambda"
    private const val AVOID_SUFFIX = "\$\$inlined\$combine\$1\$3"

    /** Frames replaced on a surface, restored when hiding ends. Weak: an animation may be rebuilt. */
    private val ringFrames = Collections.synchronizedMap(WeakHashMap<Any, Int>())

    /** Every painter seen, so a switch change can invalidate it. Weak for the same reason. */
    private val views = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    private val ringCache = ConcurrentHashMap<Int, Boolean>()
    private val fieldCache = ConcurrentHashMap<String, Any>()
    private val noField = Any()

    @Volatile private var installed = false
    @Volatile private var enabled = false
    @Volatile private var ringHooked = 0
    @Volatile private var iconHooked = 0
    @Volatile private var paintHooked = 0
    @Volatile private var avoidHooked = 0
    @Volatile private var suppressLogAt = 0L

    /**
     * The panel combine's 8th input, an OEM-side MutableStateFlow carrying our policy. Hooking
     * `invoke` alone rewrote each emission but nothing re-emitted when the switch moved, so the
     * rows kept their old lift (HMC's NotificationSink policy flow, 2026-11-27).
     */
    private val policyFlows = Collections.synchronizedList(ArrayList<WeakReference<Any>>())

    /** The gxzw overlay windows' own visibility, before we hid them. */
    private val gxzwRoots = Collections.synchronizedMap(WeakHashMap<View, Int>())
    @Volatile private var lastWindowLog = ""

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (installed) return
        installed = true
        hookRing(module, classLoader)
        hookIcon(module, classLoader)
        hookPrintView(module, classLoader)
        hookHighlight(module, classLoader)
        hookAvoidance(module, classLoader)
        refresh()
    }

    /**
     * The switch comes through the compiled customization bundle, not through app
     * SharedPreferences: this code runs inside SystemUI, whose prefs file is a different one.
     */
    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        HookLogger.w(
            TAG,
            "hide fingerprint -> $value ring=$ringHooked icon=$iconHooked paint=$paintHooked " +
                "avoid=$avoidHooked tracked=${synchronized(views) { views.size }}"
        )
        refreshPolicy()
        refresh()
    }

    private fun hookRing(module: XposedModule, classLoader: ClassLoader) {
        val cls = resolve(classLoader, CLS_FOD_ANIM) ?: return
        val methods = cls.declaredMethods.filter {
            it.name == "draw" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (methods.isEmpty()) {
            HookLogger.w(TAG, "no draw(int) on $CLS_FOD_ANIM; the ring will still pulse")
            return
        }
        for (method in methods) {
            runCatching { HookRegistry.hook(module, FEATURE_ID, method, RingHooker) }
                .onFailure { HookLogger.w(TAG, "ring hook failed: ${method.name}", it) }
        }
        ringHooked = methods.size
        HookLogger.w(TAG, "ring hooked (${methods.size} draw overloads)")
    }

    private fun hookIcon(module: XposedModule, classLoader: ClassLoader) {
        val cls = resolve(classLoader, CLS_FOD_ICON) ?: return
        for (ctor in cls.declaredConstructors) {
            runCatching { HookRegistry.hook(module, FEATURE_ID, ctor, IconCtorHooker()) }
                .onFailure { HookLogger.w(TAG, "icon ctor hook failed", it) }
        }
        hookPaint(module, cls, "icon")
        iconHooked = cls.declaredConstructors.size
        HookLogger.w(TAG, "icon hooked ctors=${cls.declaredConstructors.size}")
    }

    private fun hookPrintView(module: XposedModule, classLoader: ClassLoader) {
        val cls = resolve(classLoader, CLS_FOD_ANIM_VIEW) ?: return
        hookPaint(module, cls, "print")
        HookLogger.w(TAG, "print view hooked")
    }

    private fun hookHighlight(module: XposedModule, classLoader: ClassLoader) {
        val cls = resolve(classLoader, CLS_FOD_HIGHLIGHT) ?: return
        hookPaint(module, cls, "highlight")
    }

    private fun hookPaint(module: XposedModule, cls: Class<*>, what: String) {
        val names = setOf("onDraw", "draw", "dispatchDraw")
        var hooked = 0
        for (method in cls.declaredMethods) {
            if (method.name !in names || method.parameterCount != 1) continue
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, PaintHooker(what))
                hooked++
            }.onFailure { HookLogger.w(TAG, "$what paint hook failed: ${method.name}", it) }
        }
        paintHooked += hooked
        HookLogger.w(TAG, "$what paint hooks=$hooked on ${cls.name}")
    }

    private fun resolve(classLoader: ClassLoader, name: String): Class<*>? {
        val cls = SymbolResolver.resolveClass(classLoader, FEATURE_ID, name)
        if (cls == null) HookLogger.w(TAG, "class unresolved: $name")
        return cls
    }

    private fun hide(): Boolean = enabled

    private object RingHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val args = chain.args
            val animation = chain.thisObject ?: return chain.proceed()
            if (args.size != 1) return chain.proceed()
            val res = args[0] as? Int ?: return chain.proceed()
            val view = fodViewOf(animation)
            if (hide() && isRing(res) && forKeyguard(view ?: animation)) {
                ringFrames[animation] = res
                logSuppress("ring res=$res")
                // Substituting the drawable, not skipping the draw: the animation keeps its own
                // timing and lifecycle, it just paints nothing.
                return chain.proceed(arrayOf<Any>(android.R.color.transparent))
            }
            ringFrames.remove(animation)
            return chain.proceed()
        }
    }

    private class IconCtorHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            (chain.thisObject as? View)?.let { v ->
                views[v] = true
                if (!hide()) runCatching { v.postInvalidate() }
            }
            return result
        }
    }

    private class PaintHooker(private val what: String) : Hooker {
        override fun intercept(chain: Chain): Any? {
            val start = chain.thisObject
            if (start is View) views[start] = true
            if (hide() && forKeyguard(start)) {
                // Painting nothing, rather than dimming: a frame that is never painted cannot be
                // animated back, and an app's own prompt is excluded by forKeyguard().
                logSuppress("paint[$what] ${start?.javaClass?.simpleName}")
                return null
            }
            return chain.proceed()
        }
    }

    /** The OEM's view carrying the state its frames are drawn for. */
    private fun fodViewOf(animation: Any?): Any? {
        if (animation == null) return null
        return runCatching {
            findField(animation.javaClass, "mMiuiGxzwAnimationView")?.get(animation)
        }.getOrNull()
    }

    /**
     * Whether the print is showing for the lock screen rather than the AOD or an app's own
     * prompt. `mDozing` is true in the doze/AOD, so that alone disqualifies; `mKeyguardAuthen`
     * is the lock screen's own authentication flag. A build without them falls back to the
     * keyguard being locked while the screen is interactive (the AOD is not).
     */
    private fun forKeyguard(start: Any?): Boolean {
        var dozing: Boolean? = null
        var authen: Boolean? = null
        var cur: Any? = start
        for (depth in 0 until 8) {
            if (cur == null) break
            if (dozing == null) dozing = flag(cur, "mDozing")
            if (authen == null) authen = flag(cur, "mKeyguardAuthen")
            if (dozing != null && authen != null) break
            cur = (cur as? View)?.parent
        }
        if (dozing == true) return false
        if (authen == true) return true
        if (dozing == null && authen == null) return keyguardShowing()
        logSuppress("forKeyguard=false dozing=$dozing authen=$authen")
        return false
    }

    private fun flag(o: Any, name: String): Boolean? {
        val key = o.javaClass.name + "#" + name
        val cached = fieldCache.getOrPut(key) {
            findField(o.javaClass, name) ?: noField
        }
        val f = cached as? Field ?: return null
        return runCatching { f.getBoolean(o) }.getOrNull()
    }

    private fun findField(type: Class<*>, name: String): Field? {
        var c: Class<*>? = type
        while (c != null && c != Any::class.java) {
            runCatching {
                val f = c.getDeclaredField(name)
                if (f.type == Boolean::class.javaPrimitiveType) {
                    f.isAccessible = true
                    return f
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun logSuppress(what: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - suppressLogAt < 3000L) return
        suppressLogAt = now
        HookLogger.w(TAG, "suppressed $what")
    }

    private fun isRing(resId: Int): Boolean {
        ringCache[resId]?.let { return it }
        val ctx = appContext() ?: return false
        val ring = runCatching {
            val name = ctx.resources.getResourceEntryName(resId)
            name.startsWith("finger_circle") || name.contains("fingerprint_circle")
        }.getOrDefault(false)
        ringCache[resId] = ring
        return ring
    }

    /** The sensor's own Y/offset, for judging whether the media card still clears it. */
    private fun fodGeometry(): String = runCatching {
        val cls = Class.forName(
            "com.miui.keyguard.biometrics.fod.MiuiGxzwUtils", false,
            FingerprintHider::class.java.classLoader
        )
        val y = cls.getField("GXZW_ICON_Y").getInt(null)
        val offset = cls.getField("mGxzwIconYOffset").getInt(null)
        val low = Class.forName("com.miui.systemui.util.BaseKeyguardUtils")
            .getMethod("isGxzwLowPosition").invoke(null)
        "fodY=$y offset=$offset low=$low"
    }.getOrElse { "fodGeometry=unavailable" }

    private fun screenInteractive(): Boolean {
        val ctx = appContext() ?: return false
        return runCatching {
            (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .isInteractive
        }.getOrDefault(false)
    }

    private fun keyguardShowing(): Boolean {
        val ctx = appContext() ?: return false
        return runCatching {
            val keyguard = (ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
                .isKeyguardLocked
            val interactive = (ctx.getSystemService(Context.POWER_SERVICE)
                as android.os.PowerManager).isInteractive
            keyguard && interactive
        }.getOrDefault(false)
    }

    /**
     * Applies the current setting to everything this generation has seen: suppressed frames are
     * replayed when hiding is off, and every tracked painter is invalidated so the next draw
     * reads the new value.
     */
    fun refresh() {
        adoptFodIcons()
        if (!hide()) restoreFrames()
        val snapshot = synchronized(views) { views.keys.toList() }
        for (v in snapshot) runCatching { v.postInvalidate() }
    }

    private fun restoreFrames() {
        val snapshot = synchronized(ringFrames) {
            HashMap(ringFrames).also { ringFrames.clear() }
        }
        for ((animation, res) in snapshot) {
            runCatching {
                animation.javaClass
                    .getMethod("draw", Int::class.javaPrimitiveType)
                    .invoke(animation, res)
            }.onFailure { HookLogger.w(TAG, "frame restore failed", it) }
        }
    }

    /**
     * The print's views live in their own windows (`gxzw_touch`, `gxzw_anim`), not in the
     * keyguard tree. Constructor hooks do not always see them on this OEM, so they are adopted
     * from WindowManagerGlobal by window name.
     */
    private fun adoptFodIcons() {
        runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
            val g = wmg.getMethod("getInstance").invoke(null)
            val names = wmg.getMethod("getViewRootNames").invoke(g) as? Array<*> ?: return
            val getRoot = wmg.getMethod("getRootView", String::class.java)
            for (name in names) {
                val n = name as? String ?: continue
                if (!n.lowercase(Locale.ROOT).contains("gxzw")) continue
                val root = getRoot.invoke(g, n) as? View ?: continue
                // The painters inside the window can be missed (a different R8 run, a child
                // view drawing the print); the window root itself is the last line of defence.
                val original = synchronized(gxzwRoots) {
                    gxzwRoots.getOrPut(root) { root.visibility }
                }
                // The gxzw windows are the lock screen's own print; an app's prompt draws in
                // its own windows. Interactive is the reliable signal here (isKeyguardLocked
                // read false once while the keyguard was plainly up, 2026-11-27).
                val want = if (hide() && screenInteractive()) View.INVISIBLE else original
                if (root.visibility != want) root.visibility = want
                if (n != lastWindowLog) {
                    lastWindowLog = n
                    HookLogger.w(
                        TAG,
                        "gxzw window $n root=${root.javaClass.simpleName} " +
                            "vis=${root.visibility} hide=${hide()} " + fodGeometry()
                    )
                }
                adopt(root, 0)
            }
        }.onFailure { HookLogger.w(TAG, "fingerprint windows unreadable", it) }
    }

    private fun adopt(v: View, depth: Int) {
        if (depth > 6) return
        val name = v.javaClass.name
        if (name.endsWith("IconView") || name.endsWith("HighlightView") ||
            name == CLS_FOD_ANIM_VIEW
        ) {
            views[v] = true
            return
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) adopt(v.getChildAt(i), depth + 1)
        }
    }

    /**
     * The keyguard's notification combine (`nsslLockYPosition_delegate$lambda...`) is what
     * lifts the rows above the fingerprint sensor. Once the print is hidden, that avoidance is
     * wrong: the rows should use the space. The combine's inputs carry the two booleans at
     * indexes 5 and 6; forcing them false is HMC's fpavoid=1 ("always sinks"), not a guess.
     *
     * The lambda's R8 ordinal changes per build, so classes are found by the shape HMC uses:
     * a dex entry whose name starts with the panel's field lambda prefix and ends with the
     * combine transform suffix. The ordinal loop is only a fallback for loaders whose dex
     * tables cannot be walked.
     */
    private fun hookAvoidance(module: XposedModule, classLoader: ClassLoader) {
        val classes = findAvoidCombineClasses(classLoader)
        if (classes.isEmpty()) {
            HookLogger.w(TAG, "no nsslLockYPosition combine on this build; avoidance stays OEM")
            return
        }
        var hooked = 0
        for (cls in classes) {
            for (method in cls.declaredMethods) {
                if (method.name != "invoke" || method.parameterCount != 3) continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, AvoidHooker)
                    hooked++
                }.onFailure { HookLogger.w(TAG, "avoid combine hook failed", it) }
            }
            hookPolicyFlow(module, classLoader, cls)
        }
        avoidHooked = hooked
        HookLogger.w(TAG, "avoidance hooks installed=$hooked classes=${classes.size}")
    }

    private fun findAvoidCombineClasses(classLoader: ClassLoader): List<Class<*>> {
        val names = LinkedHashSet<String>()
        runCatching {
            val base = Class.forName("dalvik.system.BaseDexClassLoader")
            val pathListField = base.getDeclaredField("pathList").apply { isAccessible = true }
            val pathList = pathListField.get(classLoader) ?: return@runCatching
            val elementsField = pathList.javaClass.getDeclaredField("dexElements")
                .apply { isAccessible = true }
            val elements = elementsField.get(pathList) as? Array<*> ?: return@runCatching
            for (element in elements) {
                val dexField = element?.javaClass?.getDeclaredField("dexFile")
                    ?.apply { isAccessible = true } ?: continue
                val dex = dexField.get(element) ?: continue
                val entries = dex.javaClass.getMethod("entries").invoke(dex)
                    as? java.util.Enumeration<*> ?: continue
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement() as? String ?: continue
                    val normalized = name.replace('/', '.')
                    if (normalized.startsWith(AVOID_PREFIX) &&
                        normalized.endsWith(AVOID_SUFFIX)
                    ) {
                        names += normalized
                    }
                }
            }
        }.onFailure { HookLogger.w(TAG, "dex walk for the avoid combine failed", it) }
        if (names.isEmpty()) {
            for (i in 1..400) names += AVOID_PREFIX + "$" + i + AVOID_SUFFIX
        }
        return names.mapNotNull {
            runCatching { Class.forName(it, false, classLoader) }.getOrNull()
        }
    }

    /**
     * The transform `$1$3` is collected by its enclosing `$1` combined flow, which owns the
     * 7-element input array. Appending an 8th MutableStateFlow lets us wake the combine when
     * the switch moves; the OEM's own seven inputs stay untouched.
     */
    private fun hookPolicyFlow(module: XposedModule, classLoader: ClassLoader, combine: Class<*>) {
        val name = combine.name
        if (!name.endsWith("\$3")) return
        val enclosing = runCatching {
            Class.forName(name.substring(0, name.length - 2), false, classLoader)
        }.getOrNull() ?: return
        var hooked = 0
        for (method in enclosing.declaredMethods) {
            if (method.name != "collect" || method.parameterCount != 2) continue
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, PolicyCollectHooker)
                runCatching { module.deoptimize(method) }
                hooked++
            }.onFailure { HookLogger.w(TAG, "policy collect hook failed", it) }
        }
        HookLogger.w(TAG, "policy collect hooks=$hooked on ${enclosing.simpleName}")
    }

    private object PolicyCollectHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching { attachPolicy(chain.thisObject) }
                .onFailure { HookLogger.w(TAG, "policy attach failed", it) }
            return chain.proceed()
        }
    }

    private fun attachPolicy(combined: Any?) {
        if (combined == null) return
        for (field in combined.javaClass.declaredFields) {
            if (!field.type.isArray) continue
            val flowClass = field.type.componentType ?: continue
            if (!flowClass.isInterface) continue
            field.isAccessible = true
            val original = field.get(combined) as? Array<*> ?: continue
            if (original.size != 7) continue
            @Suppress("UNCHECKED_CAST")
            val inputs = java.lang.reflect.Array.newInstance(flowClass, 8) as Array<Any?>
            System.arraycopy(original, 0, inputs, 0, 7)
            val pkg = flowClass.name.substringBeforeLast('.', flowClass.name)
            val policy = Class.forName("$pkg.StateFlowKt", false, flowClass.classLoader)
                .getMethod("MutableStateFlow", Any::class.java)
                .invoke(null, policyMode())
            inputs[7] = policy
            field.set(combined, inputs)
            policyFlows.add(WeakReference(policy))
            HookLogger.w(TAG, "policy flow attached mode=${policyMode()}")
            return
        }
    }

    private fun policyMode(): Int = if (hide()) 1 else 0

    private fun refreshPolicy() {
        val mode = policyMode()
        var updated = 0
        synchronized(policyFlows) {
            val it = policyFlows.iterator()
            while (it.hasNext()) {
                val policy = it.next().get()
                if (policy == null) {
                    it.remove()
                    continue
                }
                runCatching {
                    policy.javaClass.getMethod("setValue", Any::class.java)
                        .invoke(policy, mode)
                    updated++
                }
            }
        }
        if (updated > 0) HookLogger.w(TAG, "policy flow refreshed mode=$mode flows=$updated")
    }

    private object AvoidHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val args = chain.args
            @Suppress("UNCHECKED_CAST")
            val values = args.getOrNull(1) as? Array<Any?> ?: return chain.proceed()
            if (values.size != 7 && values.size != 8) return chain.proceed()
            // Mode 1 = sink (print hidden, avoid nothing), 2 = always lift. The policy flow's
            // value wins for this emission; a 7-element emission follows the switch.
            val mode = (values.getOrNull(7) as? Int) ?: policyMode()
            if (mode == 0) return chain.proceed()
            val copy = values.copyOf()
            copy[5] = mode == 2
            copy[6] = mode == 2
            logSuppress("avoid rewrite mode=$mode")
            @Suppress("UNCHECKED_CAST")
            val next = arrayOf<Any?>(args[0], copy, args.getOrNull(2)) as Array<Any>
            return chain.proceed(next)
        }
    }

    /**
     * The transform emits `Triple(lift, y, icHeight)`; `y` is where the media header lands.
     * Adding the leftover distance to `y` drops the card onto the island row - the one place
     * MIUI does not re-base our write (2026-11-28).
     */
    private fun appContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()
}
