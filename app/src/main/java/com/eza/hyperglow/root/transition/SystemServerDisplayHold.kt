package com.eza.hyperglow.root.transition

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the primary display panel alive while HyperOS is still bringing up the AOD dream.
 *
 * On this build DisplayPowerController turns the panel completely OFF right after the native
 * screen fade, then spends ~1.5-2.3s loading/attaching MiuiDozeService before requesting
 * STATE_DOZE. SurfaceFlinger still composites our high-layer lyric during that gap (which is
 * why screenrecord looks continuous), but the physical panel is dark. HyperAlive solves the
 * same issue in system_server by holding STATE_ON through the display-off transition.
 *
 * We do the minimal equivalent for AOD-enabled displays: when DisplayPowerController starts
 * an OFF transition, skip the setScreenState(OFF) call and keep the last positive brightness
 * until the real DOZE state arrives (or a short safety timeout fires and re-evaluates).
 * This never touches wake/unlock, input, or WindowManager state.
 */
internal object SystemServerDisplayHold {
    private const val FEATURE_ID = "aod-display-hold"
    private const val TAG = "SystemServerDisplayHold"
    private const val DISPLAY_STATE_OFF = 1
    private const val DISPLAY_STATE_ON = 2
    private const val DISPLAY_STATE_DOZE = 3
    private const val HOLD_WINDOW_MS = 4_000L
    private const val SLEEP_WINDOW_MS = 4_500L
    private const val FALLBACK_BRIGHTNESS = 0.01f
    private const val MAX_HOLD_BRIGHTNESS = 0.15f
    private const val MIN_HOLD_BRIGHTNESS = 0.0005f

    private const val DISPLAY_POWER_CONTROLLER =
        "com.android.server.display.DisplayPowerController"
    private const val DISPLAY_POWER_CONTROLLER_IMPL =
        "com.android.server.display.DisplayPowerControllerImpl"
    private const val DISPLAY_POWER_STATE = "com.android.server.display.DisplayPowerState"
    private const val POWER_GROUP = "com.android.server.power.PowerGroup"
    private const val LOCAL_DISPLAY_CALLBACK =
        "com.android.server.display.LocalDisplayAdapter\$LocalDisplayDevice\$2"

    private val hookedKeys = Collections.synchronizedSet(HashSet<String>())
    private val retryStarted = AtomicBoolean(false)

    @Volatile
    private var aodEnabled: Boolean? = null
    @Volatile
    private var settingWatcherStarted = false
    @Volatile
    private var holdClampLogged = false

    @Volatile
    private var holdActive = false
    @Volatile
    private var holdUntilUptime = 0L
    @Volatile
    private var lastPositiveBrightness = Float.NaN
    @Volatile
    private var lastPositiveSdr = Float.NaN
    @Volatile
    private var sleepWindowUntil = 0L
    @Volatile
    private var sleepSignalAvailable = false
    @Volatile
    private var holdTimedOut = false
    @Volatile
    private var waitingOffAnimatorCalls = 0
    private var dpcRef = WeakReference<Any>(null)
    private var dpcHandler: Handler? = null

    private val cleanupRunnable = Runnable { cleanupTimedOutHold() }
    private val updateRunnable = Runnable { requestDpcUpdate(dpcRef.get()) }

