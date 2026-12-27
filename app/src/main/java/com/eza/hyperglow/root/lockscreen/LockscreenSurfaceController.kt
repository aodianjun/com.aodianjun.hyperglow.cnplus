package com.eza.hyperglow.root.lockscreen

import com.eza.hyperglow.hmc.HmcMain
import com.eza.hyperglow.hmc.LockIslands
import com.eza.hyperglow.hmc.MiniPlayerRuntime

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.SurfaceEvidence
import com.eza.hyperglow.customization.CardMaterialTuning
import com.eza.hyperglow.customization.CompiledCustomization
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.metadataExpectedExtraLines
import com.eza.hyperglow.customization.spectrumWidgetHeightDp
import com.eza.hyperglow.aod.SpectrumFrame
import com.eza.hyperglow.root.aod.AodLyricCanvasView
import com.eza.hyperglow.root.aod.AodCanvasVerticalAlignment
import com.eza.hyperglow.root.aod.artworkSideDp
import com.eza.hyperglow.root.aod.metadataWidgetHeightDp
import com.eza.hyperglow.aod.tailTimeoutActive
import com.eza.hyperglow.root.aod.shouldReleaseStockForNoContent
import com.eza.hyperglow.root.aod.shouldReleaseStockForTailTimeout
import com.eza.hyperglow.root.aod.toAodCanvasContent
import com.eza.hyperglow.root.capability.XiaomiCapability
import com.eza.hyperglow.root.capability.XiaomiCapabilityResolver
import com.eza.hyperglow.root.projection.LyricKeepAliveSignal
import com.eza.hyperglow.root.projection.isAuthorizedForPresentation
import com.eza.hyperglow.root.projection.LYRIC_SNAPSHOT_FRESH_MS
import com.eza.hyperglow.root.projection.LyricRenderContent
import com.eza.hyperglow.root.projection.LyricRetentionAnchor
import com.eza.hyperglow.root.projection.LyricSnapshot
import com.eza.hyperglow.root.projection.LyricSurfaceKind
import com.eza.hyperglow.root.projection.SystemUiLyricProjectionRuntime
import com.eza.hyperglow.root.projection.SystemUiLyricSubscriber
import com.eza.hyperglow.root.projection.nextLyricRetentionAnchor
import com.eza.hyperglow.root.projection.pauseLingerRemainingMs
import com.eza.hyperglow.root.aod.AodSurfaceController
import com.eza.hyperglow.root.transition.LinkageSceneRole
import com.eza.hyperglow.root.transition.LinkageSurface
import com.eza.hyperglow.root.transition.LinkageTransitionCoordinator
import com.eza.hyperglow.root.transition.TransitionRect
import com.eza.hyperglow.root.transition.animateLinkageView
import com.eza.hyperglow.root.transition.fadeOutLinkageView
import com.eza.hyperglow.root.transition.LinkageLineSnapshot
import com.eza.hyperglow.root.transition.LinkageGlyphOnScreen
import com.eza.hyperglow.root.transition.SurfaceAlignmentAnchor
import com.eza.hyperglow.root.transition.captureViewRect
import com.eza.hyperglow.root.transition.fadeInLinkageView
import com.eza.hyperglow.root.transition.presentationRectInWindow
import com.eza.hyperglow.root.transition.viewRectOnScreen
import com.eza.hyperglow.root.transition.resetLinkageView
import com.eza.hyperglow.root.transition.transitionRectInWindow
import com.eza.hyperglow.root.surface.PlacementEngine
import com.eza.hyperglow.root.surface.PlacementEnvironment
import com.eza.hyperglow.root.surface.PlacementRect
import com.eza.hyperglow.root.surface.WidgetMeasurement
import com.eza.hyperglow.root.utils.PlatformVersion
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import kotlin.math.roundToInt

internal const val MIN_VISIBLE_ALPHA = 0.01f

private const val MAX_NOTIFICATION_TRACE_CHILDREN = 6

private const val VISIBILITY_DIAGNOSTIC_INTERVAL_MS = 2_000L

/** 锚点探针最短间隔:进出锁屏时几何会连续变化,只按秒采样,避免刷屏。 */
private const val OS4_ANCHOR_PROBE_INTERVAL_MS = 1_000L

/** 非 OS4 上布局算式与可见底边的容差;超过才认为是测量口径漂移。 */
private const val CLOCK_ANCHOR_MISMATCH_TOLERANCE_DP = 32f
private const val MEDIA_ANCHOR_MISMATCH_TOLERANCE_DP = 32f

private const val NOTIFICATION_TRACE_INTERVAL_MS = 1_000L

internal const val LOCKSCREEN_INSERTION_INDEX = 0

/**
 * The lock-screen capsules - the media pill, the notification and focus islands - belong to the
 * HyperMusicCover runtime in hmc/ (LockIslands, MiniPlayerRuntime). This controller draws the
 * lyric block only: it reads the capsule row's state to place the block and never builds a
 * capsule of its own. It does not write the lock screen's notification stack either: whether
 * the rows are folded, and what stands for them then, is that runtime's alone (LockIslands
 * with NumState). This side only asks OemStackState whether the list is out.
 */

internal object LockscreenSurfaceController : SystemUiLyricSubscriber, LinkageSurface {
    private const val TAG = "LockscreenSurface"
    private const val FOCUS_FLAG_FIELD = "focusNotificationWithinInflatedView"
    private const val FOCUS_SYNC_INTERVAL_MS = 100L
    private const val SURFACE_TAG = "hyper_aod_lyrics_lockscreen_surface"
    /**
     * HMC 小胶囊高度上限(占宿主高度)。胶囊是锁屏常驻媒体形态,它一出现 OEM 媒体卡
     * 就会被 HMC 隐藏;超过这个高度的"胶囊"其实是展开的大卡,不能当小胶囊处理。
     */
    private const val HMC_SMALL_PILL_HEIGHT_FRACTION = 0.12f
    private val mainHandler = Handler(Looper.getMainLooper())
    /** Re-run the surface while the shade is open so its close edge is not missed. */
    private val panelRefreshTick = object : Runnable {
        override fun run() {
            requestRefresh()
        }
    }
    private var attachmentGeneration = 0L
    private var controllerRef = WeakReference<Any>(null)
    private var rootRef = WeakReference<ViewGroup>(null)
    private var hostRef = WeakReference<FrameLayout>(null)
    private var surface: FrameLayout? = null
    private var sceneCard: FrameLayout? = null
    private var cardBackgroundView: AdaptiveLyricCardBackgroundView? = null
    private var lyricCanvas: AodLyricCanvasView? = null
    /** AMLL 多行歌词栈;仅 profile.multiLineLyrics 时可见,canvas 同时隐藏(仍用于测量)。 */
    private var stackView: HmcLyricStackView? = null
    /** 媒体胶囊边缘光效进度条当前是否已激活(只在状态切换时通知 HMC 清空)。 */
    private var capsuleProgressActive = false
    /** API 37 背景虚化层(多行栈):全屏壁纸虚化或仅歌词行后方,见 LyricBlurSurfaceView。 */
    private var lyricBlurView: LyricBlurSurfaceView? = null
    /**
     * 挂在锁屏时钟窗口里的虚化层:SurfaceView 的 layer 位于该窗口内容之后,
     * 时钟画在窗口内容层上,因此时钟天然保持清晰(挂在 shade 窗口里会糊掉时钟)。
     */
    private var clockBlurView: LyricBlurSurfaceView? = null
    private var lastBlurMode = "off"

