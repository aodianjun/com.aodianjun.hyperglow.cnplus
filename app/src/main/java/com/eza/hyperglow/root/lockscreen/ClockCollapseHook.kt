package com.eza.hyperglow.root.lockscreen

import android.view.View
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * Drives the OEM lock-screen clock into its collapsed pose while the AMLL lyric stack is up.
 *
 * HyperMusicCover's `ClockCollapse` is a 2,850-line state machine; this is the small, safe part
 * of it: hook the clock container's `notifStateChange(y, anim, type)` and the interactor's
 * `setNotifY(y)`, remember the enum the OEM passes, and reassert one target y while the lyric
 * stack wants the room. When the stack goes away, the last OEM y is put back.
 *
 * The target is a stable fraction of the host height, not the live lyric rect: feeding the
 * rect back in would chase the clock's own bottom as it collapses. The clock's own
 * `notifStateChange` recomputes the variable font and layout; the container is invalidated
 * after a reassert so the glass has a chance to redraw. True glass-edge redraw (TimeView's
 * scale-dependent edges) is still the upstream module's own work and is not claimed here.
 *
 * Symbols (HyperOS 4):
 *   com.android.keyguard.clock.KeyguardClockContainer.notifStateChange(float, boolean, enum)
 *   com.android.keyguard.interactor.KeyguardClockNotifInteractor.setNotifY(float)
 */
internal object ClockCollapseHook {

    private const val TAG = "ClockCollapse"
    private const val CLS_CONTAINER = "com.android.keyguard.clock.KeyguardClockContainer"
    private const val CLS_INTERACTOR =
        "com.android.keyguard.interactor.KeyguardClockNotifInteractor"

    @Volatile private var installed = false
    @Volatile private var active = false
    @Volatile private var targetY = Float.NaN
    @Volatile private var lastOemY = Float.NaN
    @Volatile private var typeValue: Any? = null
    @Volatile private var container: View? = null
    @Volatile private var interactor: Any? = null
    @Volatile private var lastApplied = Float.NaN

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
                runCatching {
                    HookRegistry.hook(module, "clock-collapse", method, ContainerHooker())
                    hooked++
                }.onFailure { HookLogger.w(TAG, "notifStateChange hook failed", it) }
            }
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
            if (method.parameterTypes[0] != Float::class.javaPrimitiveType) continue
            runCatching {
                HookRegistry.hook(module, "clock-collapse", method, InteractorHooker())
                setNotifY++
            }.onFailure { HookLogger.w(TAG, "setNotifY hook failed", it) }
        }
        HookLogger.i(TAG, "clock interactor hooked ($setNotifY setNotifY overloads)")
    }

    /** The lyric stack is visible: keep the clock collapsed to this notification-top y. */
    fun setRoom(topPx: Float) {
        if (!topPx.isFinite()) {
            restore()
            return
        }
        if (active && kotlin.math.abs(topPx - targetY) < DEADBAND_PX) return
        active = true
        targetY = topPx
        reassert(topPx)
        HookLogger.i(TAG, "clock room -> $topPx")
    }

    /** The lyric stack is gone: give the clock the last OEM y back. */
    fun restore() {
        if (!active) return
        active = false
        val back = lastOemY
        if (back.isFinite()) reassert(back)
        else container?.let { runCatching { it.invalidate() } }
        HookLogger.i(TAG, "clock room restored (oemY=$back)")
    }

    private fun reassert(y: Float) {
        if (kotlin.math.abs(y - lastApplied) < DEADBAND_PX) return
        val c = container
        val type = typeValue
        if (c != null && type != null) {
            val method = findMethod(
                c.javaClass, "notifStateChange", java.lang.Float.TYPE,
                java.lang.Boolean.TYPE, type.javaClass
            )
            if (method != null) {
                runCatching {
                    method.isAccessible = true
                    // false = a state change, not a drag/fling: the clock runs its
                    // notification-height animation (the one-line pose). Passing true only
                    // translated it, straight off the screen.
                    method.invoke(c, y, false, neutralType(type))
                    lastApplied = y
                    c.invalidate()
                }.onFailure { HookLogger.w(TAG, "notifStateChange reassert failed", it) }
                return
            }
        }
        val i = interactor
        if (i != null) {
            val method = findMethod(i.javaClass, "setNotifY", java.lang.Float.TYPE)
            if (method != null) {
                runCatching {
                    method.isAccessible = true
                    method.invoke(i, y)
                    lastApplied = y
                }.onFailure { HookLogger.w(TAG, "setNotifY reassert failed", it) }
            }
        }
    }

    private class ContainerHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val args = chain.args
            if (args.size != 3) return chain.proceed()
            (chain.thisObject as? View)?.let { container = it }
            typeValue = args[2]
            (args[0] as? Number)?.toFloat()?.let { lastOemY = it }
            if (active && targetY.isFinite()) {
                // ClockRoom's rule: give way only as far as the content really reaches, never
                // past what the OEM itself asked for. An OEM y that already clears the card
                // wins; ours only lifts a request that would squeeze the clock further.
                val requested = (args[0] as? Number)?.toFloat() ?: targetY
                val effective = if (requested.isFinite()) maxOf(requested, targetY) else targetY
                // A state change, not the drag/fling translation: the clock keeps its one-line
                // notification pose and moves up by the clamped amount. The neutral change
                // type avoids replaying a charging/other template animation.
                val copy = arrayOf<Any>(effective, false, neutralType(args[2] as Any))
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
            if (active && targetY.isFinite()) {
                val requested = (args[0] as? Number)?.toFloat() ?: targetY
                val effective = if (requested.isFinite()) maxOf(requested, targetY) else targetY
                return chain.proceed(arrayOf<Any>(effective))
            }
            return chain.proceed()
        }
    }

    /** The neutral change type (UNKNOWN): no charging/template animation replays. */
    private fun neutralType(type: Any): Any {
        val constants = type.javaClass.enumConstants ?: return type
        return constants.firstOrNull { (it as? Enum<*>)?.name == "UNKNOWN" } ?: type
    }

    private fun findMethod(
        type: Class<*>,
        name: String,
        vararg params: Class<*>,
    ): Method? {
        var c: Class<*>? = type
        while (c != null && c != Any::class.java) {
            runCatching {
                c.getDeclaredMethod(name, *params).let { return it }
            }
            c = c.superclass
        }
        return null
    }

    private fun resolve(classLoader: ClassLoader, name: String): Class<*>? =
        runCatching { Class.forName(name, false, classLoader) }.getOrNull()

    private const val DEADBAND_PX = 8f
}
