package com.eza.hyperglow.root.lockscreen

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.ViewGroup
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

internal object LockscreenSurfaceController : SystemUiLyricSubscriber, LinkageSurface {
    private const val TAG = "LockscreenSurface"
    private const val SURFACE_TAG = "hyper_aod_lyrics_lockscreen_surface"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var attachmentGeneration = 0L
    private var controllerRef = WeakReference<Any>(null)
    private var rootRef = WeakReference<ViewGroup>(null)
    private var hostRef = WeakReference<FrameLayout>(null)
    private var surface: FrameLayout? = null
    private var sceneCard: FrameLayout? = null
    private var cardBackgroundView: AdaptiveLyricCardBackgroundView? = null
    private var lyricCanvas: AodLyricCanvasView? = null
    private var progressView: MediaProgressView? = null
    private var latestSnapshot: LyricSnapshot? = null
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
        latestSnapshot = null
        lastVisibleSnapshot = null
        retainedMediaSnapshot = null
        retentionAnchor = null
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
        hideSurface()
    }

    override fun onCustomization(configuration: CompiledCustomization) {
        customization = configuration
        val receivedLock = configuration.profiles[SceneCompiler.SURFACE_LOCKSCREEN]
        // 诊断留痕:与 AodSurfaceController 同款,确认锁屏控制器收到配置及收到的档位。
        HookLogger.w(
            TAG,
            "Customization received: lockAnim=${receivedLock?.animation} " +
                "lockGlow=${receivedLock?.glow} rtNull=${runtimeProfile == null}"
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
        val wasVisible = directSurface.visibility == View.VISIBLE && canvas.visibility == View.VISIBLE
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
        LyricReserveState.update(
            stack,
            header,
            if (visible) layoutResult?.mediaHeaderOffsetPx ?: 0 else 0,
            if (visible) layoutResult?.notificationOffsetPx ?: 0 else 0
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
            visible -> View.VISIBLE
            anchorPending -> View.INVISIBLE
            else -> View.GONE
        }
        if (directSurface.visibility != targetVisibility) {
            directSurface.visibility = targetVisibility
        }
        sceneCard?.let { card ->
            if (card.visibility != targetVisibility) card.visibility = targetVisibility
        }
        if (canvas.visibility != targetVisibility) {
            canvas.visibility = targetVisibility
        }
        val progressEnabled = layoutResult?.progressVisible == true
        val showProgress = visible && progressEnabled && eligibleSnapshot.durationMs > 0L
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
        if (!visible) {
            canvas.stop()
            progressView?.stop()
        } else {
            val renderContent = eligibleSnapshot.renderContent()
            val renderProfile = checkNotNull(layoutResult) {
                "visible lockscreen implies a layout result"
            }.profile
            if (!wasVisible || renderContent != lastRenderContent ||
                renderProfile != lastRenderedProfile
            ) {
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
        val notificationBounds = resolveNotificationBounds(controller, host)
        val profile = currentLockscreenProfile()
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
        val mediaHeaderTop = if (aboveMedia || reserveEnabled) {
            resolveVisibleMediaHeaderTop(controller, host)
        } else {
            null
        }
        val mediaHeaderBottom = if (reserveEnabled || aboveMedia) {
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
        // lyricLineLimit=0 时估算值是 +∞:先按屏高收敛,避免 Int 溢出成负数。
        val estimatedSceneHeightPx = estimatedLockscreenSceneHeight(profile, density, fontScale)
            .coerceAtMost(host.height.toFloat())
            .roundToInt()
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
            val requested = estimatedSceneHeightPx + mediaCardGap
            val available = (mediaHeaderTop - (clockBottom + margin) -
                mediaCardGap - estimatedSceneHeightPx).coerceAtLeast(0)
            minOf(requested, available)
        } else {
            0
        }
        // 下方模式:媒体卡也要上移,把「卡片高度 + 间距」从卡下腾出来;上移量用估算值,
        // 歌词行数变化只改通知位移,不再推动媒体卡。
        val belowShiftPx = if (pinnedBelowMediaHeader && mediaHeaderTop != null) {
            val requested = estimatedSceneHeightPx + mediaCardGap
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
            aboveRegion != null -> aboveRegion
            belowFallbackRegion != null -> belowFallbackRegion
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
            avoidsNotifications -> lockscreenCardRegionAfterNotifications(
                host.width,
                host.height,
                clockBottom,
                margin,
                notificationGap,
                bottomReserve,
                notificationBounds
            )
            else -> largestLockscreenFreeRegion(
                host.width,
                host.height,
                clockBottom,
                margin,
                bottomReserve,
                notificationBounds
            )
        }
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
        // 自适应卡片高度:宽度与高度无关,先按放置宽(卡片样式取通知宽)定内容宽,再实测内容
        // 自然堆叠高;「高度」设置仍是上限,设置估算只兜底无内容/未测量时。
        val placementWidth = freeRegion.width * placementWidthFraction
        val placedLeft = freeRegion.left + (freeRegion.width - placementWidth) / 2f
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
        // 上方可用区成立时用「贴媒体卡底部」的锚点(通知切段时换成通知块外侧的窄带)。
        // 上方被通知挤没、退到媒体卡下方时回到常规 below_stock_clock 锚点。
        val usesAboveMediaAnchor = aboveMedia && aboveRegion != null
        val usesBelowMediaFallback = aboveRegion == null && belowFallbackRegion != null
        val placementProfile = when {
            // 上方模式:卡片贴住预留区底部(媒体卡上方),高度变化向上生长。
            usesAboveMediaAnchor -> profile.copy(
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
        val mediaHeaderOffsetPx = when {
            usesAboveMediaAnchor -> -aboveShiftPx
            pinnedBelowMediaHeader -> -belowShiftPx
            else -> 0
        }
        val notificationOffsetPx = when {
            usesAboveMediaAnchor -> -aboveShiftPx
            pinnedBelowMediaHeader ->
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
                    lockscreenNotificationCandidateFromLayout(
                        className = className,
                        stackLeft = stackPosition.first - notification.scrollX,
                        stackTop = stackPosition.second - notification.scrollY,
                        childX = child.x,
                        childY = child.y,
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

    private fun logVisibilityDiagnostic(
        visible: Boolean,
        inputs: LockscreenVisibilityInputs
    ) {
        if (!HookLogger.traceEnabled) return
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
        HookLogger.i(TAG, "Visibility $diagnostic")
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
        surface?.keepScreenOn = false
        surface?.visibility = View.GONE
        sceneCard?.visibility = View.GONE
        lyricCanvas?.stop()
        progressView?.stop()
        progressView?.visibility = View.GONE
        lyricCanvas?.visibility = View.GONE
        lastRenderContent = null
    }

    private fun detachCurrent() {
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
        progressView?.stop()
        surface?.keepScreenOn = false
        surface?.let { directSurface ->
            (directSurface.parent as? ViewGroup)?.removeView(directSurface)
        }
        surface = null
        sceneCard = null
        cardBackgroundView = null
        lyricCanvas = null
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
            "snapAnim=${snapshot.animationMode} snapGlow=${snapshot.glowMode}"
        if (key == lastRenderProbeKey) return
        lastRenderProbeKey = key
        HookLogger.w(TAG, "Render profile probe: $key")
    }

    private fun isSceneActive(): Boolean = sceneRole != LinkageSceneRole.INACTIVE

    private fun canRenderLockscreen(
        snapshot: LyricSnapshot,
        allowExpired: Boolean = false
    ): Boolean =
        isSceneActive() && shouldRenderLockscreenSnapshot(
            if (allowExpired) snapshot.copy(updatedAtElapsedMs = SystemClock.elapsedRealtime()) else snapshot,
            profileEnabled = lockscreenProfile()?.enabled != false,
            transitionFailed = transitionFailedHidden,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )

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