    private var lastFocusFoldKey = ""
    private var lastNotificationBottomPx = 0
    private var progressView: MediaProgressView? = null
    private var latestSnapshot: LyricSnapshot? = null
    /** The track that was showing when the lyric producer went away: while its session is still
     *  on, the surface keeps its state instead of clearing with the projection. */
    private var islandSnapshot: LyricSnapshot? = null
    private var lastIslandInteractive = false
    private var lastMediaViewsLog = ""
    private var lastEligibilityLog = ""
    private var lastRowsReadable: Boolean? = null
    private var lastPanelOpen = false
    private var lastPanelProbe = ""
    private var lastVisibleSnapshot: LyricSnapshot? = null
    private var lastPresentationVisible = false
    private var retainedMediaSnapshot: LyricSnapshot? = null
    private var retentionAnchor: LyricRetentionAnchor? = null
    private val pauseLingerExpiry = object : Runnable {
        override fun run() {
            retainedMediaSnapshot?.let(::refreshPauseLingerExpiry)
        }
    }
    private var stockMediaPlayerObserved = false
    private var customization: CompiledCustomization? = null
    private var runtimeProfile: CompiledSurfaceProfile? = null
    private var lastRenderedProfile: CompiledSurfaceProfile? = null
    private var lastRenderContent: LyricRenderContent? = null
    private var layoutDiagnostic = "not-computed"
    private var lastVisibilityDiagnostic: String? = null
    private var lastVisibilityStateKey: String? = null
    private var lastVisibilityDiagnosticAt = 0L
    private var defaultThemeProbeLogged = false
    private var lastNotificationBounds: LockscreenNotificationBounds? = null
    private var lastNotificationTrace: String? = null
    private var lastNotificationTraceAt = 0L
    private var lastCardBackgroundStyle: String? = null
    private var lastCardAlpha: Int = -1
    private var lastCardColor: String? = null
    private var lastCardMaterial: String? = null
    private var lastCardHdrHighlight: Boolean? = null
    private var lastCardMaterialAlpha: Int? = null
    private var lastCardMaterialTuning: CardMaterialTuning? = null
    private var lastOs4ClockProbe: String? = null
    private var lastOs4MediaProbe: String? = null
    private var lastOs4ProbeAt = 0L
    private var sceneRole = LinkageSceneRole.INACTIVE
    private var reRegisterGeneration = -1L
    private var handoffActive = false
    private var transitionFailedHidden = false
    private val reverseAnchorGate = LockscreenAnchorStabilityGate(
        REVERSE_ANCHOR_MINIMUM_DELAY_MS,
        REVERSE_ANCHOR_QUIET_PERIOD_MS,
        REVERSE_ANCHOR_FALLBACK_DEADLINE_MS
    )
    private val settledRectTracker = LockscreenSettledRectTracker(REVERSE_ANCHOR_QUIET_PERIOD_MS)
    private var reverseAnchorGateActive = false
    private var reverseExpectedRect: LockscreenSceneRect? = null
    /** Last real notification-card obstacle measured while visible; reused across wake settling. */
    private var lastStableNotificationObstacleTop = -1
    private val NOTIFICATION_OBSTACLE_WAKE_JITTER_PX = 24
    private var freshnessGeneration = -1L
    private val observedViews = ArrayList<View>(4)
    private val refreshGate = LatestFrameRequestGate()
    private var refreshPostOwner = WeakReference<View>(null)
    private var notificationMotionView = WeakReference<ViewGroup>(null)
    private val notificationMotionTracker = LockscreenMotionChangeTracker()
    private val motionClipRect = Rect()
    private val notificationMotionMethods = object : ClassValue<NotificationMotionMethods>() {
        override fun computeValue(type: Class<*>): NotificationMotionMethods =
            NotificationMotionMethods(
                findNotificationContentClassName(type),
                publicNoArgMethod(type, "getActualHeight"),
                publicNoArgMethod(type, "getClipTopAmount"),
                publicNoArgMethod(type, "getClipBottomAmount")
            )
    }
    private val refreshFrame = Runnable {
        refreshPostOwner.clear()
        if (refreshGate.consume()) refreshCurrent()
    }
    private val layoutChangeListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        requestRefresh()
    }
    private val freshnessExpiry = Runnable {
        if (freshnessGeneration == attachmentGeneration) requestRefresh()
    }
    private val notificationPreDrawListener = ViewTreeObserver.OnPreDrawListener {
        val notification = notificationMotionView.get()
        if (notification != null && shouldSampleNotificationMotion()) {
            val fingerprint = notificationMotionFingerprint(notification)
            if (notificationMotionTracker.update(fingerprint)) requestRefresh()
        }
        true
    }
    private val reverseAnchorProbe = object : Runnable {
        override fun run() {
            if (!reverseAnchorGateActive) return
            refreshCurrent()
            if (reverseAnchorGateActive) {
                mainHandler.postDelayed(this, REVERSE_ANCHOR_PROBE_MS)
            }
        }
    }

    override val surfaceKind = LyricSurfaceKind.LOCKSCREEN
    override val linkageSurfaceKind = LyricSurfaceKind.LOCKSCREEN

    fun attach(controller: Any, root: ViewGroup?) {
        mainHandler.post {
            // A card opening/folding or a focus note arriving changes the lyric block's room;
            // the HMC side pushes that here, so the block moves even with no lyric frame.
            HmcMain.onIslandLayoutChanged = { requestRefresh() }
            val candidateRoot = root ?: readField(controller, "keyguardRootView") as? ViewGroup
                ?: run {
                    SurfaceEvidence.once("lockscreen_surface_disabled_root")
                    return@post
                }
            XiaomiCapabilityResolver.observeContext(candidateRoot.context)
            val supported = XiaomiCapabilityResolver.hasCapability(XiaomiCapability.LOCKSCREEN_HOST) &&
                XiaomiCapabilityResolver.hasCapability(XiaomiCapability.LOCKSCREEN_GEOMETRY)
            if (!supported) {
                SurfaceEvidence.once("lockscreen_surface_disabled_capability")
                if (controllerRef.get() === controller) detachCurrent()
                return@post
            }
            val candidateHost = findHost(controller, candidateRoot) ?: run {
                SurfaceEvidence.once("lockscreen_surface_disabled_host")
                return@post
            }
            if (shouldReuseLockscreenHost(hostRef.get(), candidateHost, surface != null)) {
                controllerRef = WeakReference(controller)
                rootRef = WeakReference(candidateRoot)
                requestRefresh()
                return@post
            }
            detachCurrent()
            attachmentGeneration++
            controllerRef = WeakReference(controller)
            rootRef = WeakReference(candidateRoot)
            hostRef = WeakReference(candidateHost)
            candidateHost.findViewWithTag<View>(SURFACE_TAG)?.let(candidateHost::removeView)
            val directSurface = buildSurface(candidateHost)
            surface = directSurface
            candidateHost.addView(
                directSurface,
                LOCKSCREEN_INSERTION_INDEX,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            LinkageTransitionCoordinator.registerSurface(this)
            observeLayouts(controller, candidateRoot, candidateHost)
            val generation = attachmentGeneration
            candidateHost.post {
                if (generation == attachmentGeneration && hostRef.get() === candidateHost) {
                    refreshCurrent()
                }
            }
            SystemUiLyricProjectionRuntime.projection.attach(this, candidateRoot.context)
            SystemUiLyricProjectionRuntime.projection.reportCapabilities()
            HookLogger.i(
                TAG,
                "Lockscreen surface attached os4=${PlatformVersion.isHyperOs4OrNewer} " +
                    "sdk=${android.os.Build.VERSION.SDK_INT} " +
                    "osName=${PlatformVersion.rawVersionName ?: "-"}"
            )
            SurfaceEvidence.once("lockscreen_surface_attached")
        }
    }

    fun detach(controller: Any?, root: ViewGroup? = null) {
        mainHandler.post {
            if (controller != null && controllerRef.get() !== controller) return@post
            if (root != null && rootRef.get() !== root) return@post
            detachCurrent()
        }
    }

    fun refresh(controller: Any?) {
        mainHandler.post {
            if (controller != null && controllerRef.get() !== controller) return@post
            requestRefresh()
        }
    }

    fun refreshNotificationState(controller: Any?) {
        mainHandler.post {
            if (controller != null && controllerRef.get() !== controller) return@post
            val present = hasStockMediaPlayer(controllerRef.get())
            if (present) {
                stockMediaPlayerObserved = true
            } else if (stockMediaPlayerObserved) {
                stockMediaPlayerObserved = false
                lastVisibleSnapshot = null
                retainedMediaSnapshot = null
                retentionAnchor = null
                cancelPauseLingerExpiry()
            }
            AodSurfaceController.onStockMediaPlayerPresenceChanged(present)
            requestRefresh()
        }
    }

    override fun onLyricSnapshot(snapshot: LyricSnapshot) {
        val resolvedSnapshot = LinkageTransitionCoordinator.resolveSnapshot(snapshot)
        lyricCanvas?.setPlaybackActive(resolvedSnapshot.playbackActive)
        latestSnapshot = resolvedSnapshot
        if (resolvedSnapshot.visible) {
            lastVisibleSnapshot = resolvedSnapshot
            retainedMediaSnapshot = null
            retentionAnchor = null
            scheduleFreshnessExpiry(resolvedSnapshot)
        } else {
            cancelFreshnessExpiry()
            if (lastVisibleSnapshot == null) {
                lastVisibleSnapshot = SystemUiLyricProjectionRuntime.projection
                    .cachedVisibleSnapshot()
            }
            val nowElapsedMs = SystemClock.elapsedRealtime()
            retentionAnchor = nextLyricRetentionAnchor(
                resolvedSnapshot, retentionAnchor, nowElapsedMs
            )
            retainedMediaSnapshot = retainedLockscreenSnapshotAfterUpdate(
                resolvedSnapshot,
                lastVisibleSnapshot,
                retainedMediaSnapshot,
                retentionAnchor,
                nowElapsedMs,
                customization?.pauseLingerMs ?: 5_000L,
                pauseRetentionEnabled = customization?.pauseShowContent ?: false
            )
            if (retainedMediaSnapshot == null && !resolvedSnapshot.playbackActive) {
                lastVisibleSnapshot = null
            }
        }
        schedulePauseLingerExpiry(retainedMediaSnapshot)
        requestRefresh()
    }

    override fun onLyricKeepAlive(signal: LyricKeepAliveSignal) {
        lyricCanvas?.setPlaybackActive(signal.playbackActive)
        latestSnapshot = latestSnapshot?.copy(
            updatedAtElapsedMs = signal.updatedAtElapsedMs,
            playbackActive = signal.playbackActive,
            pauseRetentionEligible = signal.pauseRetentionEligible
        )
        latestSnapshot?.let(::scheduleFreshnessExpiry)
        requestRefresh()
    }

    override fun onSpectrum(frame: SpectrumFrame) {
        lyricCanvas?.setSpectrum(frame)
        stackView?.setSpectrum(frame)
    }

    private fun updateCapsuleEdgeProgress(profile: CompiledSurfaceProfile, snapshot: LyricSnapshot?) {
        val active = profile.musicIsland == true && profile.islandProgressGlow &&
            snapshot != null && snapshot.durationMs > 0L
        if (!active) {
            clearCapsuleEdgeProgress()
            return
        }
        capsuleProgressActive = true
        MiniPlayerRuntime.updateCapsuleProgress(
            enabled = true,
            coverColor = profile.islandGlowCoverColor,
            gradient = profile.islandProgressGradient,
            style = profile.islandProgressStyle,
            durationMs = snapshot!!.durationMs,
            positionMs = snapshot.positionMs,
            sampledAtElapsedMs = snapshot.sampledAtElapsedMs,
            speed = snapshot.speed,
            playbackActive = snapshot.playbackActive,
            artworkJpeg = snapshot.artworkJpeg,
            artworkKey = snapshot.artworkKey,
            customColor = profile.islandProgressColor
        )
    }

    private fun clearCapsuleEdgeProgress() {
        if (!capsuleProgressActive) return
        capsuleProgressActive = false
        MiniPlayerRuntime.clearCapsuleProgress()
    }

    override fun onLyricProjectionDisconnected() {
        // A lyric producer going away is not the player going away: a paused song (or a
        // player whose lyric source stopped) keeps its pill, as HMC's mini player does.
        if (islandSnapshot != null && mediaSessionStillOn(islandSnapshot)) {
            latestSnapshot = null
            lastVisibleSnapshot = null
            retainedMediaSnapshot = null
            retentionAnchor = null
            cancelPauseLingerExpiry()
            cancelFreshnessExpiry()
            lyricCanvas?.setPlaybackActive(false)
            lyricCanvas?.clearSpectrum()
            stackView?.clearSpectrum()
            clearCapsuleEdgeProgress()
            requestRefresh()
            return
        }
        latestSnapshot = null
        lastVisibleSnapshot = null
        lastPresentationVisible = false
        retainedMediaSnapshot = null
        retentionAnchor = null
        islandSnapshot = null
        cancelPauseLingerExpiry()
        customization = null
        runtimeProfile = null
        lastRenderedProfile = null
        cancelFreshnessExpiry()
        lyricCanvas?.setPlaybackActive(false)
        lyricCanvas?.clearSpectrum()
        stackView?.clearSpectrum()
        clearCapsuleEdgeProgress()
        hideSurface()
    }

    override fun onLyricProjectionStale() {
        latestSnapshot = null
        lastVisibleSnapshot = null
        lastPresentationVisible = false
        retainedMediaSnapshot = null
        retentionAnchor = null
        cancelPauseLingerExpiry()
        cancelFreshnessExpiry()
        lyricCanvas?.setPlaybackActive(false)
        lyricCanvas?.clearSpectrum()
        stackView?.clearSpectrum()
        clearCapsuleEdgeProgress()
        // Stale lyics are not a dead player: the island stays and the lyrics just stop.
        if (islandSnapshot != null && mediaSessionStillOn(islandSnapshot)) {
            requestRefresh()
            return
        }
        islandSnapshot = null
        hideSurface()
    }

    /**
     * Whether the system still has a media session for the track the island is showing. A
     * paused session counts; a different app's session does not.
     */
    private fun mediaSessionStillOn(snapshot: LyricSnapshot?): Boolean {
        val track = snapshot?.title ?: return false
        val context = hostRef.get()?.context ?: return false
        val controller = activeMediaController(context) ?: return false
        val title = runCatching {
            controller.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
        }.getOrNull().orEmpty()
        if (title.isBlank()) return false
        return title == track || title.contains(track) || track.contains(title)
    }

    override fun onCustomization(configuration: CompiledCustomization) {
        customization = configuration
        // A new configuration may turn the lockscreen surface on (or off) while the keyguard
        // window is already up. The linkage registration is per attachment; without this the
        // surface stayed INACTIVE and every snapshot was rejected (the profile came back on but
        // the lyrics did not, 2026-11-30). Let the next refresh register again.
        reRegisterGeneration = -1
        FingerprintHider.setEnabled(configuration.hideFingerprint)
        val receivedLock = configuration.profiles[SceneCompiler.SURFACE_LOCKSCREEN]
        // 「堆叠胶囊」是 HMC 自身配置(style row/stack),文档变更即推给运行时,不等下一帧刷新。
        MiniPlayerRuntime.setStackedCapsule(receivedLock?.stackedCapsule == true)
        // 诊断留痕:与 AodSurfaceController 同款,确认锁屏控制器收到配置及收到的档位。
        HookLogger.w(
            TAG,
            "Customization received: lockEnabled=${receivedLock?.enabled} " +
                "lockAnim=${receivedLock?.animation} " +
                "lockGlow=${receivedLock?.glow} " +
                "lockHmc=${receivedLock?.multiLineLyrics}/${receivedLock?.clockCollapse}/" +
                "${receivedLock?.musicIsland}/${receivedLock?.stackedCapsule}/" +
                "${receivedLock?.islandGestures}/${receivedLock?.mediaCardTitleTap} " +
                "rtNull=${runtimeProfile == null}"
        )
        // 「暂停时显示歌曲信息、歌词」关闭(或驻留时长已过)时,丢弃暂停驻留快照并立即隐藏,
        // 与 AOD 侧同一语义:开关切换立即生效,不等下一条暂停边。
        val retained = retainedMediaSnapshot?.takeIf { snapshot ->
            !snapshot.pauseRetentionEligible || configuration.pauseShowContent &&
                pauseLingerRemainingMs(
                    snapshot.sampledAtElapsedMs,
                    configuration.pauseLingerMs,
                    SystemClock.elapsedRealtime()
                ) != null
        }
        if (retainedMediaSnapshot != null && retained == null) {
            retainedMediaSnapshot = null
            retentionAnchor = null
            lastVisibleSnapshot = null
            latestSnapshot = null
            cancelPauseLingerExpiry()
            cancelFreshnessExpiry()
            hideSurface()
            return
        }
        runtimeProfile = null
        lastRenderedProfile = null
        lastRenderContent = null
        latestSnapshot?.let(::onLyricSnapshot)
        schedulePauseLingerExpiry(retainedMediaSnapshot)
    }

    private fun requestRefresh() {
        if (!refreshGate.request()) return
        val owner = surface ?: hostRef.get()
        if (owner != null && owner.isAttachedToWindow) {
            refreshPostOwner = WeakReference(owner)
            owner.postOnAnimation(refreshFrame)
        } else {
            refreshPostOwner.clear()
            mainHandler.post(refreshFrame)
        }
    }

    private fun cancelPendingRefresh() {
        refreshPostOwner.get()?.removeCallbacks(refreshFrame)
        refreshPostOwner.clear()
        mainHandler.removeCallbacks(refreshFrame)
        refreshGate.cancel()
    }

    private fun schedulePauseLingerExpiry(retained: LyricSnapshot?) {
        cancelPauseLingerExpiry()
        retained?.let(::refreshPauseLingerExpiry)
    }

    /**
     * 为保留卡重新推导「Spotify 暂停之后」窗口,并据此安排下一次检查或退役该卡。该计时只
     * 管暂停驻留:仍在播放的传输间隙卡归间隙自身的界,故此处不动它。
     */
    private fun refreshPauseLingerExpiry(retained: LyricSnapshot) {
        val remaining = lockscreenPauseLingerRemainingMs(
            retained,
            customization?.pauseLingerMs ?: 5_000L,
            SystemClock.elapsedRealtime()
        )
        if (remaining == null) {
            if (retained.pauseRetentionEligible) discardRetainedSnapshot()
            return
        }
        if (remaining != Long.MAX_VALUE) mainHandler.postDelayed(pauseLingerExpiry, remaining)
    }

    private fun discardRetainedSnapshot() {
        retainedMediaSnapshot = null
        retentionAnchor = null
        lastVisibleSnapshot = null
        requestRefresh()
    }

    private fun cancelPauseLingerExpiry() {
        mainHandler.removeCallbacks(pauseLingerExpiry)
    }

    private fun refreshCurrent() {
        val controller = controllerRef.get() ?: return
        val host = hostRef.get() ?: return
        val directSurface = surface ?: return
        val canvas = lyricCanvas ?: return
        // An AOD -> lockscreen handover can leave this surface attached but unregistered
        // (sceneRole INACTIVE). canRenderLockscreen then rejects every snapshot and the lyric
        // block stays gone until the next attach. Registration is idempotent; re-assert it.
        if (sceneRole == LinkageSceneRole.INACTIVE &&
            reRegisterGeneration != attachmentGeneration
        ) {
            reRegisterGeneration = attachmentGeneration
            LinkageTransitionCoordinator.registerSurface(this)
        }
        // CN+ 源可能不走 MIUI 锁屏媒体头;live 快照可见时仍允许锁屏卡独立布局。
        val mediaPlayerPresent = resolveLockscreenMediaPlayerPresent(
            stockMediaPlayerVisible = isStockMediaPlayerVisible(controller),
            liveSnapshotVisible = latestSnapshot?.visible == true
        )
        if (hasStockMediaPlayer(controller)) {
            stockMediaPlayerObserved = true
            AodSurfaceController.onStockMediaPlayerPresenceChanged(true)
        }
        val snapshot = resolveLockscreenMediaSnapshot(
            latestSnapshot,
            retainedMediaSnapshot,
            mediaPlayerPresent,
            transitionSourceActive = handoffActive &&
                sceneRole == LinkageSceneRole.TRANSITION_SOURCE
        )
        val wasVisible = directSurface.visibility == View.VISIBLE &&
            (canvas.visibility == View.VISIBLE || stackView?.visibility == View.VISIBLE)
        val eligibleSnapshot = snapshot?.takeIf {
            canRenderLockscreen(it, allowExpired = it === retainedMediaSnapshot)
        }
        val layoutResult = layoutCanvas(controller, host, canvas, eligibleSnapshot)
        val rect = layoutResult?.rect
        val supported = XiaomiCapabilityResolver.hasCapability(XiaomiCapability.LOCKSCREEN_HOST) &&
            XiaomiCapabilityResolver.hasCapability(XiaomiCapability.LOCKSCREEN_GEOMETRY)
        val defaultThemeProbe = readBooleanOrNull(controller, "isDefaultTheme")
        if (defaultThemeProbe == null && !defaultThemeProbeLogged) {
            defaultThemeProbeLogged = true
            HookLogger.w(
                TAG,
                "isDefaultTheme probe missing; assuming default theme for lockscreen lyrics"
            )
        }
        val visibilityInputs = LockscreenVisibilityInputs(
            featureEnabled = true,
            supported = supported,
            defaultTheme = resolveDefaultTheme(defaultThemeProbe),
            primaryDisplay = host.display?.displayId == Display.DEFAULT_DISPLAY,
            keyguardShowing = readBoolean(controller, "keyguardVisibility", false),
            bouncerShowing = isSecurityOrEditorObscured(controller),
            freshSnapshot = eligibleSnapshot != null,
            usableArea = rect != null && rect.width >= minWidth(host) &&
                rect.height >= minHeight(host)
        )
        val lockscreenProfile = currentLockscreenProfile()
        updateCapsuleEdgeProgress(lockscreenProfile, eligibleSnapshot)
        // 尾奏按锁屏自己的延迟算到点与否(与息屏各自独立);纯音乐/真无歌词仍优先。
        val tailActive = eligibleSnapshot != null && tailTimeoutActive(
            tailEligible = eligibleSnapshot.tailEligible,
            lineStartMs = eligibleSnapshot.lineStartMs,
            lineEndMs = eligibleSnapshot.lineEndMs,
            positionMs = eligibleSnapshot.positionMs,
            sampledAtElapsedMs = eligibleSnapshot.sampledAtElapsedMs,
            speed = eligibleSnapshot.speed,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            delaySeconds = lockscreenProfile.tailTimeoutDelaySeconds
        )
        // 无歌词内容(纯音乐标记行或真无歌词) RESTORE_DEFAULT(per-surface):本面「交还
        // 系统默认」——不显示 CN+ 歌词卡片(含卡片背景/进度条),整块交还系统锁屏默认内容。
        // 纯音乐识别接管例外:本面改画配置文本(有内容可画),不交还。
        val releaseStock = eligibleSnapshot != null && (shouldReleaseStockForNoContent(
            pureMusic = eligibleSnapshot.pureMusic,
            noLyrics = eligibleSnapshot.noLyrics,
            noLyricsBehavior = lockscreenProfile.noLyricsBehavior,
            pureMusicTextOverride = eligibleSnapshot.pureMusic &&
                lockscreenProfile.pureMusicDisplay
        ) || shouldReleaseStockForTailTimeout(
            tailActive = tailActive,
            tailTimeoutBehavior = lockscreenProfile.tailTimeoutBehavior
        ))
        // 内嵌原生媒体卡:仅原版锁屏样式生效;独立歌词卡片/多行栈让位给内嵌渲染。
        val embedMode = lockscreenProfile.embedInMediaCard && !lockscreenProfile.multiLineLyrics
        val baseVisible = eligibleSnapshot != null && shouldShowLockscreen(visibilityInputs) &&
            !releaseStock
        val anchorReady = !reverseAnchorGateActive ||
            (rect != null && reverseAnchorGate.observe(rect, SystemClock.elapsedRealtime()))
        val anchorPending = reverseAnchorGateActive && eligibleSnapshot != null && !anchorReady
        if (reverseAnchorGateActive && anchorReady) {
            val anchorMode = if (reverseExpectedRect != null) "expected" else "quiet-fallback"
            reverseAnchorGateActive = false
            mainHandler.removeCallbacks(reverseAnchorProbe)
            reverseAnchorGate.clear()
            reverseExpectedRect = null
            HookLogger.i(TAG, "Reverse anchor stable mode=$anchorMode rect=$rect")
        }
        val visible = baseVisible && anchorReady
        lastPresentationVisible = visible && !embedMode
        if (!visibilityInputs.keyguardShowing) {
            lastStableNotificationObstacleTop = -1
            LinkageTransitionCoordinator.onKeyguardHidden()
        }
        val stack = readField(controller, "notificationStackScrollLayout") as? ViewGroup
        val header = stack?.let { findMediaHeader(it, requireVisible = true) }
        // HMC reads the card's presence, not its visibility: while its pill replaces the card,
        // HMC itself keeps the header INVISIBLE. Handing it a visible-only lookup made the
        // island vanish the moment the card was hidden, the suppression let go, the card came
        // back, and the pair flip-flopped every frame (the "no capsule" loop, 2026-11-30).
        HmcMain.mediaHeaderView = stack?.let { findMediaHeader(it, requireVisible = false) }
        // The stock media card's container: the resource id when this build has it, otherwise
        // the highest child of the stack around the media header (that is what the card is).
        val mediaCard = MediaCardTapHook.findCard(host) ?: mediaCardOf(header, stack)
        val shadeOpen = panelIsExpanded(controller)
        HmcMain.shadeExpandedFlag = shadeOpen
        val panelOpen = shadeOpen || HmcMain.panelExpanded()
        if (panelOpen != lastPanelOpen) {
            lastPanelOpen = panelOpen
            // HMC's row/card suppression lives in the shade window too: the transition has to
            // reach it now, not on its next media callback (the card would stay hidden).
            MiniPlayerRuntime.refresh()
        }
        if (!panelOpen) logMediaViews(host.rootView)
        if (panelOpen) {
            // The shade hands the media header back to us when it closes. Its exit may not
            // schedule another refresh (lyric frames stop while it is open), which left the
            // OEM card visible beside the island - the old coexistence (2026-11-30). Keep
            // polling until it is closed, then the next pass re-hides the card.
            mainHandler.removeCallbacks(panelRefreshTick)
            mainHandler.postDelayed(panelRefreshTick, 200L)
        }
        // Count the focus rows before layoutCanvas asks about a focus card. Internally
        // throttled to keep reflection off the animation frames.
        val rowsReadable = visibilityInputs.keyguardShowing &&
            !visibilityInputs.bouncerShowing &&
            host.display?.state == Display.STATE_ON &&
            // The keyguard and the shade share one stack: its rows belong to the notification
            // centre while that is open, and are not the lock screen's to read.
            !panelOpen
        if (rowsReadable != lastRowsReadable) {
            lastRowsReadable = rowsReadable
            HookLogger.w(TAG, "rows readable=$rowsReadable panelOpen=$panelOpen")
        }
        syncFocusRowCount(allowed = rowsReadable)
        // Kept across a pause and a tail release: the track that was showing when the lyric
        // producer goes away decides whether the surface clears with it.
        (latestSnapshot?.takeIf(::isIslandTrack) ?: snapshot?.takeIf(::isIslandTrack))
            ?.let { islandSnapshot = it }
        val islandProfile = layoutResult?.profile ?: currentLockscreenProfile()
        // HMC 运行时由 enableForModule 常开,用户关掉「胶囊」时必须把开关传过去,
        // 否则锁屏/状态栏的媒体胶囊与通知岛仍会出现,且 OEM 媒体卡被继续压着(2026-12-02)。
        // 内嵌媒体卡样式同理:歌词已嵌进原生媒体卡,必须压掉胶囊并放行原生卡片,
        // 否则胶囊会取代媒体卡,内嵌歌词无处可挂。
        val effectiveMusicIsland = islandProfile.musicIsland == true
        MiniPlayerRuntime.setModuleWanted(effectiveMusicIsland)
        MiniPlayerRuntime.setStackedCapsule(effectiveMusicIsland && islandProfile.stackedCapsule)
        // 内嵌媒体卡只压掉「媒体胶囊」(歌词已嵌进原生媒体卡);其他通知仍可变成胶囊/通知岛。
        MiniPlayerRuntime.setMediaCapsuleSuppressed(embedMode)
        // 锁屏原生媒体卡内嵌:不走独立歌词卡片布局(不需要 rect/可用区),直接用可见的
        // MiuiMediaHeaderView 做宿主;卡片不可见(bouncer/通知面板)就恢复原尺寸。
        // 真无歌词(视频等 lyricKind NONE 媒体,含空行兜底判出的纯音乐占位)不内嵌:
        // 视频的媒体卡上不盖歌词占位。纯音乐标记曲目(歌词源返回标记行)照常内嵌占位。
        val embedNoLyrics = eligibleSnapshot?.noLyrics == true
        val embedVisible = embedMode && eligibleSnapshot != null && !releaseStock &&
            !embedNoLyrics &&
            shouldShowLockscreen(visibilityInputs.copy(usableArea = true)) &&
            !panelOpen && host.display?.state == Display.STATE_ON &&
            !MiniPlayerRuntime.nativeMediaSuppressed()
        // 独立歌词画布可见 = 业务可见且不是内嵌样式;内嵌样式由 embedVisible 表示。
        val lyricsVisible = visible && !embedMode
        // 内嵌样式:屏上的歌词实际是内嵌画布上的那张。只有把它记为 presentation visible,
        // 休眠信号(灭屏瞬间、doze 重排/释放锁屏表面之前)的源行 hold 才会启动并抓住正确
        // 起始位置;否则 hold 缺席,过渡只能等 Linkage 时从已被重排/释放的表面重新采样。
        lastPresentationVisible = if (embedMode) embedVisible else lyricsVisible
        val keepLockscreenAwake = shouldKeepLockscreenAwake(
            enabled = customization?.lockscreenKeepAwake == true,
            visible = lyricsVisible || embedVisible,
            bouncerShowing = visibilityInputs.bouncerShowing,
            mediaPlayerPresent = mediaPlayerPresent,
            playbackSpeed = eligibleSnapshot?.speed ?: 0f
        )
        if (embedMode) {
            // 锁屏可能同时有多张媒体卡(视频 + 音乐):歌词要挂到歌词所属应用的那张,
            // 固定取第一张会把歌词画到视频卡上、音乐卡反而没有。
            val embedHeader = stack?.let { findEmbedMediaHeader(it, eligibleSnapshot) }
            logEmbedHeaderSelection(stack, embedHeader, eligibleSnapshot)
            MediaCardLyricEmbedController.update(
                header = embedHeader,
                snapshot = eligibleSnapshot.takeIf { embedVisible },
                profile = lockscreenProfile,
                visible = embedVisible,
                keepScreenOn = keepLockscreenAwake,
                onNeedsRefresh = { requestRefresh() }
            )
        } else {
            MediaCardLyricEmbedController.release()
        }
        val islandInteractive = visibilityInputs.keyguardShowing &&
            !visibilityInputs.bouncerShowing &&
            host.display?.state == Display.STATE_ON
        if (islandInteractive && !lastIslandInteractive) {
            // The gxzw overlay windows are only hidden while the screen is interactive; the
            // config often lands during the AOD, so re-apply on the wake edge (2026-11-27).
            FingerprintHider.refresh()
        }
        lastIslandInteractive = islandInteractive
        // The reference layout keeps the big OEM clock while the capsule is up; the clock
        // only gives way when the island is off.
        val wantClockCollapse = lyricsVisible && layoutResult?.profile?.clockCollapse == true
        if (wantClockCollapse) {
            // ClockRoom: the clock gives way to the card's own top, not to a fixed fraction.
            // A constant 0 squeezed it to nothing even when the card sat half a screen down;
            // the hook keeps max(OEM request, this) so a request that already clears the card
            // is left alone.
            val cardTop = cardTopInHost(host, mediaCard)
            ClockCollapseHook.setRoom(
                if (cardTop.isFinite()) cardTop else host.height * CLOCK_COLLAPSE_Y_FRACTION
            )
        } else {
            ClockCollapseHook.restore()
        }
        if (lyricsVisible && layoutResult?.profile?.mediaCardTitleTap == true) {
            MediaCardTapHook.arm(host) { toggleMediaPlayback(host.context) }
        }
        // Only lyric reservation here. The media card's own position belongs to MIUI's keyguard
        // state machine; an absolute pin fought the shared stack and produced the
        // jump/coexistence cycle (2026-11-30).
        // While the shade is open the module must not move the media header or the lyrics'
        // reservation either, not just stop folding the rows.
        // HMC 已压掉 OEM 卡时更不能给它加让位位移:卡片是隐藏的,位移只会在它瞬时
        // 可见或恢复时被看见,表现为卡片位置闪(2026-12-02)。
        val reserveAllowed = !panelOpen && lyricsVisible &&
            !MiniPlayerRuntime.nativeMediaSuppressed()
        LyricReserveState.update(
            stack,
            header,
            if (reserveAllowed) layoutResult?.mediaHeaderOffsetPx ?: 0 else 0,
            if (reserveAllowed) layoutResult?.notificationOffsetPx ?: 0 else 0
        )
        directSurface.keepScreenOn = keepLockscreenAwake
        if (lyricsVisible && rect != null && sceneRole == LinkageSceneRole.AUTHORITATIVE) {
            settledRectTracker.observe(rect, SystemClock.elapsedRealtime())
        }
        logVisibilityDiagnostic(visible, visibilityInputs)
        // 只在目标值变化时写 visibility。每帧重复赋值会触发宿主 layout,再经
        // layoutChangeListener 回到 requestRefresh,在自定义主题上形成刷新环。
        val targetVisibility = when {
            lyricsVisible -> View.VISIBLE
            anchorPending -> View.INVISIBLE
            else -> View.GONE
        }
        if (directSurface.visibility != targetVisibility) {
            directSurface.visibility = targetVisibility
        }
        val stackActive = layoutResult?.profile?.multiLineLyrics == true
        // 背景虚化只在多行栈真正上屏时挂载;全屏/歌词区域两档由 profile 决定。
        val blurMode = if (stackActive && targetVisibility == View.VISIBLE &&
            !com.eza.hyperglow.hmc.MiniPlayerScene.aodActive
        ) {
            layoutResult?.profile?.multiLineBlur ?: "off"
        } else {
            "off"
        }
        if (blurMode != lastBlurMode) {
            lastBlurMode = blurMode
            // 暂停态没有帧循环;切到「歌词区域」时补一次绘制,让行包围盒立刻上报。
            stackView?.invalidate()
        }
        if (blurMode == "off") {
            // 关键:off 时必须把已经挂在时钟窗口里的那层也关掉,否则它会带着旧的
            // blurRegions 一直留在 AOD/锁屏窗口里(息屏卡顿、一闪一跳的根因)。
            lyricBlurView?.setMode("off")
            clockBlurView?.setMode("off")
        } else {
            val blurTarget = ensureClockBlurView(host.context) ?: lyricBlurView
            // 时钟窗口里的虚化层在场时,shade 里的那层必须关掉,避免双重模糊。
            if (blurTarget !== lyricBlurView) lyricBlurView?.setMode("off")
            val blurProfile = layoutResult?.profile
            blurTarget?.setBlurScalePercent(blurProfile?.multiLineBlurScalePercent ?: 100)
            blurTarget?.setMode(blurMode)
            // 背景虚化叠加材质自动压暗(壁纸越亮压得越深),系数走材质页既有曲线与参数,
            // 再乘多行设置里的「压暗比例」。
            val darkenScale = (blurProfile?.multiLineDarkenPercent ?: 100) / 100f
            blurTarget?.setAutoDimAlpha(
                (cardBackgroundView?.autoDarkenAlpha() ?: 0f) * darkenScale
            )
        }
        // The multi-line stack is a full-band text layer; the single-line card's glass is not
        // part of it (it stayed on behind the stack, "多行歌词还有歌词材质").
        val cardTarget = if (stackActive) View.GONE else targetVisibility
        sceneCard?.let { card ->
            if (card.visibility != cardTarget) card.visibility = cardTarget
        }
        val canvasTarget = if (stackActive) View.GONE else targetVisibility
        if (canvas.visibility != canvasTarget) {
            canvas.visibility = canvasTarget
        }
        stackView?.let { stack ->
            val stackTarget = if (stackActive) targetVisibility else View.GONE
            if (stack.visibility != stackTarget) stack.visibility = stackTarget
            // The card (with main's glass background) is added after the stack and would draw
            // over it. The stack is a full-band layer; keep it on top while it owns the screen.
            if (stackTarget == View.VISIBLE &&
                directSurface.indexOfChild(stack) != directSurface.childCount - 1
            ) {
                stack.bringToFront()
            }
        }
        val progressEnabled = layoutResult?.progressVisible == true
        val showProgress = lyricsVisible && progressEnabled && eligibleSnapshot.durationMs > 0L
        val progressVisibility = if (showProgress) View.VISIBLE else View.GONE
        progressView?.let { progress ->
            if (progress.visibility != progressVisibility) progress.visibility = progressVisibility
        }
        // 自定义主题的锁屏背景/容器可能盖在默认插入位(index=0)之上,卡片虽然
        // visible=true 却看不见。仅在非默认主题且确实被压住时提到最前;默认主题
        // 保持原有的「在原生子视图之后」层级,避免改变既有视觉。
        if (lyricsVisible && defaultThemeProbe == false) {
            val parent = directSurface.parent as? ViewGroup
            if (parent != null &&
                parent.indexOfChild(directSurface) != parent.childCount - 1
            ) {
                directSurface.bringToFront()
            }
        }
        cardBackgroundView?.invalidate()
        if (showProgress) {
            progressView?.setPlayback(
                eligibleSnapshot.durationMs,
                eligibleSnapshot.positionMs,
                eligibleSnapshot.sampledAtElapsedMs,
                eligibleSnapshot.speed
            )
        } else {
            progressView?.stop()
        }
        if (!lyricsVisible) {
            canvas.stop()
            stackView?.stop()
            progressView?.stop()
        } else {
            val renderContent = eligibleSnapshot.renderContent()
            val renderProfile = checkNotNull(layoutResult) {
                "visible lockscreen implies a layout result"
            }.profile
            if (renderProfile.multiLineLyrics) {
                // Two independent renderers, never both live: the canvas is stopped while the
                // stack owns the screen, and the stack is stopped while the canvas owns it.
                canvas.stop()
                stackView?.setSnapshot(eligibleSnapshot, renderProfile)
                stackView?.let { positionStack(controller, host, directSurface, it) }
                lastRenderContent = renderContent
                lastRenderedProfile = renderProfile
            } else if (!wasVisible || renderContent != lastRenderContent ||
                renderProfile != lastRenderedProfile
            ) {
                stackView?.stop()
                logRenderProfileProbe(eligibleSnapshot, renderProfile)
                canvas.setContent(
                    eligibleSnapshot.toAodCanvasContent(renderProfile, duet = true)
                )
                lastRenderContent = renderContent
                lastRenderedProfile = renderProfile
            }
            publishActiveLineAnchor()
            if (!wasVisible && !handoffActive) {
                animateFrom(
                    source = null,
                    fadeIn = false,
                    preserveAlpha = true,
                    durationMs = renderProfile.transition.durationMs.toLong(),
                    token = -attachmentGeneration,
                    onComplete = {}
                )
                HookLogger.i(TAG, "Fallback lockscreen reveal animation started")
            }
        }
        // ready 是「本面刚变为可见」的边沿信号,不是每帧心跳。每帧发送会让
        // LinkageTransition 在自定义主题上刷屏并拖住主线程。
        if (lyricsVisible && !wasVisible) {
            LinkageTransitionCoordinator.onSurfaceReady(LyricSurfaceKind.LOCKSCREEN)
        }
    }

    /**
     * The media card's container inside the notification stack: the highest child of the stack
     * around the media header. HMC hides `mi_media_controls`; this is the same view when the
     * resource id is available, and the header's containing card when it is not.
     */
    private fun mediaCardOf(header: View?, stack: ViewGroup?): View? {
        if (header == null) return null
        var child: View = header
        var parent: ViewParent? = header.parent
        while (parent is ViewGroup && parent !== stack) {
            child = parent
            parent = parent.parent
        }
        return if (parent === stack) child else header
    }

    /**
     * The AMLL stack's band: from the clock's bottom to the shortcut row's top, the full
     * surface width. HyperMusicCover's LyricView uses the same band; the card rect that the
     * canvas uses is only as tall as the placement engine's lyrics widget.
     */
    private fun positionStack(
        controller: Any,
        host: FrameLayout,
        surface: FrameLayout,
        stack: View,
    ) {
        val hostW = host.width
        val hostH = host.height
        if (hostW <= 0 || hostH <= 0) return
        val density = host.resources.displayMetrics.density
        val clockBottom = resolveClockBottom(controller, host)
        val top = (clockBottom + 16f * density).roundToInt().coerceIn(0, hostH)
        val islandTop = (hostH - 96f * density).toInt()
        val bottom = (islandTop - 12f * density).roundToInt().coerceIn(top, hostH)
        val width = (hostW - 16f * density).roundToInt().coerceAtLeast(1)
        val height = (bottom - top).coerceAtLeast((80f * density).roundToInt())
        val lp = stack.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != width || lp.height != height ||
            lp.leftMargin != (8f * density).roundToInt() || lp.topMargin != top
        ) {
            stack.layoutParams = FrameLayout.LayoutParams(width, height).apply {
                leftMargin = (8f * density).roundToInt()
                topMargin = top
            }
            if (stack.parent === surface) stack.bringToFront()
        }
    }


    private class FocusFieldRef(val field: java.lang.reflect.Field?)
    private class InjectorMethodRef(val method: java.lang.reflect.Method?)

    // Reflection is cached per class. Refresh runs on animation frames; rebuilding
    // Field[]/Method for every row on every frame was enough to saturate the main thread
    // (review, 2026-11-24). Null results are cached too, or a class that never matches would
    // be rescanned on the next frame.
    private val focusFieldCache =
        java.util.concurrent.ConcurrentHashMap<Class<*>, FocusFieldRef>()
    private val injectorMethodCache =
        java.util.concurrent.ConcurrentHashMap<Class<*>, InjectorMethodRef>()
    private val injectorFieldCache =
        java.util.concurrent.ConcurrentHashMap<Class<*>, List<java.lang.reflect.Field>>()
    private var lastFocusRowCount = 0
    private var lastFocusSignature = ""
    private var lastFocusSyncAt = 0L

    private fun focusFieldOf(cls: Class<*>): java.lang.reflect.Field? {
        focusFieldCache[cls]?.let { return it.field }
        var found: java.lang.reflect.Field? = null
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (field in c.declaredFields) {
                if (field.name == FOCUS_FLAG_FIELD) {
                    runCatching { field.isAccessible = true }
                    found = field
                    break
                }
            }
            if (found != null) break
            c = c.superclass
        }
        focusFieldCache[cls] = FocusFieldRef(found)
        return found
    }

    private fun hasFocusField(target: Any): Boolean {
        val field = focusFieldOf(target.javaClass) ?: return false
        return runCatching { field.get(target) == true }.getOrDefault(false)
    }

    /** One declared field by name, walking the superclasses once per class (cached). */
    private fun declaredFieldOf(
        cls: Class<*>,
        name: String,
        cache: java.util.concurrent.ConcurrentHashMap<Class<*>, FocusFieldRef>,
    ): java.lang.reflect.Field? {
        cache[cls]?.let { return it.field }
        var found: java.lang.reflect.Field? = null
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (field.name == name) {
                    runCatching { field.isAccessible = true }
                    found = field
                    break
                }
            }
            if (found != null) break
            current = current.superclass
        }
        cache[cls] = FocusFieldRef(found)
        return found
    }

    private fun injectorMethodOf(cls: Class<*>): java.lang.reflect.Method? {
        injectorMethodCache[cls]?.let { return it.method }
        val method = runCatching { cls.getMethod("getInjector") }.getOrNull()
        if (method != null) runCatching { method.isAccessible = true }
        injectorMethodCache[cls] = InjectorMethodRef(method)
        return method
    }

    private fun injectorFieldsOf(cls: Class<*>): List<java.lang.reflect.Field> {
        injectorFieldCache[cls]?.let { return it }
        val fields = ArrayList<java.lang.reflect.Field>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (field in c.declaredFields) {
                if (!field.type.name.endsWith("Injector")) continue
                runCatching { field.isAccessible = true }
                fields.add(field)
            }
            c = c.superclass
        }
        injectorFieldCache[cls] = fields
        return fields
    }

    /** Focus-notification rows in the stack: the ones the count line does not include. */
    /** Rows once identified as focus; the injector flag clears while the row is folded. */
    private val stickyFocusRows = ArrayList<WeakReference<View>>()
    private fun focusNotificationRows(stack: ViewGroup?): List<View> {
        if (stack == null) return emptyList()
        val rows = ArrayList<View>()
        for (index in 0 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (!isMediaHeader(child) && isFocusRow(child)) rows.add(child)
        }
        // Folding a row makes MIUI clear `focusNotificationWithinInflatedView` for it; reading
        // only the live flag then reclassified the focus row as ordinary every other pass
        // (ordinary 0 <-> 1, folded false <-> true, icon false <-> true) - the notification
        // card flickered and the OEM row surfaced over it. Once focus, focus while attached.
        val live = ArrayList<WeakReference<View>>()
        for (ref in stickyFocusRows) {
            val view = ref.get() ?: continue
            if (!view.isAttachedToWindow) continue
            live.add(ref)
            if (rows.none { it === view }) rows.add(view)
        }
        stickyFocusRows.clear()
        stickyFocusRows.addAll(live)
        for (view in rows) {
            if (stickyFocusRows.none { it.get() === view }) {
                stickyFocusRows.add(WeakReference(view))
            }
        }
        return rows
    }

    /**
     * A focus row's flag lives on the row's injector, not on the row view: HMC reads
     * `row.getInjector().focusNotificationWithinInflatedView` (and falls back to the row's
     * `*Injector`-typed field). All lookups go through the per-class caches above.
     */
    private fun isFocusRow(view: View, depth: Int = 0): Boolean {
        if (view.javaClass.name.contains("Focus", ignoreCase = true)) return true
        if (hasFocusField(view)) return true
        val injector = rowInjector(view)
        if (injector != null && hasFocusField(injector)) return true
        if (view is ViewGroup && depth < 3) {
            for (index in 0 until view.childCount) {
                if (isFocusRow(view.getChildAt(index), depth + 1)) return true
            }
        }
        return false
    }

    private fun rowInjector(view: View): Any? {
        injectorMethodOf(view.javaClass)?.let { method ->
            runCatching { method.invoke(view) }.getOrNull()?.let { return it }
        }
        for (field in injectorFieldsOf(view.javaClass)) {
            val value = runCatching { field.get(view) }.getOrNull() ?: continue
            if (focusFieldOf(value.javaClass) != null) return value
        }
        return null
    }

    private fun isMediaHeader(view: View): Boolean =
        view.javaClass.name.endsWith("MiuiMediaHeaderView")

    private fun isNotificationRowForFold(view: View): Boolean {
        if (isMediaHeader(view)) return false
        val name = view.javaClass.name
        return name.contains("NotificationRow") || name.contains("ExpandableNotification") ||
            name.contains("MiuiNotification") || name.contains("NotificationMenuRow")
    }

    private fun visibleNotificationCount(stack: ViewGroup?): Int {
        if (stack == null) return 0
        var count = 0
        for (index in 0 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (child.visibility == View.VISIBLE && child.alpha > 0.01f &&
                isNotificationRowForFold(child)
            ) {
                count++
            }
        }
        return count
    }


    /**
     * The focus rows in the OEM stack, for the lyric block to clear a focus card's room. Only
     * while [allowed]: off the lock screen the rows belong to the notification shade.
     */
    private fun syncFocusRowCount(allowed: Boolean) {
        if (!allowed) {
            lastFocusRowCount = 0
            return
        }
        val stack = controllerRef.get()?.let {
            readField(it, "notificationStackScrollLayout") as? ViewGroup
        }
        // Cheap fingerprint first: child count and visible rows. Between changes this runs at
        // most every FOCUS_SYNC_INTERVAL_MS.
        val signature = "${stack?.childCount}:${visibleNotificationCount(stack)}"
        val now = SystemClock.elapsedRealtime()
        if (signature == lastFocusSignature &&
            now - lastFocusSyncAt < FOCUS_SYNC_INTERVAL_MS
        ) {
            return
        }
        lastFocusSignature = signature
        lastFocusSyncAt = now
        val rows = focusNotificationRows(stack)
        lastFocusRowCount = rows.size
        val key = "rows=${rows.size} classes=${rows.joinToString("|") { it.javaClass.simpleName }}"
        if (key != lastFocusFoldKey) {
            lastFocusFoldKey = key
            HookLogger.w(TAG, "focus $key")
        }
    }


    /** The media card's top in the keyguard host's coordinates; NaN when it is not drawn. */
    private fun cardTopInHost(host: View, card: View?): Float {
        if (card == null || card.visibility != View.VISIBLE || card.height <= 0) return Float.NaN
        val cardLoc = IntArray(2)
        val hostLoc = IntArray(2)
        val ok = runCatching {
            card.getLocationOnScreen(cardLoc)
            host.getLocationOnScreen(hostLoc)
        }.isSuccess
        if (!ok) return Float.NaN
        val top = (cardLoc[1] - hostLoc[1]).toFloat()
        return if (top.isFinite() && top > 0f) top else Float.NaN
    }



    /**
     * The island capsule's play/pause button, through the active session's own transport
     * controls when it advertises the action, and a media key otherwise - the same two-step
     * HyperMusicCover's MiniPlayerController.command uses, so a player that does not list
     * ACTION_PLAY/ACTION_PAUSE still answers.
     */
    private fun toggleMediaPlayback(context: Context) {
        val controller = activeMediaController(context)
        val playing = controller?.playbackState?.state == PlaybackState.STATE_PLAYING
        val wanted = if (playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
        val actions = controller?.playbackState?.actions ?: 0L
        val handled = controller != null && (actions and wanted) != 0L && runCatching {
            if (playing) controller.transportControls.pause()
            else controller.transportControls.play()
        }.isSuccess
        if (!handled) {
            dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        }
        HookLogger.w(
            TAG,
            "island play toggle session=${controller?.packageName} playing=$playing " +
                "actions=$actions handled=$handled"
        )
    }

    private fun activeMediaController(context: Context): MediaController? {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE)
            as? MediaSessionManager ?: return null
        val sessions = runCatching { manager.getActiveSessions(null) }.getOrNull().orEmpty()
        return sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: sessions.firstOrNull { it.playbackState != null }
            ?: sessions.firstOrNull()
    }

    private fun dispatchMediaKey(context: Context, key: Int) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val now = SystemClock.uptimeMillis()
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0))
            audio.dispatchMediaKeyEvent(
                KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, key, 0)
            )
        }.onFailure { HookLogger.w(TAG, "island media key $key failed", it) }
    }

    private fun layoutCanvas(
        controller: Any,
        host: FrameLayout,
        canvas: AodLyricCanvasView,
        pendingSnapshot: LyricSnapshot?
    ): LockscreenLayoutResult? {
        if (host.width <= 0 || host.height <= 0) {
            layoutDiagnostic = "host=${host.width}x${host.height}"
            return null
        }
        val density = host.resources.displayMetrics.density
        val margin = (TOP_MARGIN_DP * density).roundToInt()
        val notificationGap = (NOTIFICATION_GAP_DP * density).roundToInt()
        val measuredClockBottom = resolveClockBottom(controller, host)
        val profile = currentLockscreenProfile()
        val resolvedNotificationBounds = resolveNotificationBounds(controller, host)
        val notesStack = readField(controller, "notificationStackScrollLayout") as? ViewGroup
        val notesListOpen = OemStackState.current(notesStack) == "LIST"
        // The stack is not an obstacle while the HyperMusicCover row stands for its rows (the
        // island mode for ordinary notifications): folded natively or kept out of the stack,
        // they are not on the lock screen, and the rect the stack keeps would fail closed onto
        // the whole screen ("歌词还在避让通知卡片位置", 2026-11-27). The list out is the rows again.
        val notificationsInIsland = LockIslands.standsForStack() && !notesListOpen
        val notificationBounds = if (notificationsInIsland) null else resolvedNotificationBounds
        lastNotificationBottomPx = notificationBounds?.bottom ?: 0
        if (profile.collisionPolicy == "hide_scene" && notificationBounds != null) {
            layoutDiagnostic = "notification-hide-scene bounds=$notificationBounds"
            return null
        }
        val avoidsNotifications = profile.collisionPolicy == "avoid"
        val bottomReserve = (BOTTOM_RESERVE_DP * density).roundToInt()
        val fontScale = host.resources.displayMetrics.scaledDensity / density.coerceAtLeast(0.1f)
        val configuredPlacement = com.eza.hyperglow.aod.normalizeLockscreenCardPlacement(
            customization?.lockscreenCardPlacement
        )
        // OS4 的位置弹窗只有媒体卡上下两项:默认值 clock 按「下方」生效,与弹窗展示一致。
        val placementMode = if (PlatformVersion.isHyperOs4OrNewer &&
            configuredPlacement == "clock"
        ) {
            "below_media"
        } else {
            configuredPlacement
        }
        val aboveMedia = placementMode == "above_media"
        val belowMedia = placementMode == "below_media"
        // 旧布尔值兼容:新字段仍是 clock 且旧开关为 true 时按「下方」处理。
        val reserveEnabled = belowMedia ||
            (placementMode == "clock" && customization?.lockscreenReserveBelowMediaCard == true)
        // The music island replaces the stock media card on the lock screen: once it is up the
        // card is GONE and must not anchor the lyric block. Measuring against it put the block
        // below a card that is no longer there (free region collapsed to the screen bottom,
        // no-placement, lyrics gone). The island's own row is the bottom of the band instead.
        // Only while the island is collapsed (the card is hidden). An expanded card is a real
        // OEM view again: the lyric block has to clear it, and the card must not be ignored.
        // HMC's pill is the lock screen's resting media form; the lyric block ends above it.
        // With the OEM card suppressed there is no header in the visible-only lookup, so the
        // old island's row cannot anchor the band either - the pill's own bounds do.
        val hmcPill = MiniPlayerRuntime.activePillBounds()
        val hmcPillTop = hmcPill?.let { pill ->
            val hostLocation = IntArray(2)
            host.getLocationInWindow(hostLocation)
            pill.top - hostLocation[1]
        }
        // A visible media card is an obstacle even while the pill's view is still up behind
        // it: the card's own top has to anchor the lyrics (the card and the pill are both
        // drawn during the morph, and ignoring the card put the block under it).
        // 原始顶边留给上方/下方几何:上游的自定义时钟修复靠它触发「时钟不可信时
        // clockBottom=0」和「上方放不下就退到卡下方」。margin 过滤只用来判断 HMC 胶囊
        // 是否已经取代卡片——把原始值也过滤掉,自定义时钟下媒体卡顶边只比时钟底边低
        // 十几 px 时,abovePlan/belowFallback 会整段跳过,歌词又画回卡片后面(2026-12-02)。
        val mediaCardTopRaw = resolveVisibleMediaHeaderTop(controller, host)
        val visibleCardTop = mediaCardTopRaw?.takeIf { top ->
            top >= measuredClockBottom + margin
        }
        // HMC 的小胶囊一出现,OEM 媒体卡迟早会被 HMC 隐藏。此时还按「卡可见」去上移
        // 让位,卡片会在被隐藏前先跳到让位位置再消失,看起来就是位置闪烁(2026-12-02)。
        // 小胶囊(而非展开的大卡)在场时直接按「卡已被替换」处理。
        val hmcCapsuleUp = hmcPill != null &&
            hmcPill.height() <= (host.height * HMC_SMALL_PILL_HEIGHT_FRACTION).toInt()
        // HMC 已请求压掉 OEM 卡时,它偶尔会因 keyguard 淡入瞬时 VISIBLE;那也不是
        // 真的媒体卡,不参与让位。
        val hmcNativeOwned = MiniPlayerRuntime.nativeMediaSuppressed()
        // 小胶囊只在「OEM 卡确实不可见」时才算接管媒体面。卡已经展开(native 模式、
        // 点开胶囊)时它是真实卡片,必须继续参与避让;否则歌词会沉到底、盖在展开的
        // 媒体卡上(2026-12-02)。
        val hmcOwnsMedia = hmcNativeOwned || (hmcCapsuleUp && visibleCardTop == null)
        val islandReplacesCard = profile.musicIsland == true && latestSnapshot != null &&
            (hmcPillTop != null || hmcNativeOwned) && (hmcOwnsMedia || visibleCardTop == null)
        val mediaHeaderTop = if (!islandReplacesCard && (aboveMedia || reserveEnabled)) {
            mediaCardTopRaw
        } else {
            null
        }
        val mediaHeaderBottom = if (!islandReplacesCard && (reserveEnabled || aboveMedia)) {
            resolveVisibleMediaHeaderBottom(controller, host)
        } else {
            null
        }
        val pinnedBelowMediaHeader = reserveEnabled && mediaHeaderBottom != null
        // 自定义锁屏时钟的可见容器可能一路包到媒体卡甚至整屏;时钟底边必须落在媒体卡
        // 顶边之上,否则视为锚点不可信(0)。否则「媒体卡上方」可用区会被压成 0,
        // 歌词会被误判为放不下而退到下方。
        val clockBottom = if (aboveMedia && mediaHeaderTop != null &&
            measuredClockBottom >= mediaHeaderTop
        ) {
            0
        } else {
            measuredClockBottom
        }
        val mediaCardGap = (MEDIA_CARD_GAP_DP * density).roundToInt()
        // The block ends above whatever is actually drawn at the bottom: the expanded media
        // card, the visible notification rows, or the pill. Only avoiding when *both* cards
        // were up left the lyrics under a lone card ("只显示一个卡片时歌词不避让", 2026-11-30).
        // With no media card, the row and the pill are small enough to overlay: the lyrics go
        // to the screen bottom again ("歌词不能到底，还是有避让", 2026-12-01).
        // The notification card/list is a real block when it is out (LIST), not just the small
        // capsule: the lyrics must clear it then. Closed, the capsule/pill are small overlays
        // and the lyrics reach the bottom.
        // A focus notification card (class schedule with timer/buttons, delivery) lands as a
        // full card; the ordinary focus capsule (wireless debugging) does not push the lyrics.
        // MIUI draws the card in its own overlay, outside the stack's bounds, so its own top
        // is read when present ("焦点卡还是盖住歌词").
        val focusCardTop = resolveFocusCardTop(host, clockBottom + margin)
        val focusCardPresent = lastFocusRowCount > 0 || focusCardTop != null ||
            LockIslands.hasFocusCard()
        // 展开的大卡是真实障碍,不能让歌词沉到它下面。
        val hmcBigCardUp = hmcPill != null && !hmcCapsuleUp
        // 沉底是「胶囊取代媒体卡」时的行为;胶囊总开关关闭时必须完全交给上游的
        // above_media 几何,否则 visibleCardTop 被 margin 过滤成 null 会误判为
        // 「没有媒体卡」,把 belowFallbackRegion 短路掉(2026-12-02)。
        val hmcReachBottom = profile.musicIsland == true && !hmcBigCardUp &&
            (hmcOwnsMedia || visibleCardTop == null) &&
            // 原版歌词 + 胶囊:媒体卡被胶囊替换时歌词要像旧版一样沉底;
            // 多行歌词继续避让通知列表/焦点卡。
            (profile.multiLineLyrics != true || (!notesListOpen && !focusCardPresent))
        val notificationObstacle = if (notificationsInIsland) null else resolvedNotificationBounds?.top
        val obstacleTop = if (hmcReachBottom) {
            null
        } else {
            listOfNotNull(visibleCardTop, notificationObstacle, focusCardTop, hmcPillTop)
                .filter { it >= clockBottom + margin }
                .minOrNull()
        }
        // 胶囊收起只代表「媒体卡不再是障碍」,不是「其他卡片也不用避让」。
        // 通知卡/焦点卡真正显示在屏幕上时仍然是障碍;底部的小胶囊/胶囊行不算,
        // 这样歌词才能沉到胶囊行上方,但不会盖住通知卡/焦点卡(2026-12-02)。
        // 通知卡按全局可见矩形取顶边:折叠/移进胶囊行的布局坐标会骗人。
        val liveObstacleTop = if (hmcReachBottom) {
            listOfNotNull(
                resolveVisibleNotificationCardTop(host, notesStack),
                focusCardTop
            ).filter { it >= clockBottom + margin }.minOrNull()
        } else {
            null
        }
        val wakeHandoffActive = reverseAnchorGateActive || handoffActive
        val stableObstacleUsable = hmcReachBottom &&
            notesStack != null && notesStack.childCount > 0 &&
            lastStableNotificationObstacleTop >= clockBottom + margin
        val liveWithinWakeJitter = liveObstacleTop != null &&
            stableObstacleUsable &&
            kotlin.math.abs(liveObstacleTop - lastStableNotificationObstacleTop) <=
                NOTIFICATION_OBSTACLE_WAKE_JITTER_PX
        if (liveObstacleTop != null && liveObstacleTop >= clockBottom + margin &&
            !(wakeHandoffActive && liveWithinWakeJitter)
        ) {
            lastStableNotificationObstacleTop = liveObstacleTop
        }
        // On wake the stock notification stack fades its rows back in over ~1 s. During that
        // window the rows are invisible or still offset by a few px, which made the card fall
        // to the bottom / land slightly below its settled row. While handing off/waking, keep
        // the obstacle measured before sleep when the live obstacle is missing or only within
        // wake-animation jitter; a real notification layout change still wins.
        val useRememberedObstacle = wakeHandoffActive && stableObstacleUsable &&
            (liveObstacleTop == null || liveWithinWakeJitter)
        val hmcCardObstacleTop = if (useRememberedObstacle) {
            lastStableNotificationObstacleTop
        } else {
            liveObstacleTop
        }
        // lyricLineLimit=0 时估算值是 +∞:先按屏高收敛,避免 Int 溢出成负数。
        val estimatedSceneHeightPx = estimatedLockscreenSceneHeight(profile, density, fontScale)
            .coerceAtMost(host.height.toFloat())
            .roundToInt()
        // 自适应卡片高度必须在媒体卡让位之前算出来:让位量要跟随本帧真实卡片高度
        // (行数/换行变化会变)。宽度与高度无关,放置宽取宿主宽,不依赖 freeRegion。
        val cardStyle = profile.backgroundStyle == "card"
        val horizontalInset = if (cardStyle) (CARD_HORIZONTAL_PADDING_DP * density).roundToInt() else 0
        val verticalInset = if (cardStyle) (CARD_VERTICAL_PADDING_DP * density).roundToInt() else 0
        val placementWidthFraction = if (cardStyle) {
            maxOf(profile.widthFraction, LOCKSCREEN_CARD_WIDTH_FRACTION)
        } else {
            profile.widthFraction
        }
        val progressHeightWithGap = if (profile.widgets.any { it.type == "media_progress" }) {
            (PROGRESS_HEIGHT_DP + PROGRESS_GAP_DP) * density
        } else {
            0f
        }
        val spectrumHeight = if (profile.spectrum.enabled &&
            !profile.spectrum.background &&
            profile.widgets.any { it.type == "spectrum" }
        ) {
            spectrumWidgetHeightDp(profile.spectrum.heightPercent) * density
        } else {
            0f
        }
        val placementWidth = host.width * placementWidthFraction
        val placedLeft = (host.width - placementWidth) / 2f
        val notificationLeft = notificationBounds?.left ?: 0
        val notificationRight = notificationBounds?.right ?: 0
        val matchesNotificationWidth = cardStyle &&
            notificationRight - notificationLeft >= minWidth(host)
        val sceneWidth = if (matchesNotificationWidth) {
            notificationRight - notificationLeft
        } else {
            (placedLeft + placementWidth).roundToInt() - placedLeft.roundToInt()
        }
        val measureContentWidth = (sceneWidth - horizontalInset * 2).coerceAtLeast(1)
        val metadataBudgeted = profile.metadataVisible &&
            profile.widgets.any { it.type == "metadata" }
        val measured = pendingSnapshot?.toAodCanvasContent(profile, duet = true)
            ?.copy(metadataVisible = metadataBudgeted)
            ?.let { canvas.measureContentStack(it, measureContentWidth) }
        // 歌曲信息内容(per-surface):高度预算按本面 profile 的 parts/separators 推导,
        // 与画布按面组装的口径一致(改一面不再影响另一面的布局预算)。
        val metadataExtraLines = metadataExpectedExtraLines(
            profile.metadataParts,
            profile.metadataSeparators
        )
        // 歌曲图片槽边长(dp):关闭自适应时取固定自定义边长,静态高度估算需按图片入账,
        // 否则大尺寸图片会被元数据组件裁切(实测路径走 measureContentStack 的行实测高)。
        val artworkHeightDp = if (profile.artworkVisible) {
            artworkSideDp(
                profile.metadataSizePercent,
                fontScale,
                profile.artworkAdaptiveScale,
                profile.artworkSizeDp
            )
        } else {
            0f
        }
        val metadataHeight = when {
            !metadataBudgeted -> 0f
            measured != null -> measured.metadataRowHeightPx
            else -> metadataWidgetHeightDp(
                profile.metadataSizePercent,
                metadataExtraLines,
                artworkHeightDp
            ) * density
        }
        val desiredHeight = adaptiveLockscreenSceneHeight(
            measuredContentStackPx = measured?.stackHeightPx ?: 0f,
            estimatedSceneHeightPx = estimatedLockscreenSceneHeight(
                profile,
                density,
                fontScale,
                metadataExtraLines,
                artworkHeightDp
            ),
            progressHeightWithGapPx = progressHeightWithGap,
            cardVerticalPaddingPx = verticalInset * 2f,
            maximumPx = host.height * profile.maxHeightFraction
        )
        // 本帧真实卡片高度:媒体卡让位按它计算,最低一行/收缩时也不会沿用旧高度。
        val sceneHeightPx = desiredHeight.roundToInt().coerceAtLeast(1)
        val measurements = profile.widgets.mapNotNull { widget ->
            when (widget.type) {
                "lyrics" -> WidgetMeasurement(
                    widget,
                    (desiredHeight - metadataHeight - progressHeightWithGap - spectrumHeight)
                        .coerceAtLeast(MIN_HEIGHT_DP * density)
                )
                "metadata" -> WidgetMeasurement(widget, metadataHeight)
                "media_progress" -> WidgetMeasurement(widget, progressHeightWithGap)
                "spectrum" -> WidgetMeasurement(widget, spectrumHeight)
                else -> null
            }
        }
        // 上方模式:通知已经堆进「时钟下方 ~ 媒体卡上方」的区域时,先按通知块把可用区
        // 切段,让歌词贴在通知块外侧(仍以媒体卡上方为第一优先)。通知行会盖住歌词卡
        // (surface 在原生子视图之前),所以必须绕开。通知几何是 fail-closed 全屏占位
        // (没有实测左右边界)时按未知处理,不参与切段。
        val abovePlan = if (aboveMedia && mediaHeaderTop != null) {
            planAboveMediaRegions(
                rootWidth = host.width,
                clockBottom = clockBottom,
                topMargin = margin,
                mediaCardTop = mediaHeaderTop,
                mediaCardGap = mediaCardGap,
                notificationGap = notificationGap,
                notificationBounds = notificationBounds.takeIf { avoidsNotifications }
            )
        } else {
            null
        }
        val minimumSceneHeightPx = MIN_HEIGHT_DP * density
        val notificationAdjusted = abovePlan?.notificationAdjusted == true
        val notificationAdjustedRegion = if (notificationAdjusted) {
            // 取能放下最小歌词高度的最大空带:两条空带(通知块上/下)高度差很大时,
            // 窄的那条会把卡片压到只够最小高度,优先保证内容完整。
            abovePlan.regions
                .filter { it.height >= minimumSceneHeightPx }
                .maxByOrNull { it.height }
        } else {
            null
        }
        // 上方模式:用设置估算高度给媒体卡一次性让位(稳定值,不随当前行数抖动),
        // 实际空间不足时按剩余空间收紧;卡片在该区域底部向上生长。
        // 通知已经侵入时不再上移媒体卡/通知栈:媒体卡会顶进上方的通知行。
        // 自定义锁屏时钟量到整屏/0 时,时钟锚点不可信;这时不要用估算高度上移媒体卡,
        // 否则会把媒体卡和通知栈整体顶飞。可用区仍以媒体卡顶边为底,卡片贴底生长。
        val clockAnchorValid = mediaHeaderTop == null || clockBottom in 1 until mediaHeaderTop
        // 媒体卡保持原厂位置:上方/下方两种位置模式都不再给卡片让位,只让歌词块避让
        // 固定卡片。之前按歌词高度上移卡片,表现就是显示歌词时媒体卡往歌词靠。
        val aboveShiftPx = 0
        val belowShiftPx = 0
        val shiftedMediaTop = if (!notificationAdjusted && aboveMedia &&
            mediaHeaderTop != null
        ) {
            (mediaHeaderTop - aboveShiftPx).coerceAtLeast(clockBottom + margin)
        } else {
            null
        }
        val aboveRegion = notificationAdjustedRegion ?: shiftedMediaTop?.let { mediaTop ->
            PlacementRect(
                0f,
                (clockBottom + margin).toFloat(),
                host.width.toFloat(),
                (mediaTop - mediaCardGap)
                    .coerceAtLeast(clockBottom + margin)
                    .toFloat()
            )
        }?.takeIf { it.height >= minimumSceneHeightPx }
        // 通知把「媒体卡上方」挤到放不下最小歌词高度时,退到媒体卡/通知块下方的空带;
        // 媒体卡本身被顶到时钟下面时,上方已经没有任何可读空间。
        val belowFallbackRegion = if (aboveMedia && aboveRegion == null &&
            mediaHeaderTop != null
        ) {
            belowMediaFallbackRegion(
                rootWidth = host.width,
                rootHeight = host.height,
                mediaCardTop = mediaHeaderTop,
                mediaCardBottom = mediaHeaderBottom,
                notificationGap = notificationGap,
                bottomReserve = bottomReserve,
                notificationBounds = notificationBounds.takeIf { avoidsNotifications }
            )?.takeIf { it.height >= minimumSceneHeightPx }
        } else {
            null
        }
        if (aboveMedia && mediaHeaderTop != null &&
            aboveRegion == null && belowFallbackRegion == null
        ) {
            layoutDiagnostic =
                "above-media-squeezed host=${host.width}x${host.height} clock=$clockBottom " +
                "media=$mediaHeaderTop notification=${notificationBounds ?: "none"} " +
                "regions=${abovePlan?.regions.orEmpty()}"
            return null
        }
        val freeRegion = when {
            hmcReachBottom -> {
                // 沉底区域:时钟下方到胶囊行上方;通知列表/焦点卡真在显示时以它们的
                // 顶边为底,避免歌词盖住其他卡片(2026-12-02)。
                val bottom = (hmcCardObstacleTop?.minus(mediaCardGap)
                    ?: (host.height - bottomReserve))
                    .coerceAtLeast(clockBottom + margin)
                PlacementRect(
                    0f,
                    (clockBottom + margin).toFloat(),
                    host.width.toFloat(),
                    bottom.toFloat()
                )
            }
            // 上方/下方回退是上游「媒体卡上方被挤没」修复的产物,必须排在通用
            // obstacleTop 之前:自定义时钟把卡片顶到钟下时,通知/焦点卡顶边会落在
            // 媒体卡内部,通用避让会把歌词塞回卡后面(2026-12-02)。
            aboveRegion != null -> aboveRegion
            belowFallbackRegion != null -> belowFallbackRegion
            obstacleTop != null -> PlacementRect(
                0f,
                (clockBottom + margin).toFloat(),
                host.width.toFloat(),
                (obstacleTop - mediaCardGap)
                    .coerceAtLeast(clockBottom + margin)
                    .toFloat()
            )
            islandReplacesCard && hmcPillTop != null -> PlacementRect(
                0f,
                (clockBottom + margin).toFloat(),
                host.width.toFloat(),
                (hmcPillTop - mediaCardGap)
                    .coerceAtLeast(clockBottom + margin)
                    .toFloat()
            )
            pinnedBelowMediaHeader -> {
                val top = (mediaHeaderBottom - belowShiftPx + mediaCardGap)
                    .coerceIn(0, host.height)
                PlacementRect(
                    0f,
                    top.toFloat(),
                    host.width.toFloat(),
                    (host.height - bottomReserve).toFloat()
                )
            }
            avoidsNotifications -> {
                val afterNotifications = lockscreenCardRegionAfterNotifications(
                    host.width,
                    host.height,
                    clockBottom,
                    margin,
                    notificationGap,
                    bottomReserve,
                    notificationBounds
                )
                // "After the notifications" only works while there is room below them. A row
                // pinned to the bottom left a zero-height strip there and the lyric block was
                // dropped (no-placement). Take the largest free region - above the rows - then.
                if (afterNotifications.height >= MIN_HEIGHT_DP * density) {
                    afterNotifications
                } else {
                    largestLockscreenFreeRegion(
                        host.width,
                        host.height,
                        clockBottom,
                        margin,
                        bottomReserve,
                        notificationBounds
                    )
                }
            }
            else -> largestLockscreenFreeRegion(
                host.width,
                host.height,
                clockBottom,
                margin,
                bottomReserve,
                notificationBounds
            )
        }
        // 上方可用区成立时用「贴媒体卡底部」的锚点(通知切段时换成通知块外侧的窄带)。
        // 上方被通知挤没、退到媒体卡下方时回到常规 below_stock_clock 锚点。
        // 媒体卡被胶囊取代/收起时,可用区已经是「时钟下方到胶囊上方」的整条带,
        // 不管设置是上方还是下方模式都要贴底生长,否则卡片仍钉在时钟下面(2026-12-02)。
        val usesAboveMediaAnchor = aboveMedia && aboveRegion != null
        val usesBelowMediaFallback = aboveRegion == null && belowFallbackRegion != null
        val hmcReachBottomAnchor = hmcReachBottom ||
            (islandReplacesCard && hmcPillTop != null)
        val placementProfile = when {
            // 上方模式:卡片贴住预留区底部(媒体卡上方),高度变化向上生长。
            // 卡片收起、可用区是整屏空带时同样贴底,这就是「沉底」。
            usesAboveMediaAnchor || hmcReachBottomAnchor ||
                (aboveMedia && belowFallbackRegion == null) -> profile.copy(
                anchor = "screen_bottom_safe",
                maxHeightFraction = 1f,
                widthFraction = placementWidthFraction
            )
            usesBelowMediaFallback || avoidsNotifications || pinnedBelowMediaHeader ->
                profile.copy(
                    anchor = "below_stock_clock",
                    maxHeightFraction = 1f,
                    widthFraction = placementWidthFraction
                )
            else -> profile.copy(widthFraction = placementWidthFraction)
        }
        val placement = PlacementEngine.resolve(
            placementProfile,
            PlacementEnvironment(
                safeCanvas = freeRegion,
                stockClockBottom = freeRegion.top,
                bottomReserveTop = freeRegion.bottom
            ),
            measurements,
            minimumLyricHeight = MIN_HEIGHT_DP * density
        )
        val placed = placement.contentRect ?: run {
            layoutDiagnostic =
                "no-placement host=${host.width}x${host.height} clock=$clockBottom " +
                "notification=${notificationBounds ?: "none"} free=$freeRegion"
            return null
        }
        val visibleTypes = placement.visibleWidgets.mapTo(HashSet()) { it.type }
        val renderProfile = profile.copy(
            widgets = profile.widgets.filter { it.type in visibleTypes },
            metadataVisible = profile.metadataVisible && "metadata" in visibleTypes
        )
        runtimeProfile = renderProfile
        progressView?.setPalette(renderProfile.palette)
        val rect = LockscreenSceneRect(
            if (matchesNotificationWidth) notificationLeft else placed.left.roundToInt(),
            placed.top.roundToInt(),
            if (matchesNotificationWidth) notificationRight else placed.right.roundToInt(),
            placed.bottom.roundToInt()
        )
        if (rect.width <= 0 || rect.height <= 0) {
            layoutDiagnostic = "invalid-rect=$rect"
            return null
        }
        // 卡片固定:headerOffset 恒为 0。歌词在卡片下方时,只把卡片之后的子视图(通知行)
        // 下移,给歌词让出空间;卡片本身不动。
        val usedPinnedBelowRegion = pinnedBelowMediaHeader && !hmcReachBottom &&
            aboveRegion == null && belowFallbackRegion == null && obstacleTop == null &&
            !(islandReplacesCard && hmcPillTop != null)
        val mediaHeaderOffsetPx = 0
        val notificationOffsetPx = when {
            usedPinnedBelowRegion ->
                mediaCardGap + rect.height + notificationGap
            else -> 0
        }
        layoutDiagnostic =
            "rect=$rect clock=$clockBottom media=${mediaHeaderBottom ?: "none"} " +
            "mode=$placementMode pin=$pinnedBelowMediaHeader " +
            "notifBand=$notificationAdjusted belowFallback=$usesBelowMediaFallback " +
            "headerOffset=$mediaHeaderOffsetPx childOffset=$notificationOffsetPx " +
            "notification=${notificationBounds ?: "none"} free=$freeRegion"
        val progressEnabled = "media_progress" in visibleTypes
        val progressHeight = if (progressEnabled) (PROGRESS_HEIGHT_DP * density).roundToInt() else 0
        val progressGap = if (progressEnabled) (PROGRESS_GAP_DP * density).roundToInt() else 0
        val contentWidth = (rect.width - horizontalInset * 2).coerceAtLeast(0)
        val lyricHeight = (rect.height - progressHeight - progressGap - verticalInset * 2)
            .coerceAtLeast(0)
        val card = sceneCard ?: return null
        applyCardBackground(
            style = renderProfile.backgroundStyle,
            alpha = renderProfile.cardAlpha,
            color = renderProfile.cardColor,
            material = renderProfile.cardMaterial,
            hdrHighlight = renderProfile.cardHdrHighlight,
            materialAlpha = renderProfile.cardMaterialAlpha,
            tuning = renderProfile.cardMaterialTuning
        )
        applyFrameLayoutGeometry(card, rect.width, rect.height, rect.left, rect.top)
        applyFrameLayoutGeometry(canvas, contentWidth, lyricHeight, horizontalInset, verticalInset)
        progressView?.let { progress ->
            applyFrameLayoutGeometry(
                progress,
                contentWidth,
                progressHeight,
                horizontalInset,
                verticalInset + lyricHeight + progressGap
            )
        }
        return LockscreenLayoutResult(
            rect,
            renderProfile,
            progressEnabled,
            mediaHeaderBottom,
            mediaHeaderOffsetPx,
            notificationOffsetPx
        )
    }

    private fun applyFrameLayoutGeometry(
        view: View,
        width: Int,
        height: Int,
        left: Int,
        top: Int
    ) {
        val current = view.layoutParams as? FrameLayout.LayoutParams
        if (current != null && !frameLayoutGeometryChanged(
                current.width,
                current.height,
                current.leftMargin,
                current.topMargin,
                width,
                height,
                left,
                top
            )
        ) return
        view.layoutParams = FrameLayout.LayoutParams(width, height).apply {
            leftMargin = left
            topMargin = top
        }
    }

    private fun resolveClockBottom(controller: Any, host: ViewGroup): Int {
        val injector = readField(controller, "keyguardClockInjector")
        // 自定义锁屏时钟的容器可能铺满整屏,getClockBottom/可见底边会量到 host.height。
        // 这种值会把锁屏歌词的「时钟下方」锚点直接压到屏底,过滤掉再回落到真实候选。
        val preferred = invokeNoArgInt(injector, "getClockBottom")
            .takeIf { it in 1 until host.height } ?: 0
        val clockView = readField(injector, "keyguardClockView") as? View
        val direct = invokeNoArgInt(clockView, "getClockBottom")
            .takeIf { it in 1 until host.height } ?: 0
        val root = rootRef.get() ?: host
        val clockContainer = root.findViewById<View>(
            root.resources.getIdentifier(
                "miui_keyguard_clock_container",
                "id",
                "com.android.systemui"
            )
        )
        val foregroundClockContainer = root.findViewById<View>(
            root.resources.getIdentifier(
                "miui_keyguard_foreground_clock_container",
                "id",
                "com.android.systemui"
            )
        )
        val visible = listOf(
            visibleBottomInHost(host, clockView),
            visibleBottomInHost(host, clockContainer),
            visibleBottomInHost(host, foregroundClockContainer)
        ).map { bottom -> bottom.takeIf { it in 1 until host.height } ?: 0 }
        val resolved = preferredLockscreenClockBottom(
            host.height,
            preferred,
            listOf(direct) + visible
        )
        val density = host.resources.displayMetrics.density
        val tolerance = if (PlatformVersion.isHyperOs4OrNewer) {
            0
        } else {
            (CLOCK_ANCHOR_MISMATCH_TOLERANCE_DP * density).roundToInt()
        }
        val chosen = adaptiveLockscreenClockBottom(resolved, visible, tolerance)
        logAnchorProbe(
            "clock",
            "preferred=$preferred direct=$direct visible=$visible resolved=$resolved " +
                "os4=${PlatformVersion.isHyperOs4OrNewer} chosen=$chosen",
            always = chosen != resolved
        )
        return chosen
    }

    /**
     * 锚点采样:把「布局算式值」和「可见边界值」同时打进日志,便于下次现场日志直接核对
     * 补偿量是否命中,而不是只看到一个最终 top。OS3 只在真正发生补偿时输出。
     */
    private fun logAnchorProbe(kind: String, probe: String, always: Boolean = false) {
        if (!always && !PlatformVersion.isHyperOs4OrNewer) return
        val previous = if (kind == "clock") lastOs4ClockProbe else lastOs4MediaProbe
        if (probe == previous) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastOs4ProbeAt < OS4_ANCHOR_PROBE_INTERVAL_MS) return
        if (kind == "clock") lastOs4ClockProbe = probe else lastOs4MediaProbe = probe
        lastOs4ProbeAt = now
        HookLogger.i(TAG, "anchor probe $kind $probe")
    }

    /**
     * The focus notification card's own top, in host pixels. MIUI draws it in
     * `notification_focus_overlay`, outside the notification stack, so the stack's bounds do
     * not contain it; the lyric block still has to clear it.
     */
    private fun resolveFocusCardTop(host: ViewGroup, minTop: Int): Int? {
        val resources = host.resources
        fun idOf(name: String): Int = runCatching {
            resources.getIdentifier(name, "id", "com.android.systemui")
        }.getOrDefault(0)
        val overlayId = idOf("notification_focus_overlay")
        if (overlayId == 0) return null
        val overlay = runCatching { host.findViewById<View>(overlayId) }.getOrNull() ?: return null
        if (!overlay.isShown) return null
        // 焦点“卡片”才避让;底部焦点胶囊高度很小,按卡片处理会把歌词永远顶在胶囊上方。
        val minHeight = (96f * resources.displayMetrics.density).toInt()
        val hostLocation = IntArray(2).also(host::getLocationOnScreen)
        for (name in listOf("focused_notif_content_remote", "focus_pager", "focus_status")) {
            val id = idOf(name)
            if (id == 0) continue
            val view = runCatching { overlay.findViewById<View>(id) }.getOrNull() ?: continue
            if (!view.isShown || view.width <= 0 || view.height < minHeight) continue
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            val top = location[1] - hostLocation[1]
            if (top >= minTop) return top
        }
        val location = IntArray(2)
        overlay.getLocationOnScreen(location)
        val top = location[1] - hostLocation[1]
        return top.takeIf {
            it >= minTop && overlay.height in minHeight until host.height / 2
        }
    }

    /**
     * 真正显示在屏幕上的通知卡顶边(host 坐标)。
     *
     * 栈内通知行的布局坐标并不可靠:HMC 把行用 translation 移进底部胶囊行之后,
     * `child.y` 仍停在原来的槽位(实测 1522..1725),按布局坐标判断会在没有卡片的
     * 位置"避让",而真正展开的通知卡又测不到。全局可见矩形包含 translation 和
     * 裁剪,才是用户看到的卡片。
     */
    private fun resolveVisibleNotificationCardTop(host: ViewGroup, stack: ViewGroup?): Int? {
        if (stack == null || !stack.isShown) return null
        val hostLocation = IntArray(2).also(host::getLocationOnScreen)
        // 只有真正的通知卡才挡歌词;底部岛行里的小胶囊/折叠行(约 150-200px)不算,
        // 否则锁屏常驻态歌词会被永远顶在胶囊上方,沉不到底(2026-12-09)。
        val minHeight = (96f * host.resources.displayMetrics.density).toInt()
        var top: Int? = null
        for (index in 0 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (isMediaHeader(child)) continue
            val className = notificationContentClassName(child) ?: continue
            if (!className.endsWith("ExpandableNotificationRow") &&
                !className.contains("NotificationRow") &&
                !className.contains("MiuiNotification")
            ) continue
            if (!child.isShown || child.visibility != View.VISIBLE || child.alpha <= 0.2f) continue
            val visible = Rect()
            if (!child.getGlobalVisibleRect(visible)) continue
            if (visible.width() <= 0 || visible.height() < minHeight) continue
            val childTop = visible.top - hostLocation[1]
            top = top?.let { minOf(it, childTop) } ?: childTop
        }
        return top
    }

    private fun resolveNotificationBounds(
        controller: Any,
        host: ViewGroup
    ): LockscreenNotificationBounds? {
        val hasNotification = readBoolean(controller, "hasNotification", false)
        val notification = if (hasNotification) {
            readField(controller, "notificationStackScrollLayout") as? ViewGroup
        } else {
            null
        }
        // 栈存在但 isShown=false(keyguard 淡入、通知被隐藏)时不按全屏占位处理,
        // 否则 resolveLockscreenNotificationGeometry 会 fail-closed 成 0..hostHeight,
        // 把锁屏歌词的可用区挤成零高度。
        val useNotificationGeometry = shouldUseLockscreenNotificationGeometry(
            hasNotification,
            notification?.isShown == true
        )
        val traceDue = HookLogger.traceEnabled &&
            SystemClock.elapsedRealtime() - lastNotificationTraceAt >=
            NOTIFICATION_TRACE_INTERVAL_MS
        val childTraces = if (traceDue) ArrayList<String>(4) else null
        val current = if (useNotificationGeometry &&
            notification != null && notification.visibility != View.GONE
        ) {
            val stackPosition = stableLayoutPositionInHost(host, notification)
            val linkageActive = sceneRole == LinkageSceneRole.TRANSITION_SOURCE ||
                sceneRole == LinkageSceneRole.TRANSITION_TARGET
            // LyricReserveState 用 offsetTopAndBottom 移动媒体卡(以及它之后的子视图),
            // 这是模块自己的位移,不属于原厂几何。测量时不扣掉会把「留出的空带」当成
            // 通知占位,歌词退回无放置、位移清零、下一帧又放下——每 10ms 循环一次,
            // 媒体卡就在原位和上移位之间闪(2026-12-02)。
            var mediaHeaderIndex = -1
            for (index in 0 until notification.childCount) {
                if (isMediaHeader(notification.getChildAt(index))) {
                    mediaHeaderIndex = index
                    break
                }
            }
            val reserveHeaderShift = LyricReserveState.currentHeaderOffsetPx()
            val reserveChildShift = LyricReserveState.currentChildOffsetPx()
            val candidates = if (stackPosition == null) emptyList() else buildList {
                for (index in 0 until notification.childCount) {
                    val child = notification.getChildAt(index)
                    val className = notificationContentClassName(child) ?: continue
                    if (childTraces != null && childTraces.size < MAX_NOTIFICATION_TRACE_CHILDREN) {
                        childTraces += describeNotificationChild(child, className, host)
                    }
                    if (!shouldIncludeLockscreenNotificationChild(
                            child.visibility,
                            child.alpha,
                            linkageActive
                        )
                    ) continue
                    val clip = child.clipBounds?.let {
                        LockscreenNotificationClipBounds(it.left, it.top, it.right, it.bottom)
                    }
                    val reserveShift = when {
                        mediaHeaderIndex < 0 -> 0
                        index == mediaHeaderIndex -> reserveHeaderShift
                        index > mediaHeaderIndex -> reserveChildShift
                        else -> 0
                    }
                    lockscreenNotificationCandidateFromLayout(
                        className = className,
                        stackLeft = stackPosition.first - notification.scrollX,
                        stackTop = stackPosition.second - notification.scrollY,
                        childX = child.x,
                        childY = child.y - reserveShift,
                        layoutWidth = child.width,
                        layoutHeight = child.height,
                        actualHeight = invokePublicNoArgInt(child, "getActualHeight"),
                        clipTopAmount = invokePublicNoArgInt(child, "getClipTopAmount"),
                        clipBottomAmount = invokePublicNoArgInt(child, "getClipBottomAmount"),
                        clipBounds = clip
                    )?.let(::add)
                }
            }
            lockscreenNotificationBounds(candidates, host.height)
        } else {
            null
        }
        // Dead-band stabilize the freshly computed bounds against the last applied one so that
        // per-frame animation jitter (a few px) doesn't re-derive the lyric card's placement every
        // frame and make it "jump". Only a drift beyond the dead band is adopted as a real change.
        val deadBandPx = (NOTIFICATION_GEOMETRY_DEAD_BAND_DP * host.resources.displayMetrics.density)
            .toInt()
            .coerceAtLeast(1)
        val stabilizedCurrent = stabilizeNotificationBounds(
            current,
            lastNotificationBounds,
            deadBandPx
        )
        val geometry = resolveLockscreenNotificationGeometry(
            useNotificationGeometry,
            stabilizedCurrent,
            lastNotificationBounds,
            host.height
        )
        lastNotificationBounds = geometry.cachedBounds
        if (traceDue) {
            traceNotificationGeometry(
                controller,
                host,
                notification,
                hasNotification,
                current,
                geometry,
                childTraces.orEmpty()
            )
        }
        return geometry.effectiveBounds
    }

    private fun describeNotificationChild(
        child: View,
        className: String,
        host: ViewGroup
    ): String {
        val hostLocation = IntArray(2)
        host.getLocationInWindow(hostLocation)
        val visible = Rect()
        val hasGlobalRect = child.getGlobalVisibleRect(visible)
        val actualHeight = invokePublicNoArgInt(child, "getActualHeight")
        val intrinsicHeight = invokePublicNoArgInt(child, "getIntrinsicHeight")
        val clipTop = invokePublicNoArgInt(child, "getClipTopAmount")
        val clipBottom = invokePublicNoArgInt(child, "getClipBottomAmount")
        val animateHeight = (readHierarchyField(child, "mAnimateHeight") as? Number)?.toInt()
        val lockscreenHeight = (readHierarchyField(child, "mediaLockScreenHeight") as? Number)?.toInt()
        val global = if (hasGlobalRect) {
            "${visible.left - hostLocation[0]},${visible.top - hostLocation[1]}.." +
                "${visible.right - hostLocation[0]},${visible.bottom - hostLocation[1]}"
        } else {
            "none"
        }
        return "${className.substringAfterLast('.')} vis=${child.visibility}/${child.isShown} " +
            "alpha=${child.alpha}/${child.transitionAlpha} layout=${child.left},${child.top}.." +
            "${child.right},${child.bottom} y=${child.y} ty=${child.translationY} " +
            "height=${child.height}/${child.measuredHeight} actual=$actualHeight " +
            "intrinsic=$intrinsicHeight clip=$clipTop/$clipBottom animate=$animateHeight " +
            "lockHeight=$lockscreenHeight global=$global clipBounds=${child.clipBounds}"
    }

    private fun stableLayoutPositionInHost(host: View, target: View): Pair<Int, Int>? {
        fun positionFromRoot(view: View): Triple<View, Int, Int> {
            var current = view
            var x = 0
            var y = 0
            while (true) {
                x += current.left
                y += current.top
                val parent = current.parent as? View ?: return Triple(current, x, y)
                x -= parent.scrollX
                y -= parent.scrollY
                current = parent
            }
        }
        val hostPosition = positionFromRoot(host)
        val targetPosition = positionFromRoot(target)
        if (hostPosition.first !== targetPosition.first) return null
        return (targetPosition.second - hostPosition.second) to
            (targetPosition.third - hostPosition.third)
    }

    private fun traceNotificationGeometry(
        controller: Any,
        host: ViewGroup,
        notification: ViewGroup?,
        hasNotification: Boolean,
        current: LockscreenNotificationBounds?,
        geometry: LockscreenNotificationGeometry,
        childTraces: List<String>
    ) {
        val injector = readField(controller, "notificationStackScrollLayoutControllerInjector")
        val visibleCount = invokePublicNoArgInt(injector, "getVisibleNotificationCount")
        val stackTrace = notification?.let { stack ->
            val hostLocation = IntArray(2)
            val stackLocation = IntArray(2)
            host.getLocationInWindow(hostLocation)
            stack.getLocationInWindow(stackLocation)
            "stack=${stackLocation[0] - hostLocation[0]},${stackLocation[1] - hostLocation[1]} " +
                "size=${stack.width}x${stack.height} shown=${stack.isShown} " +
                "alpha=${stack.alpha}/${stack.transitionAlpha} ty=${stack.translationY} " +
                "padding=${readHierarchyField(stack, "mTopPadding")}/" +
                "${readHierarchyField(stack, "mIntrinsicPadding")} " +
                "scroll=${readHierarchyField(stack, "mOwnScrollY")} clip=${stack.clipBounds}"
        } ?: "stack=none"
        val trace = "Notification system has=$hasNotification visibleCount=$visibleCount $stackTrace " +
            "current=$current cached=${geometry.cachedBounds} effective=${geometry.effectiveBounds} " +
            "children=[${childTraces.joinToString("; ")}]"
        lastNotificationTraceAt = SystemClock.elapsedRealtime()
        if (trace == lastNotificationTrace) return
        lastNotificationTrace = trace
        HookLogger.i(TAG, trace)
    }

    private fun notificationContentClassName(view: View): String? =
        findNotificationContentClassName(view.javaClass)

    private fun findNotificationContentClassName(startType: Class<*>): String? {
        var type: Class<*>? = startType
        while (type != null) {
            if (isLockscreenNotificationContentClass(type.name)) return type.name
            type = type.superclass
        }
        return null
    }

    /**
     * One-shot diagnostic for the media card: every view whose class says Media under the
     * keyguard window, with its place in the tree. HMC's suppression targets
     * MiuiMediaHeaderView; on a build where the lock screen draws a different view for the
     * card, this names the one that is actually visible (2026-11-30).
     */
    private fun logMediaViews(root: View) {
        val out = ArrayList<String>()
        fun visit(view: View, depth: Int) {
            if (depth > 40) return
            val cls = view.javaClass.simpleName
            if (cls.contains("Media", ignoreCase = true)) {
                val id = runCatching {
                    view.resources.getResourceEntryName(view.id)
                }.getOrNull()
                val parent = view.parent as? View
                out += "${"  ".repeat(depth.coerceAtMost(10))}$cls#" +
                    "${id ?: view.id.toString()} vis=${view.visibility} alpha=${view.alpha} " +
                    "shown=${view.isShown} size=${view.width}x${view.height} " +
                    "parent=${parent?.javaClass?.simpleName}"
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) {
                visit(view.getChildAt(index), depth + 1)
            }
        }
        visit(root, 0)
        val signature = out.joinToString("\n")
        if (signature == lastMediaViewsLog) return
        lastMediaViewsLog = signature
        HookLogger.w(TAG, "media views:\n$signature")
    }

    private fun logVisibilityDiagnostic(
        visible: Boolean,
        inputs: LockscreenVisibilityInputs
    ) {
        val diagnostic =
            "visible=$visible eligible=${inputs.freshSnapshot} supported=${inputs.supported} " +
            "theme=${inputs.defaultTheme} display=${inputs.primaryDisplay} " +
            "keyguard=${inputs.keyguardShowing} bouncer=${inputs.bouncerShowing} " +
            "area=${inputs.usableArea} $layoutDiagnostic"
        if (diagnostic == lastVisibilityDiagnostic) return
        val stateKey = "$visible/${inputs.freshSnapshot}/${inputs.keyguardShowing}/" +
            "${inputs.bouncerShowing}/${inputs.usableArea}"
        val now = SystemClock.elapsedRealtime()
        if (stateKey == lastVisibilityStateKey &&
            now - lastVisibilityDiagnosticAt < VISIBILITY_DIAGNOSTIC_INTERVAL_MS
        ) return
        lastVisibilityDiagnostic = diagnostic
        lastVisibilityStateKey = stateKey
        lastVisibilityDiagnosticAt = now
        HookLogger.w(TAG, "Visibility $diagnostic")
    }

    private fun visibleBottomInHost(host: ViewGroup, view: View?): Int {
        if (view == null || view.visibility == View.GONE) return 0
        if (view is ViewGroup) {
            var bottom = 0
            for (index in 0 until view.childCount) {
                bottom = maxOf(bottom, visibleBottomInHost(host, view.getChildAt(index)))
            }
            if (bottom > 0) return bottom
        }
        val visible = Rect()
        if (!view.getGlobalVisibleRect(visible)) return 0
        val hostLocation = IntArray(2)
        host.getLocationInWindow(hostLocation)
        return (visible.bottom - hostLocation[1]).coerceIn(0, host.height)
    }

    /**
     * 媒体卡可见顶边(host 坐标)。上方模式用它算让位量;可见矩形拿不到时返回 null,
     * 该帧退回旧布局,而不是把卡片放到未知位置。
     */
    private fun resolveVisibleMediaHeaderTop(controller: Any?, host: ViewGroup): Int? {
        val stack = readField(controller, "notificationStackScrollLayout") as? ViewGroup
            ?: return null
        val header = findMediaHeader(stack, requireVisible = true) ?: return null
        val visible = Rect()
        if (!header.getGlobalVisibleRect(visible)) return null
        val hostLocation = IntArray(2)
        host.getLocationInWindow(hostLocation)
        return (visible.top - hostLocation[1] - LyricReserveState.currentHeaderOffsetPx())
            .coerceIn(0, host.height)
    }

    private fun resolveVisibleMediaHeaderBottom(controller: Any?, host: ViewGroup): Int? {
        val stack = readField(controller, "notificationStackScrollLayout") as? ViewGroup
            ?: return null
        val header = findMediaHeader(stack, requireVisible = true) ?: return null
        // 媒体卡自身可能已被上一帧的占位位移顶上去:测量时扣掉,始终回到原厂位置。
        val appliedHeaderOffset = LyricReserveState.currentHeaderOffsetPx()
        val position = stableLayoutPositionInHost(host, header)
        val layoutBottom = if (position != null && header.height > 0) {
            val parentTranslation = (header.parent as? View)?.translationY ?: 0f
            (position.second - appliedHeaderOffset + header.translationY +
                parentTranslation + header.height)
                .roundToInt()
                .coerceIn(0, host.height)
                .takeIf { it > 0 }
        } else {
            null
        }
        val visibleBottom = (visibleBottomInHost(host, header) - appliedHeaderOffset)
            .coerceIn(0, host.height)
        val density = host.resources.displayMetrics.density
        val tolerance = if (PlatformVersion.isHyperOs4OrNewer) {
            0
        } else {
            (MEDIA_ANCHOR_MISMATCH_TOLERANCE_DP * density).roundToInt()
        }
        val chosen = adaptiveMediaHeaderBottom(layoutBottom, visibleBottom, tolerance)
        logAnchorProbe(
            "media",
            "layout=$layoutBottom visible=$visibleBottom class=${header.javaClass.name} " +
                "os4=${PlatformVersion.isHyperOs4OrNewer} chosen=$chosen",
            always = chosen != layoutBottom
        )
        return chosen
    }

    private var lastSinkLogAt = 0L

    private fun findMediaHeader(stack: ViewGroup, requireVisible: Boolean): View? {
        for (index in 0 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (!isMediaHeaderCard(child)) continue
            if (!requireVisible ||
                (child.visibility == View.VISIBLE && child.alpha > MIN_VISIBLE_ALPHA)
            ) {
                return child
            }
        }
        for (index in 0 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (notificationContentClassName(child)?.substringAfterLast('.') ==
                "ExpandableNotificationRow"
            ) continue
            if (child.height > 0 &&
                (!requireVisible ||
                    (child.visibility == View.VISIBLE && child.alpha > MIN_VISIBLE_ALPHA))
            ) {
                return child
            }
        }
        return null
    }

    /** 与 [isMediaHeader] 的严格类名判断不同,这里沿用 findMediaHeader 的宽松口径(含 MediaControl)。 */
    private fun isMediaHeaderCard(child: View): Boolean {
        val className = notificationContentClassName(child)?.substringAfterLast('.')
            ?: child.javaClass.name.substringAfterLast('.')
        return className == "MiuiMediaHeaderView" ||
            className.contains("MediaHeader", ignoreCase = true) ||
            className.contains("MediaControl", ignoreCase = true)
    }

    /**
     * 内嵌歌词的宿主媒体卡:按歌词快照的歌名/歌手在锁屏的媒体卡里挑(见 [MediaCardMatcher]);
     * 一张都找不到时退回旧的「取第一张可见媒体卡」。
     */
    private fun findEmbedMediaHeader(stack: ViewGroup, snapshot: LyricSnapshot?): View? {
        val candidates = collectMediaHeaders(stack)
        if (candidates.isEmpty()) return findMediaHeader(stack, requireVisible = true)
        if (snapshot == null) return candidates.first()
        return MediaCardMatcher.pick(
            cards = candidates,
            labels = ::mediaCardLabels,
            title = snapshot.title,
            artist = snapshot.artist
        )
    }

    /**
     * 锁屏媒体区的所有媒体卡:直接挂在通知栈下的,以及嵌在媒体轮播容器(MediaContainerView /
     * MediaScrollView / 分页容器)里的。HyperOS 4 同时有视频和音乐时会各占一页,只找第一层
     * 会漏掉音乐页,歌词就被判成「没有对应的卡」。通知行(ExpandableNotificationRow 等)整棵跳过。
     */
    private fun collectMediaHeaders(stack: ViewGroup): List<View> {
        val result = ArrayList<View>()
        fun inside(view: View, depth: Int) {
            if (depth > 8 || result.size >= 6) return
            if (view !== stack && isMediaHeaderCard(view)) {
                result += view
                return
            }
            if (view !is ViewGroup) return
            val className = view.javaClass.name
            if (view !== stack && className.contains("NotificationRow")) return
            for (index in 0 until view.childCount) inside(view.getChildAt(index), depth + 1)
        }
        inside(stack, 0)
        return result
    }

    /** 日志用:候选卡的父链(类名),用来确认第二张卡挂在哪个容器下。 */
    private fun parentChain(view: View): String {
        val names = ArrayList<String>(4)
        var parent = view.parent
        var guard = 0
        while (parent is View && guard < 4) {
            names += parent.javaClass.simpleName
            parent = parent.parent
            guard++
        }
        return names.joinToString(">")
    }

    /**
     * 媒体卡此刻显示的歌曲。HyperOS 4 的锁屏只有一张媒体卡,视频/音乐靠重绑定同一张卡切换,
     * 所以以卡片上实际显示的歌名/歌手文本为准;卡片自己的 MediaData 是轮播的顶层媒体,
     * 和当前显示的可能不同步,只在文本读不到时兜底。
     */
    private fun mediaCardLabels(header: View): List<MediaCardLabel> {
        val resources = header.resources
        val pkg = header.context.packageName
        val titleId = resources.getIdentifier("header_title", "id", pkg)
        val artistId = resources.getIdentifier("header_artist", "id", pkg)
        fun text(idName: String): String? = resources.getIdentifier(idName, "id", pkg)
            .takeIf { it != 0 }
            ?.let { (header.findViewById<View>(it) as? android.widget.TextView)?.text?.toString() }
        val labels = ArrayList<MediaCardLabel>(3)
        val displayed = MediaCardLabel(text("header_title"), text("header_artist"))
        if (displayed.readable) {
            labels += displayed
        } else {
            val data = readHierarchyField(header, "topMediaData")
            val dataTitle = data?.let { readTextMember(it, "song") ?: readTextMember(it, "title") }
            if (dataTitle != null) {
                labels += MediaCardLabel(dataTitle, data?.let { readTextMember(it, "artist") })
            }
        }
        // 同一头里可能并排视频/音乐多页:把所有页显示的标题/歌手也纳入比对,
        // 否则页头只读到可见页(视频)时会错过里面的音乐页;具体挂哪页由内嵌控制器按页再挑并按页面可见性裁决。
        if (titleId != 0) {
            val titles = ArrayList<String?>()
            val artists = ArrayList<String?>()
            fun visit(view: View, depth: Int) {
                if (depth > 10 || titles.size > 6) return
                if (view is android.widget.TextView) {
                    if (view.id == titleId) titles += view.text?.toString()
                    if (view.id == artistId) artists += view.text?.toString()
                }
                if (view is ViewGroup) {
                    for (index in 0 until view.childCount) visit(view.getChildAt(index), depth + 1)
                }
            }
            visit(header, 0)
            val count = maxOf(titles.size, artists.size)
            for (index in 0 until count) {
                val label = MediaCardLabel(titles.getOrNull(index), artists.getOrNull(index))
                if (label.readable && label !in labels) labels += label
            }
        }
        if (labels.isEmpty()) labels += displayed
        return labels
    }

    private fun readTextMember(owner: Any, name: String): String? = runCatching {
        val getter = owner.javaClass.methods.firstOrNull {
            it.name == "get${name.replaceFirstChar(Char::uppercase)}" && it.parameterCount == 0
        }
        val value = getter?.invoke(owner) ?: owner.javaClass.getField(name).get(owner)
        (value as? CharSequence)?.toString()
    }.getOrNull()

    private fun logEmbedHeaderSelection(stack: ViewGroup?, picked: View?, snapshot: LyricSnapshot?) {
        HookLogger.iThrottled("embedHeader", 3000L, TAG) {
            val cards = stack?.let(::collectMediaHeaders) ?: emptyList()
            val description = cards.joinToString(" ; ") {
                "${it.hashCode()}:${mediaCardLabels(it)}@${parentChain(it)}"
            }
            "embed header cards=${cards.size} picked=${picked?.hashCode()} " +
                "lyric=${snapshot?.title}/${snapshot?.artist} " +
                "latest=${latestSnapshot?.title}/${latestSnapshot?.visible} cards=[$description]"
        }
    }

    /**
     * 虚化层优先挂进锁屏时钟窗口(KeyguardClockContainer):
     * 该窗口在 shade 窗口之下、壁纸之上,SurfaceView 又位于窗口内容之后,所以
     * 模糊只作用于壁纸,时钟(窗口内容)始终保持清晰。
     * 容器不可用时回退到 shade 里的 lyricBlurView(时钟会被模糊,已是旧行为)。
     */
    private fun ensureClockBlurView(context: android.content.Context): LyricBlurSurfaceView? {
        val container = ClockCollapseHook.clockContainerView() as? ViewGroup ?: return null
        // A detached container (stale captured clock view during a keyguard transition) must
        // not receive a new surface; fall back to the shade layer until the new clock window
        // attaches.
        if (!container.isAttachedToWindow) return null
        clockBlurView?.let { existing ->
            if (existing.parent === container) return existing
        }
        clockBlurView?.let { stale ->
            (stale.parent as? ViewGroup)?.removeView(stale)
        }
        val blur = LyricBlurSurfaceView(context)
        return runCatching {
            container.addView(
                blur,
                0,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            clockBlurView = blur
            HookLogger.w(TAG, "blur attached to clock window")
            blur
        }.onFailure {
            HookLogger.w(TAG, "clock blur attach failed", it)
            clockBlurView = null
        }.getOrNull()
    }

    private fun activeBlurView(): LyricBlurSurfaceView? = clockBlurView ?: lyricBlurView

    private fun buildSurface(host: FrameLayout): FrameLayout {
        val density = host.resources.displayMetrics.density
        return FrameLayout(host.context).apply {
            tag = SURFACE_TAG
            visibility = View.GONE
            // 多行栈在换行滚动动画里会把下一行从栈下沿带进来。默认 clipChildren=true
            // 会把超出栈 View 边界的这一行裁掉(“字因为过低被裁切”);surface 本身是全屏的,
            // 放开子视图裁剪即可让动画过程完整绘制。
            clipChildren = false
            clipToPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isClickable = false
            isLongClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            // API 37 背景虚化层:SurfaceView 的 layer 位于窗口内容之后、壁纸之前,
            // 虚化区域由 setBlurRegions 交给合成器;歌词/时钟仍画在窗口层上保持清晰。
            lyricBlurView = LyricBlurSurfaceView(context).also { blur ->
                blur.visibility = View.GONE
                addView(
                    blur,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
            sceneCard = FrameLayout(context).also { card ->
                card.visibility = View.GONE
                card.isClickable = false
                card.isLongClickable = false
                card.isFocusable = false
                card.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                // HyperLight 柔光玻璃的承载层:位于卡片背景之下;HyperLight 生效且材质是玻璃档位时
                // 由它按 HyperLight 的参数画这块圆角玻璃(见 AdaptiveLyricCardBackgroundView),
                // 否则保持 GONE,走本地材质。
                val cardGlassView = View(context).also { glass ->
                    glass.visibility = View.GONE
                    glass.isClickable = false
                    glass.isFocusable = false
                    glass.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    card.addView(glass, FrameLayout.LayoutParams(0, 0))
                }
                cardBackgroundView = AdaptiveLyricCardBackgroundView(context).also { background ->
                    background.visibility = View.GONE
                    background.isClickable = false
                    background.isFocusable = false
                    background.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    card.addView(
                        background,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    background.attachGlass(cardGlassView)
                }
                lyricCanvas = AodLyricCanvasView(
                    context,
                    useDozeHandlerCadence = true,
                    refreshRateCapProvider = { customization?.aodRefreshRateCap ?: 0 },
                    surfaceKind = LyricSurfaceKind.LOCKSCREEN
                ).also { canvas ->
                    canvas.visibility = View.GONE
                    canvas.isClickable = false
                    canvas.isLongClickable = false
                    canvas.isFocusable = false
                    canvas.isFocusableInTouchMode = false
                    canvas.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    canvas.setVerticalAlignment(AodCanvasVerticalAlignment.TOP)
                    canvas.setPadding((8f * density).roundToInt(), 0, (8f * density).roundToInt(), 0)
                    card.addView(canvas, FrameLayout.LayoutParams(0, 0))
                }
                stackView = HmcLyricStackView(context).also { stack ->
                    stack.setPadding(
                        (8f * density).roundToInt(), 0, (8f * density).roundToInt(), 0
                    )
                    stack.onBlurLineBounds = { bounds ->
                        activeBlurView()?.setLineRegions(bounds)
                    }
                    // The stack is a full-band layer, not a card: it covers the area between
                    // the clock and the shortcut row and must not inherit the small card rect.
                    addView(stack, FrameLayout.LayoutParams(0, 0))
                }
                progressView = MediaProgressView(context).also { progress ->
                    progress.visibility = View.GONE
                    progress.isClickable = false
                    progress.isFocusable = false
                    progress.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    card.addView(progress, FrameLayout.LayoutParams(0, 0))
                }
                cardBackgroundView?.bind(checkNotNull(lyricCanvas), checkNotNull(progressView))
                addView(card, FrameLayout.LayoutParams(0, 0))
            }
        }
    }

    private fun applyCardBackground(
        style: String,
        alpha: Int,
        color: String,
        material: String,
        hdrHighlight: Boolean,
        materialAlpha: Int,
        tuning: CardMaterialTuning
    ) {
        val enabled = style == "card"
        // style 变了必须重设 enabled;外观字段变了只在 enabled 时重绘。
        val styleChanged = lastCardBackgroundStyle != style
        val appearanceChanged = enabled && (
            lastCardAlpha != alpha ||
                lastCardColor != color ||
                lastCardMaterial != material ||
                lastCardHdrHighlight != hdrHighlight ||
                lastCardMaterialAlpha != materialAlpha ||
                lastCardMaterialTuning != tuning
            )
        // 多行模式下卡片本体隐藏,但背景虚化还要复用材质自动压暗的参数/采样间隔。
        val tuningChanged = lastCardMaterialTuning != tuning
        if (!styleChanged && !appearanceChanged && !tuningChanged) return
        HookLogger.w(
            "LyricCard",
            "apply style=$style material=$material hdr=$hdrHighlight strength=$materialAlpha " +
                "alpha=$alpha color=$color tuning=$tuning"
        )
        lastCardBackgroundStyle = style
        lastCardAlpha = alpha
        lastCardColor = color
        lastCardMaterial = material
        lastCardHdrHighlight = hdrHighlight
        lastCardMaterialAlpha = materialAlpha
        lastCardMaterialTuning = tuning
        sceneCard?.background = null
        cardBackgroundView?.let { view ->
            view.setCardEnabled(enabled)
            view.setDarkenTuning(tuning)
            if (enabled) {
                view.setCardAppearance(
                    alpha,
                    color,
                    material,
                    hdrHighlight,
                    materialAlpha,
                    tuning
                )
            }
        }
    }

    private fun observeLayouts(controller: Any, root: ViewGroup, host: FrameLayout) {
        setNotificationMotionView(null)
        observedViews.clear()
        observedViews += root
        observedViews += host
        val injector = readField(controller, "keyguardClockInjector")
        (readField(injector, "keyguardClockView") as? View)?.let(observedViews::add)
        (readField(controller, "notificationStackScrollLayout") as? ViewGroup)?.let {
            observedViews += it
            setNotificationMotionView(it)
        }
        observedViews.distinct().forEach { it.addOnLayoutChangeListener(layoutChangeListener) }
    }

    private fun setNotificationMotionView(view: ViewGroup?) {
        notificationMotionView.get()?.viewTreeObserver?.takeIf { it.isAlive }
            ?.removeOnPreDrawListener(notificationPreDrawListener)
        notificationMotionView = WeakReference(view)
        notificationMotionTracker.clear()
        view?.viewTreeObserver?.takeIf { it.isAlive }
            ?.addOnPreDrawListener(notificationPreDrawListener)
    }

    private fun shouldSampleNotificationMotion(): Boolean {
        val snapshot = latestSnapshot ?: return false
        val notification = notificationMotionView.get() ?: return false
        return isSceneActive() && canRenderLockscreen(snapshot) &&
            (notification.childCount > 0 || lastNotificationBounds != null) &&
            notification.isAttachedToWindow && notification.windowVisibility == View.VISIBLE
    }

    private fun notificationMotionFingerprint(notification: ViewGroup): Long {
        var hash = 0xcbf29ce484222325uL.toLong()
        hash = mixMotionFingerprint(hash, notification.visibility)
        hash = mixMotionFingerprint(hash, if (notification.isShown) 1 else 0)
        hash = mixMotionFingerprint(hash, notification.alpha.toBits())
        hash = mixMotionFingerprint(hash, notification.transitionAlpha.toBits())
        hash = mixMotionFingerprint(hash, notification.translationX.toBits())
        hash = mixMotionFingerprint(hash, notification.translationY.toBits())
        hash = mixMotionFingerprint(hash, notification.scrollX)
        hash = mixMotionFingerprint(hash, notification.scrollY)
        hash = mixMotionFingerprint(hash, notification.width)
        hash = mixMotionFingerprint(hash, notification.height)
        hash = mixClipBounds(hash, notification)
        hash = mixMotionFingerprint(hash, notification.childCount)
        for (index in 0 until notification.childCount) {
            val child = notification.getChildAt(index)
            val methods = notificationMotionMethods.get(child.javaClass)
            if (methods.contentClassName == null) continue
            hash = mixMotionFingerprint(hash, System.identityHashCode(child))
            hash = mixMotionFingerprint(hash, child.visibility)
            hash = mixMotionFingerprint(hash, if (child.isShown) 1 else 0)
            hash = mixMotionFingerprint(hash, child.alpha.toBits())
            hash = mixMotionFingerprint(hash, child.transitionAlpha.toBits())
            hash = mixMotionFingerprint(hash, child.x.toBits())
            hash = mixMotionFingerprint(hash, child.y.toBits())
            hash = mixMotionFingerprint(hash, child.width)
            hash = mixMotionFingerprint(hash, child.height)
            hash = mixClipBounds(hash, child)
            hash = mixMotionFingerprint(hash, invokeMotionInt(methods.actualHeight, child))
            hash = mixMotionFingerprint(hash, invokeMotionInt(methods.clipTopAmount, child))
            hash = mixMotionFingerprint(hash, invokeMotionInt(methods.clipBottomAmount, child))
        }
        return hash
    }

    private fun mixClipBounds(initial: Long, view: View): Long {
        var hash = initial
        val clipped = view.getClipBounds(motionClipRect)
        hash = mixMotionFingerprint(hash, if (clipped) 1 else 0)
        if (clipped) {
            hash = mixMotionFingerprint(hash, motionClipRect.left)
            hash = mixMotionFingerprint(hash, motionClipRect.top)
            hash = mixMotionFingerprint(hash, motionClipRect.right)
            hash = mixMotionFingerprint(hash, motionClipRect.bottom)
        }
        return hash
    }

    private fun mixMotionFingerprint(hash: Long, value: Int): Long =
        (hash xor value.toLong()) * 0x100000001b3L

    private fun publicNoArgMethod(type: Class<*>, name: String): Method? = runCatching {
        type.getMethod(name).apply { isAccessible = true }
    }.getOrNull()

    private fun invokeMotionInt(method: Method?, owner: Any): Int = try {
        (method?.invoke(owner) as? Number)?.toInt() ?: -1
    } catch (_: Exception) {
        -1
    }

    private fun hideSurface() {
        MediaCardLyricEmbedController.release()
        surface?.keepScreenOn = false
        surface?.visibility = View.GONE
        sceneCard?.visibility = View.GONE
        lastFocusRowCount = 0
        lyricCanvas?.stop()
        progressView?.stop()
        progressView?.visibility = View.GONE
        lyricCanvas?.visibility = View.GONE
        lastRenderContent = null
    }

    private fun detachCurrent() {
        attachmentGeneration++
        MediaCardLyricEmbedController.release()
        // 卸载/换宿主时清掉交接隐藏态:unregisterSurface 对未注册实例会提前返回,
        // 不能指望它兜底复位,避免下一张画布一直 INVISIBLE。
        MediaCardLyricEmbedController.setHandoffActive(false, reverse = false)
        cancelPendingRefresh()
        setNotificationMotionView(null)
        clearReverseAnchorGate()
        cancelFreshnessExpiry()
        LinkageTransitionCoordinator.unregisterSurface(this)
        SystemUiLyricProjectionRuntime.projection.detach(this)
        observedViews.distinct().forEach { it.removeOnLayoutChangeListener(layoutChangeListener) }
        observedViews.clear()
        lyricCanvas?.setContentBoundsChangedListener(null)
        lyricCanvas?.stop()
        stackView?.stop()
        clearCapsuleEdgeProgress()
        HmcMain.onIslandLayoutChanged = null
        stickyFocusRows.clear()
        lastFocusRowCount = 0
        ClockCollapseHook.restore()
        progressView?.stop()
        surface?.keepScreenOn = false
        surface?.let { directSurface ->
            (directSurface.parent as? ViewGroup)?.removeView(directSurface)
        }
        surface = null
        sceneCard = null
        cardBackgroundView = null
        lyricCanvas = null
        stackView = null
        lyricBlurView = null
        clockBlurView?.let { blur ->
            blur.setMode("off")
            (blur.parent as? ViewGroup)?.removeView(blur)
        }
        clockBlurView = null
        progressView = null
        latestSnapshot = null
        lastVisibleSnapshot = null
        lastPresentationVisible = false
        retainedMediaSnapshot = null
        retentionAnchor = null
        stockMediaPlayerObserved = false
        cancelPauseLingerExpiry()
        customization = null
        runtimeProfile = null
        lastRenderedProfile = null
        lastRenderContent = null
        layoutDiagnostic = "not-computed"
        lastVisibilityDiagnostic = null
        lastVisibilityStateKey = null
        lastVisibilityDiagnosticAt = 0L
        lastNotificationBounds = null
        lastNotificationTrace = null
        lastNotificationTraceAt = 0L
        lastCardBackgroundStyle = null
        lastCardAlpha = -1
        lastCardColor = null
        lastCardMaterial = null
        lastCardHdrHighlight = null
        lastCardMaterialAlpha = null
        lastCardMaterialTuning = null
        sceneRole = LinkageSceneRole.INACTIVE
        handoffActive = false
        transitionFailedHidden = false
        settledRectTracker.clear()
        reverseExpectedRect = null
        lastStableNotificationObstacleTop = -1
        controllerRef.clear()
        rootRef.clear()
        hostRef.clear()
        SurfaceAlignmentAnchor.clearLockscreenActiveLine()
    }

    /** The view that currently owns the lyric scene: the multi-line stack or the single card. */
    private fun activeSceneView(): View? {
        val profile = lastRenderedProfile ?: currentLockscreenProfile()
        if (profile.embedInMediaCard && !profile.multiLineLyrics) {
            // 内嵌样式只认挂在卡上的内嵌画布。画布已释放/未挂载时返回 null 让目标重试,
            // 绝不回落独立 sceneCard(它在内嵌样式下不参与布局,位置是错的)。
            return MediaCardLyricEmbedController.currentCanvas()
        }
        return if (profile.multiLineLyrics) stackView else sceneCard
    }

    override fun transitionRectInWindow(): TransitionRect? =
        if (reverseAnchorGateActive) null else transitionRectInWindow(activeSceneView())

    override fun isTransitionTargetReady(): Boolean = !reverseAnchorGateActive

    override fun presentationRectInWindow(): TransitionRect? =
        presentationRectInWindow(activeSceneView())

    override fun setSceneRole(role: LinkageSceneRole) {
        if (sceneRole == role) return
        sceneRole = role
        val active = isSceneActive()
        lyricCanvas?.setSceneActive(active)
        progressView?.setSceneActive(active)
        if (active) requestRefresh() else hideSurface()
    }

    override fun setHandoffActive(active: Boolean) {
        handoffActive = active
        lyricCanvas?.setHandoffActive(active)
        val reverse = active && sceneRole == LinkageSceneRole.TRANSITION_TARGET
        // 内嵌画布同样进出交接态:灭屏时作源隐藏活动行;亮屏时作目标整张压 INVISIBLE
        // (保持布局供采集目标几何/字形),交接落地后再恢复。
        MediaCardLyricEmbedController.setHandoffActive(active, reverse = reverse)
        if (reverse) {
            stackView?.settleForHandoff()
            reverseExpectedRect = settledRectTracker.settledRect(SystemClock.elapsedRealtime())
            reverseAnchorGateActive = true
            reverseAnchorGate.start(SystemClock.elapsedRealtime(), reverseExpectedRect)
            surface?.alpha = 0f
            surface?.visibility = View.INVISIBLE
            sceneCard?.visibility = View.INVISIBLE
            lyricCanvas?.visibility = View.INVISIBLE
            mainHandler.removeCallbacks(reverseAnchorProbe)
            mainHandler.post(reverseAnchorProbe)
        } else {
            if (active && sceneRole == LinkageSceneRole.TRANSITION_SOURCE) {
                settledRectTracker.settledRect(SystemClock.elapsedRealtime())
            }
            clearReverseAnchorGate()
        }
    }

    override fun animateFrom(
        source: TransitionRect?,
        fadeIn: Boolean,
        preserveAlpha: Boolean,
        durationMs: Long,
        token: Long,
        onComplete: (Long) -> Unit
    ) {
        surface?.let { if (it.alpha != 1f) it.alpha = 1f }
        animateLinkageView(
            view = sceneCard,
            source = source,
            fadeIn = true,
            preserveAlpha = preserveAlpha,
            durationMs = durationMs,
            token = token,
            onComplete = onComplete,
            additionalStartTranslationY = if (preserveAlpha) {
                LOCKSCREEN_ENTRY_SLIDE_DP * (sceneCard?.resources?.displayMetrics?.density ?: 1f)
            } else {
                0f
            },
            initialAlpha = 0f
        )
    }

    override fun fadeOut(durationMs: Long) {
        fadeOutLinkageView(surface, durationMs)
    }

    override fun fadeIn(durationMs: Long, token: Long, onComplete: (Long) -> Unit) {
        fadeInLinkageView(surface, durationMs, token, onComplete)
    }

    private fun activeLineView(): View? {
        val profile = lastRenderedProfile ?: currentLockscreenProfile()
        // 内嵌样式:活动行在内嵌画布里(媒体卡内),过渡的源/目标几何、字形与快照都取它。
        // 画布不在(已释放/未挂载)时返回 null:独立 lyricCanvas 在内嵌样式下是隐藏且不
        // 参与布局的旧几何,回落到它会让飞行行从错误位置起飞(锁屏→AOD 起始位置错位)。
        if (profile.embedInMediaCard && !profile.multiLineLyrics) {
            return MediaCardLyricEmbedController.currentCanvas()
        }
        return if (profile.multiLineLyrics) stackView else lyricCanvas
    }

    override fun captureActiveLineSnapshot(): LinkageLineSnapshot? {
        val view = activeLineView() ?: return null
        // 换行(退场/位移/入场)途中的绘制位置带位移/缩放,而 activeLineBoundsInView 取的是
        // 目标布局几何:先落定过渡再裁图,否则睡眠交接的源行/休眠 hold 会从错位处起飞。
        (view as? AodLyricCanvasView)?.settleLineTransitionNow()
        val bounds = when (view) {
            is HmcLyricStackView -> view.activeLineBoundsInView()
            is AodLyricCanvasView -> view.activeLineBoundsInView()
            else -> null
        } ?: return null
        return captureViewRect(view, bounds)
    }

    override fun activeLineCount(): Int {
        val view = activeLineView() ?: return 0
        return when (view) {
            is HmcLyricStackView -> view.activeLineCount()
            is AodLyricCanvasView -> view.activeLineCount()
            else -> 0
        }
    }

    override fun isActiveLineSettled(): Boolean {
        val view = activeLineView() ?: return false
        return view !is HmcLyricStackView || view.isActiveLineSettled()
    }

    override fun activeLineGlyphsOnScreen(): List<LinkageGlyphOnScreen>? {
        val view = activeLineView() ?: return null
        (view as? AodLyricCanvasView)?.settleLineTransitionNow()
        val local = when (view) {
            is HmcLyricStackView -> view.activeLineGlyphsInView()
            is AodLyricCanvasView -> view.activeLineGlyphsInView()
            else -> null
        } ?: return null
        val result = ArrayList<LinkageGlyphOnScreen>(local.size)
        for (glyph in local) {
            val rect = viewRectOnScreen(view, glyph.rect) ?: return null
            result += LinkageGlyphOnScreen(glyph.char, rect)
        }
        return result
    }

    override fun activeLineRectOnScreen(): TransitionRect? {
        // The handoff overlay starts while the destination surface is still held invisible
        // behind the reverse-anchor gate; the stack keeps a valid laid-out geometry, so do not
        // reject hidden surfaces here or wake transitions wait ~300ms before showing the line.
        val view = activeLineView() ?: return null
        (view as? AodLyricCanvasView)?.settleLineTransitionNow()
        val bounds = when (view) {
            is HmcLyricStackView -> view.activeLineBoundsInView()
            is AodLyricCanvasView -> view.activeLineBoundsInView()
            else -> null
        } ?: return null
        return viewRectOnScreen(view, bounds)
    }

    override fun overlayHost(): ViewGroup? = rootRef.get() ?: hostRef.get()

    override fun isPresentationVisible(): Boolean = lastPresentationVisible

    /** Keep AOD's align-to-lockscreen target on the row that is actually being sung. */
    private fun publishActiveLineAnchor() {
        val view = activeLineView() ?: return
        val bounds = when (view) {
            is HmcLyricStackView -> view.activeLineBoundsInView()
            is AodLyricCanvasView -> view.activeLineBoundsInView()
            else -> null
        } ?: return
        SurfaceAlignmentAnchor.updateLockscreenActiveLine(viewRectOnScreen(view, bounds))
    }

    override fun resetTransition() {
        clearReverseAnchorGate()
        transitionFailedHidden = false
        MediaCardLyricEmbedController.setHandoffActive(false, reverse = false)
        resetLinkageView(surface)
        resetLinkageView(sceneCard)
        resetLinkageView(lyricCanvas)
        resetLinkageView(cardBackgroundView)
        resetLinkageView(progressView)
    }

    override fun hideForFailedTransition() {
        transitionFailedHidden = true
        hideSurface()
    }

    override fun applyTransitionSnapshot(snapshot: LyricSnapshot) {
        onLyricSnapshot(snapshot)
        // Coordinator samples the destination active-line geometry/glyphs immediately after
        // this call, before refreshCurrent's visible-frame layout runs. Push the frozen
        // snapshot into the stack/canvas synchronously or the overlay target still has the
        // previous line's layout and the handoff lands on the wrong row.
        val profile = currentLockscreenProfile()
        if (profile.multiLineLyrics) {
            stackView?.let { stack ->
                // refreshCurrent will reposition the stack once the surface becomes visible.
                // Do the same sizing/layout now so the overlay destination boxes match the
                // real stack (otherwise the glyph animation runs against stale rows/width
                // and live-refresh rejects the shifted rect, freezing the karaoke progress).
                positionStackForHandoff(profile)
                stack.setSnapshot(snapshot, profile)
                stack.settleForHandoff()
                stack.invalidate()
            }
        } else {
            // 内嵌样式:冻结快照同步推进内嵌画布(目标字形几何按它算),再推独立画布兜底。
            if (profile.embedInMediaCard) {
                MediaCardLyricEmbedController.applyTransitionSnapshot(snapshot, profile)
            }
            lyricCanvas?.setContent(snapshot.toAodCanvasContent(profile, duet = true))
        }
    }

    private fun positionStackForHandoff(profile: CompiledSurfaceProfile) {
        if (!profile.multiLineLyrics) return
        val stack = stackView ?: return
        val controller = controllerRef.get() ?: return
        val host = hostRef.get() ?: return
        val container = surface ?: return
        positionStack(controller, host, container, stack)
        val lp = stack.layoutParams as? FrameLayout.LayoutParams ?: return
        val width = lp.width.coerceAtLeast(1)
        val height = lp.height.coerceAtLeast(1)
        stack.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        val left = lp.leftMargin
        val top = lp.topMargin
        stack.layout(left, top, left + width, top + height)
    }

    private fun lockscreenProfile() =
        customization?.profiles?.get(SceneCompiler.SURFACE_LOCKSCREEN)

    private fun currentLockscreenProfile(): CompiledSurfaceProfile =
        lockscreenProfile() ?: DEFAULT_LOCKSCREEN_PROFILE

    private var lastRenderProbeKey = ""

    /**
     * 诊断探针(配置下发排查):与 AodSurfaceController 同款,记录锁屏渲染时实际
     * 读到的 profile 档位与快照档位,只在值变化时留痕。
     */
    private fun logRenderProfileProbe(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        val key = "custNull=${customization == null} rtNull=${runtimeProfile == null} " +
            "profileAnim=${profile.animation} profileGlow=${profile.glow} " +
            "snapAnim=${snapshot.animationMode} snapGlow=${snapshot.glowMode} " +
            "hmc=${profile.multiLineLyrics}/${profile.clockCollapse}/${profile.musicIsland}/" +
            "${profile.stackedCapsule}/${profile.islandGestures}/${profile.mediaCardTitleTap}"
        if (key == lastRenderProbeKey) return
        lastRenderProbeKey = key
        HookLogger.w(TAG, "Render profile probe: $key")
    }

    private fun isSceneActive(): Boolean = sceneRole != LinkageSceneRole.INACTIVE

    private fun canRenderLockscreen(
        snapshot: LyricSnapshot,
        allowExpired: Boolean = false
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        val effective = if (allowExpired) snapshot.copy(updatedAtElapsedMs = now) else snapshot
        val active = isSceneActive()
        val profileEnabled = lockscreenProfile()?.enabled != false
        val result = active && shouldRenderLockscreenSnapshot(
            effective,
            profileEnabled = profileEnabled,
            transitionFailed = transitionFailedHidden,
            nowElapsedMs = now
        )
        if (!result) {
            val freshMs = if (effective.playbackActive) LOCKSCREEN_PLAYBACK_FRESH_MS
            else LYRIC_SNAPSHOT_FRESH_MS
            val why = "active=$active vis=${effective.visible} " +
                "auth=${effective.isAuthorizedForPresentation()} " +
                "lock=${effective.lockscreenEnabled} profile=$profileEnabled " +
                "failed=${transitionFailedHidden} " +
                "demo=${effective.metadata.startsWith("AOD DEMO")} " +
                "age=${now - effective.updatedAtElapsedMs}/$freshMs " +
                "play=${effective.playbackActive} title='${effective.title.take(12)}'"
            if (why != lastEligibilityLog) {
                lastEligibilityLog = why
                HookLogger.w(TAG, "Lyric eligibility $why")
            }
        }
        return result
    }

    /**
     * A snapshot may stand for the island only when it still names the track: a title or a
     * picture. The producer's pause/transport edge can arrive with the metadata blanked or the
     * artwork dropped, and taking it replaced the pill's cover and title with nothing (2026-11-25).
     */
    private fun isIslandTrack(snapshot: LyricSnapshot): Boolean =
        snapshot.title.isNotBlank() || snapshot.artworkKey.isNotBlank()

    private fun hasStockMediaPlayer(controller: Any?): Boolean {
        controller ?: return false
        if (!readBoolean(controller, "hasNotification", false)) return false
        val notification = readField(controller, "notificationStackScrollLayout") as? ViewGroup
            ?: return false
        for (index in 0 until notification.childCount) {
            val child = notification.getChildAt(index)
            if (notificationContentClassName(child)?.substringAfterLast('.') ==
                "MiuiMediaHeaderView" && child.visibility != View.GONE
            ) return true
        }
        return false
    }

    private fun isStockMediaPlayerVisible(controller: Any?): Boolean {
        controller ?: return false
        if (!readBoolean(controller, "hasNotification", false)) return false
        val notification = readField(controller, "notificationStackScrollLayout") as? ViewGroup
            ?: return false
        for (index in 0 until notification.childCount) {
            val child = notification.getChildAt(index)
            if (notificationContentClassName(child)?.substringAfterLast('.') ==
                "MiuiMediaHeaderView" && child.visibility == View.VISIBLE &&
                child.alpha > MIN_VISIBLE_ALPHA
            ) return true
        }
        return false
    }

    private fun scheduleFreshnessExpiry(snapshot: LyricSnapshot) {
        cancelFreshnessExpiry()
        if (!snapshot.visible) return
        freshnessGeneration = attachmentGeneration
        val freshMs = if (snapshot.playbackActive) LOCKSCREEN_PLAYBACK_FRESH_MS
        else LYRIC_SNAPSHOT_FRESH_MS
        val delay = (snapshot.updatedAtElapsedMs + freshMs -
            SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 1L
        mainHandler.postDelayed(freshnessExpiry, delay)
    }

    private fun cancelFreshnessExpiry() {
        freshnessGeneration = -1L
        mainHandler.removeCallbacks(freshnessExpiry)
    }

    private fun clearReverseAnchorGate() {
        reverseAnchorGateActive = false
        reverseAnchorGate.clear()
        reverseExpectedRect = null
        mainHandler.removeCallbacks(reverseAnchorProbe)
    }

    private fun findHost(controller: Any, root: ViewGroup): FrameLayout? {
        (readField(controller, "keyguardTranslationInfo") as? FrameLayout)?.let { return it }
        val id = root.resources.getIdentifier(
            "keyguard_translation_info",
            "id",
            "com.android.systemui"
        )
        return root.findViewById(id)
    }

    private fun readField(owner: Any?, name: String): Any? = runCatching {
        owner ?: return null
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    }.getOrNull()

    private fun readHierarchyField(owner: Any?, name: String): Any? {
        owner ?: return null
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            val currentType = type
            val value = runCatching {
                currentType.getDeclaredField(name).apply { isAccessible = true }.get(owner)
            }.getOrNull()
            if (value != null) return value
            type = currentType.superclass
        }
        return null
    }

    private fun invokePublicNoArgInt(owner: Any?, name: String): Int = runCatching {
        owner ?: return -1
        (owner.javaClass.getMethod(name).invoke(owner) as? Number)?.toInt() ?: -1
    }.getOrDefault(-1)

    /**
     * The notification centre is actually pulled down. `NotificationPanelViewController.isExpanded()`
     * is true on the lock screen too (the shade is the current surface), so it can only mean
     * "the panel is up at all": every guard read it as "shade open" and the lock screen lost its
     * islands. QS's own expanded flag flips only on a pull (2026-11-30).
     */
    private fun panelIsExpanded(controller: Any?): Boolean {
        if (controller == null) return false
        if (lastPanelProbe.isEmpty()) {
            val expandFields = controller.javaClass.declaredFields
                .map { it.name }
                .filter { it.contains("expand", ignoreCase = true) }
                .take(12)
            HookLogger.w(
                TAG,
                "panel controller class=${controller.javaClass.name} " +
                    "expandFields=$expandFields"
            )
        }
        val fraction = (readHierarchyField(controller, "mExpandedFraction") as? Number)?.toFloat()
        val qs = readField(controller, "quickSettingsControllerImpl")
        val qsExpanded = qs?.let {
            runCatching { it.javaClass.getMethod("getExpanded").invoke(it) as? Boolean }.getOrNull()
        } ?: false
        val barState = readHierarchyField(controller, "mBarState")
            ?: readHierarchyField(controller, "barState")
        val bucket = when {
            fraction == null -> "?"
            fraction < 0.01f -> "0"
            fraction > 0.99f -> "1"
            else -> "mid"
        }
        val probe = "fraction=$bucket qs=$qsExpanded bar=$barState"
        if (probe != lastPanelProbe) {
            lastPanelProbe = probe
            HookLogger.w(TAG, "panel probe $probe")
        }
        return qsExpanded
    }

    private fun readBoolean(owner: Any, name: String, fallback: Boolean): Boolean =
        (readField(owner, name) as? Boolean) ?: fallback

    /**
     * 字段缺失与方法式属性(如 Kotlin 的 `isDefaultTheme`)要区分开:前者返回 null,
     * 后者按 `isDefaultTheme()`/`getIsDefaultTheme()` 取值。缺失时由调用方决定兜底,
     * 不再把「探针没读到」误判成「非默认主题」。
     */
    private fun readBooleanOrNull(owner: Any, name: String): Boolean? {
        (readField(owner, name) as? Boolean)?.let { return it }
        val methodNames = listOf(
            name,
            "get" + name.replaceFirstChar { it.uppercase() }
        )
        for (methodName in methodNames) {
            runCatching {
                owner.javaClass.getMethod(methodName).invoke(owner) as? Boolean
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun readFloat(owner: Any, name: String, fallback: Float): Float =
        (readField(owner, name) as? Number)?.toFloat() ?: fallback

    private fun isSecurityOrEditorObscured(controller: Any): Boolean {
        val editorState = readField(controller, "editorState")?.toString()
        val keyguardStateController = readField(controller, "keyguardStateController")
        val quickSettingsController = readField(controller, "quickSettingsControllerImpl")
        return readBoolean(controller, "keyguardBouncerShowing", false) ||
            readFloat(controller, "keyguardBouncerFraction", 0f) > 0.01f ||
            isEditorActivelyObscuring(editorState) ||
            (readField(keyguardStateController, "mKeyguardGoingAway") as? Boolean) == true ||
            invokeNoArgBoolean(quickSettingsController, "getExpanded", false)
    }

    /**
     * editorState may be an enum name, an int ordinal, or absent. Only explicitly recognized
     * editing/dragging states obscure playback; numeric ordinals and unknown values fail open so
     * a type mismatch never hides lyrics during normal lockscreen use.
     */
    private fun isEditorActivelyObscuring(editorState: String?): Boolean {
        val state = editorState?.uppercase() ?: return false
        if (state in setOf("IDLE", "IDEL", "0", "NULL", "")) return false
        return state.contains("EDIT") || state.contains("DRAG")
    }

    private fun invokeNoArgInt(owner: Any?, name: String): Int = runCatching {
        owner ?: return 0
        (owner.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(owner) as? Number)
            ?.toInt() ?: 0
    }.getOrDefault(0)

    private fun invokeNoArgBoolean(owner: Any?, name: String, fallback: Boolean): Boolean =
        runCatching {
            owner ?: return fallback
            owner.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(owner) as? Boolean
                ?: fallback
        }.getOrDefault(fallback)

    private fun minWidth(view: View): Int =
        (MIN_WIDTH_DP * view.resources.displayMetrics.density).roundToInt()

    private fun minHeight(view: View): Int =
        (MIN_HEIGHT_DP * view.resources.displayMetrics.density).roundToInt()

    private val DEFAULT_LOCKSCREEN_PROFILE =
        SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
}
