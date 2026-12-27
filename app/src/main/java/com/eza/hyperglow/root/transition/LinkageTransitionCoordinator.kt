package com.eza.hyperglow.root.transition

import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import com.eza.hyperglow.root.capability.XiaomiCapability
import com.eza.hyperglow.root.capability.XiaomiCapabilityResolver
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.aod.AodDisplayStateHook
import com.eza.hyperglow.root.aod.AodEarlyDozeReset
import com.eza.hyperglow.root.projection.LyricSnapshot
import com.eza.hyperglow.root.projection.LyricSurfaceKind
import com.eza.hyperglow.root.projection.SystemUiLyricProjectionRuntime
import com.eza.hyperglow.hmc.HmcMain
import com.eza.hyperglow.hmc.MiniPlayerScene
import com.eza.hyperglow.customization.SceneCompiler
import java.util.EnumMap

internal interface LinkageSurface {
    val linkageSurfaceKind: LyricSurfaceKind

    fun transitionRectInWindow(): TransitionRect?

    fun presentationRectInWindow(): TransitionRect?

    fun setSceneRole(role: LinkageSceneRole)

    fun setHandoffActive(active: Boolean)

    fun animateFrom(
        source: TransitionRect?,
        fadeIn: Boolean,
        preserveAlpha: Boolean,
        durationMs: Long,
        token: Long,
        onComplete: (Long) -> Unit
    )

    fun fadeOut(durationMs: Long)

    /** Fade this (destination) surface's other content in behind the travelling active line. */
    fun fadeIn(durationMs: Long, token: Long, onComplete: (Long) -> Unit)

    /** Capture this surface's active singing line (transparent bitmap + screen rect). */
    fun captureActiveLineSnapshot(): LinkageLineSnapshot?

    /** Screen-space rect of this surface's active singing line, or null while not laid out. */
    fun activeLineRectOnScreen(): TransitionRect?

    /** Number of wrapped rows in the active lyric line (0 when unavailable). */
    fun activeLineCount(): Int = 0

    /** True when any transient line-scroll motion has settled at the active anchor. */
    fun isActiveLineSettled(): Boolean = true

    /** Destination surface has applied its final style/layout and can be sampled safely. */
    fun isTransitionTargetReady(): Boolean = true

    /** Per-character glyph cells of the active line in screen coordinates, when available. */
    fun activeLineGlyphsOnScreen(): List<LinkageGlyphOnScreen>? = null

    /** Destination AOD: stop masking its active-line band once the overlay reaches it. */
    fun revealHandoffLine() {}

    /** Root overlay host where the travelling line is drawn for a transition into this surface. */
    fun overlayHost(): ViewGroup?

    /** True while this surface is currently presented to the user. */
    fun isPresentationVisible(): Boolean = true

    fun resetTransition()

    fun hideForFailedTransition()

    fun applyTransitionSnapshot(snapshot: LyricSnapshot)
}

internal fun isDimmedAodDisplayState(state: Int): Boolean = state == 3 || state == 4

internal object LinkageTransitionCoordinator {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val surfaces = EnumMap<LyricSurfaceKind, LinkageSurface>(LyricSurfaceKind::class.java)
    private val stateMachine = LinkageStateMachine()
    private val freeze = HandoffSnapshotFreeze(2_000L)
    private var sourceRect: TransitionRect? = null
    private var targetKind: LyricSurfaceKind? = null
    private var activeToken = -1L
    private var animationStartedToken = -1L
    private var timeoutToken = -1L
    private var activeDurationMs = DEFAULT_DURATION_MS
    private var targetWaitLoggedToken = -1L
    private var awaitingAodDimOwnership = false
    private val timeout = Runnable { onTimeout(timeoutToken) }
    private var sourceLineSnapshot: LinkageLineSnapshot? = null
    private var sourceGlyphsSnapshot: List<LinkageGlyphOnScreen>? = null
    private var sourceHoldOverlay: LinkageLineOverlay? = null
    private var sleepHoldOverlay: LineHoldOverlay? = null
    private var sleepHoldSnapshot: LinkageLineSnapshot? = null
    private var sleepHoldGlyphs: List<LinkageGlyphOnScreen>? = null
    private var targetLineSnapshot: LinkageLineSnapshot? = null
    private var lineOverlay: LinkageLineOverlay? = null
    private var surfaceAnimationEnabled = true
    private var lastDisplayState: Int? = null
    private var wakeSignalAtElapsed = 0L
    @Volatile private var wakeSignalPostedAtElapsed = 0L
    private var sleepSignalAtElapsed = 0L
    private var pendingWakeStart = false
    private var retryToken = -1L
    private var handoffTargetFade: Runnable? = null
    private var lineHandoffStartedToken = -1L
    private var overlayFinishedToken = -1L
    private var targetFadeCompleteToken = -1L
    private val retryTarget = Runnable {
        val token = retryToken
        retryToken = -1L
        if (token >= 0L && token == activeToken) tryStartTarget()
    }
    private var pendingDisplayWake = false
    private var pendingAodCompleteToken = -1L
    /** AOD-only sleep edge waiting for the AOD root to attach before the AOD takes the scene. */
    private var pendingDirectAodEntry = false
    private var directAodEntryAtElapsed = 0L
    private val displayWakeFallback = Runnable {
        if (!pendingDisplayWake) return@Runnable
        pendingDisplayWake = false
        if (isTransitionActive() || stateMachine.state != LinkageTransitionState.AOD) return@Runnable
        if (lastDisplayState != DISPLAY_STATE_ON) return@Runnable
        if (isKeyguardLeavingForUnlock()) {
            HookLogger.i(TAG, "Display-state wake fallback skipped: keyguard unlocking")
            return@Runnable
        }
        if (surfaces[LyricSurfaceKind.LOCKSCREEN] != null &&
            surfaces[LyricSurfaceKind.AOD] != null
        ) {
            HookLogger.i(
                TAG,
                "Display-state wake fallback linkage toLockscreen=true state=$lastDisplayState"
            )
            onLinkage(toLockscreen = true)
        }
    }

    fun registerSurface(surface: LinkageSurface) = onMain {
        surfaces[surface.linkageSurfaceKind] = surface
        surface.resetTransition()
        stateMachine.attach(surface.linkageSurfaceKind)
        publishAuthority()
        HookLogger.i(
            TAG,
            "Surface registered kind=${surface.linkageSurfaceKind} state=${stateMachine.state} " +
                "attached=${surfaces.keys}"
        )
        if (isTransitionActive() && targetKind == surface.linkageSurfaceKind) {
            // Sleep-signal transitions start before AODView exists; initialize its handoff
            // state and push the frozen snapshot before sampling target line geometry.
            surface.setHandoffActive(true)
            SystemUiLyricProjectionRuntime.projection.cachedSnapshot()?.let { snapshot ->
                surface.applyTransitionSnapshot(resolveSnapshot(snapshot))
            }
            tryStartTarget()
        } else if (!isTransitionActive()) {
            val snapshot = SystemUiLyricProjectionRuntime.projection.cachedSnapshot()
            snapshot?.let(surface::applyTransitionSnapshot)
            if (surface.linkageSurfaceKind == LyricSurfaceKind.AOD &&
                !enterAodWithoutLockscreen("aod-attached")
            ) {
                tryConsumeDeferredWakeLinkage(snapshot)
            }
        }
    }

    fun unregisterSurface(surface: LinkageSurface) = onMain {
        if (surfaces[surface.linkageSurfaceKind] !== surface) return@onMain
        val kind = surface.linkageSurfaceKind
        val wasTransitionActive = isTransitionActive()
        val target = targetKind
        // AODView can detach once wake animation starts while the target lock-screen handoff
        // (overlay drawn in the target root) is still running. Keep the transition alive and
        // let target completion settle it instead of cutting the handoff short.
        val keepTransitionAfterSourceDetach = wasTransitionActive &&
            target != null && kind != target && surfaces[target] != null &&
            activeToken >= 0L && animationStartedToken == activeToken
        surfaces.remove(kind)
        if (keepTransitionAfterSourceDetach) {
            stateMachine.detachSourceDuringTransition(kind)
        } else {
            stateMachine.detach(kind)
        }
        surface.setSceneRole(LinkageSceneRole.INACTIVE)
        publishAuthority()
        surface.resetTransition()
        HookLogger.i(
            TAG,
            "Surface unregistered kind=$kind state=${stateMachine.state} " +
                "attached=${surfaces.keys}"
        )
        if (wasTransitionActive && !keepTransitionAfterSourceDetach) {
            if (kind != target && target != null && surfaces[target] != null) {
                finishAuthoritativeDetach(activeToken)
            } else {
                finishWithoutTarget(activeToken)
            }
        }
    }