    fun install(module: XposedModule, classLoader: ClassLoader) {
        val loaders = ArrayList<ClassLoader>(4)
        loaders += classLoader
        runCatching { ClassLoader.getSystemClassLoader() }.getOrNull()?.let {
            if (it !in loaders) loaders += it
        }
        runCatching { Thread.currentThread().contextClassLoader }.getOrNull()?.let {
            if (it !in loaders) loaders += it
        }
        getSystemContext()?.classLoader?.let {
            if (it !in loaders) loaders += it
        }
        var missing = 0
        val dpc = resolveClass(DISPLAY_POWER_CONTROLLER, loaders) ?: run {
            missing++
            null
        }
        val impl = resolveClass(DISPLAY_POWER_CONTROLLER_IMPL, loaders)
        val powerState = resolveClass(DISPLAY_POWER_STATE, loaders) ?: run {
            missing++
            null
        }
        if (missing > 0) {
            startRetry(module, loaders)
            HookLogger.w(TAG, "display power classes missing=$missing retry scheduled")
            return
        }
        if (dpc != null) {
            hookMethods(module, dpc, "animateScreenStateChange") { ScreenStateChangeHooker }
            hookMethods(module, dpc, "animateScreenBrightness") { BrightnessHooker }
            hookMethods(module, dpc, "setScreenState") { method ->
                ScreenStateHooker(defaultReturnValue(method.returnType))
            }
            hookMethods(module, dpc, "prepareColorFade") { ColorFadeHooker }
        }
        if (impl != null) {
            hookMethods(module, impl, "setScreenState") { method ->
                ScreenStateHooker(defaultReturnValue(method.returnType))
            }
            hookMethods(module, impl, "prepareColorFade") { ColorFadeHooker }
            val waitHooks = hookMethods(module, impl, "setWaitingScreenOffAnimator") {
                WaitingScreenOffAnimatorHooker
            }
            if (waitHooks > 0) {
                HookLogger.w(TAG, "Screen-off animator wait hook installed hooks=$waitHooks")
            }
        }
        if (powerState != null) {
            hookMethods(module, powerState, "setScreenState") { method ->
                ScreenStateHooker(defaultReturnValue(method.returnType))
            }
            hookMethods(module, powerState, "prepareColorFade") { ColorFadeHooker }
            hookMethods(module, powerState, "setScreenBrightness") { DisplayPowerBrightnessHooker }
            hookMethods(module, powerState, "setSdrScreenBrightness") { DisplayPowerBrightnessHooker }
            hookMethods(module, powerState, "updateSdrScreenBrightness") { DisplayPowerBrightnessHooker }
        }
        val localCallback = resolveClass(LOCAL_DISPLAY_CALLBACK, loaders)
        if (localCallback != null) {
            hookMethods(module, localCallback, "setDisplayBrightness") { LocalDisplayBrightnessHooker }
            hookMethods(module, localCallback, "setDisplayState") { LocalDisplayStateHooker }
        } else {
            HookLogger.w(TAG, "LocalDisplayAdapter callback class missing")
        }
        val powerGroup = resolveClass(POWER_GROUP, loaders)
        if (powerGroup != null) {
            val count = hookMethods(module, powerGroup, "setWakefulnessLocked") { PowerWakefulnessHooker }
            if (count > 0) {
                sleepSignalAvailable = true
                HookLogger.w(TAG, "Sleep signal hook installed hooks=$count")
            }
        }
        startAodSettingWatcher()
        HookLogger.w(
            TAG,
            "Display hold hooks ready dpc=${dpc != null} impl=${impl != null} state=${powerState != null} " +
                "localCallback=${localCallback != null} powerGroup=${powerGroup != null} " +
                "sleepSignal=$sleepSignalAvailable"
        )
    }

    private fun startRetry(module: XposedModule, loaders: List<ClassLoader>) {
        if (!retryStarted.compareAndSet(false, true)) return
        Thread({
            var attempt = 0
            while (attempt < 120) {
                Thread.sleep(500)
                attempt++
                val dpc = resolveClass(DISPLAY_POWER_CONTROLLER, loaders)
                val powerState = resolveClass(DISPLAY_POWER_STATE, loaders)
                if (dpc != null && powerState != null) {
                    install(module, dpc.classLoader ?: ClassLoader.getSystemClassLoader())
                    return@Thread
                }
            }
        }, "hyperglow-display-hold-retry").apply { isDaemon = true }.start()
    }

