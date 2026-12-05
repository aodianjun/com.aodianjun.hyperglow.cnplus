package com.eza.hyperglow.root.lockscreen

import com.eza.hyperglow.hmc.HmcMain
import com.eza.hyperglow.hmc.LockIslands
import com.eza.hyperglow.hmc.MiniPlayerRuntime

import android.content.Context
import android.graphics.Rect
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
import com.eza.hyperglow.root.transition.presentationRectInWindow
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
 * The ported HyperMusicCover island runtime (hmc/LockIslands + MiniPlayerRuntime) owns the
 * lock-screen islands. The old simplified capsule/controller stays compiled but is not created,
 * so only one island row exists (2026-11-30).
 */
internal const val HMC_ISLAND_BACKEND = true

internal object LockscreenSurfaceController : SystemUiLyricSubscriber, LinkageSurface {
    private const val TAG = "LockscreenSurface"
    private const val FOCUS_FLAG_FIELD = "focusNotificationWithinInflatedView"
    private const val FOCUS_SYNC_INTERVAL_MS = 100L
    private const val OEM_NUM_LOOKUP_INTERVAL_MS = 500L
    private const val SURFACE_TAG = "hyper_aod_lyrics_lockscreen_surface"
    /** The notification row's icon picture, by the ids SystemUI gives it. */
    private val ICON_VIEW_IDS = arrayOf("icon", "app_icon", "notification_icon")
    /** Island arrangement changes, HMC's island swipe: 50dp or a 1200dp/s fling commits. */
    private const val SWIPE_COMMIT_DP = 50f
    private const val SWIPE_FLING_DP = 1200f
    private const val ROW_MOTION_MS = 240L
    /** Don't re-fold the pile faster than this; the stack's own state animation needs room. */
    private const val PILE_FOLD_INTERVAL_MS = 700L
    /** Let the stack settle after a list pull before judging whether LIST was reached. */
    private const val LIST_OPEN_SETTLE_MS = 1200L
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
    /** 音乐岛胶囊;同一 profile 开关下显示,叠在 surface 顶部。 */
    private var islandView: HmcMiniPlayerView? = null
    private var noteCapsule: HmcNotificationCapsuleView? = null
    private var focusCapsule: HmcNotificationCapsuleView? = null
    private var focusFolded = false
    private var lastFoldedCount = -1