    fun onSurfaceReady(kind: LyricSurfaceKind) = onMain {
        HookLogger.i(
            TAG,
            "Surface ready kind=$kind target=$targetKind state=${stateMachine.state}"
        )
        if (targetKind == kind) {
            tryStartTarget()
        } else if (!isTransitionActive()) {
            val surface = surfaces[kind] ?: return@onMain
            if (!stateMachine.recoverTimedOutTarget(kind)) return@onMain
            surface.resetTransition()
            publishAuthority()
            SystemUiLyricProjectionRuntime.projection.cachedSnapshot()
                ?.let(surface::applyTransitionSnapshot)
            HookLogger.i(TAG, "Timed-out target recovered kind=$kind state=${stateMachine.state}")
        }
    }

    fun onAodSurfaceMode(linkageMode: Boolean) = onMain {
        if (!linkageMode ||
            stateMachine.state != LinkageTransitionState.TO_AOD ||
            targetKind != LyricSurfaceKind.AOD
        ) return@onMain
        awaitingAodDimOwnership = true
        mainHandler.removeCallbacks(timeout)
        publishAuthority()
        HookLogger.i(
            TAG,
            "AOD target prepared; waiting for dimmed ownership token=$activeToken " +
                "hook=${AodDisplayStateHook.isInstalled()}"
        )
    }

    fun onAodDisplayState(state: Int) = onMain {
        val now = SystemClock.elapsedRealtime()
        // Real wake goes DOZE -> transient DOZE/ON reports -> ON. A wake signal may have
        // already started the AOD->lockscreen handoff; never treat that wake-time dimmed
        // report as a fresh entry into AOD (it used to flip the transition direction).
        if (isDimmedAodDisplayState(state) &&
            wakeSignalAtElapsed != 0L &&
            now - wakeSignalAtElapsed < WAKE_SIGNAL_GUARD_MS
        ) {
            HookLogger.i(TAG, "Ignore wake-time display-state $state during wake handoff")
            return@onMain
        }
        val previousState = lastDisplayState
        val leavingAodReport = state == DISPLAY_STATE_ON &&
            previousState != null && isDimmedAodDisplayState(previousState)
        val wakeSignalPosted = wakeSignalPostedAtElapsed != 0L &&
            now - wakeSignalPostedAtElapsed <= WAKE_SIGNAL_GUARD_MS
        val wakeSignalRecent = wakeSignalAtElapsed != 0L &&
            now - wakeSignalAtElapsed <= WAKE_SIGNAL_GUARD_MS
        if (state == DISPLAY_STATE_ON &&
            stateMachine.state == LinkageTransitionState.AOD &&
            !isTransitionActive()
        ) {
            // HyperAlive's AOD keep-alive briefly reports ON for ~480ms after the handoff
            // settled, then returns to DOZE. The edge can arrive twice (DozeService hook and
            // AODView's display listener); the second report has previousState=ON and used to
            // slip past an edge-only check, flip stable ownership to LOCKSCREEN and reveal
            // the lock-screen fallback. Any ON while AOD is still authoritative must stay
            // deferred until a real keyguard wake signal / unlock confirms the wake; record
            // only the interactive flag and arm the bounded fallback once.
            if (previousState != state) lastDisplayState = state
            stateMachine.onDisplayState(state, applyState = false)
            val firstDefer = !pendingDisplayWake
            if (firstDefer) schedulePendingDisplayWake()
            HookLogger.i(
                TAG,
                "Display-state ON deferred while AOD authoritative state=$state " +
                    "previous=$previousState first=$firstDefer wakePosted=$wakeSignalPosted " +
                    "wakeRecent=$wakeSignalRecent"
            )
            return@onMain
        }
        if (leavingAodReport && wakeSignalPosted) {
            // The keyguard wake callback runs off the main thread and posts to this handler;
            // DisplayManager's ON edge can beat that post. Letting the state machine flip to
            // LOCKSCREEN here made onWakeSignal think this was not an AOD wake, so the OEM
            // linkage callback later started a reverse handoff against an unsettled stack.
            if (previousState != state) lastDisplayState = state
            stateMachine.onDisplayState(state, applyState = false)
            HookLogger.i(
                TAG,
                "Defer display-state ON to queued wake signal state=${stateMachine.state}"
            )
            return@onMain
        }
        val stateBeforeDisplay = stateMachine.state
        val wasStableAod = stateBeforeDisplay == LinkageTransitionState.AOD
        val wasStableLockscreen = stateBeforeDisplay == LinkageTransitionState.LOCKSCREEN
        if (previousState != state) lastDisplayState = state
        if (stateMachine.onDisplayState(state)) {
            publishAuthority()
            if (!isTransitionActive()) {
                val activeKind = stateMachine.authority.stableSurface
                SystemUiLyricProjectionRuntime.projection.cachedSnapshot()?.let { snapshot ->
                    activeKind?.let { surfaces[it]?.applyTransitionSnapshot(snapshot) }
                }
            }
        }
        // Fallback direction trigger: OEM linkage callbacks can be absent/replaced on HyperOS 4,
        // but display-state edges are still observed directly from the AOD root. Start the same
        // preserved-line handoff when both surfaces exist and the display crosses the AOD edge.
        val enteringAod = isDimmedAodDisplayState(state) &&
            (previousState == null || !isDimmedAodDisplayState(previousState))
        val leavingAod = leavingAodReport
        if (!isTransitionActive() &&
            surfaces[LyricSurfaceKind.LOCKSCREEN] != null &&
            surfaces[LyricSurfaceKind.AOD] != null
        ) {
            if (enteringAod) {
                cancelPendingDisplayWake()
                if (wasStableAod) {
                    // HyperAlive's AOD keep-alive produces OFF -> DOZE edges after the handoff
                    // already settled. Treating the trailing DOZE as a fresh AOD entry started
                    // a second full transition ~250ms after arrival (visible flash).
                    HookLogger.i(
                        TAG,
                        "Ignore duplicate display-state AOD entry state=$state already=AOD"
                    )
                } else {
                    HookLogger.i(TAG, "Display-state fallback linkage toLockscreen=false state=$state")
                    onLinkage(toLockscreen = false)
                    if (!isTransitionActive()) clearSleepHold()
                }
            } else if (leavingAod) {
                if (wasStableLockscreen) {
                    HookLogger.i(
                        TAG,
                        "Ignore duplicate display-state lockscreen entry state=$state already=LOCKSCREEN"
                    )
                } else if (isKeyguardLeavingForUnlock()) {
                    cancelPendingDisplayWake()
                    HookLogger.i(TAG, "Display-state wake skipped: keyguard unlocking")
                } else if (wakeSignalAtElapsed != 0L &&
                    now - wakeSignalAtElapsed <= WAKE_SIGNAL_GUARD_MS
                ) {
                    HookLogger.i(TAG, "Display-state fallback linkage toLockscreen=true state=$state")
                    onLinkage(toLockscreen = true)
                } else {
                    // Fingerprint/face unlock wakes the panel before authentication finishes and
                    // before KeyguardPanel reports onStartedWakingUp. Wait briefly for the real
                    // keyguard wake signal; unlock-in-progress is filtered out above.
                    schedulePendingDisplayWake()
                    HookLogger.i(
                        TAG,
                        "Display-state wake deferred: awaiting keyguard wake signal state=$state"
                    )
                }
            }
        }
        if (!isDimmedAodDisplayState(state)) return@onMain
        grantAodDimOwnership(activeToken, "display-state-$state")
        flushPendingAodComplete()
    }

