package com.eza.hyperglow.root.aod

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.transition.LinkageTransitionCoordinator
import java.lang.ref.WeakReference

/**
 * Cuts the lockscreen -> AOD keep-screen-on fallback short while the module's lyric
 * transition is waiting for AOD ownership.
 *
 * On MIUI's linkage wallpaper path `DozeScreenState` enters its keep-screen-on state (2)
 * and arms a 6 s `AlarmTimeout`. The timeout normally fires only as a safety net, but when
 * the lock screen's layout makes the stock clock transition a no-op the reset task is never
 * triggered otherwise and the panel stays on the lock screen for ~7 s. Once the coordinator
 * has already prepared the AOD target and is waiting for dimmed ownership, execute the
 * same reset task early (cancel the safety timeout, then let it set OFF and pending DOZE).
 */
internal object AodEarlyDozeReset {
    private const val TAG = "AodEarlyDozeReset"
    private const val EARLY_RESET_DELAY_MS = 300L
    private const val OWNERSHIP_RETRY_MS = 120L
    private const val MAX_OWNERSHIP_RETRIES = 8
    private const val RESET_PULSE_WINDOW_MS = 500L

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var target: WeakReference<Any>? = null

    @Volatile
    private var retryCount = 0

    /** Intentional OFF pulse produced by replaying mResetScreenTask, until DOZE replaces it. */
    @Volatile
    private var resetPulseUntilElapsed = 0L

    private val resetTask = Runnable {
        executeReset()
    }

    /** New sleep edge: drop any pending reset from a previous cycle. */
    fun onSleepEdge() = cancel()

    /** Wake/detach: never run a reset from an abandoned sleep edge. */
    fun onWakeEdge() = cancel()

    /** True while our replay of mResetScreenTask owns the transient OFF edge. */
    fun isResetPulseActive(): Boolean =
        resetPulseUntilElapsed != 0L &&
            SystemClock.elapsedRealtime() <= resetPulseUntilElapsed

    /**
     * Called when `DozeScreenState.applyScreenState(2)` has just run during a lockscreen -> AOD
     * transition. At this point the AOD surface may be attached a few tens of milliseconds later,
     * so gate on the TO_AOD transition rather than on ownership already being awaited; the
     * pending reset waits for ownership in [executeReset].
     */
    fun onDozeKeepOn(dozeScreenState: Any?) {
        if (dozeScreenState == null) return
        if (!LinkageTransitionCoordinator.isTransitioningToAod()) return
        cancel()
        target = WeakReference(dozeScreenState)
        mainHandler.postDelayed(resetTask, EARLY_RESET_DELAY_MS)
        HookLogger.w(
            TAG,
            "Scheduling early AOD reset delayMs=$EARLY_RESET_DELAY_MS " +
                "awaitingOwnership=${LinkageTransitionCoordinator.isAwaitingAodDimOwnership()}"
        )
    }

    private fun cancel() {
        mainHandler.removeCallbacks(resetTask)
        target = null
        retryCount = 0
        resetPulseUntilElapsed = 0L
    }

    private fun executeReset() {
        val obj = target?.get() ?: return
        if (!LinkageTransitionCoordinator.isTransitioningToAod() ||
            LinkageTransitionCoordinator.isAodDisplayDimmed()
        ) {
            target = null
            return
        }
        if (!LinkageTransitionCoordinator.isAwaitingAodDimOwnership()) {
            // The AOD surface can finish attaching a frame or two after the keep-on state was
            // applied; wait briefly for `onAodSurfaceMode` before replaying the reset task.
            if (retryCount < MAX_OWNERSHIP_RETRIES) {
                retryCount++
                mainHandler.postDelayed(resetTask, OWNERSHIP_RETRY_MS)
                return
            }
            target = null
            return
        }
        target = null
        runCatching {
            val destroyed = field(obj, "isDestroyed") as? Boolean
            if (destroyed == true) return@runCatching
            // Cancel first so applyScreenState(3) inside the reset task is not left waiting on
            // the still-scheduled 6 s alarm (`applyScreenState` skips applying while it is set).
            val timeout = field(obj, "mResetScreenTaskTimeout")
            if (timeout != null) {
                val cancel = timeout.javaClass.getDeclaredMethod("cancel")
                cancel.isAccessible = true
                cancel.invoke(timeout)
            }
            val reset = field(obj, "mResetScreenTask") as? Runnable
                ?: error("mResetScreenTask missing")
            resetPulseUntilElapsed = SystemClock.elapsedRealtime() + RESET_PULSE_WINDOW_MS
            reset.run()
            HookLogger.w(TAG, "Early AOD reset executed")
        }.onFailure {
            HookLogger.w(TAG, "Early AOD reset failed", it)
        }
        retryCount = 0
    }

    private fun field(obj: Any, name: String): Any? {
        var type: Class<*>? = obj.javaClass
        while (type != null && type != Any::class.java) {
            val hit = runCatching { type!!.getDeclaredField(name) }.getOrNull()
            if (hit != null) {
                hit.isAccessible = true
                return hit.get(obj)
            }
            type = type.superclass
        }
        return null
    }
}