    /** Ordinary (non-focus) rows in the stack; the count capsule's oracle when the theme
     *  has no OEM "N 个通知" line (magazine themes remove it). */
    private var lastOrdinaryCount = 0
    /** The newest folded notification's app icon; HMC's small island shows the app's picture. */
    private var lastIslandIcon: android.graphics.drawable.Drawable? = null
    /** The newest ordinary notification's title, for the big notification island (HMC shows
     *  the notification itself there, not "N 个通知"). */
    private var lastOrdinaryTitle = ""
    private var lastNoteLabel = ""
    private val islandIconCache =
        HashMap<String, android.graphics.drawable.Drawable?>()
    private val entryFieldCache =
        java.util.concurrent.ConcurrentHashMap<Class<*>, FocusFieldRef>()
    private val entryAltFieldCache =
        java.util.concurrent.ConcurrentHashMap<Class<*>, FocusFieldRef>()
    private val sbnFieldCache =
        java.util.concurrent.ConcurrentHashMap<Class<*>, FocusFieldRef>()
    private var loggedIconMiss = false
    /** Child count of the stack when it was last folded; a change means new rows to fold. */
    private var lastFoldChildCount = -1
    private val focusRowsLive = ArrayList<View>()
    private var oemNumStateRef: WeakReference<View>? = null
    private var oemNumStateHidden = false
    private val hiddenFocusRows = ArrayList<WeakReference<View>>()
    /** The rows' own transitionAlpha before the fold zeroed it (restored on unfold). */
    private val hiddenRowTransitionAlpha = java.util.WeakHashMap<View, Float>()
    private var lastFocusFoldKey = ""
    private var lastFocusCapsuleKey = ""
    private var islandController: MediaIslandController? = null
    private var lastIslandPlacement = ""
    private var lastNotificationBottomPx = 0
    private var progressView: MediaProgressView? = null
    private var latestSnapshot: LyricSnapshot? = null
    /**
     * The pill's own copy of the track: lyrics come and go with pause/tail release, but the
     * media island stays as long as the player is there - HMC's mini player does not fold
     * back into the stock card when the song pauses.
     */
    private var islandSnapshot: LyricSnapshot? = null
    private var lastIslandAvailableLog = false
    private var lastIslandInteractive = false
    /** Last sane row edges, kept while a shortcut is missing (pulled to its app, animating). */
    private var lastLeftLimit = -1f
    private var lastRightLimit = -1f
    private var lastPlaybackSyncAt = 0L
    /** The session's last known play state for the island's track; null = unknown/other app. */
    private var sessionPlaying: Boolean? = null
    private var lastIslandTrackLog = ""
    private var lastMediaViewsLog = ""
    private var lastEligibilityLog = ""
    /** The notification island was pulled up into the OEM list; independent of the media card. */
    private var notesExpanded = false
    private var notesExpandedAt = 0L
    /** The OEM keyguard default state we last held (NUMBER/LIST); null = setting's own. */
    private var lastFoldDefault: String? = null
    private var lastPileFoldAt = 0L
    private var lastFoldAllowed: Boolean? = null
    private var lastPanelOpen = false
    private var lastPanelProbe = ""
    /** The media card is expanded: the row shows only the notification island. */
    private var rowCardOut = false
    private var lastVisibleSnapshot: LyricSnapshot? = null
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
            requestRefresh()
            return
        }
        latestSnapshot = null
        lastVisibleSnapshot = null
        retainedMediaSnapshot = null
        retentionAnchor = null
        islandSnapshot = null
        sessionPlaying = null
        cancelPauseLingerExpiry()
        customization = null
        runtimeProfile = null
        lastRenderedProfile = null
        cancelFreshnessExpiry()
        lyricCanvas?.setPlaybackActive(false)
        lyricCanvas?.clearSpectrum()
        hideSurface()
    }

    override fun onLyricProjectionStale() {
        latestSnapshot = null
        lastVisibleSnapshot = null
        retainedMediaSnapshot = null
        retentionAnchor = null
        cancelPauseLingerExpiry()
        cancelFreshnessExpiry()
        lyricCanvas?.setPlaybackActive(false)
        lyricCanvas?.clearSpectrum()
        // Stale lyics are not a dead player: the island stays and the lyrics just stop.
        if (islandSnapshot != null && mediaSessionStillOn(islandSnapshot)) {
            requestRefresh()
            return
        }
        islandSnapshot = null
        sessionPlaying = null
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

    /** The session's play/pause for the island's track; null when another app owns the session. */
    private fun sessionPlaybackFor(snapshot: LyricSnapshot): Boolean? {
        val context = hostRef.get()?.context ?: return null
        val controller = activeMediaController(context) ?: return null
        val title = runCatching {
            controller.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
        }.getOrNull().orEmpty()
        if (title.isBlank()) return null
        val track = snapshot.title
        if (track.isBlank()) return null
        if (title != track && !title.contains(track) && !track.contains(title)) return null
        return controller.playbackState?.state == PlaybackState.STATE_PLAYING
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
        // 诊断留痕:与 AodSurfaceController 同款,确认锁屏控制器收到配置及收到的档位。
        HookLogger.w(
            TAG,
            "Customization received: lockEnabled=${receivedLock?.enabled} " +
                "lockAnim=${receivedLock?.animation} " +
                "lockGlow=${receivedLock?.glow} " +
                "lockHmc=${receivedLock?.multiLineLyrics}/${receivedLock?.clockCollapse}/" +
                "${receivedLock?.musicIsland}/${receivedLock?.islandGestures}/" +
                "${receivedLock?.mediaCardTitleTap} rtNull=${runtimeProfile == null}"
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
        val baseVisible = eligibleSnapshot != null && shouldShowLockscreen(visibilityInputs)
            // 无歌词内容(纯音乐标记行或真无歌词) RESTORE_DEFAULT(per-surface):本面「交还
            // 系统默认」——不显示 CN+ 歌词卡片(含卡片背景/进度条),整块交还系统锁屏默认内容。
            // 纯音乐识别接管例外:本面改画配置文本(有内容可画),不交还。
            && !(eligibleSnapshot != null && (shouldReleaseStockForNoContent(
                pureMusic = eligibleSnapshot.pureMusic,
                noLyrics = eligibleSnapshot.noLyrics,
                noLyricsBehavior = lockscreenProfile.noLyricsBehavior,
                pureMusicTextOverride = eligibleSnapshot.pureMusic &&
                    lockscreenProfile.pureMusicDisplay
            ) || shouldReleaseStockForTailTimeout(
                tailActive = tailActive,
                tailTimeoutBehavior = lockscreenProfile.tailTimeoutBehavior
            )))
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
        // Count the rows before islandAvailable reads them: sync used to run after, so a
        // notification-only lock screen saw 0/0 on the frame the rows arrived and, with no
        // lyric motion to schedule another pass, never brought the capsule up (2026-11-29).
        // Internally throttled to keep reflection off the animation frames; the rows belong
        // to the OEM stack, which the shade shares - only read them while the lock screen is up.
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
        val foldAllowed = visibilityInputs.keyguardShowing &&
            !visibilityInputs.bouncerShowing &&
            host.display?.state == Display.STATE_ON &&
            // The keyguard and the shade share one stack: folding (or hiding) its rows
            // while the notification centre is open made them vanish there too.
            !panelOpen
        if (foldAllowed != lastFoldAllowed) {
            lastFoldAllowed = foldAllowed
            HookLogger.w(TAG, "fold allowed=$foldAllowed panelOpen=$panelOpen")
        }
        syncFocusNotificationFold(host, allowFold = foldAllowed)
        // The pill belongs to the player, not to the lyric block: a pause (or a lyric release
        // at the tail) must not take the island - or anything it did to the lock screen - down.
        // HMC's mini player stays while paused; only the projection going away ends it.
        // The lyric producer may not publish a pause edge (no lyrics, video apps); keep the
        // pill's play/pause icon on the session's own state, matched by title, at most twice a
        // second - MediaSessionManager is a binder call. The stored snapshot is corrected, not
        // the view: overwriting it only for drawing let the next pass put "playing" back.
        val nowPlayback = SystemClock.elapsedRealtime()
        if (nowPlayback - lastPlaybackSyncAt >= 500L) {
            lastPlaybackSyncAt = nowPlayback
            val probe = islandSnapshot?.takeIf(::isIslandTrack)
                ?: latestSnapshot?.takeIf(::isIslandTrack)
            sessionPlaying = probe?.let(::sessionPlaybackFor)
        }
        val islandTrack = latestSnapshot?.takeIf(::isIslandTrack)
            ?: snapshot?.takeIf(::isIslandTrack)
        if (islandTrack != null) {
            val playing = sessionPlaying
            var next = if (playing != null && islandTrack.playbackActive != playing) {
                islandTrack.copy(playbackActive = playing)
            } else {
                islandTrack
            }
            // A paused edge can drop the artwork while keeping the title; the pill must not go
            // blank. Same title = same track, so the previous cover still belongs to it.
            val previous = islandSnapshot
            if (next.artworkKey.isBlank() && previous != null &&
                previous.artworkKey.isNotBlank() && previous.title == next.title
            ) {
                next = next.copy(artworkKey = previous.artworkKey, artworkJpeg = previous.artworkJpeg)
            }
            islandSnapshot = next
            val sig = "title=${next.title.take(16)} artist=${next.artist.take(12)} " +
                "art=${next.artworkKey.take(8)} bytes=${next.artworkJpeg.size} " +
                "playing=${next.playbackActive}"
            if (sig != lastIslandTrackLog) {
                lastIslandTrackLog = sig
                HookLogger.w(TAG, "island track $sig")
            }
        }
        val islandProfile = layoutResult?.profile ?: currentLockscreenProfile()
        // HMC 运行时由 enableForModule 常开,用户关掉「胶囊」时必须把开关传过去,
        // 否则锁屏/状态栏的媒体胶囊与通知岛仍会出现,且 OEM 媒体卡被继续压着(2026-12-02)。
        MiniPlayerRuntime.setModuleWanted(islandProfile.musicIsland == true)
        val islandInteractive = visibilityInputs.keyguardShowing &&
            !visibilityInputs.bouncerShowing &&
            host.display?.state == Display.STATE_ON
        // One switch (胶囊) governs the whole capsule row: the media pill and the notification
        // capsule. A lock screen with notifications but no music still gets its capsule
        // (2026-11-27).
        val hasNotificationContent = lastFocusRowCount + lastOrdinaryCount > 0
        val islandAvailable = islandInteractive && islandProfile.musicIsland == true &&
            (islandSnapshot != null || hasNotificationContent)
        // Every lock-screen wake starts from the default arrangement (media pill + the
        // notification capsule on the right). A swap made in a previous session used to
        // persist and left the lock screen without the notification capsule, which read as
        // "where did it go" (2026-11-25).
        if (islandInteractive && !lastIslandInteractive) {
            rowState = IslandRowState(big = IslandSlot.MEDIA, split = true, smallOnRight = true)
            // A list left open when the screen went off must not keep the disc hidden on the
            // next wake ("上滑显示通知卡片怎么没了", 2026-11-25).
            notesExpanded = false
            lastRowFrame = null
            // The gxzw overlay windows are only hidden while the screen is interactive; the
            // config often lands during the AOD, so re-apply on the wake edge (2026-11-27).
            FingerprintHider.refresh()
        }
        lastIslandInteractive = islandInteractive
        // HMC's NumState.folding: while the island stands for the notifications, hold the OEM
        // keyguard default state at NUMBER in memory. SystemUI then folds the rows itself -
        // they stop taking layout room (focusNotifsHeight drops to the folded pile) and its
        // NumberStateStrategy puts the media card at the bottom (HMC measures 1700..2257 on
        // this screen). Alpha-hiding rows under a LIST-laid stack kept their full height, so
        // the stack pushed the card up and re-slotted it on every layout (2026-11-29).
        val foldDefault = when {
            notesExpanded -> "LIST"
            islandAvailable -> "NUMBER"
            else -> null
        }
        if (foldDefault != lastFoldDefault &&
            StackFold.setDefaultState(foldDefault, stack)
        ) {
            lastFoldDefault = foldDefault
        }
        val foldsToCount = islandAvailable && !notesExpanded
        StackFold.setFolding(foldsToCount, stack)
        if (foldsToCount && stack != null && StackFold.stateOf(stack) == "STACK" &&
            !StackFold.busy(stack)
        ) {
            // A wake can land on the pile before the default takes effect; the number state is
            // the island's resting form, as HMC's foldIfPiled does after showing the islands.
            val now = SystemClock.elapsedRealtime()
            if (now - lastPileFoldAt > PILE_FOLD_INTERVAL_MS) {
                lastPileFoldAt = now
                if (StackFold.foldToNumber(stack)) {
                    HookLogger.w(TAG, "pile folded to number")
                }
            }
        }
        // HMC's DateStatus.dropZen: while the row is up the OEM's 勿扰 mark is measured away.
        LockscreenDndHook.hideMark = islandAvailable
        if (islandAvailable != lastIslandAvailableLog) {
            lastIslandAvailableLog = islandAvailable
            HookLogger.w(
                TAG,
                "island available=$islandAvailable interactive=$islandInteractive " +
                    "switch=${islandProfile.musicIsland} snapshot=${islandSnapshot != null} " +
                    "present=$mediaPlayerPresent latestVisible=${latestSnapshot?.visible} " +
                    "playback=${latestSnapshot?.playbackActive}"
            )
        }
        // Focus notifications fold whenever the stack is folded to its count - with or
        // without the music capsule. The row counts above already belong to this frame.
        val islandCollapsedBefore = islandController?.collapsed
        islandController?.setCard(mediaCard)
        islandController?.setGesturesEnabled(islandProfile.islandGestures == true)
        islandController?.setAvailable(
            islandAvailable,
            startCollapsed = islandProfile.multiLineLyrics
        )

        // The reference layout keeps the big OEM clock while the lyric island is up; the clock
        // only gives way when the stock media card is expanded, or when the island is off.
        val islandCollapsed = islandController?.collapsed == true
        // The card and the lyrics are both content: HMC's card does not take the lyrics away.
        // layoutCanvas already places the block clear of the media header when the card is up
        // (islandReplacesCard is false then), so the surface can stay visible (2026-11-25).
        val cardExpanded = islandAvailable && islandProfile.musicIsland == true &&
            !islandCollapsed
        val lyricsVisible = visible
        // layoutCanvas ran before this state was applied: the fold/unfold changed whether the
        // OEM card anchors the lyric block. One more pass recomputes the placement.
        if (islandCollapsedBefore != null && islandCollapsedBefore != islandCollapsed) {
            mainHandler.post { requestRefresh() }
        }
        islandController?.setLyricsMode(
            islandAvailable && islandProfile.multiLineLyrics && lyricsVisible && !cardExpanded &&
                eligibleSnapshot != null
        )
        val wantClockCollapse = lyricsVisible && layoutResult?.profile?.clockCollapse == true &&
            !(layoutResult?.profile?.musicIsland == true && islandCollapsed)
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
        val islandNow = islandSnapshot
        if (islandAvailable) {
            if (islandNow != null) {
                islandView?.setSnapshot(islandNow, islandProfile)
            } else {
                // Notifications only: the media island has nothing to draw, the row is the
                // notification pill (positionIsland lays it out that way).
                islandView?.stop()
            }
            // The media card takes only the music island out of the row. The notification
            // capsule is independent and stays (HMC's other islands keep the row); the row is
            // laid out with the media hidden and the disc centred.
            rowCardOut = cardExpanded
            islandView?.let { positionIsland(host, host, it) }
        } else {
            rowCardOut = false
            islandView?.stop()
            rowDragging = false
            notesExpanded = false
            noteCapsule?.visibility = View.GONE
            focusCapsule?.visibility = View.GONE
            if (focusFolded) {
                focusFolded = false
                hideFocusRows(false)
            }
            lastOrdinaryCount = 0
            lastIslandIcon = null
            hideOemNumState(false)
        }
        // HMC's NumState.hideCount: the OEM "勿扰 | N 个通知" line is hidden while the island
        // stands for it, by the children's transitionAlpha (the same property keyguard fades).
        // When the OEM list is out the line belongs to it and must stay; the old unconditional
        // hide here fought positionIsland's show every pass (hide=false/true pairs).
        if (islandAvailable) {
            findOemNumState(host)
            hideOemNumState(!notesExpanded)
        }
        if (visible && layoutResult?.profile?.mediaCardTitleTap == true) {
            MediaCardTapHook.arm(host) { toggleMediaPlayback(host.context) }
        }
        // Only lyric reservation here. The media card's own position belongs to MIUI's keyguard
        // state machine (StackFold drives NUMBER); an absolute pin fought the shared stack and
        // produced the jump/coexistence cycle (2026-11-30).
        // While the shade is open the module must not move the media header or the lyrics'
        // reservation either, not just stop folding the rows.
        // HMC 已压掉 OEM 卡时更不能给它加让位位移:卡片是隐藏的,位移只会在它瞬时
        // 可见或恢复时被看见,表现为卡片位置闪(2026-12-02)。
        val reserveAllowed = !panelOpen && lyricsVisible &&
            !(HMC_ISLAND_BACKEND && MiniPlayerRuntime.nativeMediaSuppressed())
        LyricReserveState.update(
            stack,
            header,
            if (reserveAllowed) layoutResult?.mediaHeaderOffsetPx ?: 0 else 0,
            if (reserveAllowed) layoutResult?.notificationOffsetPx ?: 0 else 0
        )
        directSurface.keepScreenOn = shouldKeepLockscreenAwake(
            enabled = customization?.lockscreenKeepAwake == true,
            visible = visible,
            bouncerShowing = visibilityInputs.bouncerShowing,
            mediaPlayerPresent = mediaPlayerPresent,
            playbackSpeed = eligibleSnapshot?.speed ?: 0f
        )
        if (visible && rect != null && sceneRole == LinkageSceneRole.AUTHORITATIVE) {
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
        if (visible && defaultThemeProbe == false) {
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
        if (visible && !wasVisible) {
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
        val island = islandView
        val islandTop = when {
            island != null && island.parent === host && island.visibility == View.VISIBLE ->
                if (island.height > 0) island.top
                else (island.layoutParams as? FrameLayout.LayoutParams)?.topMargin ?: island.top
            else -> (hostH - 96f * density).toInt()
        }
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

    /**
     * The OEM stack's "N 个通知" line (`NotificationNumStateView`). HMC hides its children's
     * transitionAlpha because the keyguard owns the line's own fade; the count itself is read
     * here so the capsule can carry the same words.
     */
    private var lastOemNumLookupAt = -OEM_NUM_LOOKUP_INTERVAL_MS

    /** The count on the OEM "N 个通知" line; null when the line cannot be read. */
    private fun oemNumStateCount(view: View?): Int? {
        var target = view ?: return null
        if (!target.javaClass.name.endsWith("NotificationNumStateView")) {
            val queue = ArrayDeque<View>()
            queue.add(target)
            while (queue.isNotEmpty()) {
                val v = queue.removeFirst()
                if (v.javaClass.name.endsWith("NotificationNumStateView")) {
                    target = v
                    break
                }
                if (v is ViewGroup) for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        val field = runCatching {
            target.javaClass.getDeclaredField("notificationCountView").apply { isAccessible = true }
        }.getOrNull() ?: return null
        val text = runCatching {
            (field.get(target) as? android.widget.TextView)?.text?.toString()
        }.getOrNull().orEmpty()
        val digits = text.filter { it.isDigit() }
        return digits.toIntOrNull()
    }

    private fun findOemNumState(root: View): View? {
        oemNumStateRef?.get()?.takeIf { it.isAttachedToWindow }?.let { return it }
        // HMC's NumState.countView walks the whole keyguard root (the stack's rootView); the
        // count/勿扰 line is not a child of the translation-info host on every theme.
        val searchRoot = rootRef.get() ?: root
        // No count line is the common case on a quiet lock screen; do not walk the host tree
        // for it on every frame.
        val now = SystemClock.elapsedRealtime()
        if (now - lastOemNumLookupAt < OEM_NUM_LOOKUP_INTERVAL_MS) return null
        lastOemNumLookupAt = now
        // The resource id is the stable seam on this build: uiautomator reports the count as
        // `systemui:id/num_state_view` (a plain ViewGroup), not as NotificationNumStateView.
        val numId = searchRoot.resources.getIdentifier("num_state_view", "id", "com.android.systemui")
        if (numId != 0) {
            searchRoot.findViewById<View>(numId)?.let {
                oemNumStateRef = WeakReference(it)
                return it
            }
        }
        val queue = ArrayDeque<View>()
        queue.add(searchRoot)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view.javaClass.name.endsWith("NotificationNumStateView")) {
                oemNumStateRef = WeakReference(view)
                return view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        oemNumStateRef = null
        return null
    }

    private fun readOemNumLabel(view: View): String {
        val parts = ArrayList<String>()
        val queue = ArrayDeque<View>()
        queue.add(view)
        while (queue.isNotEmpty() && parts.size < 3) {
            val current = queue.removeFirst()
            if (current is android.widget.TextView) {
                current.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(parts::add)
            } else if (current is ViewGroup) {
                for (index in 0 until current.childCount) queue.add(current.getChildAt(index))
            }
        }
        return parts.joinToString(" ").ifBlank {
            view.contentDescription?.toString()?.trim().orEmpty()
        }.ifBlank { "通知" }
    }

    private fun hideOemNumState(hide: Boolean) {
        // Re-apply while hiding: the OEM replaces the line's children when the count changes.
        if (!hide && !oemNumStateHidden) return
        if (hide != oemNumStateHidden) {
            HookLogger.w(
                TAG,
                "num state hide=$hide view=${oemNumStateRef?.get()?.javaClass?.simpleName}"
            )
        }
        oemNumStateHidden = hide
        val view = oemNumStateRef?.get() as? ViewGroup ?: return
        val alpha = if (hide) 0f else 1f
        for (index in 0 until view.childCount) {
            view.getChildAt(index).transitionAlpha = alpha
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
    private var lastFocusLabel = ""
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

    /**
     * A notification row's package, for its app icon: the row's `mEntry` (NotificationEntry)
     * carries the `mSbn`. Per-class field lookups are cached; the call itself only runs while
     * the fold state is refreshed (throttled), never per animation frame.
     */
    private fun notificationPackageOf(row: View): String? {
        val entry = declaredFieldOf(row.javaClass, "mEntry", entryFieldCache)
            ?.let { runCatching { it.get(row) }.getOrNull() }
            ?: declaredFieldOf(row.javaClass, "mNotificationEntry", entryAltFieldCache)
                ?.let { runCatching { it.get(row) }.getOrNull() }
            ?: return null
        val sbn = declaredFieldOf(entry.javaClass, "mSbn", sbnFieldCache)
            ?.let { runCatching { it.get(entry) }.getOrNull() }
            ?: runCatching { entry.javaClass.getMethod("getSbn").invoke(entry) }.getOrNull()
            ?: return null
        return runCatching {
            sbn.javaClass.getMethod("getPackageName").invoke(sbn) as? String
        }.getOrNull()
    }

    /** The app icon HMC's small island would show: the first folded row's package picture. */
    private fun islandIconFor(rows: List<View>, context: android.content.Context): android.graphics.drawable.Drawable? {
        // The row's own icon view is the exact picture the notification shows - preferred over
        // re-resolving a package.
        for (row in rows) {
            iconFromRow(row)?.let { return it }
        }
        for (row in rows) {
            val pkg = notificationPackageOf(row) ?: continue
            if (!islandIconCache.containsKey(pkg)) {
                islandIconCache[pkg] = runCatching {
                    context.packageManager.getApplicationIcon(pkg)
                }.getOrNull()
            }
            islandIconCache[pkg]?.let { return it }
        }
        if (!loggedIconMiss && rows.isNotEmpty()) {
            loggedIconMiss = true
            val imageViews = ArrayList<String>()
            val queue = ArrayDeque<View>()
            queue.add(rows.first())
            while (queue.isNotEmpty() && imageViews.size < 12) {
                val view = queue.removeFirst()
                if (view is android.widget.ImageView) {
                    val name = runCatching { view.resources.getResourceEntryName(view.id) }
                        .getOrNull().orEmpty()
                    imageViews.add("$name=${view.drawable != null}")
                } else if (view is ViewGroup) {
                    for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
                }
            }
            HookLogger.w(
                TAG,
                "island icon miss row=${rows.first().javaClass.simpleName} views=$imageViews"
            )
        }
        return null
    }

    /**
     * A notification row's icon drawable: the standard `icon` id, else the first ImageView whose
     * id names an icon and is not an action button. This keeps the island's picture the app's
     * own even when the entry fields are renamed.
     */
    private fun iconFromRow(row: View): android.graphics.drawable.Drawable? {
        for (name in ICON_VIEW_IDS) {
            val id = runCatching {
                row.resources.getIdentifier(name, "id", "com.android.systemui")
            }.getOrDefault(0)
            if (id == 0) continue
            (row.findViewById<View>(id) as? android.widget.ImageView)?.drawable?.let { return it }
        }
        val queue = ArrayDeque<View>()
        queue.add(row)
        var visited = 0
        while (queue.isNotEmpty() && visited < 80) {
            val view = queue.removeFirst()
            visited++
            if (view is android.widget.ImageView && view.drawable != null) {
                val name = runCatching { view.resources.getResourceEntryName(view.id) }
                    .getOrNull().orEmpty()
                if (name.contains("icon") && !name.contains("action") && !name.contains("button")) {
                    return view.drawable
                }
            } else if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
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
     * Ordinary rows the lock screen is folding. The OEM count line is the usual oracle, but
     * magazine themes drop that view entirely; without this the rows get folded and nothing
     * stands for them ("普通通知没有胶囊", 2026-11-24). Rows we folded ourselves are INVISIBLE,
     * not GONE, so they still count.
     */
    /**
     * The title walk needs the row's TextViews bound; at the first pass after a notification
     * arrives they can still be empty, and [syncFocusNotificationFold] is throttled by a
     * signature that does not change when the text appears. Retry on a timer so the big pill
     * never settles on "N 个通知" (2026-11-25).
     */
    private var lastTitleTryAt = 0L
    private var lastTitleMissLoggedAt = 0L

    private fun refreshOrdinaryTitle() {
        if (lastFocusLabel.isNotBlank() || lastOrdinaryCount <= 0) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTitleTryAt < 600) return
        lastTitleTryAt = now
        val stack = controllerRef.get()?.let {
            readField(it, "notificationStackScrollLayout") as? ViewGroup
        } ?: return
        val rows = focusRowsForCapsule(stack, includeVisible = false)
        val title = ordinaryTitleOf(stack, rows)
        if (title.isNotBlank()) {
            if (title != lastOrdinaryTitle) {
                lastOrdinaryTitle = title
                HookLogger.w(TAG, "ordinary title=$title")
            }
        } else if (now - lastTitleMissLoggedAt > 5000) {
            lastTitleMissLoggedAt = now
            HookLogger.w(TAG, "ordinary title blank children=${stack.childCount} focus=${rows.size}")
        }
    }

    /** The newest ordinary row's first line of text: the big island shows the notification. */
    private fun ordinaryTitleOf(stack: ViewGroup?, focusRows: List<View>): String {
        if (stack == null) return ""
        for (index in 0 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (!isNotificationRowForFold(child)) continue
            if (focusRows.any { it === child }) continue
            val text = firstTextOf(child)
            if (text.isNotBlank()) return text
        }
        return ""
    }

    private var lastTitleDumpRow: java.lang.ref.WeakReference<View>? = null

    /**
     * The row's texts, not its first TextView: the first non-blank one is a "•" separator.
     * Skip separators, bare times/numbers and one-character marks, then take the longest
     * remaining line (the title, or the body when it is longer) - HMC's stack note shows the
     * notification's own line (2026-11-25).
     */
    private fun firstTextOf(view: View): String {
        val queue = ArrayDeque<View>()
        queue.add(view)
        var visited = 0
        var best = ""
        var titleText = ""
        val dump = ArrayList<String>()
        var dumpWanted = lastTitleDumpRow?.get() !== view
        while (queue.isNotEmpty() && visited < 200) {
            val current = queue.removeFirst()
            visited++
            if (current is android.widget.TextView) {
                val text = current.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    val idName = runCatching {
                        if (current.id == View.NO_ID) "no-id"
                        else view.resources.getResourceEntryName(current.id)
                    }.getOrElse { current.id.toString() }
                    if (dumpWanted && dump.size < 12) {
                        dump.add("$idName='${text.take(20)}'")
                    }
                    val usable = text.length >= 2 && text.any { it.isLetterOrDigit() } &&
                        !text.matches(Regex("""^[0-9:：%\s./-]+$""")) &&
                        text != "刚刚" && !text.endsWith("前")
                    if (usable && text.length > best.length) best = text.take(14)
                    // The notification's own title view wins over the longer body
                    // (big_text is "点按即可关闭无线调试功能", the title is what HMC shows).
                    if (usable && titleText.isEmpty() &&
                        idName == "title"
                    ) titleText = text.take(14)
                }
            } else if (current is ViewGroup) {
                for (index in 0 until current.childCount) queue.add(current.getChildAt(index))
            }
        }
        if (dumpWanted) {
            lastTitleDumpRow = java.lang.ref.WeakReference(view)
            HookLogger.w(TAG, "title walk visited=$visited texts=${dump.joinToString(" | ")}")
        }
        val found = titleText.ifBlank { best }
        if (found.isBlank()) HookLogger.w(TAG, "title walk empty visited=$visited")
        return found
    }

    private fun ordinaryNotificationCount(stack: ViewGroup?, focusRows: List<View>): Int {
        if (stack == null) return 0
        var count = 0
        for (index in 0 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (!isNotificationRowForFold(child)) continue
            // Folded rows are GONE now (the stack must collapse their band); counting only
            // visible ones made the fold flip off every pass: GONE -> count 0 -> unfold ->
            // visible -> fold. The row still exists, so it still counts (2026-11-27).
            if (focusRows.any { it === child }) continue
            count++
        }
        return count
    }

    private fun syncFocusNotificationFold(host: View, allowFold: Boolean) {
        if (!allowFold) {
            // Back to the OEM rows the moment the lock screen is not the surface in use -
            // the notification shade must never inherit our folded rows.
            hideFocusRows(false)
            lastFocusRowCount = 0
            lastFocusLabel = ""
            lastOrdinaryCount = 0
            lastIslandIcon = null
            return
        }
        val stack = controllerRef.get()?.let {
            readField(it, "notificationStackScrollLayout") as? ViewGroup
        }
        val count = findOemNumState(host)
        val noteVisible = noteCapsule?.visibility == View.VISIBLE
        val countVisible = count != null && count.visibility == View.VISIBLE
        // Cheap fingerprint first: child count, visible rows, the count line and the capsule.
        // Between changes this runs at most every FOCUS_SYNC_INTERVAL_MS.
        val signature = "${stack?.childCount}:${visibleNotificationCount(stack)}:" +
            "$countVisible:$noteVisible"
        val now = SystemClock.elapsedRealtime()
        if (signature == lastFocusSignature &&
            now - lastFocusSyncAt < FOCUS_SYNC_INTERVAL_MS
        ) {
            return
        }
        lastFocusSignature = signature
        lastFocusSyncAt = now
        val rows = focusRowsForCapsule(stack, includeVisible = countVisible)
        lastFocusRowCount = rows.size
        lastFocusLabel = focusCapsuleLabel(rows)
        // Folded rows are GONE and MIUI removes them from the stack, so counting children
        // reads 0 and the island's notification capsule vanished (2026-11-30). The OEM
        // "N 个通知" text outlives the rows; take it when no focus row is in the count.
        val oemCount = if (countVisible) oemNumStateCount(count) else null
        val rowCount = ordinaryNotificationCount(stack, rows)
        lastOrdinaryCount = when {
            rows.isEmpty() && oemCount != null -> oemCount
            rowCount > 0 -> rowCount
            else -> 0
        }
        val ordinaryTitle = ordinaryTitleOf(stack, rows)
        if (ordinaryTitle.isNotBlank() && ordinaryTitle != lastOrdinaryTitle) {
            HookLogger.w(TAG, "ordinary title (sync)=$ordinaryTitle")
        }
        lastOrdinaryTitle = ordinaryTitle
        lastIslandIcon = islandIconFor(rows, host.context)
        val key = "rows=${rows.size} ordinary=$lastOrdinaryCount countShowing=$countVisible " +
            "noteVisible=$noteVisible classes=${rows.joinToString("|") { it.javaClass.simpleName }}"
        if (key != lastFocusFoldKey) {
            lastFocusFoldKey = key
            HookLogger.w(TAG, "focus $key")
        }
    }

    /** "外卖 3 分钟" for one focus row, "N 个焦点" for several. */
    private fun focusCapsuleLabel(rows: List<View>): String {
        if (rows.isEmpty()) return ""
        if (rows.size > 1) return "${rows.size} 个焦点"
        // The row's text walk joins title, separators and body ("A | | B"); the capsule only
        // has room for the title. Take the first non-blank TextView, capped.
        val queue = ArrayDeque<View>()
        queue.add(rows.first())
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is android.widget.TextView) {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) return text.take(12)
            } else if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return "焦点通知"
    }

    /**
     * Focus rows: the injector flag, nothing else. The old "while the count line is visible,
     * every visible row is focus" fallback flipped with the number state's own visibility
     * (ordinary 0 <-> 2 every pass), which resized the island and re-folded the rows each
     * frame - the notification card flickered and the OEM row's icon came back on top of it
     * (2026-11-25). HMC binds focus from the injector only, for the same reason.
     */
    private fun focusRowsForCapsule(
        stack: ViewGroup?,
        @Suppress("UNUSED_PARAMETER") includeVisible: Boolean
    ): List<View> = focusNotificationRows(stack)

    private fun hideFocusRows(hide: Boolean) {
        if (!hide) {
            for (ref in hiddenFocusRows) {
                ref.get()?.let {
                    if (it.alpha != 1f) it.alpha = 1f
                    if (it.visibility != View.VISIBLE) it.visibility = View.VISIBLE
                    // The fold zeroed transitionAlpha too; without this the row is "visible"
                    // but drawn at 0 - the pulled-up list stayed blank (2026-11-27).
                    val saved = hiddenRowTransitionAlpha.remove(it) ?: 1f
                    // MIUI may have folded the row (transitionAlpha 0) before we saved it;
                    // restoring that zero left the row without its glass (2026-11-28).
                    it.transitionAlpha = if (saved < 0.05f) 1f else saved
                }
            }
            hiddenFocusRows.clear()
            hiddenRowTransitionAlpha.clear()
            focusRowsLive.clear()
            lastFoldChildCount = -1
            lastFoldedCount = -1
            return
        }
        val stack = controllerRef.get()?.let {
            readField(it, "notificationStackScrollLayout") as? ViewGroup
        }
        val candidates = LinkedHashSet<View>(focusRowsForCapsule(stack, includeVisible = false))
        // Every notification row while the focus capsule stands for them: the count capsule
        // is not the one that hides ordinary rows, but a focus row must not stay visible
        // beside its own capsule.
        if (stack != null) {
            for (index in 0 until stack.childCount) {
                val child = stack.getChildAt(index)
                if (isNotificationRowForFold(child)) candidates.add(child)
            }
        }
        var folded = 0
        // Re-collected from scratch: every call folds the whole stack, so restoring only the
        // rows this pass saw is enough (rows that left the stack need no restore).
        hiddenFocusRows.clear()
        for (row in candidates) {
            // transitionAlpha is what the keyguard's row animation drives (HMC hides rows on
            // it); alpha + INVISIBLE alone let a newly arrived row animate back in. All three
            // are re-applied every pass from positionIsland (2026-11-27).
            if (!hiddenRowTransitionAlpha.containsKey(row)) {
                hiddenRowTransitionAlpha[row] = row.transitionAlpha
            }
            if (row.transitionAlpha != 0f) row.transitionAlpha = 0f
            if (row.alpha != 0f) row.alpha = 0f
            if (row.visibility != View.GONE) row.visibility = View.GONE
            hiddenFocusRows.add(WeakReference(row))
            folded++
        }
        focusRowsLive.clear()
        focusRowsLive.addAll(candidates)
        if (folded > 0 && folded != lastFoldedCount) {
            lastFoldedCount = folded
            HookLogger.w(TAG, "folded notification rows=$folded focus=$lastFocusRowCount")
        }
    }

    private fun applyNoteGeometry(
        note: View,
        left: Int,
        width: Int,
        height: Int,
        centerY: Float,
    ) {
        val top = (centerY - height / 2f).roundToInt()
        val lp = note.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != width || lp.height != height ||
            lp.leftMargin != left || lp.topMargin != top
        ) {
            note.layoutParams = FrameLayout.LayoutParams(width, height).apply {
                leftMargin = left
                topMargin = top
            }
        }
    }

    // ---- the island row: Dynamic Island arrangements (IslandRowModel)

    /** The arrangement the user left the row in; a new notification comes up as a split. */
    private var rowState = IslandRowState(big = IslandSlot.MEDIA, split = false)
    /** Whether a notification island exists at all right now. */
    private var rowActive = false
    private var lastHasNotes = false
    private var lastRowFrame: IslandRowFrame? = null
    private var rowAnim: android.animation.ValueAnimator? = null
    private var rowAnimating = false
    /** A finger is steering the row: the resting pass must not snap the preview back. */
    private var rowDragging = false
    private var lastRowWidth = 0
    private var lastRowLeftLimit = 0
    private var lastRowRightLimit = 0
    private var lastRowCx = 0f
    private var lastDisc = 0
    private var lastRowGap = 0
    private var rowHeightPx = 0
    private var rowCenterY = 0f
    private var rowDensity = 3f

    /** Both islands as the row's arrangement places them, in host pixels. */
    private fun rowFrameFor(state: IslandRowState): IslandRowFrame? {
        if (lastRowWidth <= 0 || rowHeightPx <= 0) return null
        var frame = IslandRowModel.frame(
            state, rowActive, lastRowWidth, 0, lastDisc, lastRowGap
        )
        val both = frame.mediaW > 0 && frame.noteW > 0
        val total = frame.mediaW + frame.noteW + if (both) lastRowGap else 0
        val start = (lastRowCx - total / 2f).roundToInt().coerceIn(
            lastRowLeftLimit,
            (lastRowRightLimit - total).coerceAtLeast(lastRowLeftLimit)
        )
        frame = frame.copy(mediaX = frame.mediaX + start, noteX = frame.noteX + start)
        return frame
    }

    /** Applies one row frame to both islands; the animation and the resting pass both use it. */
    private fun applyRowFrame(frame: IslandRowFrame) {
        val h = rowHeightPx
        if (h <= 0) return
        // HMC's openStack: the island is out while the stack is the list. Without this the
        // capsule floated over the pulled-up notifications (2026-11-27).
        if (notesExpanded) {
            // The list replaces the notification capsule only; the media pill takes the row.
            noteCapsule?.visibility = View.GONE
            islandView?.let { island ->
                if (frame.mediaW > 1) {
                    island.visibility = View.VISIBLE
                    applyNoteGeometry(
                        island, frame.mediaX, frame.mediaW.coerceAtLeast(1), h, rowCenterY
                    )
                } else {
                    island.visibility = View.GONE
                }
            }
            updateRowModes(frame)
            return
        }
        islandView?.let { island ->
            if (frame.mediaW > 1 || rowAnimating) {
                island.visibility = View.VISIBLE
                applyNoteGeometry(
                    island, frame.mediaX, frame.mediaW.coerceAtLeast(1), h, rowCenterY
                )
            } else {
                island.visibility = View.GONE
            }
        }
        noteCapsule?.let { note ->
            if (frame.noteW > 1 || rowAnimating) {
                note.visibility = View.VISIBLE
                applyNoteGeometry(note, frame.noteX, frame.noteW.coerceAtLeast(1), h, rowCenterY)
            } else {
                note.visibility = View.GONE
            }
        }
        updateRowModes(frame)
    }

    /**
     * A pill narrower than the circle plus a little is the circle: the media loses its words and
     * button there, and the notification island gains its big-pill drawing.
     */
    private fun updateRowModes(frame: IslandRowFrame) {
        val threshold = (lastDisc * 1.15f).roundToInt()
        islandView?.setCircleMode(frame.mediaW in 1..threshold)
        noteCapsule?.setBig(frame.noteW > threshold)
    }

    private fun animateRowTo(target: IslandRowFrame) {
        val from = lastRowFrame ?: target
        rowAnim?.cancel()
        rowAnimating = true
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ROW_MOTION_MS
            interpolator = android.view.animation.PathInterpolator(0.2f, 0.9f, 0.3f, 1f)
            addUpdateListener { animation ->
                val frame = from.lerpTo(target, animation.animatedFraction)
                lastRowFrame = frame
                applyRowFrame(frame)
            }
        }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (rowAnim !== anim) return
                rowAnimating = false
                rowAnim = null
                lastRowFrame = target
                applyRowFrame(target)
                // Settle the media-header hide and the capsule geometry against the frame the
                // row actually landed on (the expand edge had no other refresh, 2026-11-30).
                requestRefresh()
            }
        })
        rowAnim = anim
        anim.start()
    }

    /** The row's gestures: sideways pulls change the arrangement, a tap on the circle promotes it. */
    private val islandRowHost = object : IslandRowHost {
        override fun rowGesturesActive(): Boolean = rowActive

        override fun isSmallIsland(view: View): Boolean =
            if (view === islandView) islandView?.isCircleMode() == true
            else view === noteCapsule && noteCapsule?.isSmallMode() == true

        override fun onIslandTap(view: View) {
            if (!rowActive) return
            val slot = if (view === islandView) IslandSlot.MEDIA else IslandSlot.NOTES
            val next = IslandRowModel.tap(rowState, slot, hasNotes = true)
            if (next == rowState) return
            rowState = next
            rowFrameFor(next)?.let(::animateRowTo)
        }

        override fun onRowSwipeStart() {
            rowAnim?.cancel()
            rowAnim = null
            rowAnimating = false
            rowDragging = true
            lastRowFrame = rowFrameFor(rowState)
        }

        override fun onRowSwipeMove(dx: Float) {
            if (!rowActive) return
            val from = rowFrameFor(rowState) ?: return
            val next = IslandRowModel.swipe(rowState, dx, hasNotes = true)
            val to = rowFrameFor(next) ?: return
            val travel = (SWIPE_COMMIT_DP * rowDensity).coerceAtLeast(1f)
            val progress = (kotlin.math.abs(dx) / travel).coerceIn(0f, 1f) * 0.85f
            val frame = from.lerpTo(to, progress)
            lastRowFrame = frame
            applyRowFrame(frame)
        }

        override fun notesExpanded(): Boolean = notesExpanded

        override fun notesAreaContains(rawX: Float, rawY: Float): Boolean {
            if (!notesExpanded) return false
            val stack = controllerRef.get()?.let {
                readField(it, "notificationStackScrollLayout") as? ViewGroup
            } ?: return false
            if (!stack.isShown || stack.width <= 0 || stack.height <= 0) return false
            val loc = IntArray(2)
            stack.getLocationOnScreen(loc)
            return rawX >= loc[0] && rawX < loc[0] + stack.width &&
                rawY >= loc[1] && rawY < loc[1] + stack.height
        }

        override fun onNotesPullUp() {
            if (!rowActive || notesExpanded) return
            val stack = controllerRef.get()?.let {
                readField(it, "notificationStackScrollLayout") as? ViewGroup
            }
            // HMC's NumState.goTo("LIST"): the folded state is a scroll position, so the stack
            // has to scroll out of it or the restored rows stay clipped behind the count line.
            // If that scroll is not available, HMC keeps the island ("nothing would be left to
            // tap") - so do not claim the list is open (2026-11-27).
            // One focus notification: the list and the number state rest at the same scroll,
            // MIUI never leaves NUMBER, and opening left a blank screen with the island gone.
            // Clicking the hidden OEM row to open the notification crashed SystemUI
            // (FATAL EXCEPTION at 09:43:32 on the device), so the safe behaviour is to keep
            // the island where it is - pull-up is a no-op in this case (2026-11-30).
            if (!StackFold.canOpenList(stack)) {
                HookLogger.w(TAG, "notes list not openable (list==number); island stays")
                return
            }
            // The expanded card must not hang at the top of the list: fold it into the pill.
            islandController?.collapse(animate = false)
            rowCardOut = false
            // The list is the stack's own state: stop folding first, or the hands-up hook
            // would pull a settle back to NUMBER, and hold the default at LIST so it stays
            // open across a wake (HMC's wakeAsList), 2026-11-29.
            StackFold.setFolding(false, stack)
            StackFold.setDefaultState("LIST", stack)
            if (!StackFold.openList(stack)) {
                StackFold.setFolding(true, stack)
                StackFold.setDefaultState("NUMBER", stack)
                HookLogger.w(TAG, "notes list open failed; island stays")
                requestRefresh()
                return
            }
            notesExpanded = true
            notesExpandedAt = SystemClock.elapsedRealtime()
            focusFolded = false
            hideFocusRows(false)
            requestRefresh()
            HookLogger.w(TAG, "notes expanded (OEM list)")
        }

        override fun onNotesPullDown() {
            if (!notesExpanded) return
            notesExpanded = false
            val stack = controllerRef.get()?.let {
                readField(it, "notificationStackScrollLayout") as? ViewGroup
            }
            // Back to the island's own form: fold, and hold NUMBER as the default again.
            StackFold.setFolding(true, stack)
            StackFold.setDefaultState("NUMBER", stack)
            StackFold.foldToNumber(stack)
            requestRefresh()
            HookLogger.w(TAG, "notes collapsed (island)")
        }

        override fun onRowSwipeEnd(dx: Float, vx: Float, cancelled: Boolean) {
            // Clear the drag flag even when the row went unavailable mid-gesture (a doze, the
            // card coming out): the resting pass skips geometry while the flag is set, and a
            // stuck flag left the pill visible but 0x0 - laid out nowhere.
            rowDragging = false
            if (!rowActive) return
            val commit = !cancelled &&
                (kotlin.math.abs(dx) >= SWIPE_COMMIT_DP * rowDensity ||
                    kotlin.math.abs(vx) > SWIPE_FLING_DP * rowDensity)
            if (commit) {
                rowState = IslandRowModel.swipe(rowState, dx, hasNotes = true)
            }
            HookLogger.w(
                TAG,
                "row swipe commit=$commit dx=${dx.toInt()} vx=${vx.toInt()} " +
                    "-> ${if (rowState.split) "split" else "full"} big=${rowState.big} " +
                    "smallRight=${rowState.smallOnRight}"
            )
            rowFrameFor(rowState)?.let(::animateRowTo)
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

    private var lastBandDumpAt = 0L

    /** What actually sits under the media card while only the card is out: stack padding, the
     *  children left in it, and the island row's band (diagnostic for the empty gap). */
    private fun dumpBandOnce(host: View) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBandDumpAt < 5000) return
        lastBandDumpAt = now
        val stack = controllerRef.get()?.let {
            readField(it, "notificationStackScrollLayout") as? ViewGroup
        } ?: return
        val hostLoc = IntArray(2)
        host.getLocationOnScreen(hostLoc)
        val stackLoc = IntArray(2)
        stack.getLocationOnScreen(stackLoc)
        val clip = Rect()
        val hasClip = runCatching { stack.getClipBounds(clip) }.getOrDefault(false)
        val children = (0 until stack.childCount).joinToString("; ") { index ->
            val child = stack.getChildAt(index)
            val loc = IntArray(2)
            child.getLocationOnScreen(loc)
            val top = loc[1] - hostLoc[1]
            "${child.javaClass.simpleName} vis=${child.visibility} " +
                "y=$top..${top + child.height} h=${child.height} " +
                "ty=${child.translationY.toInt()}"
        }
        HookLogger.w(
            TAG,
            "band stack=${stack.javaClass.simpleName} ${stack.width}x${stack.height} " +
                "at=${stackLoc[1] - hostLoc[1]} pad=${stack.paddingTop}/${stack.paddingBottom} " +
                "clip=${if (hasClip) clip else "none"} children=[$children] " +
                "rowTop=${(rowCenterY - rowHeightPx / 2f).toInt()} " +
                "rowBottom=${(rowCenterY + rowHeightPx / 2f).toInt()}"
        )
    }

    /**
     * Places the capsule between the torch and camera shortcuts, at their row's centre - the
     * same place HyperMusicCover's mini player takes (shortcut_view_left_layout /
     * shortcut_view_right_layout). Falls back to the bottom centre when the row is not built.
     */
    private fun positionIsland(host: FrameLayout, surface: FrameLayout, island: View) {
        val shortcuts = findShortcutViews(host)
        // Stay in the keyguard host. Re-parenting into NotificationShadeWindowView put a child
        // into the shade root during its layout and produced a SystemUI ANR on screen-off; the
        // captured shortcut views are only needed for their coordinates.
        val anchor: FrameLayout = host
        val anchorW = anchor.width
        val anchorH = anchor.height
        if (anchorW <= 0 || anchorH <= 0) return
        val density = anchor.resources.displayMetrics.density
        val anchorLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)

        fun bounds(view: View): FloatArray? {
            if (view.width <= 0 || view.height <= 0 || view.visibility != View.VISIBLE) return null
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val l = loc[0] - anchorLoc[0]
            val t = loc[1] - anchorLoc[1]
            return floatArrayOf(
                l.toFloat(), t.toFloat(),
                (l + view.width).toFloat(), (t + view.height).toFloat()
            )
        }

        // HMC measures between the shortcut *discs*, not their wide touch frames: the theme's
        // torch/camera layouts are much wider than the icons, and using their edges left the
        // island far too short. Use the icon inside each layout.
        fun shortcutIcon(view: View): View {
            if (view is android.widget.ImageView && view.width > 0) return view
            val queue = ArrayDeque<View>()
            if (view is ViewGroup) for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
            while (queue.isNotEmpty()) {
                val v = queue.removeFirst()
                if (v is android.widget.ImageView && v.width > 0 && v.height > 0) return v
                if (v is ViewGroup) for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
            return view
        }
        val lb = shortcuts?.first?.let(::bounds)
        val rb = shortcuts?.second?.let(::bounds)
        // The layout's centre is the icon's centre (measured: torch 153, camera 926 on the
        // 1080px lock screen), but its frame is ~300px wide. Clear only the icon itself.
        val lIconB = shortcuts?.first
            ?.let(::shortcutIcon)
            ?.takeIf { it !== shortcuts.first }
            ?.let(::bounds)
        val rIconB = shortcuts?.second
            ?.let(::shortcutIcon)
            ?.takeIf { it !== shortcuts.second }
            ?.let(::bounds)
        val lHalf = lIconB?.let { (it[2] - it[0]) / 2f } ?: (24f * density)
        val rHalf = rIconB?.let { (it[2] - it[0]) / 2f } ?: (24f * density)
        var cx: Float
        var cy: Float
        var between: Float
        if (lb != null && rb != null) {
            // HMC's pillRest uses the two disc centres, not their full touch frames. The pill
            // is inserted under that layer, so a few px of frame overlap cannot sit over the
            // buttons.
            val lc = (lb[0] + lb[2]) / 2f
            val rc = (rb[0] + rb[2]) / 2f
            cx = (lc + rc) / 2f
            cy = ((lb[1] + lb[3]) / 2f + (rb[1] + rb[3]) / 2f) / 2f
            // Clear the icon half-widths plus a gap, not just the centres: a 221dp pill
            // centred between the icons otherwise reaches into the torch/camera touch frames.
            between = (rc - lc) - lHalf - rHalf - 16f * density
        } else if (lb != null) {
            cx = (lb[0] + lb[2]) / 2f
            cy = (lb[1] + lb[3]) / 2f
            between = anchorW * 0.64f
        } else if (rb != null) {
            cx = (rb[0] + rb[2]) / 2f
            cy = (rb[1] + rb[3]) / 2f
            between = anchorW * 0.64f
        } else {
            cx = anchorW / 2f
            cy = anchorH - 96f * density
            between = anchorW * 0.64f
        }
        if (between < 120f * density) {
            cx = anchorW / 2f
            between = anchorW * 0.64f
        }
        val height = (MINI_PLAYER_HEIGHT_DP * density).toInt()
        // HMC's row of islands: the media pill and the round notification island. Which one is
        // big, whether the row is a single full-width island, and which side the circle takes
        // are the Dynamic Island arrangements in IslandRowModel; this pass only measures.
        val note = noteCapsule
        val focusNote = focusCapsule
        // Look for the count line regardless of the stack's visible bounds: once a row is
        // folded the bounds can read empty while the ordinary rows still exist.
        val oemNum = findOemNumState(host)
        val gap = 12f * density
        // The row may use the icons' own edges plus a small breathing gap; HMC's pillRest keeps
        // 8dp from a disc, not the wide layout frame.
        val edgeGap = 8f * density
        // A shortcut can be temporarily pulled/gone (the camera animating into its app, the
        // icon being captured); falling back to anchorW let the row run over the camera's
        // place. Keep the last valid edge instead (2026-11-25).
        val rawLeft = (lb?.let { (it[0] + it[2]) / 2f } ?: 0f) + lHalf + edgeGap
        val rawRight = (rb?.let { (it[0] + it[2]) / 2f } ?: anchorW.toFloat()) - rHalf - edgeGap
        val leftLimit = if (lb != null) rawLeft.also { lastLeftLimit = it }
        else lastLeftLimit.takeIf { it > 0f } ?: rawLeft
        val rightLimit = if (rb != null) rawRight.also { lastRightLimit = it }
        else lastRightLimit.takeIf { it > 0f } ?: rawRight
        val rowWidth = (rightLimit - leftLimit).toInt().coerceAtLeast(height)
        refreshOrdinaryTitle()
        val ordinaryCount = lastOrdinaryCount
        val totalCount = lastFocusRowCount + ordinaryCount
        val hasNotes = totalCount > 0
        // A new notification comes up beside the music; with the last one gone the media pill
        // takes the whole row back.
        if (!hasNotes && notesExpanded) notesExpanded = false
        if (hasNotes != lastHasNotes) {
            rowState = if (!hasNotes) {
                IslandRowState(big = IslandSlot.MEDIA, split = false)
            } else {
                IslandRowState(big = IslandSlot.MEDIA, split = true, smallOnRight = true)
            }
            lastHasNotes = hasNotes
        }
        rowActive = hasNotes && !notesExpanded
        rowHeightPx = height
        rowCenterY = cy
        rowDensity = density
        lastRowWidth = rowWidth
        lastRowLeftLimit = leftLimit.toInt()
        lastRowRightLimit = rightLimit.toInt()
        lastRowCx = cx
        lastDisc = height
        lastRowGap = gap.toInt()
        val label = when {
            lastFocusRowCount > 0 && lastFocusLabel.isNotBlank() ->
                if (ordinaryCount > 0) "${lastFocusLabel.take(10)} $ordinaryCount"
                else lastFocusLabel
            // HMC's stack island shows the newest notification (icon + title), not a count.
            lastOrdinaryTitle.isNotBlank() -> lastOrdinaryTitle
            totalCount > 0 -> "$totalCount 个通知"
            else -> ""
        }
        if (label != lastNoteLabel) {
            lastNoteLabel = label
            HookLogger.w(TAG, "note label='$label'")
        }
        note?.setContent(if (hasNotes) lastIslandIcon else null, totalCount, label)
        focusNote?.visibility = View.GONE
        val target = if (notesExpanded && !rowCardOut) {
            // The list replaced the notification capsule: the media pill is the row's only
            // island now, so it fills it (2026-11-28).
            IslandRowFrame(rowWidth, leftLimit.toInt(), 0, 0)
        } else if ((rowCardOut || islandSnapshot == null) && hasNotes) {
            // Music out as its card, or no music at all: the notification island is the only
            // one left, so it takes the row as the big pill, not a small circle (2026-11-27).
            IslandRowFrame(0, 0, rowWidth, leftLimit.toInt())
        } else {
            rowFrameFor(rowState) ?: IslandRowFrame(0, 0, 0, 0)
        }
        if (!rowAnimating && !rowDragging) {
            lastRowFrame = target
            applyRowFrame(target)
        }
        // Whenever the capsule occupies the row (or the controller says the card is folded),
        // MIUI's media header is the card it stands in for: re-press it hidden here, after this
        // frame's geometry is known. MIUI re-shows the header on every stack layout, a single
        // INVISIBLE is not enough, and GONE jumps the card to the top (2026-11-28).
        // Judge the hide by this frame's target, not the last rendered frame: while the row
        // animates out to the card the old frame still says mediaW>0, so the card stayed
        // hidden until another refresh happened - and the animation's end schedules none
        // (the expanded media card never appeared, 2026-11-30).
        val capsuleUp = target.mediaW > 1
        val cardFolded = islandController?.collapsed == true
        // The header's own visibility setters are hooked: whatever MIUI asks for while this is
        // true, the card stays INVISIBLE in place (2026-11-28).
        val headerNow = controllerRef.get()?.let {
            readField(it, "notificationStackScrollLayout") as? ViewGroup
        }?.let { findMediaHeader(it, requireVisible = false) }
        // HyperMusicCover's way, verbatim: the header is kept INVISIBLE (still laid out) while
        // the pill stands in for it - not alpha, not GONE. The setVisibility/setSuperVisibility
        // hooks answer MIUI's re-shows; here only the explicit state is pressed.
        MediaCardHideHook.hidden = capsuleUp || cardFolded
        headerNow?.let { card ->
            val want = if (MediaCardHideHook.hidden) View.INVISIBLE else View.VISIBLE
            if (card.visibility != want) card.visibility = want
        }
        // The pill stays on the shortcut layer; the row's place is applyRowFrame's.
        if (island.parent !== anchor) {
            (island.parent as? ViewGroup)?.removeView(island)
            val slot = shortcuts?.first?.let { layerSlot(anchor, it) } ?: anchor.childCount
            anchor.addView(island, slot, FrameLayout.LayoutParams(1, height))
        }
        val mediaFrame = lastRowFrame ?: target
        val width = mediaFrame.mediaW
        val leftMargin = mediaFrame.mediaX
        // Only fold ordinary rows ourselves when the OEM has no count line to stand for them,
        // or when a folded focus row has to disappear behind the island. On stock themes
        // without focus the stack already hides them behind its own "N 个通知".
        // The island stands for the notifications: fold them all. Hinging this on the focus
        // flag made the fold itself flip and re-inflate the OEM card every other pass.
        // A pull-up on the notification disc with a single focus notification cannot become
        // LIST: the number state is already its resting form and the stack stays NUMBER. The
        // open state is then our un-folded focus row (the media card is collapsed first), so
        // keeping notesExpanded is the visible notification; pull-down folds it away.
        if (notesExpanded && hasNotes &&
            SystemClock.elapsedRealtime() - notesExpandedAt > LIST_OPEN_SETTLE_MS
        ) {
            val stackNow = controllerRef.get()?.let {
                readField(it, "notificationStackScrollLayout") as? ViewGroup
            }
            val state = StackFold.stateOf(stackNow)
            if (state != null && state != "LIST" && lastFocusRowCount == 0 && lastOrdinaryCount == 0) {
                notesExpanded = false
                StackFold.setFolding(true, stackNow)
                StackFold.setDefaultState("NUMBER", stackNow)
                HookLogger.w(TAG, "notes list empty (state=$state); island back")
            }
        }
        val foldRows = hasNotes && !notesExpanded
        // The island stands for the notifications unless they are out as the OEM list; then
        // the OEM count line comes back with them.
        hideOemNumState(!notesExpanded)
        if (hasNotes || focusFolded) {
            val key = "mode=${if (rowState.split) "split" else "full"} big=${rowState.big} " +
                "smallRight=${rowState.smallOnRight} mediaW=${target.mediaW} " +
                "noteW=${target.noteW} rowW=$rowWidth total=$totalCount ordinary=$ordinaryCount " +
                "folded=$focusFolded icon=${lastIslandIcon != null}"
            if (key != lastFocusCapsuleKey) {
                lastFocusCapsuleKey = key
                HookLogger.w(TAG, "island row $key")
            }
        }
        if (foldRows) {
            // HMC's way: the rows stay in the stack (their glass stays applied), drawn at
            // transitionAlpha 0. GONE is not an option: MIUI removes GONE children from the
            // shared stack, and the notification centre then lost those notifications entirely
            // (2026-11-30). The empty band under an expanded media card is the lesser evil.
            hideFocusRows(true)
            for (row in focusRowsLive) {
                if (row.alpha != 0f) row.alpha = 0f
                if (row.transitionAlpha != 0f) row.transitionAlpha = 0f
            }
        } else {
            lastFoldChildCount = -1
        }
        if (foldRows != focusFolded) {
            focusFolded = foldRows
            hideFocusRows(foldRows)
        }
        val placement = "mode=${if (rowState.split) "split" else "full"} big=${rowState.big} " +
            "smallRight=${rowState.smallOnRight} left=$leftMargin w=$width h=$height " +
            "lim=${leftLimit.toInt()}..${rightLimit.toInt()} " +
            "noteX=${mediaFrame.noteX} noteW=${mediaFrame.noteW} " +
            "shortcuts=${shortcuts != null} anchor=${anchor.javaClass.simpleName} " +
            "cy=${cy.toInt()}"
        if (placement != lastIslandPlacement) {
            lastIslandPlacement = placement
            // Some themes draw their lock screen as a full-size overlay in the same host;
            // the row was under it and invisible. Raise the row's views on change only, so
            // this never becomes per-frame layout work.
            islandView?.takeIf { it.visibility == View.VISIBLE }?.bringToFront()
            noteCapsule?.takeIf { it.visibility == View.VISIBLE }?.bringToFront()
            HookLogger.w(TAG, "island placed $placement")
            HookLogger.w(
                TAG,
                "capsule geometry island=${viewGeometry(islandView)} " +
                    "focus=${viewGeometry(focusNote)} note=${viewGeometry(note)} " +
                    "host=${viewGeometry(anchor)}"
            )
            val traceGeneration = attachmentGeneration
            mainHandler.postDelayed({
                if (traceGeneration == attachmentGeneration) {
                    HookLogger.w(
                        TAG,
                        "capsule settled island=${viewGeometry(islandView)} " +
                            "focus=${viewGeometry(focusCapsule)} note=${viewGeometry(noteCapsule)}"
                    )
                }
            }, 350L)
        }
    }

    /** Where a capsule actually lands on screen, for theme-overlay diagnosis. */
    private fun viewGeometry(view: View?): String {
        if (view == null) return "null"
        if (!view.isAttachedToWindow) return "${view.javaClass.simpleName}:detached"
        val loc = IntArray(2)
        runCatching { view.getLocationOnScreen(loc) }
        val parent = view.parent as? ViewGroup
        return "${view.javaClass.simpleName}@${loc[0]},${loc[1]} ${view.width}x${view.height} " +
            "vis=${view.visibility} alpha=${view.alpha} shown=${view.isShown} " +
            "idx=${parent?.indexOfChild(view) ?: -1}/${parent?.childCount ?: 0} " +
            "scale=${view.scaleX}x${view.scaleY} tz=${view.translationZ}"
    }

    /** The direct child of [host] that holds [view], so the pill can be inserted under it. */
    private fun layerSlot(host: ViewGroup, view: View): Int {
        var v: View = view
        while (true) {
            val parent = v.parent as? View ?: return host.childCount
            if (parent === host) {
                val at = host.indexOfChild(v)
                return if (at < 0) host.childCount else at
            }
            v = parent
        }
    }

    private fun findShortcutViews(root: View): Pair<View, View>? {
        var left: View? = null
        var right: View? = null
        fun visit(view: View) {
            val name = runCatching {
                view.resources.getResourceEntryName(view.id)
            }.getOrNull()
            if (name == "shortcut_view_left_layout") left = view
            if (name == "shortcut_view_right_layout") right = view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i))
            }
        }
        visit(root)
        val l = left
        val r = right
        if (l != null && r != null) return l to r
        return ShortcutRowHook.views()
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

    /** A sideways flick on the capsule: previous/next, as HMC's pill does. */
    private fun skipMediaPlayback(context: Context, next: Boolean) {
        val controller = activeMediaController(context)
        val wanted = if (next) PlaybackState.ACTION_SKIP_TO_NEXT
        else PlaybackState.ACTION_SKIP_TO_PREVIOUS
        val actions = controller?.playbackState?.actions ?: 0L
        val handled = controller != null && (actions and wanted) != 0L && runCatching {
            if (next) controller.transportControls.skipToNext()
            else controller.transportControls.skipToPrevious()
        }.isSuccess
        if (!handled) {
            dispatchMediaKey(
                context,
                if (next) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS
            )
        }
        HookLogger.w(
            TAG,
            "island skip next=$next session=${controller?.packageName} " +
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
        // The island stands for the notifications: their rows are folded and drawn at alpha 0,
        // but the stack keeps its laid-out rect. Avoiding that empty rect parked the lyric
        // block hundreds of px too high ("歌词还在避让通知卡片位置", 2026-11-27).
        // What matters is whether the capsule is actually standing for the rows: checking the
        // visible note capsule (not the fold/count bookkeeping) also covers the expanded media
        // card, where the fold flags flip between passes (2026-11-27).
        val notificationsInIsland = profile.musicIsland && !notesExpanded &&
            noteCapsule?.visibility == View.VISIBLE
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
        val hmcPill = if (HMC_ISLAND_BACKEND) MiniPlayerRuntime.activePillBounds() else null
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
        val hmcCapsuleUp = HMC_ISLAND_BACKEND && hmcPill != null &&
            hmcPill.height() <= (host.height * HMC_SMALL_PILL_HEIGHT_FRACTION).toInt()
        // HMC 已请求压掉 OEM 卡时,它偶尔会因 keyguard 淡入瞬时 VISIBLE;那也不是
        // 真的媒体卡,不参与让位。
        val hmcNativeOwned = HMC_ISLAND_BACKEND && MiniPlayerRuntime.nativeMediaSuppressed()
        // 小胶囊只在「OEM 卡确实不可见」时才算接管媒体面。卡已经展开(native 模式、
        // 点开胶囊)时它是真实卡片,必须继续参与避让;否则歌词会沉到底、盖在展开的
        // 媒体卡上(2026-12-02)。
        val hmcOwnsMedia = hmcNativeOwned || (hmcCapsuleUp && visibleCardTop == null)
        val islandReplacesCard = profile.musicIsland == true && latestSnapshot != null &&
            if (HMC_ISLAND_BACKEND) {
                (hmcPillTop != null || hmcNativeOwned) && (hmcOwnsMedia || visibleCardTop == null)
            } else {
                islandController?.collapsed != false
            }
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
        val notesStack = readField(controller, "notificationStackScrollLayout") as? ViewGroup
        val notesListOpen = notesStack != null && StackFold.stateOf(notesStack) == "LIST"
        // A focus notification card (class schedule with timer/buttons, delivery) lands as a
        // full card; the ordinary focus capsule (wireless debugging) does not push the lyrics.
        // MIUI draws the card in its own overlay, outside the stack's bounds, so its own top
        // is read when present ("焦点卡还是盖住歌词").
        val focusCardTop = if (HMC_ISLAND_BACKEND) {
            resolveFocusCardTop(host, clockBottom + margin)
        } else {
            null
        }
        val focusCardPresent = HMC_ISLAND_BACKEND &&
            (lastFocusRowCount > 0 || focusCardTop != null || LockIslands.hasFocusCard())
        // 展开的大卡是真实障碍,不能让歌词沉到它下面。
        val hmcBigCardUp = HMC_ISLAND_BACKEND && hmcPill != null && !hmcCapsuleUp
        // 沉底是「胶囊取代媒体卡」时的行为;胶囊总开关关闭时必须完全交给上游的
        // above_media 几何,否则 visibleCardTop 被 margin 过滤成 null 会误判为
        // 「没有媒体卡」,把 belowFallbackRegion 短路掉(2026-12-02)。
        val hmcReachBottom = HMC_ISLAND_BACKEND && profile.musicIsland == true && !hmcBigCardUp &&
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
        val hmcCardObstacleTop = if (hmcReachBottom) {
            listOfNotNull(
                resolveVisibleNotificationCardTop(host, notesStack),
                focusCardTop
            ).filter { it >= clockBottom + margin }.minOrNull()
        } else {
            null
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
        val aboveShiftPx = if (clockAnchorValid && !notificationAdjusted && aboveMedia &&
            mediaHeaderTop != null
        ) {
            val requested = sceneHeightPx + mediaCardGap
            val available = (mediaHeaderTop - (clockBottom + margin) -
                mediaCardGap - sceneHeightPx).coerceAtLeast(0)
            minOf(requested, available)
        } else {
            0
        }
        // 下方模式:媒体卡上移量跟随本帧真实歌词卡高度,行数变化时卡片让出对应空间。
        val belowShiftPx = if (pinnedBelowMediaHeader && mediaHeaderTop != null) {
            val requested = sceneHeightPx + mediaCardGap
            val available = (mediaHeaderTop - (clockBottom + margin)).coerceAtLeast(0)
            minOf(requested, available)
        } else {
            0
        }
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
        // 只有歌词真的放在媒体卡下方(pinned 分支)时,才用「卡上移腾空间」的让位。
        // 歌词被放到媒体卡上方(通知/焦点障碍把可用区切到上方)时,按「卡片原厂顶边 -
        // 歌词底边 - 间距」收拢距离:让位量跟随歌词实际高度,最低一行也不会离得太远。
        val usedPinnedBelowRegion = pinnedBelowMediaHeader && !hmcReachBottom &&
            aboveRegion == null && belowFallbackRegion == null && obstacleTop == null &&
            !(islandReplacesCard && hmcPillTop != null)
        val gapCloseShiftPx = if (pinnedBelowMediaHeader && !usedPinnedBelowRegion) {
            val stockTop = mediaCardTopRaw ?: mediaHeaderTop
            stockTop?.let { (it - (rect.bottom + mediaCardGap)).coerceAtLeast(0) } ?: 0
        } else {
            0
        }
        val mediaHeaderOffsetPx = when {
            usesAboveMediaAnchor -> -aboveShiftPx
            usedPinnedBelowRegion -> -belowShiftPx
            pinnedBelowMediaHeader -> -gapCloseShiftPx
            else -> 0
        }
        val notificationOffsetPx = when {
            usesAboveMediaAnchor -> -aboveShiftPx
            usedPinnedBelowRegion ->
                -belowShiftPx + mediaCardGap + rect.height + notificationGap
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
        val hostLocation = IntArray(2).also(host::getLocationOnScreen)
        for (name in listOf("focused_notif_content_remote", "focus_pager", "focus_status")) {
            val id = idOf(name)
            if (id == 0) continue
            val view = runCatching { overlay.findViewById<View>(id) }.getOrNull() ?: continue
            if (!view.isShown || view.width <= 0 || view.height <= 0) continue
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            val top = location[1] - hostLocation[1]
            if (top >= minTop) return top
        }
        val location = IntArray(2)
        overlay.getLocationOnScreen(location)
        val top = location[1] - hostLocation[1]
        return top.takeIf { it >= minTop && overlay.height < host.height / 2 }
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
        val minHeight = (32f * host.resources.displayMetrics.density).toInt()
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
            val className = notificationContentClassName(child)?.substringAfterLast('.')
                ?: child.javaClass.name.substringAfterLast('.')
            val isMediaHeader = className == "MiuiMediaHeaderView" ||
                className.contains("MediaHeader", ignoreCase = true) ||
                className.contains("MediaControl", ignoreCase = true)
            if (!isMediaHeader) continue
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

    private fun buildSurface(host: FrameLayout): FrameLayout {
        val density = host.resources.displayMetrics.density
        return FrameLayout(host.context).apply {
            tag = SURFACE_TAG
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isClickable = false
            isLongClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            sceneCard = FrameLayout(context).also { card ->
                card.visibility = View.GONE
                card.isClickable = false
                card.isLongClickable = false
                card.isFocusable = false
                card.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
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
                if (!HMC_ISLAND_BACKEND) {
                islandView = HmcMiniPlayerView(context).also { island ->
                    island.setOnTogglePlayback { toggleMediaPlayback(context) }
                    island.setOnSkipRequest { next -> skipMediaPlayback(context, next) }
                    // Above the shortcut row: the lyric surface itself sits at index 0 and the
                    // shortcut buttons are above it, so the pill has to live on the host.
                    val slot = findShortcutViews(host)?.first?.let { layerSlot(host, it) }
                        ?: host.childCount
                    host.addView(island, slot, FrameLayout.LayoutParams(0, 0))
                }
                noteCapsule = HmcNotificationCapsuleView(context).also { note ->
                    note.visibility = View.GONE
                    val slot = findShortcutViews(host)?.first?.let { layerSlot(host, it) }
                        ?: host.childCount
                    host.addView(note, slot, FrameLayout.LayoutParams(0, 0))
                }
                focusCapsule = HmcNotificationCapsuleView(context).also { focus ->
                    focus.visibility = View.GONE
                    val slot = findShortcutViews(host)?.first?.let { layerSlot(host, it) }
                        ?: host.childCount
                    host.addView(focus, slot, FrameLayout.LayoutParams(0, 0))
                }
                islandController = MediaIslandController(checkNotNull(islandView)).also {
                    it.bindGestures()
                    // A capsule tap/swipe that expands or folds the card changes which view
                    // represents the media: re-lay the row (and release the hide hook) now,
                    // not on the next unrelated refresh (2026-11-28).
                    it.onCollapsedChanged = { requestRefresh() }
                }
                IslandTouchRouter.bind(islandView)
                IslandTouchRouter.bindNotes(noteCapsule)
                IslandTouchRouter.bindRow(islandRowHost)
                // The magazine lock screen can dispatch through a modal window the shade hook
                // does not see; the islands take the same gestures directly as well.
                IslandTouchRouter.attach(islandView)
                IslandTouchRouter.attach(noteCapsule)
                IslandTouchRouter.bindCard(
                    { islandController?.cardForGesture() },
                    {
                        islandController?.collapse()
                        // The row's frame still has mediaW=0 (card out); re-lay it now so the
                        // media capsule comes back the moment the card folds (2026-11-28).
                        requestRefresh()
                    }
                )
                }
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
        if (!styleChanged && !appearanceChanged) return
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
        hideFocusRows(false)
        surface?.keepScreenOn = false
        surface?.visibility = View.GONE
        sceneCard?.visibility = View.GONE
        islandController?.setAvailable(false)
        rowAnim?.cancel()
        rowAnim = null
        rowAnimating = false
        rowDragging = false
        islandView?.stop()
        islandView?.visibility = View.GONE
        noteCapsule?.visibility = View.GONE
        focusCapsule?.visibility = View.GONE
        focusFolded = false
        lastFocusRowCount = 0
        lastFocusLabel = ""
        lastOrdinaryCount = 0
        lastIslandIcon = null
        sessionPlaying = null
        hideOemNumState(false)
        lyricCanvas?.stop()
        progressView?.stop()
        progressView?.visibility = View.GONE
        lyricCanvas?.visibility = View.GONE
        lastRenderContent = null
    }

    private fun detachCurrent() {
        hideFocusRows(false)
        attachmentGeneration++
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
        islandView?.stop()
        islandController?.reset()
        IslandTouchRouter.bind(null)
        IslandTouchRouter.bindNotes(null)
        IslandTouchRouter.bindRow(null)
        IslandTouchRouter.bindCard(null, null)
        HmcMain.onIslandLayoutChanged = null
        rowAnim?.cancel()
        rowAnim = null
        rowAnimating = false
        rowDragging = false
        rowActive = false
        rowState = IslandRowState(big = IslandSlot.MEDIA, split = false)
        lastLeftLimit = -1f
        lastRightLimit = -1f
        stickyFocusRows.clear()
        notesExpanded = false
        lastHasNotes = false
        lastRowFrame = null
        noteCapsule?.visibility = View.GONE
        focusCapsule?.visibility = View.GONE
        focusFolded = false
        lastFocusRowCount = 0
        lastFocusLabel = ""
        lastOrdinaryCount = 0
        lastIslandIcon = null
        sessionPlaying = null
        hideOemNumState(false)
        islandView?.let { island -> (island.parent as? ViewGroup)?.removeView(island) }
        noteCapsule?.let { note -> (note.parent as? ViewGroup)?.removeView(note) }
        focusCapsule?.let { focus -> (focus.parent as? ViewGroup)?.removeView(focus) }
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
        islandView = null
        islandController = null
        noteCapsule = null
        focusCapsule = null
        progressView = null
        latestSnapshot = null
        lastVisibleSnapshot = null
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
        controllerRef.clear()
        rootRef.clear()
        hostRef.clear()
    }

    override fun transitionRectInWindow(): TransitionRect? =
        if (reverseAnchorGateActive) null else transitionRectInWindow(sceneCard)

    override fun presentationRectInWindow(): TransitionRect? =
        presentationRectInWindow(sceneCard)

    override fun setSceneRole(role: LinkageSceneRole) {
        if (sceneRole == role) return
        sceneRole = role
        val active = isSceneActive()
        lyricCanvas?.setSceneActive(active)
        progressView?.setSceneActive(active)
        if (!active) hideSurface()
    }

    override fun setHandoffActive(active: Boolean) {
        handoffActive = active
        lyricCanvas?.setHandoffActive(active)
        val reverse = active && sceneRole == LinkageSceneRole.TRANSITION_TARGET
        if (reverse) {
            reverseExpectedRect = settledRectTracker.settledRect(SystemClock.elapsedRealtime())
            reverseAnchorGateActive = true
            reverseAnchorGate.start(SystemClock.elapsedRealtime(), reverseExpectedRect)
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
        fadeOutLinkageView(sceneCard, durationMs)
    }

    override fun resetTransition() {
        clearReverseAnchorGate()
        transitionFailedHidden = false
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
            "${profile.islandGestures}/${profile.mediaCardTitleTap}"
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