    /**
     * Fired by KeyguardPanelViewController's WakefulnessLifecycle observer before the stock
     * wake animation hides the AOD scene (DisplayManager reports ON ~200ms later). Start the
     * AOD->lockscreen handoff here; if the AOD surface is not attached yet, hold the request
     * until its registerSurface arrives.
     */
    /**
     * Fired when the keyguard starts going to sleep, before the display-state AOD edge and while
     * the native black screen-fade mask is still fading in over the lock screen. Start the
     * handoff here so the source line is captured into the high-layer overlay before the mask
     * covers the lock screen; the AOD surface attach later completes the target half.
     */
    fun onSleepSignal() = onMain {
        AodEarlyDozeReset.onSleepEdge()
        cancelPendingDisplayWake()
        val now = SystemClock.elapsedRealtime()
        sleepSignalAtElapsed = now
        val currentState = stateMachine.state
        val lock = surfaces[LyricSurfaceKind.LOCKSCREEN]
        HookLogger.i(
            TAG,
            "Sleep signal state=$currentState display=$lastDisplayState " +
                "lockVisible=${lock?.isPresentationVisible()} surfaces=${surfaces.keys}"
        )
        if (currentState != LinkageTransitionState.LOCKSCREEN) return@onMain
        if (wakeSignalAtElapsed != 0L && now - wakeSignalAtElapsed < WAKE_SIGNAL_GUARD_MS) {
            return@onMain
        }
        if (isTransitionActive() || lock == null || !lock.isPresentationVisible()) return@onMain
        if (sleepHoldOverlay != null) return@onMain
        val snapshot = SystemUiLyricProjectionRuntime.projection.cachedSnapshot() ?: return@onMain
        if (!snapshot.visible || !snapshot.aodEnabled || !snapshot.lockscreenEnabled) return@onMain
        val profiles = SystemUiLyricProjectionRuntime.projection.cachedCustomization()?.profiles
        if (profiles?.get(SceneCompiler.SURFACE_AOD)?.enabled == false ||
            profiles?.get(SceneCompiler.SURFACE_LOCKSCREEN)?.enabled == false
        ) return@onMain
        startSleepHold(lock)
    }

    /**
     * True immediately after a keyguard sleep edge while the lyric AOD handoff is starting.
     * HyperOS runs its native wallpaper-black animation before attaching the AOD root; on
     * static wallpapers that delays AODView attach by ~1.5-2.7s. HyperAlive blocks this
     * native animation so AOD comes up in ~0.1s. Only suppress it for our own lyric sleep
     * start and only while the AOD/lockscreen lyric projection is active.
     */
    fun isAodSleepStartPending(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (sleepSignalAtElapsed == 0L ||
            now - sleepSignalAtElapsed > AOD_SLEEP_START_SUPPRESS_MS
        ) return false
        if (wakeSignalAtElapsed != 0L &&
            now - wakeSignalAtElapsed <= WAKE_SIGNAL_GUARD_MS
        ) return false
        val snapshot = SystemUiLyricProjectionRuntime.projection.cachedSnapshot()
            ?: return false
        if (!snapshot.visible || !snapshot.aodEnabled || !snapshot.lockscreenEnabled) {
            return false
        }
        val profiles = SystemUiLyricProjectionRuntime.projection
            .cachedCustomization()?.profiles
        return profiles?.get(SceneCompiler.SURFACE_AOD)?.enabled != false &&
            profiles?.get(SceneCompiler.SURFACE_LOCKSCREEN)?.enabled != false
    }

    private fun startSleepHold(lock: LinkageSurface) {
        clearSleepHold()
        val snapshot = runCatching { lock.captureActiveLineSnapshot() }.getOrNull() ?: return
        // 同一时刻抓字形格:内嵌样式灭屏后锁屏表面会被 doze 重排/释放,Linkage 再采会移位,
        // 休眠 hold 这帧才是屏上歌词的真实几何,交接起飞直接采用它。
        val glyphs = runCatching { lock.activeLineGlyphsOnScreen() }.getOrNull()
        val host = runCatching { lock.overlayHost() }.getOrNull()
        if (host == null) {
            snapshot.bitmap.takeUnless { it.isRecycled }?.let { runCatching { it.recycle() } }
            HookLogger.w(TAG, "Sleep line hold unavailable host=null")
            return
        }
        val capture = {
            runCatching { lock.captureActiveLineSnapshot() }.getOrNull()
        }
        val hold = LineHoldOverlay(host, snapshot, capture)
        if (hold.start()) {
            sleepHoldOverlay = hold
            sleepHoldSnapshot = snapshot
            sleepHoldGlyphs = glyphs
            HookLogger.w(
                TAG,
                "Sleep line hold started rect=${snapshot.rect} glyphs=${glyphs?.size ?: -1} " +
                    "highLayer=${ScreenFadeLayerCapture.container() != null}"
            )
        } else {
            snapshot.bitmap.takeUnless { it.isRecycled }?.let { runCatching { it.recycle() } }
            HookLogger.w(TAG, "Sleep line hold start failed")
        }
    }