    private fun hookMethods(
        module: XposedModule,
        clazz: Class<*>,
        name: String,
        makeHooker: (java.lang.reflect.Method) -> Hooker
    ): Int {
        var installed = 0
        for (method in clazz.declaredMethods) {
            if (method.name != name) continue
            val key = "${clazz.name}#${method.name}(${method.parameterTypes.joinToString(",") { it.name }})"
            if (!hookedKeys.add(key)) continue
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, makeHooker(method))
            }.onSuccess {
                installed++
                HookLogger.w(TAG, "Hook installed $key")
            }.onFailure {
                hookedKeys.remove(key)
                HookLogger.w(TAG, "Hook failed $key", it)
            }
        }
        return installed
    }

    private fun resolveClass(name: String, loaders: List<ClassLoader>): Class<*>? {
        val candidates = LinkedHashSet<ClassLoader>(loaders)
        runCatching { Thread.currentThread().contextClassLoader }.getOrNull()?.let(candidates::add)
        runCatching { getSystemContext()?.classLoader }.getOrNull()?.let(candidates::add)
        runCatching { ClassLoader.getSystemClassLoader() }.getOrNull()?.let(candidates::add)
        for (loader in candidates) {
            runCatching { Class.forName(name, false, loader) }.getOrNull()?.let { return it }
        }
        return null
    }

    private object ScreenStateChangeHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching {
                val target = (chain.args.getOrNull(0) as? Number)?.toInt() ?: return@runCatching
                val self = chain.thisObject ?: return@runCatching
                if (!isPrimaryDisplay(self)) return@runCatching
                when (target) {
                    DISPLAY_STATE_OFF -> if (!holdActive) startHold(self)
                    DISPLAY_STATE_DOZE -> if (holdActive) clearHold("animate-doze")
                    DISPLAY_STATE_ON -> if (holdActive) clearHold("animate-on")
                }
            }.onFailure { HookLogger.w(TAG, "animate state hook error", it) }
            return chain.proceed()
        }
    }

    private class ScreenStateHooker(private val fallback: Any?) : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching {
                val state = (chain.args.getOrNull(0) as? Number)?.toInt() ?: return@runCatching
                val self = chain.thisObject ?: return@runCatching
                if (!isPrimaryDisplay(self)) return@runCatching
                when (state) {
                    DISPLAY_STATE_OFF -> {
                        if (!holdActive && self.javaClass.name == DISPLAY_POWER_CONTROLLER) {
                            startHold(self)
                        }
                        if (holdActive) {
                            HookLogger.iThrottled(
                                key = "display-hold-block-off",
                                windowMs = 1_000L,
                                area = TAG,
                                message = { "Hold panel ON: skipped setScreenState(OFF)" }
                            )
                            return fallback
                        }
                    }
                    DISPLAY_STATE_DOZE -> if (holdActive) clearHold("set-doze")
                    DISPLAY_STATE_ON -> if (holdActive) clearHold("set-on")
                }
            }.onFailure { HookLogger.w(TAG, "screen state hook error", it) }
            return chain.proceed()
        }
    }

    private object PowerWakefulnessHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching {
                val self = chain.thisObject ?: return@runCatching
                val groupId = (readField(self, "mGroupId") as? Number)?.toInt() ?: return@runCatching
                if (groupId != 0) return@runCatching
                val next = (chain.args.getOrNull(0) as? Number)?.toInt() ?: return@runCatching
                val previous = (readField(self, "mWakefulness") as? Number)?.toInt()
                when {
                    next == 1 -> {
                        if (sleepWindowUntil != 0L) {
                            sleepWindowUntil = 0L
                            holdTimedOut = false
                            waitingOffAnimatorCalls = 0
                            HookLogger.w(TAG, "Wake signal: sleep window cleared")
                            if (holdActive) clearHold("power-awake")
                        }
                    }
                    next == 0 || next == 3 -> {
                        if (previous == 1 || previous == 2) {
                            sleepWindowUntil = SystemClock.uptimeMillis() + SLEEP_WINDOW_MS
                            holdTimedOut = false
                            waitingOffAnimatorCalls = 0
                            HookLogger.w(TAG, "Sleep intent window armed ms=$SLEEP_WINDOW_MS")
                        }
                    }
                }
            }.onFailure { HookLogger.w(TAG, "power wakefulness hook error", it) }
            return chain.proceed()
        }
    }

    /**
     * DisplayPowerControllerImpl calls setWaitingScreenOffAnimator(true) twice during one
     * sleep: the first waits for the screen-fade shader (~0.36s), then after the shader
     * reports completion it arms a second wait with no animation left, which stalls for the
     * fixed 1s timeout before DreamManager starts AOD. Keep the first wait so the fade stays
     * smooth and skip only the redundant follow-up waits of the same sleep cycle.
     */
    private object WaitingScreenOffAnimatorHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val enabled = chain.args.firstOrNull() as? Boolean ?: return chain.proceed()
            if (!enabled) return chain.proceed()
            if (!holdActive || aodEnabled == false) return chain.proceed()
            if (sleepSignalAvailable &&
                SystemClock.uptimeMillis() > sleepWindowUntil
            ) return chain.proceed()
            val attempt = ++waitingOffAnimatorCalls
            if (attempt <= 1) return chain.proceed()
            HookLogger.i(
                TAG,
                "Skip redundant screen-off animator wait attempt=$attempt"
            )
            val adjusted = chain.args.toTypedArray()
            adjusted[0] = false
            return chain.proceed(adjusted)
        }
    }

    private object ColorFadeHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            if (holdActive && isPrimaryDisplay(chain.thisObject)) {
                return false
            }
            return chain.proceed()
        }
    }

    private object BrightnessHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching {
                val self = chain.thisObject ?: return@runCatching
                if (!isPrimaryDisplay(self)) return@runCatching
                val args = chain.args
                val target = (args.getOrNull(0) as? Number)?.toFloat()
                val sdr = (args.getOrNull(1) as? Number)?.toFloat()
                if (target != null && target.isFinite() && target > 0f) {
                    lastPositiveBrightness = target
                }
                if (sdr != null && sdr.isFinite() && sdr > 0f) {
                    lastPositiveSdr = sdr
                }
                if (!holdActive || target == null || sdr == null) return@runCatching
                if (target > 0f && sdr > 0f) {
                    // Real doze/wake brightness target: let it through and remember it.
                    return@runCatching
                }
                val safeB = safeHoldBrightness()
                val safeSdr = safeHoldSdr()
                val adjusted = args.toTypedArray()
                adjusted[0] = safeB
                if (adjusted.size > 1) adjusted[1] = safeSdr
                if (adjusted.size > 2) {
                    val rate = (adjusted[2] as? Number)?.toFloat()
                    if (rate == null || !rate.isFinite() || rate <= 0f) {
                        adjusted[2] = (safeB / 0.2f).coerceAtLeast(0.001f)
                    }
                }
                return chain.proceed(adjusted)
            }.onFailure { HookLogger.w(TAG, "brightness hook error", it) }
            return chain.proceed()
        }
    }

    private object DisplayPowerBrightnessHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching {
                if (!holdActive || !isPrimaryDisplay(chain.thisObject)) return@runCatching
                val args = chain.args
                val value = (args.getOrNull(0) as? Number)?.toFloat() ?: return@runCatching
                if (!value.isFinite()) return@runCatching
                val floor = safeHoldBrightness()
                if (value >= floor) return@runCatching
                val adjusted = args.toTypedArray()
                adjusted[0] = floor
                if (!holdClampLogged) {
                    holdClampLogged = true
                    HookLogger.w(TAG, "Display hold clamped power-state brightness $value -> $floor")
                }
                return chain.proceed(adjusted)
            }.onFailure { HookLogger.w(TAG, "power brightness hook error", it) }
            return chain.proceed()
        }
    }

    private object LocalDisplayBrightnessHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching {
                if (!holdActive || !isPrimaryLocalDisplay(chain.thisObject)) return@runCatching
                val args = chain.args
                val brightness = (args.getOrNull(0) as? Number)?.toFloat()
                val sdr = (args.getOrNull(1) as? Number)?.toFloat()
                if (brightness == null && sdr == null) return@runCatching
                val safeB = safeHoldBrightness()
                val safeSdr = safeHoldSdr()
                val adjusted = args.toTypedArray()
                var changed = false
                if (brightness != null && brightness.isFinite() && brightness < safeB) {
                    adjusted[0] = safeB
                    changed = true
                }
                if (sdr != null && sdr.isFinite() && sdr < safeSdr) {
                    adjusted[1] = safeSdr
                    changed = true
                }
                if (!changed) return@runCatching
                if (!holdClampLogged) {
                    holdClampLogged = true
                    HookLogger.w(
                        TAG,
                        "Display hold clamped panel brightness b=$brightness sdr=$sdr " +
                            "-> $safeB/$safeSdr"
                    )
                }
                return chain.proceed(adjusted)
            }.onFailure { HookLogger.w(TAG, "local brightness hook error", it) }
            return chain.proceed()
        }
    }

    private object LocalDisplayStateHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            runCatching {
                if (!holdActive || !isPrimaryLocalDisplay(chain.thisObject)) return@runCatching
                val state = (chain.args.getOrNull(0) as? Number)?.toInt() ?: return@runCatching
                if (state == DISPLAY_STATE_OFF) {
                    if (!holdClampLogged) {
                        holdClampLogged = true
                        HookLogger.w(TAG, "Display hold blocked panel state OFF at LocalDisplayAdapter")
                    }
                    return null
                }
            }.onFailure { HookLogger.w(TAG, "local state hook error", it) }
            return chain.proceed()
        }
    }

    private fun safeHoldBrightness(): Float {
        val last = lastPositiveBrightness
        val base = if (last.isFinite() && last > 0f) last else FALLBACK_BRIGHTNESS
        return base.coerceIn(MIN_HOLD_BRIGHTNESS, MAX_HOLD_BRIGHTNESS)
    }

    private fun safeHoldSdr(): Float {
        val last = lastPositiveSdr
        val base = if (last.isFinite() && last > 0f) last else safeHoldBrightness()
        return base.coerceIn(MIN_HOLD_BRIGHTNESS, MAX_HOLD_BRIGHTNESS)
    }

    private fun isPrimaryLocalDisplay(self: Any?): Boolean {
        if (self == null) return false
        val device = readField(self, "this\$1") ?: return true
        val first = readField(device, "mIsFirstDisplay") as? Boolean ?: return true
        return first
    }

    private fun startHold(dpc: Any) {
        if (holdActive) return
        if (holdTimedOut) {
            HookLogger.w(TAG, "Display hold skipped: timed out in this sleep cycle")
            return
        }
        if (!isHoldAllowed()) return
        val now = SystemClock.uptimeMillis()
        if (sleepSignalAvailable && now > sleepWindowUntil) {
            HookLogger.w(
                TAG,
                "Display hold skipped: outside sleep window delta=${now - sleepWindowUntil}ms"
            )
            return
        }
        val handler = readField(dpc, "mHandler") as? Handler
        dpcRef = WeakReference(dpc)
        dpcHandler = handler
        holdActive = true
        holdClampLogged = false
        holdUntilUptime = now + HOLD_WINDOW_MS
        handler?.removeCallbacks(cleanupRunnable)
        if (handler != null) {
            handler.postDelayed(cleanupRunnable, HOLD_WINDOW_MS)
        } else {
            Thread({
                runCatching { Thread.sleep(HOLD_WINDOW_MS) }
                cleanupTimedOutHold()
            }, "hyperglow-display-hold-timeout").apply { isDaemon = true }.start()
        }
        HookLogger.w(
            TAG,
            "Display hold start holdMs=$HOLD_WINDOW_MS handler=${handler != null} " +
                "lastBrightness=$lastPositiveBrightness aodEnabled=$aodEnabled " +
                "hyperAlive=${isHyperAliveActive()} " +
                "sleepWindowLeft=${(sleepWindowUntil - now).coerceAtLeast(0L)}ms"
        )
    }

    private fun clearHold(reason: String) {
        if (!holdActive) return
        holdActive = false
        holdClampLogged = false
        holdUntilUptime = 0L
        dpcHandler?.removeCallbacks(cleanupRunnable)
        HookLogger.w(TAG, "Display hold end reason=$reason")
    }

    private fun cleanupTimedOutHold() {
        if (!holdActive) return
        val now = SystemClock.uptimeMillis()
        if (now + 50L < holdUntilUptime) return
        val dpc = dpcRef.get()
        val handler = dpcHandler
        holdTimedOut = true
        clearHold("timeout")
        val target = handler ?: mainHandlerOrNull()
        if (target != null) {
            target.post(updateRunnable)
        } else {
            requestDpcUpdate(dpc)
        }
        HookLogger.w(TAG, "Display hold timeout; requested display power re-evaluation dpc=${dpc != null}")
    }

    private fun mainHandlerOrNull(): Handler? = runCatching {
        val looper = Looper.getMainLooper() ?: return@runCatching null
        Handler(looper)
    }.getOrNull()

    private fun requestDpcUpdate(dpc: Any?) {
        if (dpc == null) return
        val update = findMethod(dpc.javaClass, "sendUpdatePowerState")
            ?: findMethod(dpc.javaClass, "updatePowerState")
        if (update != null) {
            runCatching {
                update.isAccessible = true
                update.invoke(dpc)
                HookLogger.i(TAG, "DisplayPowerController update requested after hold timeout")
                return
            }.onFailure {
                HookLogger.w(TAG, "DisplayPowerController update failed", it)
            }
        }
        val impl = readField(dpc, "mDisplayPowerControllerImpl")
        val implUpdate = impl?.let { findMethod(it.javaClass, "updateBrightness") }
        runCatching {
            implUpdate?.isAccessible = true
            implUpdate?.invoke(impl)
        }
    }

    private fun isHoldAllowed(): Boolean {
        // Keep the panel alive even when HyperAlive is active: our early AOD reset drops
        // DozeScreenState to OFF for ~100ms before the real DOZE edge, and HyperAlive does
        // not hold the physical panel across that intentional reset pulse. Skipping here
        // made the panel go dark for ~280ms and flash back on at AOD arrival.
        if (aodEnabled == false) {
            HookLogger.w(TAG, "Skip display hold: doze_always_on=0")
            return false
        }
        return true
    }

    private fun isHyperAliveActive(): Boolean =
        readSystemProperty("sys.qihang.wp_active") == "1"

    private fun readSystemProperty(key: String): String? = runCatching {
        (Class.forName("android.os.SystemProperties")
            .getDeclaredMethod("get", String::class.java, String::class.java)
            .invoke(null, key, "") as? String)?.trim()
    }.getOrNull()

    private fun isPrimaryDisplay(self: Any?): Boolean {
        if (self == null) return false
        val id = readField(self, "mDisplayId") as? Number ?: return true
        return id.toInt() == 0
    }

    private fun defaultReturnValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        else -> null
    }

    private fun readField(target: Any, name: String): Any? = runCatching {
        var type: Class<*>? = target.javaClass
        while (type != null && type != Any::class.java) {
            val field = runCatching { type!!.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field.get(target)
            }
            type = type.superclass
        }
        null
    }.getOrNull()

    private fun findMethod(type: Class<*>, name: String): java.lang.reflect.Method? =
        runCatching {
            var c: Class<*>? = type
            while (c != null) {
                c.declaredMethods.firstOrNull { it.name == name }?.let { return it }
                c = c.superclass
            }
            null
        }.getOrNull()

    private fun startAodSettingWatcher() {
        if (settingWatcherStarted) return
        settingWatcherStarted = true
        Thread({
            var attempts = 0
            while (attempts < 30 && aodEnabled == null) {
                val ctx = getSystemContext()
                if (ctx != null) {
                    val read = runCatching {
                        Settings.Secure.getInt(ctx.contentResolver, "doze_always_on", 0) != 0
                    }.getOrNull()
                    if (read != null) {
                        aodEnabled = read
                        HookLogger.i(TAG, "doze_always_on=$read")
                        runCatching {
                            ctx.contentResolver.registerContentObserver(
                                Settings.Secure.getUriFor("doze_always_on"),
                                false,
                                object : ContentObserver(null) {
                                    override fun onChange(selfChange: Boolean) {
                                        Thread({
                                            runCatching {
                                                aodEnabled = Settings.Secure.getInt(
                                                    ctx.contentResolver,
                                                    "doze_always_on",
                                                    if (aodEnabled == true) 1 else 0
                                                ) != 0
                                            }
                                        }, "hyperglow-aod-setting").apply { isDaemon = true }.start()
                                    }
                                }
                            )
                        }
                        return@Thread
                    }
                }
                attempts++
                runCatching { Thread.sleep(1_000L) }
            }
        }, "hyperglow-aod-setting-init").apply { isDaemon = true }.start()
    }

    private fun getSystemContext(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getDeclaredMethod("currentActivityThread").invoke(null) ?: return null
        at.getDeclaredMethod("getSystemContext").invoke(current) as? Context
    }.getOrNull()
}
