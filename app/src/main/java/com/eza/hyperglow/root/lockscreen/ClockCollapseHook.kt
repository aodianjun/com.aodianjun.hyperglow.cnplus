package com.eza.hyperglow.root.lockscreen

import android.graphics.RectF
import android.view.View
import android.view.ViewTreeObserver
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Drives the OEM lock-screen clock into its collapsed (notification-squeezed) pose while the
 * multi-line lyric stack is up.
 *
 * HyperMusicCover's clock collapse has two hands: it holds the OEM notification-Y at the clock's
 * squeeze floor (the OEM variable-font squeeze), and on every pre-draw it additionally maps the
 * clock's ink onto the small cover pose itself. The second half is essential on clock styles
 * whose OEM squeeze is only a translation (timeHeight == timeMinHeight == adaptTimeHeight), where
 * holding y alone changes nothing visible. This port does both: hold the floor Y, and scale the
 * `time_group` clock views around their top-centre down to the HMC default collapsed height
 * (36dp) while lyrics are visible. Original transforms and the last OEM Y are restored on hide.
 *
 * Two OEM channels exist (verified against HMC's OS4 notes):
 *  - all_in_one (`time_group` present): KeyguardClockContainer.notifStateChange forwards to
 *    AllInOneClockAnimation, which calls KeyguardClockNotifInteractor.setNotifY(y) — the
 *    coercion has to happen at setNotifY; rewriting notifStateChange's Y/anim enum on this
 *    style desyncs ClockBaseAnimation's "did y change" early-out and parked the font animation.
 *  - classic (no `time_group`): setNotifY is never called; notifStateChange itself is the only
 *    channel and is coerced directly.
 *
 * Y semantics: smaller y = more squeeze (down to the floor). The old port used
 * `max(requested, cardTop)`, which never forced a smaller y — with the unobstructed sentinel or
 * a normal OEM request larger than the floor the clock could never shrink at all.
 */
internal object ClockCollapseHook {

    private const val TAG = "ClockCollapse"
    private const val CLS_CONTAINER = "com.android.keyguard.clock.KeyguardClockContainer"
    private const val CLS_INTERACTOR =
        "com.android.keyguard.interactor.KeyguardClockNotifInteractor"

    /** Upstream HMC fallback floor when ClockResult cannot be read yet. */
    private const val FALLBACK_FLOOR_DP = 246.7f
    /** Both clock containers: HyperOS renders hour in background and minute in foreground. */
    private val CLOCK_ROOT_IDS = arrayOf(
        "miui_keyguard_clock_container",
        "miui_keyguard_foreground_clock_container"
    )
    /** How often the squeeze floor is re-read while holding (layout changes are rare). */
    private const val RESOLVE_INTERVAL_MS = 500L
    @Volatile private var lastResolveAtMs = 0L

    @Volatile private var installed = false
    @Volatile private var active = false
    /** The OEM Y we are holding the clock at while [active]. NaN = not holding. */
    @Volatile private var holdY = Float.NaN
    /** Last Y the system itself asked for; restored when the stack goes away. */
    @Volatile private var lastSystemY = Float.NaN
    @Volatile private var lastApplied = Float.NaN
    @Volatile private var container: View? = null
    @Volatile private var interactor: Any? = null
    @Volatile private var selfDriving = false
    @Volatile private var typeClass: Class<*>? = null
    @Volatile private var timeGroupResId = 0
    /** HMC's default collapsed clock height (dp); also the cover look's row height. */
    private const val COLLAPSED_HEIGHT_DP = 36f
    /** Collapsed date row height (dp) — the date shrinks with the clock and sits above it. */
    private const val COLLAPSED_DATE_HEIGHT_DP = 16f
    private const val DATE_CLOCK_GAP_DP = 10f
    private const val MIN_SCALE = 0.10f
    private const val MAX_SCALE = 0.85f
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var preDrawRoot: View? = null
    private val originalTransforms = WeakHashMap<View, OriginalTransform>()

    private data class OriginalTransform(
        val pivotX: Float,
        val pivotY: Float,
        val scaleX: Float,
        val scaleY: Float,
        val translationX: Float,
        val translationY: Float
    )

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (installed) return
        installed = true
        val containerCls = resolve(classLoader, CLS_CONTAINER)
        if (containerCls == null) {
            HookLogger.w(TAG, "clock container unresolved: $CLS_CONTAINER")
        } else {
            var hooked = 0
            for (method in containerCls.declaredMethods) {
                if (method.name != "notifStateChange" || method.parameterCount != 3) continue
                val params = method.parameterTypes
                if (params[0] != java.lang.Float.TYPE || params[1] != java.lang.Boolean.TYPE) continue
                if (!params[2].isEnum) continue
                typeClass = params[2]
                runCatching {
                    HookRegistry.hook(module, "clock-collapse", method, ContainerHooker())
                    hooked++
                }.onFailure { HookLogger.w(TAG, "notifStateChange hook failed", it) }
            }
            // Capture the live container as soon as it attaches, before any notifStateChange
            // call: the blur layer and the first collapse target both need it.
            runCatching {
                val attach = findMethod(containerCls, "onAttachedToWindow")
                if (attach != null) {
                    HookRegistry.hook(module, "clock-collapse", attach, ContainerAttachHooker())
                }
            }.onFailure { HookLogger.w(TAG, "container attach hook failed", it) }
            HookLogger.i(TAG, "clock container hooked ($hooked notifStateChange overloads)")
        }

        val interactorCls = resolve(classLoader, CLS_INTERACTOR)
        if (interactorCls == null) {
            HookLogger.w(TAG, "clock interactor unresolved: $CLS_INTERACTOR")
            return
        }
        var setNotifY = 0
        for (method in interactorCls.declaredMethods) {
            if (method.name != "setNotifY" || method.parameterCount != 1) continue
            if (method.parameterTypes[0] != java.lang.Float.TYPE) continue
            runCatching {
                HookRegistry.hook(module, "clock-collapse", method, InteractorHooker())
                setNotifY++
            }.onFailure { HookLogger.w(TAG, "setNotifY hook failed", it) }
        }
        HookLogger.i(TAG, "clock interactor hooked ($setNotifY setNotifY overloads)")
    }

    /** Background flash attachment uses the captured clock container view (may be null). */
    fun clockContainerView(): View? = container

    /**
     * The lyric stack wants the collapsed clock. Called on the UI thread from the lockscreen
     * refresh pass; keeps the target in sync with the OEM's current clock layout and re-applies
     * while the target is not yet known/held.
     */
    fun setRoom(topPx: Float) {
        if (!topPx.isFinite()) {
            restore()
            return
        }
        if (!active) {
            active = true
            lastResolveAtMs = 0L
            HookLogger.i(TAG, "clock collapse on (room=$topPx)")
        }
        container?.let { ensurePreDraw(it.rootView) }
        refreshHold(topPx)
    }

    /** The lyric stack is gone: hand the clock back at the last OEM Y and undo our pose. */
    fun restore() {
        if (!active) return
        active = false
        removePreDraw()
        restoreTransforms()
        holdY = Float.NaN
        lastApplied = Float.NaN
        lastResolveAtMs = 0L
        val back = lastSystemY
        HookLogger.i(TAG, "clock collapse off (restore oemY=$back)")
        if (back.isFinite() && back < Float.MAX_VALUE / 2f) {
            applyY(back)
        } else {
            container?.let { runCatching { it.invalidate() } }
        }
    }

    private fun ensurePreDraw(root: View) {
        if (preDrawRoot === root && preDrawListener != null) return
        removePreDraw()
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (active) runCatching { applyCollapsedPose() }
            true
        }
        runCatching { root.viewTreeObserver.addOnPreDrawListener(listener) }
        preDrawRoot = root
        preDrawListener = listener
    }

    private fun removePreDraw() {
        val root = preDrawRoot
        val listener = preDrawListener
        preDrawRoot = null
        preDrawListener = null
        if (root != null && listener != null) {
            runCatching {
                val vto = root.viewTreeObserver
                if (vto.isAlive) vto.removeOnPreDrawListener(listener)
            }
        }
    }

    private fun restoreTransforms() {
        originalTransforms.keys.toList().forEach { v ->
            val orig = originalTransforms[v] ?: return@forEach
            runCatching {
                v.translationX = orig.translationX
                v.translationY = orig.translationY
                v.pivotX = orig.pivotX
                v.pivotY = orig.pivotY
                v.scaleX = orig.scaleX
                v.scaleY = orig.scaleY
            }
        }
        originalTransforms.clear()
    }

    /**
     * Every pre-draw while collapsed: measure the clock's real ink box from the TimeViews under
     * `time_group` in both clock containers (HyperOS splits hour/minute into background and
     * foreground trees), then map that ink onto HMC's cover pose — [COLLAPSED_HEIGHT_DP] tall,
     * horizontally centred, just below the date. Re-applied each frame so OEM relayouts and
     * animations underneath are absorbed; original transforms are restored on hide.
     */
    private fun applyCollapsedPose() {
        if (!active) return
        val c = container ?: return
        val root = c.rootView ?: return
        val targets = findClockTargets(root)
        val dateView = findDateView(root)
        if (targets.isEmpty() && dateView == null) return
        // Our own transform can leak into the next measurement (getTextBoundsWithPosition is
        // read off the parent's translated layout); return touched views to their original
        // transforms while measuring, then re-apply the pose below.
        for (v in targets + listOfNotNull(dateView)) {
            originalTransforms[v]?.let { orig ->
                v.translationX = orig.translationX
                v.translationY = orig.translationY
                v.pivotX = orig.pivotX
                v.pivotY = orig.pivotY
                v.scaleX = orig.scaleX
                v.scaleY = orig.scaleY
            }
        }
        val density = root.resources.displayMetrics.density
        val screenW = root.resources.displayMetrics.widthPixels

        // Date row: shrink it with the clock and keep it centred at its original top so the
        // small clock tucks in right under it (HMC's cover block: date above, clock below).
        var dateBottomTarget = Float.NaN
        if (dateView != null && dateView.width > 0 && dateView.height > 0) {
            val (lx, ly) = layoutScreenOrigin(root, dateView)
            val ox = lx + dateView.translationX
            val oy = ly + dateView.translationY
            val w = dateView.width.toFloat()
            val h = dateView.height.toFloat()
            if (w > 1f && h > 1f) {
                val dateScale = (COLLAPSED_DATE_HEIGHT_DP * density / h)
                    .coerceIn(0.35f, 1f)
                val dateTargetLeft = (screenW - w * dateScale) / 2f
                val dateTargetTop = oy
                applyPoseTransform(
                    dateView, ox, oy, dateScale,
                    boxLeft = ox, boxTop = oy,
                    targetLeft = dateTargetLeft, targetTop = dateTargetTop
                )
                dateBottomTarget = dateTargetTop + h * dateScale
            }
        }

        if (targets.isEmpty()) return
        // Gather each target's local ink rect and its original screen origin.
        data class Ink(val view: View, val originX: Float, val originY: Float, val rect: RectF)
        val inks = ArrayList<Ink>(targets.size)
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (v in targets) {
            if (v.width <= 0 || v.height <= 0) continue
            val rect = inkBoxLocal(v) ?: continue
            val (lx, ly) = layoutScreenOrigin(root, v)
            val ox = lx + v.translationX
            val oy = ly + v.translationY
            inks += Ink(v, ox, oy, rect)
            if (ox + rect.left < left) left = ox + rect.left
            if (oy + rect.top < top) top = oy + rect.top
            if (ox + rect.right > right) right = ox + rect.right
            if (oy + rect.bottom > bottom) bottom = oy + rect.bottom
        }
        if (inks.isEmpty()) return
        val inkW = right - left
        val inkH = bottom - top
        if (!(inkW > 1f) || !(inkH > 1f)) return
        val targetH = COLLAPSED_HEIGHT_DP * density
        val scale = (targetH / inkH).coerceIn(MIN_SCALE, MAX_SCALE)
        val gap = DATE_CLOCK_GAP_DP * density
        val targetTop = if (dateBottomTarget.isFinite()) dateBottomTarget + gap else top
        val targetLeft = (screenW - inkW * scale) / 2f
        for (ink in inks) {
            applyPoseTransform(
                ink.view, ink.originX, ink.originY, scale,
                boxLeft = left, boxTop = top,
                targetLeft = targetLeft, targetTop = targetTop
            )
        }
    }

    /**
     * Map an original screen box (boxLeft/boxTop + view origin ox/oy) with [scale] onto
     * (targetLeft, targetTop): affine P -> T + scale * (P - B.topLeft). With pivot (0,0), View
     * renders local q at origin + translation + scale*q, so translation =
     * T - s*B.topLeft - (1-s)*origin.
     */
    private fun applyPoseTransform(
        v: View,
        originX: Float,
        originY: Float,
        scale: Float,
        boxLeft: Float,
        boxTop: Float,
        targetLeft: Float,
        targetTop: Float
    ) {
        originalTransforms.getOrPut(v) {
            OriginalTransform(
                v.pivotX, v.pivotY, v.scaleX, v.scaleY,
                v.translationX, v.translationY
            )
        }
        val tx = targetLeft - scale * boxLeft - (1f - scale) * originX
        val ty = targetTop - scale * boxTop - (1f - scale) * originY
        if (abs(v.pivotX) > 0.01f) v.pivotX = 0f
        if (abs(v.pivotY) > 0.01f) v.pivotY = 0f
        if (abs(v.scaleX - scale) > 0.001f) v.scaleX = scale
        if (abs(v.scaleY - scale) > 0.001f) v.scaleY = scale
        if (abs(v.translationX - tx) > 0.05f) v.translationX = tx
        if (abs(v.translationY - ty) > 0.05f) v.translationY = ty
    }

    /** Real ink bounds of the TimeViews under [target] in its local coordinates. */
    private fun inkBoxLocal(target: View): RectF? {
        var box: RectF? = null
        fun visit(v: View, offX: Float, offY: Float, depth: Int) {
            if (depth > 4) return
            val isTimeView = v.javaClass.simpleName.contains("TimeView") ||
                v.javaClass.name.endsWith(".TimeView")
            if (isTimeView) {
                val r = timeViewInkRect(v)
                if (r != null) {
                    val screenLocalLeft = offX + v.left + r.left
                    val screenLocalTop = offY + v.top + r.top
                    val rect = RectF(screenLocalLeft, screenLocalTop,
                        screenLocalLeft + r.width(), screenLocalTop + r.height())
                    if (box == null) box = rect else box!!.union(rect)
                }
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) {
                    val child = v.getChildAt(i)
                    if (child.visibility == View.VISIBLE) {
                        visit(child, offX + v.left, offY + v.top, depth + 1)
                    }
                }
            }
        }
        if (target.visibility == View.VISIBLE) visit(target, 0f, 0f, 0)
        return box
    }

    private fun timeViewInkRect(v: View): RectF? {
        val m = findMethodNoArgs(v.javaClass, "getTextBoundsWithPosition") ?: return null
        val r = runCatching {
            m.isAccessible = true
            m.invoke(v) as? RectF
        }.getOrNull() ?: return null
        if (!r.width().isFinite() || !r.height().isFinite()) return null
        if (r.width() <= 0f || r.height() <= 0f) return null
        return r
    }

    /** Visible keyguard date text view ("text_area"), or null when the clock style has none. */
    private fun findDateView(root: View): View? {
        val id = runCatching {
            root.resources.getIdentifier("text_area", "id", "com.android.systemui")
        }.getOrDefault(0)
        if (id == 0) return null
        for (rootName in CLOCK_ROOT_IDS) {
            val rid = runCatching {
                root.resources.getIdentifier(rootName, "id", "com.android.systemui")
            }.getOrDefault(0)
            val rv = if (rid == 0) null else root.findViewById<View>(rid)
            val date = rv?.findViewById<View>(id) ?: continue
            if (date.isAttachedToWindow && date.visibility == View.VISIBLE &&
                date.width > 0 && date.height > 0
            ) return date
        }
        return null
    }

    private fun findMethodNoArgs(type: Class<*>, name: String): Method? {
        var c: Class<*>? = type
        while (c != null && c != Any::class.java) {
            val hit = runCatching { c!!.getDeclaredMethod(name) }.getOrNull()
            if (hit != null) return hit
            c = c.superclass
        }
        return null
    }

    /** The clock `time_group` views under both keyguard clock containers. */
    private fun findClockTargets(root: View): List<View> {
        var tgId = timeGroupResId
        if (tgId == 0) {
            tgId = runCatching {
                root.resources.getIdentifier("time_group", "id", "com.android.systemui")
            }.getOrDefault(0)
            if (tgId != 0) timeGroupResId = tgId
        }
        if (tgId == 0) return emptyList()
        val out = ArrayList<View>(2)
        for (rootName in CLOCK_ROOT_IDS) {
            val rid = runCatching {
                root.resources.getIdentifier(rootName, "id", "com.android.systemui")
            }.getOrDefault(0)
            if (rid == 0) continue
            val rootView = root.findViewById<View>(rid) ?: continue
            val target = rootView.findViewById<View>(tgId) ?: continue
            if (target.isAttachedToWindow && target.visibility == View.VISIBLE &&
                target.width > 0 && target.height > 0 && out.none { it === target }
            ) {
                out += target
            }
        }
        if (out.isEmpty()) {
            val target = container?.findViewById<View>(tgId)
            if (target != null && target.isAttachedToWindow &&
                target.visibility == View.VISIBLE && target.width > 0 && target.height > 0
            ) out += target
        }
        return out
    }

    /**
     * View's layout origin in screen pixels, absorbing ancestor translations (OEM's clock
     * placement moves the clock via a parent translation) but not the view's own current
     * scale/pivot; the caller adds the view's own translation.
     */
    private fun layoutScreenOrigin(root: View, v: View): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        var cur: View? = v
        var first = true
        while (cur != null && cur !== root) {
            x += cur.left
            y += cur.top
            if (!first) {
                x += cur.translationX
                y += cur.translationY
            }
            cur = cur.parent as? View
            first = false
        }
        val loc = IntArray(2)
        runCatching { root.getLocationOnScreen(loc) }
        return (loc[0] + x) to (loc[1] + y)
    }

    private fun refreshHold(room: Float) {
        if (!active) return
        val now = android.os.SystemClock.uptimeMillis()
        if (holdY.isFinite() && lastApplied.isFinite() && now - lastResolveAtMs < RESOLVE_INTERVAL_MS) {
            return
        }
        lastResolveAtMs = now
        val natural = naturalY()
        val target = collapseTargetY(natural)
        container?.let { ensurePreDraw(it.rootView) }
        if (!target.isFinite()) {
            // Container/interactor/clockResult not captured yet: the next refresh retries.
            return
        }
        if (holdY.isFinite() && abs(target - holdY) < 1f && lastApplied.isFinite() &&
            abs(lastApplied - target) < 1f
        ) return
        holdY = target
        applyY(target)
    }

    private fun collapseTargetY(natural: Float): Float {
        if (container == null) return Float.NaN
        // No clock-size setting in this port: default to the OEM's own squeeze floor (HMC's
        // targetY() returns floor when CLOCK_SIZE is unset too).
        val floor = floorY(natural)
        return if (floor.isFinite()) floor else Float.NaN
    }

    private fun naturalY(): Float {
        val y = lastSystemY
        if (y.isFinite() && y < Float.MAX_VALUE / 2f) return y
        // Unobstructed sentinel (or never heard from the OEM): derive the no-notification
        // boundary from the interactor's editable clock rect, like HMC's unobstructedClockY.
        val c = container ?: return Float.NaN
        runCatching {
            val it = field(c, "keyguardClockNotifInteractor") ?: return@runCatching
            val rect = field(it, "maxEditRect") as? android.graphics.Rect
            if (rect != null && rect.bottom > 0) {
                val margin = num(field(it, "clockNotificationMargin"))
                if (margin.isFinite()) return rect.bottom.toFloat() + margin
            }
            val h = c.resources.displayMetrics.heightPixels
            if (h > 0) return h.toFloat()
        }
        return Float.NaN
    }

    /**
     * Where the OEM's squeeze bottoms out, read off its own ClockResult (same derivation as
     * HMC's ClockCollapse.floorY): above the floor timeHeight = y - offset, below it timeHeight
     * sits at timeMinHeight while clockTranslationY = y - floor.
     */
    private fun floorY(natural: Float): Float {
        var derived = Float.NaN
        var how = ""
        val c = container
        val y = if (holdY.isFinite()) holdY else natural
        if (c != null && y.isFinite()) {
            runCatching {
                val it = field(c, "keyguardClockNotifInteractor")
                val res = it?.let { field(it, "clockResult") }
                if (it != null && res != null) {
                    val h = num(field(res, "timeHeight"))
                    val tr = num(field(res, "clockTranslationY"))
                    val min = num(field(it, "timeMinHeight"))
                    val max = num(field(it, "adaptTimeHeight"))
                    when {
                        h > min + 0.5f && h < max - 0.5f -> {
                            derived = y - h + min
                            how = "height"
                        }
                        tr < -0.5f && abs(h - min) <= 0.5f -> {
                            derived = y - tr
                            how = "translation"
                        }
                        abs(h - min) <= 0.5f -> {
                            derived = y
                            how = "at-floor"
                        }
                        h >= max - 0.5f && max > min -> {
                            derived = y - (max - min)
                            how = "estimated"
                        }
                    }
                }
            }.onFailure { HookLogger.w(TAG, "floor read failed", it) }
        }
        val density = c?.resources?.displayMetrics?.density ?: 1f
        val screenH = c?.resources?.displayMetrics?.heightPixels ?: 0
        val sane = derived.isFinite() && derived > 0f &&
            (screenH == 0 || derived < screenH) &&
            (!natural.isFinite() || derived <= natural + 0.5f)
        val floor = if (sane) {
            derived
        } else {
            if (natural.isFinite() && natural < Float.MAX_VALUE / 2f &&
                (screenH == 0 || natural <= screenH * 1.5f)
            ) {
                natural
            } else {
                FALLBACK_FLOOR_DP * density
            }
        }
        if (floor != lastLoggedFloor) {
            lastLoggedFloor = floor
            val it = itOrNull()
            val res = field(it, "clockResult")
            HookLogger.i(
                TAG,
                "floor=$floor ($how) natural=$natural derived=$derived " +
                    "h=${num(field(res, "timeHeight"))} " +
                    "tr=${num(field(res, "clockTranslationY"))} " +
                    "min=${num(field(it, "timeMinHeight"))} " +
                    "max=${num(field(it, "adaptTimeHeight"))} " +
                    "rawNotifY=${num(field(it, "rawNotifY"))}"
            )
        }
        return floor
    }

    private fun itOrNull(): Any? {
        val c = container ?: return null
        return field(c, "keyguardClockNotifInteractor")
    }

    @Volatile private var lastLoggedFloor = Float.NaN

    private fun applyY(y: Float) {
        val c = container ?: return
        val tc = typeClass ?: return
        if (!tc.isEnum) return
        val method = findMethod(
            c.javaClass,
            "notifStateChange",
            java.lang.Float.TYPE,
            java.lang.Boolean.TYPE,
            tc
        ) ?: return
        val type = enumConstant(method.parameterTypes[2], "STATE_CHANGED") ?: return
        selfDriving = true
        try {
            method.isAccessible = true
            // HMC's applyY: KeyguardClockContainer's second arg is isDragOrFling and
            // AllInOneClockAnimation reads withAnim = !isDragOrFling. true => snap in this
            // frame (what per-frame driving needs); false => Folme animates.
            method.invoke(c, y, true, type)
            lastApplied = y
            c.invalidate()
        } catch (t: Throwable) {
            HookLogger.w(TAG, "applyY($y) failed", t)
        } finally {
            selfDriving = false
        }
    }

    private class ContainerAttachHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            (chain.thisObject as? View)?.let { v ->
                container = v
                if (timeGroupResId == 0) {
                    timeGroupResId = v.resources.getIdentifier(
                        "time_group", "id", "com.android.systemui"
                    )
                }
            }
            return chain.proceed()
        }
    }

    private class ContainerHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val args = chain.args
            if (args.size != 3) return chain.proceed()
            val v = chain.thisObject as? View
            if (v != null && container !== v) {
                container = v
                if (timeGroupResId == 0) {
                    timeGroupResId = v.resources.getIdentifier(
                        "time_group", "id", "com.android.systemui"
                    )
                }
            }
            (args[2] as? Enum<*>)?.javaClass?.let { typeClass = it }
            val requested = (args[0] as? Number)?.toFloat() ?: Float.NaN
            if (!selfDriving) lastSystemY = requested
            // all_in_one path: leave this call untouched; ownership lives at setNotifY.
            if (v != null && hasTimeGroup(v)) return chain.proceed()
            if (active && holdY.isFinite()) {
                val copy = args.toTypedArray()
                copy[0] = holdY
                return chain.proceed(copy)
            }
            return chain.proceed()
        }
    }

    private class InteractorHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val args = chain.args
            if (args.size != 1) return chain.proceed()
            interactor = chain.thisObject
            val requested = (args[0] as? Number)?.toFloat() ?: Float.NaN
            if (!selfDriving) lastSystemY = requested
            if (active && holdY.isFinite()) {
                val copy = args.toTypedArray()
                copy[0] = holdY
                return chain.proceed(copy)
            }
            return chain.proceed()
        }
    }

    private fun hasTimeGroup(root: View): Boolean {
        var id = timeGroupResId
        if (id == 0) {
            id = runCatching {
                root.resources.getIdentifier("time_group", "id", "com.android.systemui")
            }.getOrDefault(0)
            if (id != 0) timeGroupResId = id
        }
        if (id == 0) return false
        return runCatching { root.findViewById<View>(id) != null }.getOrDefault(false)
    }

    private fun enumConstant(type: Class<*>, name: String): Any? {
        val constants = type.enumConstants ?: return null
        return constants.firstOrNull { (it as? Enum<*>)?.name == name } ?: constants.firstOrNull()
    }

    private fun field(obj: Any?, name: String): Any? {
        if (obj == null) return null
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            val hit = runCatching {
                val f = c!!.getDeclaredField(name)
                f.isAccessible = true
                f.get(obj)
            }.getOrNull()
            if (hit != null) return hit
            c = c.superclass
        }
        return null
    }

    private fun num(value: Any?): Float = when (value) {
        is Number -> value.toFloat()
        else -> Float.NaN
    }

    private fun findMethod(
        type: Class<*>,
        name: String,
        vararg params: Class<*>
    ): Method? {
        var c: Class<*>? = type
        while (c != null && c != Any::class.java) {
            val hit = runCatching { c!!.getDeclaredMethod(name, *params) }.getOrNull()
            if (hit != null) return hit
            c = c.superclass
        }
        return null
    }

    private fun resolve(classLoader: ClassLoader, name: String): Class<*>? =
        runCatching { Class.forName(name, false, classLoader) }.getOrNull()
}