    private fun clearSleepHold() {
        runCatching { sleepHoldOverlay?.cancel() }
        sleepHoldOverlay = null
        sleepHoldSnapshot?.bitmap?.let { bitmap ->
            if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
        sleepHoldSnapshot = null
        sleepHoldGlyphs = null
    }

    fun onWakeSignal() {
        wakeSignalPostedAtElapsed = SystemClock.elapsedRealtime()
        onMain {
            wakeSignalPostedAtElapsed = 0L
            AodEarlyDozeReset.onWakeEdge()
            val now = SystemClock.elapsedRealtime()
            wakeSignalAtElapsed = now
            pendingDirectAodEntry = false
            clearSleepHold()
            val forwardAod = stateMachine.state == LinkageTransitionState.TO_AOD &&
                targetKind == LyricSurfaceKind.AOD
            val aodContext = forwardAod ||
                stateMachine.state == LinkageTransitionState.AOD ||
                lastDisplayState?.let(::isDimmedAodDisplayState) == true
            HookLogger.i(
                TAG,
                "Wake signal aodContext=$aodContext state=${stateMachine.state} " +
                    "display=$lastDisplayState surfaces=${surfaces.keys}"
            )
            if (forwardAod && isTransitionActive()) {
                pendingWakeStart = false
                cancelPendingDisplayWake()
                if (isKeyguardLeavingForUnlock()) {
                    HookLogger.i(TAG, "Forward AOD wake skipped: keyguard unlocking")
                    return@onMain
                }
                if (animationStartedToken == activeToken) {
                    HookLogger.i(
                        TAG,
                        "Wake during forward AOD handoff: reversing token=$activeToken"
                    )
                    onLinkage(toLockscreen = true)
                } else {
                    HookLogger.i(
                        TAG,
                        "Wake before forward AOD target started: cancelling token=$activeToken"
                    )
                    cancelBrightForwardTransition()
                }
                return@onMain
            }
            if (!aodContext || isTransitionActive()) {
                pendingWakeStart = false
                return@onMain
            }
            if (isKeyguardLeavingForUnlock()) {
                cancelPendingDisplayWake()
                pendingWakeStart = false
                HookLogger.i(TAG, "Wake signal skipped: keyguard unlocking")
                return@onMain
            }
            cancelPendingDisplayWake()
            if (surfaces[LyricSurfaceKind.LOCKSCREEN] != null &&
                surfaces[LyricSurfaceKind.AOD] != null
            ) {
                pendingWakeStart = false
                onLinkage(toLockscreen = true)
            } else {
                pendingWakeStart = true
            }
        }
    }

    private fun tryConsumeDeferredWakeLinkage(snapshot: LyricSnapshot?) {
        if (!pendingWakeStart) return
        val now = SystemClock.elapsedRealtime()
        if (now - wakeSignalAtElapsed > WAKE_SIGNAL_GUARD_MS) {
            pendingWakeStart = false
            return
        }
        if (snapshot?.visible != true) return
        if (surfaces[LyricSurfaceKind.LOCKSCREEN] == null ||
            surfaces[LyricSurfaceKind.AOD] == null ||
            isTransitionActive()
        ) return
        pendingWakeStart = false
        HookLogger.i(
            TAG,
            "Wake signal deferred linkage toLockscreen=true state=${stateMachine.state}"
        )
        onLinkage(toLockscreen = true)
    }

    fun isAwaitingAodDimOwnership(): Boolean = awaitingAodDimOwnership

    internal fun isTransitioningToAod(): Boolean =
        stateMachine.state == LinkageTransitionState.TO_AOD

    internal fun isAodDisplayDimmed(): Boolean =
        lastDisplayState?.let(::isDimmedAodDisplayState) == true

    /**
     * True while our AOD -> lockscreen handoff owns the wake edge (including the brief
     * tail after settle so the native wake screen-fade does not restart mid-handoff).
     */
    internal fun isAodWakeTransitionActive(): Boolean {
        if (stateMachine.state == LinkageTransitionState.TO_LOCKSCREEN) return true
        val now = SystemClock.elapsedRealtime()
        if (wakeSignalAtElapsed == 0L ||
            now - wakeSignalAtElapsed > WAKE_SIGNAL_GUARD_MS
        ) return false
        return surfaces[LyricSurfaceKind.LOCKSCREEN] != null &&
            surfaces[LyricSurfaceKind.AOD] != null &&
            !isKeyguardLeavingForUnlock()
    }

    private fun grantAodDimOwnership(token: Long, reason: String) {
        if (!awaitingAodDimOwnership) return
        if (token != activeToken ||
            stateMachine.state != LinkageTransitionState.TO_AOD ||
            surfaces[LyricSurfaceKind.AOD] == null
        ) return
        awaitingAodDimOwnership = false
        // Preserve the lockscreen geometry captured at the sleep signal. When the OEM hides the
        // lock screen it re-lays its widget surface out to the bottom fallback; refreshing
        // sourceRect here shifted the held line to the bottom even though the visible lyric sat
        // at its original lockscreen row.
        if (sourceRect == null) {
            sourceRect = surfaces[LyricSurfaceKind.LOCKSCREEN]?.presentationRectInWindow()
        }
        SystemUiLyricProjectionRuntime.projection.cachedSnapshot()?.let { snapshot ->
            surfaces[LyricSurfaceKind.AOD]?.applyTransitionSnapshot(snapshot)
        }
        HookLogger.i(
            TAG,
            "AOD ownership granted token=$activeToken reason=$reason sourceRect=$sourceRect"
        )
        scheduleTargetTimeout(token)
        tryStartTarget()
    }

    /**
     * AOD-only entry (issue #275): the sleep edge has no lock-screen lyric surface to hand off
     * from, so the AOD takes the scene as soon as its root is attached — during the bright
     * display-hold window, not only once the panel reaches DOZE.
     *
     * @return true when a pending entry was handled; false when none was pending.
     */
    private fun enterAodWithoutLockscreen(reason: String): Boolean {
        if (!pendingDirectAodEntry) return false
        val surface = surfaces[LyricSurfaceKind.AOD]
        if (surface != null) {
            pendingDirectAodEntry = false
            if (stateMachine.enterAodWithoutLockscreen()) {
                surface.resetTransition()
                publishAuthority()
                SystemUiLyricProjectionRuntime.projection.cachedSnapshot()
                    ?.let(surface::applyTransitionSnapshot)
                HookLogger.i(
                    TAG,
                    "AOD-only entry: AOD owns the scene reason=$reason state=${stateMachine.state}"
                )
            }
        } else if (SystemClock.elapsedRealtime() - directAodEntryAtElapsed >
            DIRECT_AOD_ENTRY_MAX_AGE_MS
        ) {
            // The AOD root never came (e.g. tap-to-show AOD): a later attach must not be
            // mistaken for this sleep edge.
            pendingDirectAodEntry = false
            HookLogger.i(TAG, "AOD-only entry expired before the AOD root attached reason=$reason")
        }
        return true
    }

    fun onLinkage(toLockscreen: Boolean) = onMain {
        if (toLockscreen) {
            AodEarlyDozeReset.onWakeEdge()
            pendingDirectAodEntry = false
        }
        cancelPendingDisplayWake()
        pendingAodCompleteToken = -1L
        val currentState = stateMachine.state
        if (toLockscreen && currentState == LinkageTransitionState.TO_AOD &&
            awaitingAodDimOwnership
        ) {
            // If the forward AOD line already appeared, reverse from the AOD scene instead of
            // snapping back and clearing the overlay (which made the animation vanish when the
            // screen woke before the DOZE edge). Before the target started there is nothing to
            // reverse from, so keep the cheap cancellation.
            val reverseable = animationStartedToken == activeToken &&
                surfaces[LyricSurfaceKind.AOD] != null
            if (!reverseable) {
                cancelBrightForwardTransition()
                return@onMain
            }
            HookLogger.i(TAG, "Reversing bright AOD forward handoff token=$activeToken")
        }
        if ((!toLockscreen && currentState == LinkageTransitionState.TO_AOD) ||
            (toLockscreen && currentState == LinkageTransitionState.TO_LOCKSCREEN)
        ) return@onMain
        val snapshot = SystemUiLyricProjectionRuntime.projection.cachedSnapshot()
        val customization = SystemUiLyricProjectionRuntime.projection.cachedCustomization()
        val aodProfile = customization?.profiles?.get(SceneCompiler.SURFACE_AOD)
        val lockscreenProfile = customization?.profiles?.get(SceneCompiler.SURFACE_LOCKSCREEN)
        surfaceAnimationEnabled = lockscreenProfile?.surfaceTransitionAnimation != false
        val directionCapable = XiaomiCapabilityResolver.hasCapability(XiaomiCapability.LINKAGE_DIRECTION)
        val geometryCapable = XiaomiCapabilityResolver.hasCapability(XiaomiCapability.LINKAGE_GEOMETRY)
        val sourceKind = if (toLockscreen) LyricSurfaceKind.AOD else LyricSurfaceKind.LOCKSCREEN
        val nextTarget = if (toLockscreen) LyricSurfaceKind.LOCKSCREEN else LyricSurfaceKind.AOD
        val blockReason = linkageStartBlockReason(
            LinkageStartEligibility(
                directionCapable = directionCapable,
                geometryCapable = geometryCapable,
                snapshotVisible = snapshot?.visible == true,
                aodEnabled = snapshot?.aodEnabled == true,
                lockscreenEnabled = snapshot?.lockscreenEnabled == true,
                aodProfileEnabled = aodProfile?.enabled != false,
                lockscreenProfileEnabled = lockscreenProfile?.enabled != false,
                sourceAttached = surfaces[sourceKind] != null
            )
        )
        HookLogger.i(
            TAG,
            "Linkage request toLockscreen=$toLockscreen state=$currentState " +
                "snapshot=${snapshot?.revision}/${snapshot?.visible} " +
                "flags=aod:${snapshot?.aodEnabled},lock:${snapshot?.lockscreenEnabled} " +
                "profiles=aod:${aodProfile?.enabled},lock:${lockscreenProfile?.enabled} " +
                "caps=direction:$directionCapable,geometry:$geometryCapable " +
                "surfaces=${surfaces.keys}"
        )
        if (blockReason != null) {
            if (isAodOnlyLinkageEntry(
                    toLockscreen = toLockscreen,
                    blockReason = blockReason,
                    aodEnabled = snapshot?.aodEnabled == true,
                    lockscreenEnabled = snapshot?.lockscreenEnabled == true,
                    aodProfileEnabled = aodProfile?.enabled != false
                )
            ) {
                pendingDirectAodEntry = true
                directAodEntryAtElapsed = SystemClock.elapsedRealtime()
                enterAodWithoutLockscreen("sleep-edge")
                return@onMain
            }
            HookLogger.i(TAG, "Linkage rejected reason=$blockReason")
            return@onMain
        }
        val activeSnapshot = snapshot
            ?: return@onMain
        clearLineTransition()
        SurfaceAlignmentAnchor.unpinLockscreenActiveLine()
        sourceRect = surfaces[sourceKind]?.presentationRectInWindow()
        val token = stateMachine.linkage(toLockscreen)
        activeToken = token
        animationStartedToken = -1L
        lineHandoffStartedToken = -1L
        overlayFinishedToken = -1L
        targetFadeCompleteToken = -1L
        targetWaitLoggedToken = -1L
        targetKind = nextTarget
        val configuredDurationMs = (if (nextTarget == LyricSurfaceKind.AOD) {
            aodProfile?.transition?.durationMs
        } else {
            lockscreenProfile?.transition?.durationMs
        } ?: DEFAULT_DURATION_MS.toInt()).toLong()
        // Keep both handoff directions long enough to read as a continuous transform. The
        // screen-off direction used the AOD profile's short 320ms transition, and Choreographer
        // stalls while the display enters AOD, leaving almost no visible travel before settle.
        activeDurationMs = if (nextTarget == LyricSurfaceKind.LOCKSCREEN) {
            configuredDurationMs.coerceIn(AOD_TO_LOCKSCREEN_MIN_TOTAL_MS, 1400L)
        } else {
            configuredDurationMs.coerceIn(LOCKSCREEN_TO_AOD_MIN_TOTAL_MS, 1400L)
        }
        awaitingAodDimOwnership = false
        freeze.start(activeSnapshot, SystemClock.elapsedRealtime())
        publishAuthority()
        surfaces.values.forEach(LinkageSurface::resetTransition)
        surfaces.values.forEach { it.setHandoffActive(true) }
        surfaces.values.forEach { it.applyTransitionSnapshot(activeSnapshot) }
        // 内嵌样式锁屏→AOD:休眠信号 hold 里抓住的源行就是屏上歌词的真实位置。Linkage 时
        // 锁屏表面已被 doze 重排并释放内嵌画布,再采样会移位(或回落到独立画布的错误几何),
        // 飞行行会从错误位置起飞。直接采用 hold 快照/字形,并冻结 hold 的像素刷新。
        val heldSleep = if (nextTarget == LyricSurfaceKind.AOD && surfaceAnimationEnabled &&
            lockscreenProfile?.embedInMediaCard == true && lockscreenProfile.multiLineLyrics != true
        ) {
            sleepHoldSnapshot
        } else {
            null
        }
        if (heldSleep != null) {
            val fresh = if (surfaceAnimationEnabled) runCatching {
                surfaces[sourceKind]?.captureActiveLineSnapshot()
            }.getOrNull() else null
            fresh?.bitmap?.takeIf { it !== heldSleep.bitmap && !it.isRecycled }?.let {
                runCatching { it.recycle() }
            }
            sourceLineSnapshot = heldSleep
            sourceGlyphsSnapshot = sleepHoldGlyphs
            sleepHoldSnapshot = null
            sleepHoldGlyphs = null
            runCatching { sleepHoldOverlay?.freeze() }
            HookLogger.i(
                TAG,
                "Sleep hold adopted as source line rect=${heldSleep.rect} " +
                    "glyphs=${sourceGlyphsSnapshot?.size ?: -1} fresh=${fresh != null}"
            )
        } else {
            sourceLineSnapshot = if (surfaceAnimationEnabled) runCatching {
                surfaces[sourceKind]?.captureActiveLineSnapshot()
            }.getOrNull() else null
        }
        val capturedSource = sourceLineSnapshot
        if (capturedSource != null) {
            if (sourceGlyphsSnapshot == null) {
                sourceGlyphsSnapshot = runCatching {
                    surfaces[sourceKind]?.activeLineGlyphsOnScreen()
                }.getOrNull()
            }
            if (nextTarget == LyricSurfaceKind.AOD) {
                // Lockscreen -> AOD: pin the destination AOD line centre to the source row
                // that is visible right now. A stale anchor from the previous line/scroll put
                // the AOD target on a different row, so the glyph overlay did not line up
                // with the AOD surface after its line wrapping changed.
                SurfaceAlignmentAnchor.pinLockscreenActiveLine(capturedSource.rect.centerY)
                surfaces[LyricSurfaceKind.AOD]?.applyTransitionSnapshot(activeSnapshot)
            }
            startSourceLineHold(nextTarget, token, sourceKind)
        }
        HookLogger.i(
            TAG,
            "Linkage accepted token=$token source=$sourceKind target=$nextTarget " +
                "sourceRect=$sourceRect duration=$activeDurationMs line=${sourceLineSnapshot?.rect} " +
                "held=${sourceHoldOverlay != null} animation=$surfaceAnimationEnabled " +
                "authority=${stateMachine.authority}"
        )
        tryStartTarget()
        if (activeToken == token) scheduleTargetTimeout(token)
    }

    private fun startSourceLineHold(
        targetKind: LyricSurfaceKind,
        token: Long,
        sourceKind: LyricSurfaceKind
    ) {
        val snapshot = sourceLineSnapshot ?: return
        if (sleepHoldOverlay != null) {
            // The sleep hold is already visible above the native mask and stays until the
            // travelling overlay renders its first frame.
            HookLogger.w(TAG, "Source line hold deferred to sleep hold token=$token kind=$targetKind")
            return
        }
        // Starting at the sleep signal means the AOD target may not exist yet; hold the source
        // line on the source surface's overlay host (the same high-layer window) until it does.
        val host = runCatching { surfaces[targetKind]?.overlayHost() }.getOrNull()
            ?: runCatching { surfaces[sourceKind]?.overlayHost() }.getOrNull()
        val captureSource = {
            runCatching { surfaces[sourceKind]?.captureActiveLineSnapshot() }.getOrNull()
        }
        val hold = host?.let { LineHoldOverlay(it, snapshot, captureSource) }
        if (hold != null && hold.start()) {
            sourceHoldOverlay = hold
            HookLogger.w(
                TAG,
                "Source line hold started token=$token kind=$targetKind " +
                    "host=${host.width}x${host.height} rect=${snapshot.rect}"
            )
        } else {
            HookLogger.w(TAG, "Source line hold unavailable token=$token kind=$targetKind host=${host != null}")
        }
    }

    private fun clearSourceHold() {
        runCatching { sourceHoldOverlay?.cancel() }
        sourceHoldOverlay = null
    }

    fun resolveSnapshot(snapshot: LyricSnapshot): LyricSnapshot =
        if (isTransitionActive()) freeze.resolve(snapshot, SystemClock.elapsedRealtime()) else snapshot

    private fun tryStartTarget() {
        val token = activeToken
        if (token < 0L || animationStartedToken == token) return
        val kind = targetKind ?: return
        val target = surfaces[kind] ?: return
        // AOD: start as soon as its finalized customization/layout is ready instead of waiting
        // for the DOZE edge (which adds a visible pause); completion still waits for DOZE.
        // LOCKSCREEN: wait for the reverse-anchor gate to settle, otherwise the first target
        // snapshot can be taken while the wake-time notification stack is still hidden/offset
        // (the overlay then lands hundreds of px below the real row).
        if (!target.isTransitionTargetReady()) {
            if (targetWaitLoggedToken != token) {
                targetWaitLoggedToken = token
                HookLogger.i(TAG, "Target waiting token=$token kind=$kind targetReady=false")
            }
            scheduleTargetRetry(token)
            return
        }
        if (kind != LyricSurfaceKind.AOD && awaitingAodDimOwnership) {
            return
        }
        if (!surfaceAnimationEnabled) {
            val rect = target.transitionRectInWindow()
            if (rect == null) {
                scheduleTargetRetry(token)
                return
            }
            val sourceKind = if (kind == LyricSurfaceKind.AOD) {
                LyricSurfaceKind.LOCKSCREEN
            } else {
                LyricSurfaceKind.AOD
            }
            animationStartedToken = token
            HookLogger.i(
                TAG,
                "Target switch instant token=$token kind=$kind rect=$rect animation=false"
            )
            surfaces[sourceKind]?.fadeOut(0L)
            target.fadeIn(0L, token, ::onAnimationComplete)
            clearSleepHold()
            return
        }
        val sourceKind = if (kind == LyricSurfaceKind.AOD) {
            LyricSurfaceKind.LOCKSCREEN
        } else {
            LyricSurfaceKind.AOD
        }
        val source = surfaces[sourceKind]
        val targetRect = target.transitionRectInWindow()
        val targetLineRect = runCatching { target.activeLineRectOnScreen() }.getOrNull()
        val targetLineSettled = runCatching { target.isActiveLineSettled() }.getOrDefault(true)
        val line = sourceLineSnapshot
        val overlayHost = if (line != null && targetLineRect != null) {
            runCatching { target.overlayHost() }.getOrNull()
        } else {
            null
        }
        val lineBlocked = line != null &&
            (targetLineRect == null || overlayHost == null || !targetLineSettled)
        val wholeSceneBlocked = line == null && targetRect == null
        if (lineBlocked || wholeSceneBlocked) {
            if (targetWaitLoggedToken != token) {
                targetWaitLoggedToken = token
                HookLogger.i(
                    TAG,
                    "Target waiting token=$token kind=$kind rect=$targetRect " +
                        "line=${line?.rect} lineTarget=$targetLineRect host=${overlayHost != null} " +
                        "settled=$targetLineSettled"
                )
            }
            scheduleTargetRetry(token)
            return
        }
        animationStartedToken = token
        if (line != null && targetLineRect != null && overlayHost != null) {
            // Both the source and destination renderings travel together: the source image starts
            // exactly on the AOD pixels and continuously moves/scales while cross-fading into the
            // destination layout, ending pixel-identical to the target line (no hard cut).
            // While a hold overlay is showing the captured source line, keep that exact snapshot
            // and glyph layout so the moving overlay starts from the held pixels without jumping
            // if AOD alignment moved underneath during the wait.
            val heldSource = sourceHoldOverlay != null || sleepHoldOverlay != null
            val freshSource = if (heldSource) {
                null
            } else {
                runCatching { source?.captureActiveLineSnapshot() }.getOrNull()
            }
            val sourceLine = freshSource ?: line
            if (freshSource != null && freshSource !== line) {
                sourceLineSnapshot?.bitmap?.let { bitmap ->
                    if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
                }
                sourceLineSnapshot = freshSource
            }
            val targetLine = runCatching { target.captureActiveLineSnapshot() }.getOrNull()
            targetLineSnapshot = targetLine
            val travelLine = targetLine ?: sourceLine
            val destinationRect = targetLine?.rect ?: targetLineRect
            val sourceRows = runCatching { source?.activeLineCount() ?: 0 }.getOrDefault(0)
            val targetRows = runCatching { target.activeLineCount() }.getOrDefault(0)
            val layoutMismatch = targetLine != null &&
                sourceRows > 0 && targetRows > 0 && sourceRows != targetRows
            val handoffMs = LINE_HANDOFF_DURATION_MS.coerceIn(0L, activeDurationMs - 160L)
            val travelMs = (activeDurationMs - handoffMs).coerceAtLeast(160L)
            val totalMs = travelMs + handoffMs
            val sourceGlyphs = if (heldSource) {
                sourceGlyphsSnapshot
            } else {
                runCatching { source?.activeLineGlyphsOnScreen() }.getOrNull()
            }
            val targetGlyphs = runCatching { target.activeLineGlyphsOnScreen() }.getOrNull()
            val glyphCompatible = targetLine != null &&
                sourceGlyphs != null && targetGlyphs != null &&
                sourceGlyphs.isNotEmpty() &&
                sourceGlyphs.size == targetGlyphs.size &&
                sourceGlyphs.indices.all { sourceGlyphs[it].char == targetGlyphs[it].char }
            val glyphWholeLine = glyphCompatible && targetLine != null &&
                glyphLayoutMatchesWholeLine(
                    sourceGlyphs!!,
                    targetGlyphs!!,
                    sourceLine.rect,
                    targetLine.rect
                )
            var overlay: LinkageLineOverlay? = null
            var glyphStarted = false
            val travelCallback: (() -> Unit)? =
                if (kind == LyricSurfaceKind.AOD) {
                    { onLineTravelComplete(token, kind) }
                } else {
                    null
                }
            if (glyphCompatible) {
                val glyphOverlay = GlyphLineOverlay(
                    overlayHost,
                    sourceLine,
                    targetLine!!,
                    sourceGlyphs!!,
                    targetGlyphs!!,
                    totalMs,
                    handoffMs,
                    layoutMismatch,
                    wholeLineLayout = glyphWholeLine,
                    captureSource = {
                        runCatching { source?.captureActiveLineSnapshot() }.getOrNull()
                    },
                    captureTarget = {
                        runCatching { target.captureActiveLineSnapshot() }.getOrNull()
                    },
                    captureTargetGlyphs = {
                        runCatching { target.activeLineGlyphsOnScreen() }.getOrNull()
                    },
                    onTravelComplete = travelCallback,
                    onFirstDraw = { clearSleepHold() }
                ) { onLineOverlayFinished(token, kind) }
                if (glyphOverlay.start()) {
                    overlay = glyphOverlay
                    glyphStarted = true
                }
            }
            if (overlay == null) {
                val bitmapOverlay = LineTransitionOverlay(
                    overlayHost,
                    travelLine,
                    destinationRect,
                    origin = sourceLine.rect,
                    durationMs = totalMs,
                    handoffDurationMs = handoffMs,
                    sourceSnapshot = sourceLine,
                    finishLayoutBlendEarlier = layoutMismatch,
                    onTravelComplete = travelCallback,
                    onFirstDraw = { clearSleepHold() }
                ) { onLineOverlayFinished(token, kind) }
                lineOverlay = bitmapOverlay
                bitmapOverlay.start()
                overlay = bitmapOverlay
            } else {
                lineOverlay = overlay
            }
            clearSourceHold()
            HookLogger.i(
                TAG,
                "Target line animation start token=$token kind=$kind " +
                    "from=${sourceLine.rect} to=$destinationRect duration=$totalMs " +
                    "travel=$travelMs handoff=$handoffMs rows=$sourceRows->$targetRows " +
                    "layoutBlend=${if (layoutMismatch) "early" else "full"} " +
                    "targetBitmap=${targetLine != null} glyph=$glyphCompatible " +
                    "glyphWholeLine=$glyphWholeLine glyphStarted=$glyphStarted sourceHeld=$heldSource " +
                    "glyphCounts=${sourceGlyphs?.size ?: -1}->${targetGlyphs?.size ?: -1} " +
                    "sourceBitmap=${sourceLine.bitmap.width}x${sourceLine.bitmap.height}"
            )
            source?.fadeOut(travelMs)
            if (handoffMs > 0L) {
                if (kind == LyricSurfaceKind.LOCKSCREEN) {
                    // Reveal the lock-screen lyrics only after the travelling line has reached
                    // its destination, then cross-fade the handoff over a gentler duration.
                    val fade = Runnable {
                        if (activeToken == token && targetKind == kind) {
                            target.fadeIn(handoffMs, token, ::onAnimationComplete)
                        }
                    }
                    handoffTargetFade = fade
                    mainHandler.postDelayed(fade, travelMs)
                } else {
                    // Target AOD: fade its non-line content in during travel (active-line
                    // band is masked), then reveal the destination line from the overlay's
                    // travel-complete edge. Waiting until handoff to fade the whole target
                    // left the screen black after the stock lockscreen disappeared.
                    target.fadeIn(travelMs, token, ::onAodTargetSurfaceFadeComplete)
                }
            } else {
                target.fadeIn(totalMs, token, ::onAnimationComplete)
            }
            return
        }
        // Fallback when no active-line snapshot/geometry is available: the whole target scene
        // still morphs/fades as before instead of leaving the surfaces stuck.
        clearSourceHold()
        if (kind == LyricSurfaceKind.AOD) target.revealHandoffLine()
        sourceRect = sourceRect
            ?: source?.presentationRectInWindow()
            ?: source?.transitionRectInWindow()
        HookLogger.i(
            TAG,
            "Target animation start token=$token kind=$kind rect=$targetRect " +
                "sourceRect=$sourceRect line=fallback"
        )
        source?.fadeOut(activeDurationMs)
        target.animateFrom(
            sourceRect,
            fadeIn = kind == LyricSurfaceKind.AOD,
            preserveAlpha = kind == LyricSurfaceKind.LOCKSCREEN,
            durationMs = activeDurationMs,
            token = token,
            onComplete = ::onAnimationComplete
        )
    }

    private fun onLineTravelComplete(token: Long, kind: LyricSurfaceKind) {
        if (kind != LyricSurfaceKind.AOD ||
            activeToken != token || targetKind != kind ||
            lineHandoffStartedToken == token
        ) return
        val target = surfaces[kind] ?: return
        val handoffMs = LINE_HANDOFF_DURATION_MS.coerceIn(0L, activeDurationMs - 160L)
        lineHandoffStartedToken = token
        HookLogger.i(
            TAG,
            "Target handoff travel complete token=$token kind=$kind handoff=$handoffMs reveal=true"
        )
        target.revealHandoffLine()
    }

    private fun onAodTargetSurfaceFadeComplete(token: Long) {
        if (activeToken != token || targetKind != LyricSurfaceKind.AOD) return
        targetFadeCompleteToken = token
        maybeCompleteAodOverlayHandoff(token)
    }

    private fun onLineOverlayFinished(token: Long, kind: LyricSurfaceKind) {
        if (kind != LyricSurfaceKind.AOD || activeToken != token || targetKind != kind) return
        overlayFinishedToken = token
        maybeCompleteAodOverlayHandoff(token)
    }

    private fun maybeCompleteAodOverlayHandoff(token: Long) {
        if (overlayFinishedToken != token || targetFadeCompleteToken != token) return
        onAnimationComplete(token)
    }

    private fun scheduleTargetRetry(token: Long) {
        if (retryToken == token) return
        retryToken = token
        mainHandler.postDelayed(retryTarget, TARGET_RETRY_MS)
    }

    /** Drop the travelling-line overlay and snapshot; safe from any transition end path. */
    private fun clearLineTransition() {
        retryToken = -1L
        mainHandler.removeCallbacks(retryTarget)
        handoffTargetFade?.let(mainHandler::removeCallbacks)
        handoffTargetFade = null
        clearSourceHold()
        runCatching { lineOverlay?.cancel() }
        lineOverlay = null
        sourceGlyphsSnapshot = null
        sourceLineSnapshot?.bitmap?.let { bitmap ->
            if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
        sourceLineSnapshot = null
        targetLineSnapshot?.bitmap?.let { bitmap ->
            if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
        targetLineSnapshot = null
    }

    private fun onAnimationComplete(token: Long) = onMain {
        HookLogger.i(TAG, "Target animation complete token=$token state=${stateMachine.state}")
        val kind = targetKind
        if (kind == LyricSurfaceKind.AOD && !isAodDisplayDimmed()) {
            pendingAodCompleteToken = token
            HookLogger.i(TAG, "Target animation complete early token=$token awaiting DOZE")
            return@onMain
        }
        pendingAodCompleteToken = -1L
        if (!stateMachine.targetReady(token)) return@onMain
        publishAuthority()
        finishSuccessful(token)
    }

    private fun flushPendingAodComplete() {
        val token = pendingAodCompleteToken
        if (token < 0L || token != activeToken) return
        if (targetKind != LyricSurfaceKind.AOD || !isAodDisplayDimmed()) return
        pendingAodCompleteToken = -1L
        HookLogger.i(TAG, "Target animation complete flushed on DOZE token=$token")
        if (!stateMachine.targetReady(token)) return
        publishAuthority()
        finishSuccessful(token)
    }

    private fun onTimeout(token: Long) {
        HookLogger.i(TAG, "Target timeout token=$token state=${stateMachine.state} target=$targetKind")
        if (!stateMachine.timeout(token)) return
        publishAuthority()
        finishWithoutTarget(token)
    }

    private fun finishSuccessful(token: Long) {
        if (token != activeToken) return
        settleTransition()
    }

    private fun finishAuthoritativeDetach(token: Long) {
        if (token != activeToken) return
        settleTransition()
    }

    private fun settleTransition() {
        HookLogger.i(TAG, "Transition settle token=$activeToken state=${stateMachine.state}")
        mainHandler.removeCallbacks(timeout)
        SurfaceAlignmentAnchor.unpinLockscreenActiveLine()
        val settledTarget = targetKind
        val latest = freeze.settle(SystemUiLyricProjectionRuntime.projection.cachedSnapshot())
        latest?.let { snapshot -> surfaces.values.forEach { it.applyTransitionSnapshot(snapshot) } }
        surfaces.values.forEach { it.setHandoffActive(false) }
        clearLineTransition()
        clearSleepHold()
        if (settledTarget != null) {
            val sourceKind = if (settledTarget == LyricSurfaceKind.AOD) {
                LyricSurfaceKind.LOCKSCREEN
            } else {
                LyricSurfaceKind.AOD
            }
            surfaces[sourceKind]?.resetTransition()
        }
        pendingAodCompleteToken = -1L
        activeToken = -1L
        animationStartedToken = -1L
        targetKind = null
        sourceRect = null
        activeDurationMs = DEFAULT_DURATION_MS
        targetWaitLoggedToken = -1L
        awaitingAodDimOwnership = false
    }

    private fun finishWithoutTarget(token: Long) {
        if (token != activeToken) return
        HookLogger.i(TAG, "Transition failed token=$token target=$targetKind state=${stateMachine.state}")
        mainHandler.removeCallbacks(timeout)
        SurfaceAlignmentAnchor.unpinLockscreenActiveLine()
        val failedTarget = targetKind
        surfaces.forEach { (kind, surface) ->
            if (kind != failedTarget) surface.resetTransition()
        }
        failedTarget?.let { surfaces[it]?.hideForFailedTransition() }
        surfaces.values.forEach { it.setHandoffActive(false) }
        clearLineTransition()
        clearSleepHold()
        failedTarget?.let { kind ->
            val surface = surfaces[kind] ?: return@let
            if (!stateMachine.recoverTimedOutTarget(kind)) return@let
            surface.resetTransition()
            publishAuthority()
            HookLogger.i(TAG, "Timed-out target recovered inline kind=$kind state=${stateMachine.state}")
        }
        freeze.clear()
        pendingAodCompleteToken = -1L
        activeToken = -1L
        animationStartedToken = -1L
        targetKind = null
        sourceRect = null
        activeDurationMs = DEFAULT_DURATION_MS
        targetWaitLoggedToken = -1L
        awaitingAodDimOwnership = false
    }

    private fun cancelBrightForwardTransition() {
        val token = activeToken
        if (!stateMachine.cancelToSource(token)) return
        HookLogger.i(TAG, "Bright AOD handoff cancelled back to lockscreen token=$token")
        mainHandler.removeCallbacks(timeout)
        SurfaceAlignmentAnchor.unpinLockscreenActiveLine()
        awaitingAodDimOwnership = false
        publishAuthority()
        surfaces.values.forEach(LinkageSurface::resetTransition)
        surfaces.values.forEach { it.setHandoffActive(false) }
        clearLineTransition()
        clearSleepHold()
        freeze.clear()
        pendingAodCompleteToken = -1L
        activeToken = -1L
        animationStartedToken = -1L
        targetKind = null
        sourceRect = null
        activeDurationMs = DEFAULT_DURATION_MS
        targetWaitLoggedToken = -1L
    }

    /**
     * Fingerprint/face unlock can hide the keyguard before the AOD->lockscreen handoff
     * settles. Abort immediately so no travelling-line SurfaceControl or hold overlay is
     * left visible over the launcher.
     */
    fun onKeyguardHidden() = onMain {
        cancelPendingDisplayWake()
        pendingWakeStart = false
        pendingDirectAodEntry = false
        val displayOn = lastDisplayState == DISPLAY_STATE_ON
        if (!isTransitionActive()) {
            if (displayOn) {
                // A transient wake-time display ON was deferred while AOD stayed stable.
                // Unlock/keyguard-hidden confirms the panel is interactive now, so publish
                // the lock-screen state without waiting for another display-state edge.
                val changed = stateMachine.onDisplayState(DISPLAY_STATE_ON)
                if (changed) publishAuthority()
                clearSleepHold()
                HookLogger.i(
                    TAG,
                    "Keyguard hidden: synced interactive state=${stateMachine.state}"
                )
            }
            return@onMain
        }
        // Record the real interactive display state before aborting so an unlock that hides
        // the keyguard mid-handoff lands in the stable LOCKSCREEN state.
        if (displayOn) stateMachine.onDisplayState(DISPLAY_STATE_ON)
        val token = activeToken
        if (!stateMachine.abort(token)) return@onMain
        HookLogger.i(TAG, "Keyguard hidden: abort transition token=$token")
        mainHandler.removeCallbacks(timeout)
        SurfaceAlignmentAnchor.unpinLockscreenActiveLine()
        surfaces.values.forEach { it.setHandoffActive(false) }
        clearLineTransition()
        clearSleepHold()
        surfaces.values.forEach(LinkageSurface::resetTransition)
        freeze.clear()
        pendingAodCompleteToken = -1L
        activeToken = -1L
        animationStartedToken = -1L
        targetKind = null
        sourceRect = null
        activeDurationMs = DEFAULT_DURATION_MS
        targetWaitLoggedToken = -1L
        awaitingAodDimOwnership = false
    }

    private fun isKeyguardLeavingForUnlock(): Boolean =
        MiniPlayerScene.keyguardGoingAway || !HmcMain.keyguardLocked()

    private fun schedulePendingDisplayWake() {
        pendingDisplayWake = true
        mainHandler.removeCallbacks(displayWakeFallback)
        mainHandler.postDelayed(displayWakeFallback, DISPLAY_WAKE_FALLBACK_MS)
    }

    private fun cancelPendingDisplayWake() {
        pendingDisplayWake = false
        mainHandler.removeCallbacks(displayWakeFallback)
    }

    private fun scheduleTargetTimeout(token: Long) {
        if (token < 0L || awaitingAodDimOwnership) return
        timeoutToken = token
        mainHandler.removeCallbacks(timeout)
        mainHandler.postDelayed(timeout, TARGET_TIMEOUT_MS)
    }

    private fun publishAuthority() {
        val authority = stateMachine.authority
        surfaces.forEach { (kind, surface) ->
            surface.setSceneRole(authority.roleOf(kind))
        }
    }

    private fun isTransitionActive(): Boolean = when (stateMachine.state) {
        LinkageTransitionState.TO_AOD,
        LinkageTransitionState.TO_LOCKSCREEN -> true
        else -> false
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private const val DISPLAY_STATE_ON = 2
    private const val WAKE_SIGNAL_GUARD_MS = 1_500L
    private const val AOD_SLEEP_START_SUPPRESS_MS = 2_000L
    private const val DISPLAY_WAKE_FALLBACK_MS = 1_000L
    private const val DEFAULT_DURATION_MS = 320L
    private const val AOD_TO_LOCKSCREEN_MIN_TOTAL_MS = 900L
    private const val LOCKSCREEN_TO_AOD_MIN_TOTAL_MS = 900L
    private const val LINE_HANDOFF_DURATION_MS = 340L
    private const val TARGET_TIMEOUT_MS = 4_000L
    private const val DIRECT_AOD_ENTRY_MAX_AGE_MS = 6_000L
    private const val TARGET_RETRY_MS = 16L
    private const val TAG = "LinkageTransition"
}

internal fun transitionRectInWindow(view: View?): TransitionRect? {
    if (view == null || !view.isAttachedToWindow || view.visibility != View.VISIBLE ||
        view.width <= 0 || view.height <= 0
    ) return null
    val location = IntArray(2)
    view.getLocationInWindow(location)
    return TransitionRect(
        location[0].toFloat(),
        location[1].toFloat(),
        (location[0] + view.width).toFloat(),
        (location[1] + view.height).toFloat()
    )
}

internal fun presentationRectInWindow(view: View?): TransitionRect? {
    if (view == null || !view.isAttachedToWindow || view.visibility != View.VISIBLE ||
        view.width <= 0 || view.height <= 0
    ) return null
    val matrix = Matrix()
    view.transformMatrixToGlobal(matrix)
    val points = floatArrayOf(
        0f, 0f,
        view.width.toFloat(), 0f,
        view.width.toFloat(), view.height.toFloat(),
        0f, view.height.toFloat()
    )
    matrix.mapPoints(points)
    val root = view.rootView
    val screen = IntArray(2)
    val window = IntArray(2)
    root.getLocationOnScreen(screen)
    root.getLocationInWindow(window)
    val screenToWindowX = (screen[0] - window[0]).toFloat()
    val screenToWindowY = (screen[1] - window[1]).toFloat()
    return TransitionRect(
        left = minOf(points[0], points[2], points[4], points[6]) - screenToWindowX,
        top = minOf(points[1], points[3], points[5], points[7]) - screenToWindowY,
        right = maxOf(points[0], points[2], points[4], points[6]) - screenToWindowX,
        bottom = maxOf(points[1], points[3], points[5], points[7]) - screenToWindowY
    )
}

internal fun animateLinkageView(
    view: View?,
    source: TransitionRect?,
    fadeIn: Boolean,
    preserveAlpha: Boolean,
    durationMs: Long,
    token: Long,
    onComplete: (Long) -> Unit,
    additionalStartTranslationY: Float = 0f,
    initialAlpha: Float? = null
) {
    view ?: return onComplete(token)
    view.animate().cancel()
    val transform = source?.let { transitionTransformInTargetParent(it, view) }
        ?: TransitionTransform(1f, 1f, 0f, 0f)
    view.pivotX = view.width / 2f
    view.pivotY = view.height / 2f
    view.scaleX = initialLinkageScale(transform.scaleX, preserveAlpha)
    view.scaleY = initialLinkageScale(transform.scaleY, preserveAlpha)
    view.translationX = transform.translationX
    view.translationY = initialLinkageTranslationY(
        transform.translationY,
        additionalStartTranslationY
    )
    view.alpha = initialAlpha ?: if (preserveAlpha) 1f else if (fadeIn) 0f else view.alpha
    view.animate()
        .scaleX(1f)
        .scaleY(1f)
        .translationX(0f)
        .translationY(0f)
        .alpha(1f)
        .setDuration(durationMs.coerceIn(150L, 1200L))
        .setInterpolator(LINKAGE_INTERPOLATOR)
        .withEndAction { onComplete(token) }
        .start()
}

internal fun initialLinkageScale(scale: Float, preserveAlpha: Boolean): Float =
    if (preserveAlpha) scale.coerceIn(0.88f, 1.12f) else scale

internal fun initialLinkageTranslationY(baseTranslationY: Float, entrySlideY: Float): Float =
    baseTranslationY + entrySlideY.coerceAtLeast(0f)

internal fun fadeInLinkageView(
    view: View?,
    durationMs: Long,
    startDelayMs: Long? = null,
    onComplete: () -> Unit = {}
) {
    if (view == null || view.visibility != View.VISIBLE) return
    val duration = durationMs.coerceIn(150L, 1200L)
    val delay = startDelayMs?.coerceIn(0L, duration - 90L) ?: minOf(60L, duration / 4L)
    view.animate().cancel()
    view.alpha = 0f
    view.animate()
        .alpha(1f)
        .setStartDelay(delay)
        .setDuration((duration - delay).coerceAtLeast(90L))
        .setInterpolator(LINKAGE_INTERPOLATOR)
        .withEndAction(onComplete)
        .start()
}

internal fun transitionTransformInTargetParent(
    sourceInWindow: TransitionRect,
    targetView: View
): TransitionTransform? {
    if (targetView.width <= 0 || targetView.height <= 0) return null
    val parent = targetView.parent as? View ?: return transitionRectInWindow(targetView)?.let {
        transitionTransform(sourceInWindow, it)
    }
    val screenLocation = IntArray(2)
    val windowLocation = IntArray(2)
    parent.getLocationOnScreen(screenLocation)
    parent.getLocationInWindow(windowLocation)
    val windowToScreenX = (screenLocation[0] - windowLocation[0]).toFloat()
    val windowToScreenY = (screenLocation[1] - windowLocation[1]).toFloat()
    val parentToScreen = Matrix()
    parent.transformMatrixToGlobal(parentToScreen)
    val screenToParent = Matrix()
    if (!parentToScreen.invert(screenToParent)) return null
    val points = floatArrayOf(
        sourceInWindow.left + windowToScreenX,
        sourceInWindow.top + windowToScreenY,
        sourceInWindow.right + windowToScreenX,
        sourceInWindow.top + windowToScreenY,
        sourceInWindow.right + windowToScreenX,
        sourceInWindow.bottom + windowToScreenY,
        sourceInWindow.left + windowToScreenX,
        sourceInWindow.bottom + windowToScreenY
    )
    screenToParent.mapPoints(points)
    val sourceInParent = TransitionRect(
        left = minOf(points[0], points[2], points[4], points[6]),
        top = minOf(points[1], points[3], points[5], points[7]),
        right = maxOf(points[0], points[2], points[4], points[6]),
        bottom = maxOf(points[1], points[3], points[5], points[7])
    )
    val targetInParent = TransitionRect(
        targetView.left.toFloat(),
        targetView.top.toFloat(),
        targetView.right.toFloat(),
        targetView.bottom.toFloat()
    )
    return transitionTransform(sourceInParent, targetInParent)
}

internal fun fadeOutLinkageView(view: View?, durationMs: Long) {
    view?.animate()?.cancel()
    if (durationMs <= 0L) {
        view?.alpha = 0f
        return
    }
    view?.animate()
        ?.alpha(0f)
        ?.setDuration(durationMs.coerceIn(150L, 1200L))
        ?.setInterpolator(LINKAGE_INTERPOLATOR)
        ?.start()
}

internal fun resetLinkageView(view: View?) {
    view?.animate()?.cancel()
    view?.alpha = 1f
    view?.scaleX = 1f
    view?.scaleY = 1f
    view?.translationX = 0f
    view?.translationY = 0f
}

private val LINKAGE_INTERPOLATOR = PathInterpolator(0.4f, 0f, 0.2f, 1f)
