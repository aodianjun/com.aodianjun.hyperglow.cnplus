package com.eza.hyperglow.root.aod

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.eza.hyperglow.BuildConfig
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.SurfaceEvidence
import com.eza.hyperglow.root.readHierarchyField
import com.eza.hyperglow.aod.AOD_ROTATION_MODE_PORTRAIT
import com.eza.hyperglow.aod.DEFAULT_CANVAS_PADDING_PERCENT
import com.eza.hyperglow.aod.DEFAULT_FULLSCREEN_SAFE_MARGIN_PERCENT
import com.eza.hyperglow.aod.SpectrumFrame
import com.eza.hyperglow.customization.spectrumWidgetHeightDp
import com.eza.hyperglow.aod.tailTimeoutActive
import com.eza.hyperglow.customization.CompiledCustomization
import com.eza.hyperglow.customization.metadataExpectedExtraLines
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.root.capability.XiaomiCapability
import com.eza.hyperglow.root.capability.XiaomiCapabilityResolver
import com.eza.hyperglow.root.projection.LyricKeepAliveSignal
import com.eza.hyperglow.root.projection.LyricRenderContent
import com.eza.hyperglow.root.utils.PlatformVersion
import com.eza.hyperglow.root.projection.LyricRetentionAnchor
import com.eza.hyperglow.root.projection.LyricSnapshot
import com.eza.hyperglow.root.projection.LyricSurfaceKind
import com.eza.hyperglow.root.projection.SystemUiLyricProjectionRuntime
import com.eza.hyperglow.root.projection.SystemUiLyricSubscriber
import com.eza.hyperglow.root.projection.isAuthorizedForPresentation
import com.eza.hyperglow.root.projection.nextLyricRetentionAnchor
import com.eza.hyperglow.root.projection.pauseLingerRemainingMs
import com.eza.hyperglow.root.projection.shouldRenewAodDraw
import com.eza.hyperglow.root.projection.shouldRequestAodWake
import com.eza.hyperglow.root.surface.SurfaceEnvironment
import com.eza.hyperglow.root.surface.PlacementEngine
import com.eza.hyperglow.root.surface.PlacementEnvironment
import com.eza.hyperglow.root.surface.PlacementRect
import com.eza.hyperglow.root.surface.WidgetMeasurement
import com.eza.hyperglow.root.transition.LinkageSceneRole
import com.eza.hyperglow.root.transition.LinkageSurface
import com.eza.hyperglow.root.transition.LinkageTransitionCoordinator
import com.eza.hyperglow.root.transition.SystemUiClockMorphHook
import com.eza.hyperglow.root.transition.TransitionRect
import com.eza.hyperglow.root.transition.animateLinkageView
import com.eza.hyperglow.root.transition.fadeOutLinkageView
import com.eza.hyperglow.root.transition.LinkageLineSnapshot
import com.eza.hyperglow.root.transition.LinkageGlyphOnScreen
import com.eza.hyperglow.root.transition.SurfaceAlignmentAnchor
import com.eza.hyperglow.root.transition.captureViewRect
import com.eza.hyperglow.root.transition.presentationRectInWindow
import com.eza.hyperglow.root.transition.viewRectOnScreen
import com.eza.hyperglow.root.transition.fadeInLinkageView
import com.eza.hyperglow.root.transition.resetLinkageView
import com.eza.hyperglow.root.transition.transitionRectInWindow
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

internal object AodSurfaceController : SystemUiLyricSubscriber, LinkageSurface {
    private const val TAG = "AodSurfaceController"
    private const val SURFACE_TAG = "hyper_aod_lyrics_surface"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val positionUpdates = AodPositionUpdateCoalescer()
    private var attachmentGeneration = 0L
    private var environment = SurfaceEnvironment(LyricSurfaceKind.AOD, 0L)
    private var rootRef = WeakReference<ViewGroup>(null)
    private var burnInContainerRef = WeakReference<ViewGroup>(null)
    private var surface: LinearLayout? = null
    private var lyricCanvas: AodLyricCanvasView? = null
    private var spicyAnimationView: AodSpicyAnimationView? = null
    private var latestSnapshot: LyricSnapshot? = null

    /** 保活时长定时器已到点：歌词面已关闭，等新会话（expired 复位）再重新打开。 */
    private var lyricsWindowEnded = false
    private var lastVisibleSnapshot: LyricSnapshot? = null
    private var retainedMediaSnapshot: LyricSnapshot? = null
    private var retentionAnchor: LyricRetentionAnchor? = null
    private var stockMediaPlayerPresent = false
    private var customization: CompiledCustomization? = null
    private var runtimeProfile: CompiledSurfaceProfile? = null
    private var lastRenderContent: LyricRenderContent? = null
    /** 视觉内容签名（去掉位置/采样时刻/speed）：用于判断是否需要内容变化短脉冲。 */
    private var lastVisualContentKey: LyricRenderContent? = null
    /**
     * 内容感知续期测试包开关：Debug 包启用静态/行级“只按内容变化打短脉冲”，
     * Release 保持原连续续期。所有决策都会写 wakeProbe 日志。
     */
    private val contentAwareWakeRenewalEnabled = BuildConfig.DEBUG
    private var lastWakeSignal = Long.MIN_VALUE
    private var sceneRole = LinkageSceneRole.INACTIVE
    private var handoffActive = false
    /** True after the target surface applied layout + styled content for the current transition. */
    @Volatile private var handoffLayoutReady = false
    /** Persistent align-to-lockscreen translation owned by [alignSurfaceToLockscreenActiveLine]. */
    private var alignmentTranslationY = 0f
    private var transitionFailedHidden = false
    private var lastLayoutBlockTrace: String? = null
    private var lastSnapshotTrace: String? = null
    private var lastBrightClockMorphPhase: Boolean? = null
    private var lastClockGeometryAuthority: String? = null
    private var lastClockReserveFallback: AodRenderedClockBounds? = null
    private var lastDrawWakePulseResult: AodDrawWakePulseResult? = null
    private var lastDrawWakeRuntimeClass = ""
    private var postHandoffDiagnosticGeneration = 0L
    private var postHandoffEarlyGeneration = -1L
    private var postHandoffLateGeneration = -1L
    private var rememberedPhysicalClockBounds: AodRenderedClockBounds? = null
    private var rememberedPhysicalClockRootHeight = 0
    /** rememberedPhysicalClockBounds 最近一次写入的单调时钟,用于判断缓存是否已过期。 */
    private var rememberedPhysicalClockBoundsSinceElapsedMs = Long.MIN_VALUE
    @Volatile private var stockWidgetControlActive = false
    @Volatile private var suppressStockAodContent = false
    @Volatile private var suppressGateActive = false
    @Volatile private var clockPinActive = false
    @Volatile private var currentRotationStep = AodOrientationStep.PORTRAIT
    private var aodRotateWithDevice = false
    private var aodLandscapeFullscreen = false
    private var aodRotationMode = AOD_ROTATION_MODE_PORTRAIT
    private var aodRotationSettleMs = 1_000L
    /** 系统时钟保留区:抑制系统内容前最后一次实测的物理时钟顶部位置。 */
    private var stockClockReserveTop: Int? = null
    @Volatile private var burnInPattern = "static_bottom"
    private var burnInIntervalMs = 60_000L
    private var sceneZone = AodSceneZone.STOCK
    private var controlledClockTop: Int? = null
    private var controlledClockBottom: Int? = null
    private var controlledLyricTopSafe: Int? = null
    private var systemUiClockBounds: AodRenderedClockBounds? = null
    private var aodControllerClockBounds: AodRenderedClockBounds? = null
    private var renderedClockBounds: AodRenderedClockBounds? = null
    private var clockAnchor: AodClockAnchor? = null

    /** 根高度变化丢锚时继承的防抖记忆(旧锚 sinceElapsedMs),消费一次后清空。 */
    private var droppedAnchorHoldSinceMs: Long? = null
    private val renderedClockRootLocation = IntArray(2)
    private val renderedClockUnion = Rect()
    private val renderedClockScratch = Rect()
    private var displayManager: DisplayManager? = null
    private var observedDisplayId = -1
    private var lastObservedDisplayState = -1
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != observedDisplayId) return
            val state = rootRef.get()?.display?.state ?: return
            val changed = state != lastObservedDisplayState
            if (changed) {
                lastObservedDisplayState = state
                HookLogger.i(TAG, "AOD root display state=$state displayId=$displayId")
                if (state == Display.STATE_ON) {
                    rootRef.get()?.let(::releaseDrawWakeLock)
                }
            }
            LinkageTransitionCoordinator.onAodDisplayState(state)
            AodPowerCoordinator.onAodDisplayState(state)
            if (changed) {
                updateLifetimeGuard()
                requestGeometryUpdate()
            }
        }
    }
    private var pendingStockMotionUpdate: AodPositionUpdate? = null
    private var stockMotionRevealPending = false
    private var stockMotionTransitionActive = false
    private var stockMotionAlphaAnimationActive = false
    private var stockMotionAlphaCompletesTransition = false
    private var stockMotionAlphaStartedAt = 0L
    private var stockMotionAlphaDurationMs = 0L
    private var stockMotionAlphaFrom = 1f
    private var stockMotionAlphaTo = 1f
    private var drawWakeRenewalActive = false
    // Stock settle drift watchdog: MIUI moves the AOD clock to a burn-in initial
    // position about 10s after AOD entry (AODUpdatePositionController, translated via
    // setTranslationY, which never fires OnLayoutChange). The follow-up hook can miss it,
    // so we re-check the physical clock bounds on a schedule and force a geometry refresh.
    private var stockSettleCheckScheduled = false
    private var stockSettleCheckIndex = 0
    private val stockSettleCheckIntervals = longArrayOf(
        10_000L, 10_000L, 15_000L, 20_000L, 30_000L,
        40_000L, 60_000L, 80_000L, 120_000L, 160_000L, 240_000L
    )
    private val stockSettleCheck = object : Runnable {
        override fun run() {
            stockSettleCheckScheduled = false
            checkStockSettleDrift()
        }
    }

    private var renderStallWatchdogScheduled = false
    private var lastPlacedTrace: String? = null
    private var managedPositionRetryCount = 0
    private var managedPositionUnavailable = false
    private var initialRevealPending = true
    private var initialRevealActive = false
    private var initialRevealStartedAt = 0L
    private var initialRevealDurationMs = 0L
    private val pausedKeepAliveExpiry = Runnable {
        val retained = retainedMediaSnapshot ?: return@Runnable
        val expired = expirePausedAodKeepAlive(retained, SystemClock.elapsedRealtime())
        if (expired.keepAlive == retained.keepAlive) return@Runnable
        retainedMediaSnapshot = expired
        latestSnapshot = latestSnapshot?.copy(keepAlive = expired.keepAlive)
        HookLogger.i(TAG, "Paused AOD keepalive grace expired")
        updateLifetimeGuard()
    }
    private val pauseLingerExpiry = object : Runnable {
        override fun run() {
            val retained = retainedMediaSnapshot?.takeIf { it.pauseRetentionEligible } ?: return
            val remaining = pauseLingerRemainingMs(
                retained.sampledAtElapsedMs,
                customization?.pauseLingerMs ?: 5_000L,
                SystemClock.elapsedRealtime()
            )
            if (remaining != null) {
                if (remaining != Long.MAX_VALUE) mainHandler.postDelayed(this, remaining)
                return
            }
            retainedMediaSnapshot = null
            retentionAnchor = null
            lastVisibleSnapshot = null
            latestSnapshot = latestSnapshot?.takeUnless { it === retained }
            setStockWidgetControlActive(false)
            hideSurfaceOnly(pulse = false)
        }
    }
    private val layoutChangeListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        requestGeometryUpdate()
    }
    private val clockGeometryPreDrawListener = ViewTreeObserver.OnPreDrawListener {
        val root = rootRef.get()
        val burnInContainer = burnInContainerRef.get()
        root?.display?.state?.let(LinkageTransitionCoordinator::onAodDisplayState)
        val snapshot = latestSnapshot
        val brightClockMorph = root?.let(::isBrightClockMorphPhase) == true
        val exactSystemUiBounds = root?.let(SystemUiClockMorphHook::renderedBoundsInRoot)
        val exactAodControllerBounds = root?.let(AodPositionHook::renderedTargetBoundsInRoot)
        val exactBoundsChanged = exactSystemUiBounds != systemUiClockBounds ||
            exactAodControllerBounds != aodControllerClockBounds
        if (exactBoundsChanged) {
            systemUiClockBounds = exactSystemUiBounds
            aodControllerClockBounds = exactAodControllerBounds
            requestGeometryUpdate()
        } else if (!brightClockMorph &&
            !stockWidgetControlActive && root != null && burnInContainer != null &&
            snapshot != null && canRenderAod(snapshot)
        ) {
            val nextBounds = renderedStockClockBounds(
                root,
                burnInContainer,
                renderedClockBounds
            )
            if (nextBounds != null && nextBounds != renderedClockBounds) {
                renderedClockBounds = nextBounds
                requestGeometryUpdate()
            }
        }
        true
    }
    private val geometryUpdate = Runnable {
        val update = positionUpdates.drain(attachmentGeneration) ?: return@Runnable
        environment = environment.copy(
            burnInTranslationX = update.translationX,
            burnInTranslationY = update.translationY,
            safeBottom = update.safeBottom
        )
        sceneZone = update.zone
        controlledClockTop = update.clockTop
        controlledClockBottom = update.clockBottom
        controlledLyricTopSafe = update.lyricTopSafe
        val root = rootRef.get() ?: return@Runnable
        val burnInContainer = burnInContainerRef.get() ?: return@Runnable
        val directSurface = surface ?: return@Runnable
        layoutSurface(root, burnInContainer, directSurface)
    }
    private val stockMotionSettleTimeout = Runnable {
        settleStockMotion("timeout")
    }

    private fun settleStockMotion(source: String) {
        val update = pendingStockMotionUpdate ?: return
        pendingStockMotionUpdate = null
        if (update.generation != attachmentGeneration) return
        stockMotionRevealPending = true
        HookLogger.i(TAG, "Stock scene motion settled source=$source zone=${update.zone}")
        enqueueGeometryUpdate(update)
    }
    private val stockMotionAlphaFrame = object : Runnable {
        override fun run() {
            if (!stockMotionAlphaAnimationActive) return
            val directSurface = surface ?: return cancelStockMotionTransition(resetAlpha = false)
            val elapsed = (SystemClock.elapsedRealtime() - stockMotionAlphaStartedAt)
                .coerceAtLeast(0L)
            val linear = (elapsed / stockMotionAlphaDurationMs.coerceAtLeast(1L).toFloat())
                .coerceIn(0f, 1f)
            val progress = smoothAodRevealProgress(linear)
            directSurface.alpha = stockMotionAlphaFrom +
                (stockMotionAlphaTo - stockMotionAlphaFrom) * progress
            directSurface.invalidate()
            rootRef.get()?.invalidate()
            if (linear < 1f) {
                mainHandler.postDelayed(this, AOD_ANIMATION_FRAME_MS)
            } else {
                stockMotionAlphaAnimationActive = false
                directSurface.alpha = stockMotionAlphaTo
                if (stockMotionAlphaCompletesTransition) {
                    stockMotionTransitionActive = false
                    stockMotionAlphaCompletesTransition = false
                }
            }
        }
    }
    private val drawWakeRenewal = object : Runnable {
        override fun run() {
            if (!drawWakeRenewalActive) {
                wakeProbe("renewal-tick skipped active=false")
                return
            }
            val root = rootRef.get()
            if (root == null || !isSceneActive()) {
                wakeProbe("renewal-tick stop root=${root != null} scene=${isSceneActive()}")
                setDrawWakeRenewalActive(false)
                return
            }
            val profile = currentWakeContentProfile()
            wakeProbe(
                "renewal-tick interval=${DRAW_WAKE_RENEW_INTERVAL_MS} " +
                    "content=[${profile.summary()}]"
            )
            pulseDrawWakeLock(root, DRAW_WAKE_LOCK_MS, "renewal-tick")
            mainHandler.postDelayed(this, DRAW_WAKE_RENEW_INTERVAL_MS)
        }
    }
    /**
     * 渲染停摆看门狗(issue #6):切歌 + 锁屏过渡并发窗口里,快照应用链路可能停摆、
     * Draw wake renewal 被关掉后没有任何事件再把它拉起来,画布节律也随之停止,
     * AOD 只能等下一次锁屏 attach 重放才恢复。看门狗在「息屏 + 已附着 + 场景激活 +
     * 快照可渲染 + 仍在播放」时周期自检,发现停摆就强制重放快照并补画布唤醒脉冲。
     */
    private val renderStallWatchdog = object : Runnable {
        override fun run() {
            if (!renderStallWatchdogScheduled) return
            mainHandler.postDelayed(this, RENDER_STALL_WATCHDOG_INTERVAL_MS)
            runCatching { recoverRenderStallIfNeeded() }
        }
    }
    private val postHandoffDiagnosticEarly = Runnable {
        logPostHandoffSurfaceState("+1s", postHandoffEarlyGeneration)
    }
    private val postHandoffDiagnosticLate = Runnable {
        logPostHandoffSurfaceState("+7s", postHandoffLateGeneration)
    }
    private val initialRevealFrame = object : Runnable {
        override fun run() {
            if (!initialRevealActive) return
            val directSurface = surface ?: return finishInitialReveal()
            val elapsed = (SystemClock.elapsedRealtime() - initialRevealStartedAt).coerceAtLeast(0L)
            val linear = (elapsed / initialRevealDurationMs.coerceAtLeast(1L).toFloat())
                .coerceIn(0f, 1f)
            directSurface.alpha = smoothAodRevealProgress(linear)
            directSurface.invalidate()
            rootRef.get()?.invalidate()
            if (linear < 1f) mainHandler.postDelayed(this, AOD_ANIMATION_FRAME_MS)
            else finishInitialReveal()
        }
    }
    private val managedBurnInStart = object : Runnable {
        override fun run() {
            if (!stockWidgetControlActive) return
            if (AodPositionHook.hasManagedPosition() ||
                AodPositionHook.advanceManagedPosition(burnInPattern, animated = false)
            ) {
                managedPositionRetryCount = 0
                if (managedAodPatternRepeats(burnInPattern)) {
                    mainHandler.postDelayed(managedBurnInAdvance, burnInIntervalMs)
                }
            } else {
                managedPositionRetryCount++
                if (shouldRetryManagedAodPosition(
                        managedPositionRetryCount,
                        MAX_MANAGED_POSITION_RETRIES
                    )
                ) {
                    mainHandler.postDelayed(this, MANAGED_BURN_IN_RETRY_MS)
                } else {
                    // The controller geometry never resolved on this ROM. Release managed
                    // control so the scene follows Xiaomi's stock clock (enabling the
                    // stock-geometry measurement path) instead of staying pinned to the
                    // initial top fallback with control nominally still on. 仅限「实时跟随
                    // 系统时钟」开启:锚定(固定)模式下时钟由 integral pin 接管,耗尽只记
                    // 日志,不释放控制、不置 latch(issue #33 锚定优先)。
                    val aodClockFollow = currentAodProfile().aodClockFollow
                    if (shouldReleaseManagedControlOnExhaustion(aodClockFollow)) {
                        managedPositionUnavailable = true
                        setStockWidgetControlActive(false)
                    }
                    HookLogger.i(TAG, "Managed AOD position unavailable; using stock geometry")
                }
            }
        }
    }
    private val managedBurnInAdvance = object : Runnable {
        override fun run() {
            if (!stockWidgetControlActive) return
            if (!managedAodPatternRepeats(burnInPattern)) return
            val moved = AodPositionHook.advanceManagedPosition(burnInPattern)
            mainHandler.postDelayed(
                this,
                if (moved) burnInIntervalMs else MANAGED_BURN_IN_RETRY_MS
            )
        }
    }

    override val surfaceKind = LyricSurfaceKind.AOD
    override val linkageSurfaceKind = LyricSurfaceKind.AOD

    fun attach(root: ViewGroup) {
        wakeProbe("attach-request root=${root.javaClass.name} ${root.width}x${root.height}")
        mainHandler.post {
            runCatching {
                HookLogger.i(
                    TAG,
                    "attach requested root=${root.javaClass.name} ${root.width}x${root.height}"
                )
                // AOD root 已经加载,用它所在的 loader 刷新 AOD 探针,避免能力上报端
                // 因为没看到 classloader 事件而继续把 AOD 符号当成 pending。
                XiaomiCapabilityResolver.observeAodLoader(root.javaClass.classLoader)
                XiaomiCapabilityResolver.observeContext(root.context)
                SystemUiLyricProjectionRuntime.projection.reportCapabilities()
                if (!XiaomiCapabilityResolver.hasCapability(XiaomiCapability.AOD_SURFACE)) {
                    if (rootRef.get() != null || surface != null) detachCurrent()
                    val report = XiaomiCapabilityResolver.snapshot()
                    HookLogger.w(
                        TAG,
                        "AOD surface capability unavailable; surface disabled " +
                            "aodSurface=${report.symbols.aodSurface} " +
                            "aodHostContainer=${report.symbols.aodHostContainer} " +
                            "profile=${report.profileState.wireValue}"
                    )
                    SurfaceEvidence.once("aod_surface_disabled_capability")
                    return@runCatching
                }

                val burnInContainer = findBurnInContainer(root) ?: run {
                    val fields = runCatching {
                        root.javaClass.declaredFields
                            .joinToString(",") { "${it.name}:${it.type.simpleName}" }
                    }.getOrDefault("<unreadable>")
                    HookLogger.w(
                        TAG,
                        "mTableModeContainer unavailable; surface disabled. Fields: $fields"
                    )
                    SurfaceEvidence.once("aod_surface_disabled_container")
                    return@runCatching
                }
                HookLogger.i(TAG, "Burn-in container resolved; building surface")
                if (rootRef.get() === root && surface != null) return@runCatching
                detachCurrent()
                attachmentGeneration++
                environment = SurfaceEnvironment(
                    LyricSurfaceKind.AOD,
                    attachmentGeneration,
                    fullAodSupported = XiaomiCapabilityResolver.hasCapability(
                        XiaomiCapability.FULL_AOD
                    ),
                    videoDepthSupported = XiaomiCapabilityResolver.hasCapability(
                        XiaomiCapability.VIDEO_DEPTH
                    )
                )
                rootRef = WeakReference(root)
                burnInContainerRef = WeakReference(burnInContainer)
                observeDisplayState(root)
                AodPositionHook.observeAodRoot(root)
                if (clockAnchor == null) {
                    val nowSeedingElapsedMs = SystemClock.elapsedRealtime()
                    rememberedPhysicalClockBounds
                        ?.takeIf { rememberedPhysicalClockRootHeight == root.height }
                        ?.takeIf {
                            nowSeedingElapsedMs - rememberedPhysicalClockBoundsSinceElapsedMs <=
                                REMEMBERED_CLOCK_MAX_AGE_MS
                        }
                        ?.let { b ->
                            clockAnchor = AodClockAnchor(b.top, b.bottom, nowSeedingElapsedMs)
                            HookLogger.i(TAG, "Anchor seeded from remembered bounds ${b.top}..${b.bottom} (re-attach throttle)")
                        }
                } else if (rememberedPhysicalClockRootHeight != root.height) {
                    // 根高度变化丢弃锚时继承防抖记忆(issue #23 建议三):新锚的 hold 窗口
                    // 从旧锚的确认时刻起算,而不是重新计满 40s。
                    droppedAnchorHoldSinceMs = clockAnchor?.sinceElapsedMs
                    clockAnchor = null
                    HookLogger.i(
                        TAG,
                        "Display root height changed; anchor dropped (hold since inherited=" +
                            "$droppedAnchorHoldSinceMs)"
                    )
                }
                val directSurface = buildSurface(root)
                surface = directSurface
                root.overlay.add(directSurface)
                root.addOnLayoutChangeListener(layoutChangeListener)
                burnInContainer.addOnLayoutChangeListener(layoutChangeListener)
                burnInContainer.viewTreeObserver.addOnPreDrawListener(
                    clockGeometryPreDrawListener
                )
                LinkageTransitionCoordinator.registerSurface(this)
                AodPowerCoordinator.onSurfaceAttached()
                startRenderStallWatchdog()
                startStockSettleWatchdog()
                LinkageTransitionCoordinator.onAodSurfaceMode(AodPositionHook.isLinkageMode())
                val windowEnded = lyricsWindowEnded ||
                    latestSnapshot?.keepAliveExpired == true ||
                    AodPowerCoordinator.isKeepAliveExpired()
                if (windowEnded) {
                    // 到点后重新 attach：不再压制原厂内容/钉时钟，保持歌词面隐藏。
                    releaseStockClock()
                } else {
                    applySuppressionAndRotation(latestSnapshot)
                }
                val generation = attachmentGeneration
                root.post {
                    if (generation == attachmentGeneration && rootRef.get() === root) {
                        root.display?.state?.let(LinkageTransitionCoordinator::onAodDisplayState)
                        if (windowEnded) {
                            hideSurfaceOnly(pulse = true)
                            return@post
                        }
                        val laidOut = layoutSurface(root, burnInContainer, directSurface)
                        HookLogger.i(
                            TAG,
                            "Attach layout replay result=$laidOut root=${root.width}x${root.height} " +
                                "snapshot=${latestSnapshot?.revision}"
                        )
                    }
                }
                SystemUiLyricProjectionRuntime.projection.attach(this, root.context)
                HookLogger.i(TAG, "Surface attached")
                SurfaceEvidence.once("aod_surface_attached")
            }.onFailure {
                runCatching { detachCurrent() }
                SurfaceEvidence.once("aod_surface_attach_failed")
                HookLogger.e(TAG, "Attach failed", it)
            }
        }
    }

    fun detach(root: ViewGroup) {
        wakeProbe("detach-request sameRoot=${rootRef.get() === root}")
        mainHandler.post {
            if (rootRef.get() !== root) return@post
            runCatching { detachCurrent() }
        }
    }

    fun onStockPositionUpdated(
        translationX: Float,
        translationY: Float,
        safeBottom: Int?,
        clockTop: Int?,
        clockBottom: Int?,
        lyricTopSafe: Int?,
        zone: AodSceneZone,
        zoneChanged: Boolean,
        animated: Boolean
    ) {
        val dispatch = dispatch@{
            val positionEnabled = latestSnapshot?.positionFollowingEnabled == true &&
                XiaomiCapabilityResolver.hasCapability(XiaomiCapability.AOD_POSITION_UPDATES)
            if (!positionEnabled && sceneZone == AodSceneZone.STOCK &&
                zone == AodSceneZone.STOCK && !zoneChanged &&
                pendingStockMotionUpdate == null
            ) return@dispatch
            val update = AodPositionUpdate(
                attachmentGeneration,
                translationX,
                translationY,
                safeBottom,
                clockTop,
                clockBottom,
                lyricTopSafe,
                zone
            )
            if (zoneChanged) {
                HookLogger.i(
                    TAG,
                    "Stock scene zone=$zone translation=($translationX,$translationY) " +
                        "clock=${clockTop ?: "?"}..${clockBottom ?: "?"}"
                )
            }
            if (zoneChanged && animated) {
                pendingStockMotionUpdate = update
                mainHandler.removeCallbacks(stockMotionSettleTimeout)
                fadeForStockMotion()
                mainHandler.postDelayed(stockMotionSettleTimeout, STOCK_MOTION_SETTLE_TIMEOUT_MS)
            } else if (pendingStockMotionUpdate != null && animated) {
                pendingStockMotionUpdate = update
            } else {
                if (!animated) {
                    pendingStockMotionUpdate = null
                    mainHandler.removeCallbacks(stockMotionSettleTimeout)
                    cancelStockMotionTransition(resetAlpha = true)
                }
                enqueueGeometryUpdate(update)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch()
        } else {
            mainHandler.post { dispatch() }
        }
    }

    fun isStockWidgetControlActive(): Boolean = stockWidgetControlActive

    fun onStockPositionSettled() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mainHandler.removeCallbacks(stockMotionSettleTimeout)
            settleStockMotion("callback")
        } else {
            mainHandler.post {
                mainHandler.removeCallbacks(stockMotionSettleTimeout)
                settleStockMotion("callback")
            }
        }
    }

    fun managedBurnInPattern(): String = burnInPattern

    fun onStockMediaPlayerPresenceChanged(present: Boolean) {
        val update = update@{
            if (stockMediaPlayerPresent == present) return@update
            stockMediaPlayerPresent = present
            if (present) {
                latestSnapshot?.takeUnless { it.visible }?.let(::onLyricSnapshot)
                return@update
            }
            if (retainedMediaSnapshot == null) return@update
            cancelPausedKeepAliveExpiry()
            cancelPauseLingerExpiry()
            retainedMediaSnapshot = null
            retentionAnchor = null
            lastVisibleSnapshot = null
            latestSnapshot = null
            setStockWidgetControlActive(false)
            hideSurfaceOnly(pulse = false)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            update()
        } else {
            mainHandler.post(update)
        }
    }

    override fun onLyricSnapshot(snapshot: LyricSnapshot) {
        val incomingSnapshot = LinkageTransitionCoordinator.resolveSnapshot(snapshot)
        lyricCanvas?.setPlaybackActive(incomingSnapshot.playbackActive)
        if (incomingSnapshot.visible) lastVisibleSnapshot = incomingSnapshot
        else if (lastVisibleSnapshot == null) {
            lastVisibleSnapshot = SystemUiLyricProjectionRuntime.projection.cachedVisibleSnapshot()
        }
        val nowElapsedMs = SystemClock.elapsedRealtime()
        retentionAnchor = nextLyricRetentionAnchor(incomingSnapshot, retentionAnchor, nowElapsedMs)
        retainedMediaSnapshot = retainedAodSnapshotAfterUpdate(
            incomingSnapshot,
            lastVisibleSnapshot,
            retainedMediaSnapshot,
            retentionAnchor,
            stockMediaPlayerPresent,
            nowElapsedMs,
            customization?.pauseLingerMs ?: 5_000L,
            pauseRetentionEnabled = customization?.pauseShowContent ?: false
        )
        schedulePausedKeepAliveExpiry(retainedMediaSnapshot)
        schedulePauseLingerExpiry(retainedMediaSnapshot)
        val resolvedSnapshot = if (incomingSnapshot.visible) {
            incomingSnapshot
        } else {
            retainedMediaSnapshot ?: incomingSnapshot
        }
        val wasFollowingPosition = latestSnapshot?.positionFollowingEnabled == true
        latestSnapshot = resolvedSnapshot
        // 「无限期保活 + 时长定时器」：到点只做一件事——关闭歌词面并释放时钟，不再靠
        // smartHide 间接熄灭；到点后不再渲染新内容，等新会话（expired 复位）再打开。
        if (resolvedSnapshot.keepAliveExpired) {
            wakeProbe("snapshot-path=keepalive-expired rev=${resolvedSnapshot.revision}")
            endLyricsWindow()
            return
        }
        lyricsWindowEnded = false
        if (!incomingSnapshot.visible && retainedMediaSnapshot == null &&
            !incomingSnapshot.playbackActive
        ) {
            lastVisibleSnapshot = null
        }
        if (HookLogger.traceEnabled) {
            val snapshotTrace =
                "Snapshot revision=${resolvedSnapshot.revision} visible=${resolvedSnapshot.visible} " +
                    "retained=${retainedMediaSnapshot != null && !incomingSnapshot.visible} " +
                    "lineLevel=${resolvedSnapshot.lineLevelSync} " +
                    "keepAlive=${resolvedSnapshot.keepAlive} " +
                    "render=${canRenderAod(resolvedSnapshot)} " +
                    "surface=${surface != null}/${surface?.visibility} " +
                    "effAlpha=${surface?.let(::effectiveSurfaceAlpha)} " +
                    "alphaChain=${surface?.let(::surfaceAlphaChain)} " +
                    "root=${rootRef.get()?.width}x${rootRef.get()?.height} " +
                    "failed=$transitionFailedHidden"
            if (snapshotTrace != lastSnapshotTrace) {
                lastSnapshotTrace = snapshotTrace
                HookLogger.i(TAG, snapshotTrace)
            }
        }
        val burnInScheduleChanged = burnInPattern != resolvedSnapshot.burnInPattern ||
            managedAodPatternRepeats(resolvedSnapshot.burnInPattern) &&
            burnInIntervalMs != resolvedSnapshot.burnInIntervalMs
        burnInPattern = resolvedSnapshot.burnInPattern
        burnInIntervalMs = resolvedSnapshot.burnInIntervalMs
        if (burnInScheduleChanged) managedPositionUnavailable = false
        setStockWidgetControlActive(
            resolvedSnapshot.positionFollowingEnabled &&
                canRenderAod(resolvedSnapshot) &&
                XiaomiCapabilityResolver.hasCapability(XiaomiCapability.AOD_POSITION_UPDATES) &&
                shouldAttemptManagedPosition(managedPositionUnavailable, burnInScheduleChanged),
            restartSchedule = burnInScheduleChanged
        )
        applySuppressionAndRotation(resolvedSnapshot)
        if (!resolvedSnapshot.positionFollowingEnabled && wasFollowingPosition) {
            environment = environment.copy(
                burnInTranslationX = 0f,
                burnInTranslationY = 0f,
                safeBottom = null
            )
            requestGeometryUpdate()
        } else if (resolvedSnapshot.positionFollowingEnabled && !wasFollowingPosition &&
            XiaomiCapabilityResolver.hasCapability(XiaomiCapability.AOD_POSITION_UPDATES)
        ) {
            val burnInContainer = burnInContainerRef.get()
            enqueueGeometryUpdate(
                burnInContainer?.translationX ?: 0f,
                burnInContainer?.translationY ?: 0f,
                null
            )
        }
        if (!canRenderAod(resolvedSnapshot)) {
            wakeProbe(
                "snapshot-path=not-renderable rev=${resolvedSnapshot.revision} " +
                    "visible=${resolvedSnapshot.visible} keepAlive=${resolvedSnapshot.keepAlive}"
            )
            hideSurfaceOnly()
            return
        }
        val demo = resolvedSnapshot.metadata.startsWith("AOD DEMO")
        val renderContent = resolvedSnapshot.renderContent()
        // 位置/采样时刻每拍都在变，不能拿完整 renderContent 判“内容变化”。这里只比较
        // 视觉输入：位置、采样时刻、speed 归零后相等的快照不触发内容短脉冲。
        val visualContentKey = renderContent.copy(
            positionMs = 0L,
            sampledAtElapsedMs = 0L,
            speed = 0f
        )
        val contentChanged = visualContentKey != lastVisualContentKey
        val directSurface = surface ?: run {
            wakeProbe("snapshot-skip reason=no-surface")
            return
        }
        val root = rootRef.get() ?: run {
            wakeProbe("snapshot-skip reason=no-root")
            return
        }
        val burnInContainer = burnInContainerRef.get() ?: run {
            wakeProbe("snapshot-skip reason=no-burn-in-container")
            return
        }
        val wakeRequired = isNewAodWakeSignal(lastWakeSignal, resolvedSnapshot.wakeSignal)
        lastWakeSignal = resolvedSnapshot.wakeSignal
        val profile = currentWakeContentProfile()
        wakeProbe(
            "snapshot-apply rev=${resolvedSnapshot.revision} visible=${resolvedSnapshot.visible} " +
                "lineLevel=${resolvedSnapshot.lineLevelSync} keepAlive=${resolvedSnapshot.keepAlive} " +
                "playback=${resolvedSnapshot.playbackActive} wakeRequired=$wakeRequired " +
                "contentChanged=$contentChanged renderChanged=${renderContent != lastRenderContent} " +
                "experiment=$contentAwareWakeRenewalEnabled content=[${profile.summary()}]"
        )
        if (renderContent == lastRenderContent && directSurface.visibility == View.VISIBLE) {
            wakeProbe("snapshot-path=content-equal rev=${resolvedSnapshot.revision}")
            updateLifetimeGuard()
            requestWakeIfAllowed(root, directSurface, wakeRequired, contentChanged)
            return
        }
        if (!layoutSurface(root, burnInContainer, directSurface)) {
            wakeProbe("snapshot-path=layout-failed rev=${resolvedSnapshot.revision}")
            return
        }
        // 布局成功后才消费视觉签名；布局失败时保留旧值，下一次同内容重试仍算变化。
        if (contentChanged) lastVisualContentKey = visualContentKey
        logRenderProfileProbe("main", resolvedSnapshot, effectiveAodProfile())
        lyricCanvas?.setContent(
                    resolvedSnapshot.toAodCanvasContent(effectiveAodProfile(), duet = true)
                )
        lastRenderContent = renderContent
        lyricCanvas?.visibility = if (demo) View.GONE else View.VISIBLE
        spicyAnimationView?.visibility = if (demo) View.VISIBLE else View.GONE
        if (demo) spicyAnimationView?.start() else spicyAnimationView?.stop()
        directSurface.visibility = View.VISIBLE
        alignSurfaceToLockscreenActiveLine(directSurface)
        handoffLayoutReady = customization != null && !demo && canRenderAod(resolvedSnapshot)
        updateLifetimeGuard()
        LinkageTransitionCoordinator.onSurfaceReady(LyricSurfaceKind.AOD)
        val appliedProfile = currentWakeContentProfile()
        wakeProbe(
            "snapshot-path=content-applied rev=${resolvedSnapshot.revision} " +
                "demo=$demo content=[${appliedProfile.summary()}]"
        )
        requestWakeIfAllowed(root, directSurface, wakeRequired, contentChanged)
    }

    override fun onLyricKeepAlive(signal: LyricKeepAliveSignal) {
        lyricCanvas?.setPlaybackActive(signal.playbackActive)
        val retained = retainedMediaSnapshot?.let {
            expirePausedAodKeepAlive(it, SystemClock.elapsedRealtime())
        }
        if (retained != retainedMediaSnapshot) retainedMediaSnapshot = retained
        schedulePausedKeepAliveExpiry(retained)
        // 心跳 keepAlive=false 不具租约过期权威(issue #22):播放中宽限为续期,与下方
        // playback-active 脉搏注释同源;全量快照的 keepAlive=false 不受影响。
        val effectiveKeepAlive = retained?.keepAlive
            ?: heartbeatKeepAliveWithGrace(
                signal.keepAlive,
                signal.playbackActive,
                signal.keepAliveExpired
            )
        latestSnapshot = latestSnapshot?.copy(
            updatedAtElapsedMs = signal.updatedAtElapsedMs,
            keepAlive = effectiveKeepAlive,
            keepAliveExpired = signal.keepAliveExpired,
            wakeSignal = signal.wakeSignal,
            playbackActive = signal.playbackActive,
            pauseRetentionEligible = signal.pauseRetentionEligible
        )
        if (signal.keepAliveExpired) {
            endLyricsWindow()
            return
        }
        lyricsWindowEnded = false
        updateLifetimeGuard()
        val wakeRequired = isNewAodWakeSignal(lastWakeSignal, signal.wakeSignal)
        lastWakeSignal = signal.wakeSignal
        // Playback-active keepalives must still pulse the draw wake even when the keepAlive flag
        // is false: some producers report playbackActive without keepAlive, and the immediate
        // pulse on each ~4 s keepalive complements the 2.75 s periodic renewal to keep the doze
        // surface compositing a fresh frame while the screen is off.
        // 内容感知测试包：静态/纯行级不再在每次心跳上续 mWakeLock；只有 wakeRequired
        // 或画布报告的连续动画才放行（requestWakeIfAllowed 内统一判定并打日志）。
        if (!effectiveKeepAlive && !wakeRequired && !signal.playbackActive) {
            wakeProbe(
                "keepalive-skip reason=no-keepalive-no-wake-no-playback " +
                    "keepAlive=${signal.keepAlive} expired=${signal.keepAliveExpired}"
            )
            return
        }
        val directSurface = surface ?: return
        val root = rootRef.get() ?: return
        val profile = currentWakeContentProfile()
        wakeProbe(
            "keepalive-request keepAlive=$effectiveKeepAlive rawKeepAlive=${signal.keepAlive} " +
                "playback=${signal.playbackActive} wakeRequired=$wakeRequired " +
                "expired=${signal.keepAliveExpired} experiment=$contentAwareWakeRenewalEnabled " +
                "content=[${profile.summary()}]"
        )
        requestWakeIfAllowed(root, directSurface, wakeRequired, contentChanged = false)
    }

    override fun onSpectrum(frame: SpectrumFrame) {
        lyricCanvas?.setSpectrum(frame)
    }

    override fun onLyricProjectionDisconnected() {
        wakeProbe("projection-disconnected renewalActive=$drawWakeRenewalActive")
        cancelPausedKeepAliveExpiry()
        cancelPauseLingerExpiry()
        latestSnapshot = null
        lastVisibleSnapshot = null
        retainedMediaSnapshot = null
        retentionAnchor = null
        customization = null
        runtimeProfile = null
        setStockWidgetControlActive(false)
        lyricCanvas?.setPlaybackActive(false)
        lyricCanvas?.clearSpectrum()
        hideSurfaceOnly(pulse = false)
    }

    override fun onLyricProjectionStale() {
        wakeProbe("projection-stale renewalActive=$drawWakeRenewalActive")
        cancelPausedKeepAliveExpiry()
        cancelPauseLingerExpiry()
        latestSnapshot = null
        lastVisibleSnapshot = null
        retainedMediaSnapshot = null
        retentionAnchor = null
        setStockWidgetControlActive(false)
        lyricCanvas?.setPlaybackActive(false)
        lyricCanvas?.clearSpectrum()
        hideSurfaceOnly(pulse = false)
    }

    override fun onCustomization(configuration: CompiledCustomization) {
        handoffLayoutReady = false
        customization = configuration
        val receivedAod = configuration.profiles[SceneCompiler.SURFACE_AOD]
        // 诊断留痕:确认本控制器确实收到了配置以及收到的 aod 档位(与 projection 侧
        // 「Configuration applied」配对,区分「没收到」与「收到了但渲染读了别的 profile」)。
        HookLogger.w(
            TAG,
            "Customization received: aodAnim=${receivedAod?.animation} " +
                "aodGlow=${receivedAod?.glow} rtNull=${runtimeProfile == null}"
        )
        AodBrightnessController.setBoostEnabled(configuration.aodBrightnessBoost)
        AodBrightnessController.setBrightnessOverride(
            configuration.aodBrightnessOverride,
            configuration.aodBrightnessLevel
        )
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
            setStockWidgetControlActive(false)
            hideSurfaceOnly(pulse = false)
            return
        }
        runtimeProfile = null
        lastRenderContent = null
        lastVisualContentKey = null
        latestSnapshot?.let(::onLyricSnapshot)
        if (retained != null) {
            retainedMediaSnapshot = retained
            latestSnapshot = retained
            schedulePausedKeepAliveExpiry(retained)
            schedulePauseLingerExpiry(retained)
        }
    }

    private fun schedulePausedKeepAliveExpiry(retained: LyricSnapshot?) {
        mainHandler.removeCallbacks(pausedKeepAliveExpiry)
        if (retained?.keepAlive != true) return
        val pausedForMs = (SystemClock.elapsedRealtime() - retained.sampledAtElapsedMs)
            .coerceAtLeast(0L)
        val delayMs = (PAUSED_AOD_KEEP_ALIVE_MS - pausedForMs).coerceAtLeast(0L)
        mainHandler.postDelayed(pausedKeepAliveExpiry, delayMs)
    }

    private fun cancelPausedKeepAliveExpiry() {
        mainHandler.removeCallbacks(pausedKeepAliveExpiry)
    }

    private fun schedulePauseLingerExpiry(retained: LyricSnapshot?) {
        cancelPauseLingerExpiry()
        retained?.takeIf { it.pauseRetentionEligible } ?: return
        val remaining = pauseLingerRemainingMs(
            retained.sampledAtElapsedMs,
            customization?.pauseLingerMs ?: 5_000L,
            SystemClock.elapsedRealtime()
        ) ?: run {
            retainedMediaSnapshot = null
            retentionAnchor = null
            lastVisibleSnapshot = null
            latestSnapshot = latestSnapshot?.takeUnless { it === retained }
            setStockWidgetControlActive(false)
            hideSurfaceOnly(pulse = false)
            return
        }
        if (remaining != Long.MAX_VALUE) mainHandler.postDelayed(pauseLingerExpiry, remaining)
    }

    private fun cancelPauseLingerExpiry() {
        mainHandler.removeCallbacks(pauseLingerExpiry)
    }

    private fun hideSurfaceOnly(pulse: Boolean = true) {
        if (latestSnapshot?.let(::canRenderAod) != true) {
            setStockWidgetControlActive(false)
        }
        finishInitialReveal()
        surface?.animate()?.cancel()
        surface?.alpha = 1f
        val wasVisible = surface?.visibility == View.VISIBLE
        surface?.visibility = View.GONE
        lyricCanvas?.stop()
        lyricCanvas?.visibility = View.GONE
        spicyAnimationView?.stop()
        spicyAnimationView?.visibility = View.GONE
        lastRenderContent = null
        lastVisualContentKey = null
        val profile = currentWakeContentProfile()
        wakeProbe(
            "surface-hide pulse=$pulse wasVisible=$wasVisible scene=${isSceneActive()} " +
                "content=[${profile.summary()}]"
        )
        updateLifetimeGuard()
        if (pulse && wasVisible && isSceneActive()) {
            rootRef.get()?.let {
                pulseDrawWakeLock(it, CONTENT_PULSE_WAKE_LOCK_MS, "surface-hide")
            }
        }
    }

    /**
     * 保活时长到点：直接关闭歌词面并释放系统时钟控制（回到原厂时钟），
     * 不再只依赖 smartHide 的 hide 回放。幂等；新会话（expired 复位）会重新打开歌词。
     */
    private fun endLyricsWindow() {
        val first = !lyricsWindowEnded
        lyricsWindowEnded = true
        wakeProbe("lyrics-window-expired first=$first renewalActive=$drawWakeRenewalActive")
        if (first) {
            HookLogger.i(TAG, "Lyrics window expired; hiding lyrics and releasing stock clock")
            releaseStockClock()
        }
        // 歌词面可能晚于到点才 attach（或被杀后重建）：不能只隐藏一次就早退，
        // 只要仍可见就继续隐藏，直到新会话把 expired 复位。
        if (surface?.visibility == View.VISIBLE || lyricCanvas?.visibility == View.VISIBLE) {
            hideSurfaceOnly(pulse = true)
        }
    }

    /** 释放系统时钟控制：停止托管位移/钉住/内容压制，并复位锚点与偏移。 */
    private fun releaseStockClock() {
        setStockWidgetControlActive(false)
        AodPositionHook.setSuppressActive(false)
        AodPositionHook.setHoldStockPosition(false)
        AodPositionHook.setIntegralClockPin(false)
        AodPositionHook.setClockYOffset(0)
        AodPositionHook.resetStockAnchor("lyrics window expired")
        // 清掉本控制器侧的时钟锚/记忆几何：下一次会话重新测量播种，避免抬起恢复时
        // 仍按旧锚把原厂时钟钉在偏移位置。
        clockAnchor = null
        rememberedPhysicalClockBounds = null
        rememberedPhysicalClockBoundsSinceElapsedMs = Long.MIN_VALUE
    }

    private fun detachCurrent() {
        wakeProbe("detach-current renewalActive=$drawWakeRenewalActive generation=$attachmentGeneration")
        attachmentGeneration++
        stopRenderStallWatchdog()
        stopStockSettleWatchdog()
        mainHandler.removeCallbacks(geometryUpdate)
        mainHandler.removeCallbacks(stockMotionSettleTimeout)
        mainHandler.removeCallbacks(managedBurnInStart)
        mainHandler.removeCallbacks(managedBurnInAdvance)
        cancelPostHandoffDiagnostics()
        cancelPausedKeepAliveExpiry()
        cancelPauseLingerExpiry()
        pendingStockMotionUpdate = null
        stockMotionRevealPending = false
        cancelStockMotionTransition(resetAlpha = false)
        positionUpdates.clear()
        stockWidgetControlActive = false
        managedPositionUnavailable = false
        managedPositionRetryCount = 0
        suppressStockAodContent = false
        suppressGateActive = false
        stockClockReserveTop = null
        AodPositionHook.restoreStockTranslation()
        AodPositionHook.abandonManagedSession()
        AodPositionHook.setSuppressActive(false)
        AodPositionHook.setHoldStockPosition(false)
        AodPositionHook.setIntegralClockPin(false)
        // 不在每次 detach 时清空跨 controller 锚定(issue #36):旋转/LinkageTransition 会
        // 导致同一 AOD 会话内 surface 高频重建,清锚会让锚点落到已漂移的请求值,
        // 防下移失效、旋转回竖屏回不到原位。锚定只在 AOD 显示真正关闭后清空
        // (见 AodPowerCoordinator.onAodDisplayState)。
        clockPinActive = false
        AodSurfaceHook.clearSuppressedState()
        AodOrientationMonitor.detach()
        AodPowerStateMonitor.detach()
        currentRotationStep = AodOrientationStep.PORTRAIT
        setDrawWakeRenewalActive(false)
        finishInitialReveal()
        AodPowerCoordinator.onSurfaceDetached()
        LinkageTransitionCoordinator.unregisterSurface(this)
        SystemUiLyricProjectionRuntime.projection.detach(this)
        rootRef.get()?.removeOnLayoutChangeListener(layoutChangeListener)
        burnInContainerRef.get()?.removeOnLayoutChangeListener(layoutChangeListener)
        burnInContainerRef.get()?.viewTreeObserver?.takeIf { it.isAlive }
            ?.removeOnPreDrawListener(clockGeometryPreDrawListener)
        displayManager?.unregisterDisplayListener(displayListener)
        displayManager = null
        observedDisplayId = -1
        lastObservedDisplayState = -1
        surface?.let { directSurface ->
            rootRef.get()?.overlay?.remove(directSurface)
            (directSurface.parent as? ViewGroup)?.removeView(directSurface)
        }
        surface = null
        lyricCanvas = null
        spicyAnimationView = null
        rootRef.clear()
        burnInContainerRef.clear()
        latestSnapshot = null
        lastVisibleSnapshot = null
        retainedMediaSnapshot = null
        retentionAnchor = null
        stockMediaPlayerPresent = false
        customization = null
        runtimeProfile = null
        lastRenderContent = null
        lastVisualContentKey = null
        lastWakeSignal = Long.MIN_VALUE
        sceneRole = LinkageSceneRole.INACTIVE
        handoffActive = false
        handoffLayoutReady = false
        initialRevealPending = true
        initialRevealActive = false
        initialRevealStartedAt = 0L
        initialRevealDurationMs = 0L
        transitionFailedHidden = false
        lastLayoutBlockTrace = null
        lastPlacedTrace = null
        lastSnapshotTrace = null
        lastBrightClockMorphPhase = null
        lastClockGeometryAuthority = null
        lastDrawWakePulseResult = null
        lastDrawWakeRuntimeClass = ""
        sceneZone = AodSceneZone.STOCK
        controlledClockTop = null
        controlledClockBottom = null
        controlledLyricTopSafe = null
        systemUiClockBounds = null
        aodControllerClockBounds = null
        renderedClockBounds = null
        environment = SurfaceEnvironment(LyricSurfaceKind.AOD, attachmentGeneration)
    }

    private fun setStockWidgetControlActive(active: Boolean, restartSchedule: Boolean = false) {
        if (stockWidgetControlActive == active) {
            if (active && restartSchedule) startManagedBurnInSchedule()
            return
        }
        stockWidgetControlActive = active
        // 位置决策路由在此切换(managed ↔ 原厂透传),issue #33 建议三:转换必须可见。
        HookLogger.i(TAG, "Stock widget control active=$active")
        if (active) {
            startManagedBurnInSchedule()
        } else {
            pendingStockMotionUpdate = null
            stockMotionRevealPending = false
            mainHandler.removeCallbacks(stockMotionSettleTimeout)
            cancelStockMotionTransition(resetAlpha = true)
            managedPositionRetryCount = 0
            mainHandler.removeCallbacks(managedBurnInStart)
            mainHandler.removeCallbacks(managedBurnInAdvance)
            AodPositionHook.restoreStockTranslation()
        }
    }

    private fun startManagedBurnInSchedule() {
        mainHandler.removeCallbacks(managedBurnInStart)
        mainHandler.removeCallbacks(managedBurnInAdvance)
        AodPositionHook.restartManagedPattern()
        managedPositionRetryCount = 0
        mainHandler.post(managedBurnInStart)
    }

    /** suppress 空场:保留系统时钟占位区,让后续关闭抑制时布局不塌陷。 */
    private fun holdStockSuppression(snapshot: LyricSnapshot?) {
        val root = rootRef.get()
        val physical = selectPhysicalAodClockBounds(systemUiClockBounds, aodControllerClockBounds)
            ?: AodPositionHook.renderedTargetBoundsInRoot(root ?: return)
        stockClockReserveTop = physical?.top
        if (snapshot != null && snapshot.visible) AodPositionHook.setHoldStockPosition(true)
    }

    private fun applyStockSuppression(suppress: Boolean, snapshot: LyricSnapshot?) {
        if (suppressGateActive == suppress) {
            if (suppress) holdStockSuppression(snapshot)
            return
        }
        suppressGateActive = suppress
        suppressStockAodContent = suppress
        AodPositionHook.setSuppressActive(suppress)
        AodSurfaceHook.setSuppressionGate(suppress)
        if (suppress) {
            burnInContainerRef.get()?.let(AodSurfaceHook::registerSuppressedRoot)
            holdStockSuppression(snapshot)
        } else {
            AodSurfaceHook.clearSuppressedState()
            stockClockReserveTop = null
            AodPositionHook.setHoldStockPosition(false)
        }
        HookLogger.i(TAG, "Stock content suppression active=$suppress")
    }

    /** 是否应抑制系统息屏内容:全局开关 或 (横屏 && 随设备旋转 && 横屏隐藏开关)。 */
    private fun shouldSuppressStock(snapshot: LyricSnapshot?, renderable: Boolean): Boolean {
        if (!renderable || snapshot == null) return false
        val profile = effectiveAodProfile()
        // 无歌词内容(纯音乐标记行或真无歌词) RESTORE_DEFAULT(per-surface):本面「交还系统
        // 默认」,必须解除抑制——否则系统内容被藏而本面又无内容可显示(空白屏)。
        // 尾奏同理:按本面自己的延迟算到点与否,息屏与锁屏各等各的。
        val tailActive = tailTimeoutActive(
            tailEligible = snapshot.tailEligible,
            lineStartMs = snapshot.lineStartMs,
            lineEndMs = snapshot.lineEndMs,
            positionMs = snapshot.positionMs,
            sampledAtElapsedMs = snapshot.sampledAtElapsedMs,
            speed = snapshot.speed,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            delaySeconds = profile.tailTimeoutDelaySeconds
        )
        if (shouldReleaseStockForNoContent(
                pureMusic = snapshot.pureMusic,
                noLyrics = snapshot.noLyrics,
                noLyricsBehavior = profile.noLyricsBehavior,
                // 纯音乐识别接管:本面改画配置文本(有内容可画),不交还系统默认。
                pureMusicTextOverride = snapshot.pureMusic && profile.pureMusicDisplay
            ) ||
            // 尾奏超时 RESTORE_DEFAULT:最后一行已被本面清空,同样交还系统默认。
            shouldReleaseStockForTailTimeout(
                tailActive = tailActive,
                tailTimeoutBehavior = profile.tailTimeoutBehavior
            )
        ) {
            return false
        }
        return shouldHideStockAodContent(
            suppressBase = snapshot.suppressStockAodContent,
            landscapeStep = currentRotationStep != AodOrientationStep.PORTRAIT,
            rotateWithDevice = snapshot.aodRotateWithDevice,
            landscapeHideStock = snapshot.aodLandscapeHideStock
        )
    }

    private fun onOrientationStepResolved(step: AodOrientationStep) {
        if (currentRotationStep == step) return
        currentRotationStep = step
        lyricCanvas?.setRotationStep(step)
        // 旋转步进变化会影响「横屏隐藏系统息屏内容」的求值:进横屏时隐藏、回落竖屏时恢复。
        val latest = latestSnapshot
        applyStockSuppression(
            shouldSuppressStock(latest, latest != null && canRenderAod(latest)),
            latest
        )
        requestGeometryUpdate()
    }

    /** 从快照应用抑制 + 旋转配置;不足一次渲染时两者均关闭。 */
    private fun applySuppressionAndRotation(snapshot: LyricSnapshot?) {
        val renderable = snapshot != null && canRenderAod(snapshot)
        val suppress = shouldSuppressStock(snapshot, renderable)
        applyStockSuppression(suppress, snapshot)
        // 关闭「实时跟随系统时钟」(锚定模式)且息屏歌词确实在渲染时,把系统时钟纵向钉住、
        // 只保留横向防烧屏位移 —— 与「隐藏系统时钟」解耦(issue #26)。无歌词/无歌曲/歌词语
        // 不可渲染时必须释放时钟控制,恢复系统时钟自身的显示与移动;否则空屏时会把时钟一直
        // 锁在我们的偏移高度上。
        val pinClock = renderable && !currentAodProfile().aodClockFollow
        // 自定义时钟 Y 偏移仅作用于「钉住」状态:把 App 端滑块值推到 AodPositionHook,
        // 叠加到被钉住的系统时钟 Y 上;未钉住时清零,确保不施加偏移。
        AodPositionHook.setClockYOffset(if (pinClock) (customization?.aodClockYOffset ?: 0) else 0)
        applyClockPin(pinClock)
        applyRotation(snapshot?.takeIf { renderable })
    }

    /** 系统时钟 Y 钉住:仅由 [applySuppressionAndRotation] 驱动,带变化检测避免反复调用。 */
    private fun applyClockPin(active: Boolean) {
        if (clockPinActive == active) return
        clockPinActive = active
        AodPositionHook.setIntegralClockPin(active)
        HookLogger.i(TAG, "System clock position pin=$active")
    }

    private fun applyRotation(snapshot: LyricSnapshot?) {
        val rotate = snapshot?.aodRotateWithDevice == true
        val mode = snapshot?.aodRotationMode ?: AOD_ROTATION_MODE_PORTRAIT
        val settle = snapshot?.aodRotationSettleMs ?: 1_000L
        val anchorLandscape = snapshot?.aodCanvasAnchorLandscape ?: 0.5f
        val textScale = snapshot?.aodLandscapeTextScale ?: 1f
        val fullscreen = snapshot?.aodLandscapeFullscreen == true
        val fullscreenSafeMargin =
            snapshot?.aodLandscapeFullscreenSafeMarginPercent
                ?: DEFAULT_FULLSCREEN_SAFE_MARGIN_PERCENT
        val debugShowCanvasFrame = snapshot?.aodDebugShowCanvasFrame == true
        val padPX = snapshot?.aodCanvasPaddingPortraitXPercent ?: DEFAULT_CANVAS_PADDING_PERCENT
        val padPY = snapshot?.aodCanvasPaddingPortraitYPercent ?: DEFAULT_CANVAS_PADDING_PERCENT
        val padLX = snapshot?.aodCanvasPaddingLandscapeXPercent ?: DEFAULT_CANVAS_PADDING_PERCENT
        val padLY = snapshot?.aodCanvasPaddingLandscapeYPercent ?: DEFAULT_CANVAS_PADDING_PERCENT
        aodRotateWithDevice = rotate
        aodLandscapeFullscreen = fullscreen
        aodRotationMode = mode
        aodRotationSettleMs = settle
        lyricCanvas?.updateOrientation(
            rotate = rotate,
            mode = mode,
            landscapeTextScale = textScale,
            landscapeAnchor = anchorLandscape,
            landscapeFullscreen = fullscreen,
            debugShowCanvasFrame = debugShowCanvasFrame,
            paddingPortraitXPercent = padPX,
            paddingPortraitYPercent = padPY,
            paddingLandscapeXPercent = padLX,
            paddingLandscapeYPercent = padLY,
            landscapeFullscreenSafeMarginPercent = fullscreenSafeMargin
        )
        if (rotate && !AodOrientationMonitor.isAttached()) {
            val context = rootRef.get()?.context
            if (context != null) {
                AodOrientationMonitor.attach(context, mode, settle) { step ->
                    mainHandler.post { onOrientationStepResolved(step) }
                }
            }
        } else if (!rotate) {
            AodOrientationMonitor.detach()
            onOrientationStepResolved(AodOrientationStep.PORTRAIT)
        } else {
            // 旋转已附着:刷新模式与防抖窗口。
            AodOrientationMonitor.attach(
                rootRef.get()?.context ?: return,
                mode,
                settle
            ) { step -> mainHandler.post { onOrientationStepResolved(step) } }
        }
    }

    private fun updateLifetimeGuard() {
        val snapshot = latestSnapshot
        // The draw-wake renewal pulses mWakeLock on the AOD root to force Xiaomi's doze
        // surface to composite a fresh frame, which is what keeps synced-lyric highlights
        // advancing while the screen is off. It must not be gated on the AOD_LIFETIME_GUARD
        // capability: that symbol is independent of mWakeLock, and gating on it silently
        // freezes AOD updates on versions where the probe fails. pulseDrawWakeLock is
        // guarded by runCatching, so an absent field fails harmlessly.
        // 播放态额外取 Lyricon 中心服务的真值:切歌 BUFFERING/位置未知窗口里 app 侧快照会
        // 短暂报 playbackActive=false(issue #6),若只信快照,续期会在缓冲窗口被关掉且
        // 没有事件再拉起,直到下次锁屏 attach 才恢复。
        val attached = rootRef.get() != null
        val sceneActive = isSceneActive()
        val visible = isSurfaceRenderActive() && snapshot != null && canRenderAod(snapshot)
        val pendingStockMotion = pendingStockMotionUpdate != null
        val keepAlive = snapshot?.keepAlive == true
        val keepAliveExpired = snapshot?.keepAliveExpired == true ||
            AodPowerCoordinator.isKeepAliveExpired()
        val playbackActive = snapshot?.playbackActive == true ||
            AodWakeBroker.isLyriconPlaybackActive()
        val profile = currentWakeContentProfile()
        val continuous = !contentAwareWakeRenewalEnabled || profile.continuousAnimation
        val displayOn = rootRef.get()?.display?.state == Display.STATE_ON
        val active = !displayOn && shouldRenewAodDraw(
            surfaceKind = surfaceKind,
            attached = attached,
            sceneActive = sceneActive,
            effectivelyVisible = visible,
            pendingStockMotion = pendingStockMotion,
            keepAlive = keepAlive,
            keepAliveExpired = keepAliveExpired,
            playbackActive = playbackActive,
            continuousContentAnimation = continuous
        )
        wakeProbe(
            "guard-eval kind=$surfaceKind attached=$attached scene=$sceneActive visible=$visible " +
                "pendingStock=$pendingStockMotion keepAlive=$keepAlive expired=$keepAliveExpired " +
                "playback=$playbackActive displayOn=$displayOn experiment=$contentAwareWakeRenewalEnabled " +
                "content=[${profile.summary()}] continuous=$continuous -> renewal=$active"
        )
        setDrawWakeRenewalActive(active)
    }

    private fun currentWakeContentProfile(): AodWakeContentProfile {
        val canvasProfile = lyricCanvas?.wakeContentProfile() ?: AodWakeContentProfile.STATIC
        return if (spicyAnimationView?.visibility == View.VISIBLE) {
            canvasProfile.copy(demoAnimation = true)
        } else {
            canvasProfile
        }
    }

    /** 测试包统一探针：始终进 logcat（tag=HyperGlow），不受诊断日志总闸影响。 */
    private fun wakeProbe(message: String) {
        // rev 用于区分测试包版本：versionName/versionCode 相同，只有安装的 APK 不同。
        HookLogger.w(
            TAG,
            "wakeProbe rev=$WAKE_PROBE_REVISION build=${BuildConfig.BUILD_TYPE} " +
                "v=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) " +
                "t=${SystemClock.elapsedRealtime()} $message"
        )
    }

    private fun setDrawWakeRenewalActive(active: Boolean) {
        if (drawWakeRenewalActive == active) {
            wakeProbe("renewal-state unchanged active=$active")
            return
        }
        drawWakeRenewalActive = active
        mainHandler.removeCallbacks(drawWakeRenewal)
        // 续期被关时带上 alpha 链现场:0.3.83 的祖先 alpha 门控回归靠这行定位。
        val offContext = if (!active) {
            val directSurface = surface
            " effAlpha=${directSurface?.let(::effectiveSurfaceAlpha)}" +
                " alphaChain=${directSurface?.let(::surfaceAlphaChain)}"
        } else {
            ""
        }
        val profile = currentWakeContentProfile()
        HookLogger.i(TAG, "Draw wake renewal active=$active$offContext")
        wakeProbe(
            "renewal-state active=$active experiment=$contentAwareWakeRenewalEnabled " +
                "content=[${profile.summary()}]$offContext"
        )
        if (!active) {
            rootRef.get()?.let(::releaseDrawWakeLock)
            return
        }
        rootRef.get()?.let {
            pulseDrawWakeLock(
                it,
                DRAW_WAKE_LOCK_MS,
                "renewal-start"
            )
        }
        mainHandler.postDelayed(drawWakeRenewal, DRAW_WAKE_RENEW_INTERVAL_MS)
    }

    private fun startStockSettleWatchdog() {
        stopStockSettleWatchdog()
        stockSettleCheckIndex = 0
        scheduleNextStockSettleCheck()
    }

    private fun stopStockSettleWatchdog() {
        stockSettleCheckScheduled = false
        mainHandler.removeCallbacks(stockSettleCheck)
        stockSettleCheckIndex = 0
    }

    private fun scheduleNextStockSettleCheck() {
        if (stockSettleCheckScheduled) return
        stockSettleCheckScheduled = true
        val delay = if (stockSettleCheckIndex < stockSettleCheckIntervals.size) {
            stockSettleCheckIntervals[stockSettleCheckIndex++]
        } else {
            STOCK_SETTLE_RETRY_MS
        }
        mainHandler.postDelayed(stockSettleCheck, delay)
    }

    private fun checkStockSettleDrift() {
        val root = rootRef.get()
        val directSurface = surface
        if (root == null || directSurface == null ||
            directSurface.visibility != View.VISIBLE
        ) {
            scheduleNextStockSettleCheck()
            return
        }
        val physical = selectPhysicalAodClockBounds(
            systemUiClockBounds,
            aodControllerClockBounds
        ) ?: AodPositionHook.renderedTargetBoundsInRoot(root)
        val anchor = clockAnchor
        if (physical != null && anchor != null &&
            physical.bottom - anchor.bottom > STOCK_SETTLE_DRIFT_PX
        ) {
            // 为防止防烧屏沉降把时钟逐步下拖而 anchor 未及时跟随,这里仅请求一次几何刷新;
            // anchor 的更新完全交给 stabilizeAodClockAnchor:下行立即硬同步(issue #23 补充),
            // 因此刷新后 anchor 会立刻吸附到新的 physical 底部,24px 阈值不会再把锚困在旧位。
            HookLogger.i(
                TAG,
                "Stock settle drift detected +${physical.bottom - anchor.bottom}px " +
                    "anchor=${anchor.top}..${anchor.bottom} " +
                    "physical=${physical.top}..${physical.bottom}; requesting geometry refresh"
            )
            requestGeometryUpdate()
        }
        scheduleNextStockSettleCheck()
    }

    private fun startRenderStallWatchdog() {
        if (renderStallWatchdogScheduled) return
        renderStallWatchdogScheduled = true
        mainHandler.postDelayed(renderStallWatchdog, RENDER_STALL_WATCHDOG_INTERVAL_MS)
    }

    private fun stopRenderStallWatchdog() {
        renderStallWatchdogScheduled = false
        mainHandler.removeCallbacks(renderStallWatchdog)
    }

    private fun recoverRenderStallIfNeeded() {
        val root = rootRef.get() ?: return
        val directSurface = surface ?: return
        if (!isSceneActive() || !directSurface.isAttachedToWindow) return
        // 亮屏时 AOD 本来就不呈现,不做任何恢复。
        if (root.display?.state == android.view.Display.STATE_ON) return
        val snapshot = latestSnapshot ?: return
        if (snapshot.keepAliveExpired || AodPowerCoordinator.isKeepAliveExpired()) return
        if (!canRenderAod(snapshot)) return
        val playbackLive = snapshot.playbackActive || snapshot.keepAlive ||
            AodWakeBroker.isLyriconPlaybackActive()
        if (!playbackLive) return
        val profile = currentWakeContentProfile()
        if (contentAwareWakeRenewalEnabled && !profile.continuousAnimation) {
            wakeProbe(
                "stall-skip reason=static-or-line-level content=[${profile.summary()}] " +
                    "renewalActive=$drawWakeRenewalActive"
            )
            return
        }
        val now = SystemClock.elapsedRealtime()
        // 恢复 1:续期掉线。过渡/缓冲窗口把 renewal 关掉后,若期间没有新的快照/心跳
        // 事件到达,updateLifetimeGuard 不会再被调用——看门狗直接补一次评估和脉冲。
        if (!drawWakeRenewalActive) {
            HookLogger.i(
                TAG,
                "Render stall watchdog: draw renewal inactive while playing; re-arming rev=${snapshot.revision}"
            )
            wakeProbe("stall-rearm renewal rev=${snapshot.revision} content=[${profile.summary()}]")
            updateLifetimeGuard()
            if (!drawWakeRenewalActive) {
                pulseDrawWakeLock(root, DRAW_WAKE_LOCK_MS, "stall-rearm")
            }
        }
        // 恢复 2:行级时间轴内容在播放中本应持续重绘,但画布长时间没有 onDraw——
        // 强制重放当前快照,走完整 setContent/syncCadence 路径重启画布节律。
        val lastDrawAt = lyricCanvas?.lastDrawAtElapsedMs() ?: 0L
        if (lyricCanvas?.isTimingEffectActive() == true && lastDrawAt > 0L &&
            now - lastDrawAt > RENDER_STALL_THRESHOLD_MS
        ) {
            HookLogger.i(
                TAG,
                "Render stall watchdog: canvas stalled for ${now - lastDrawAt}ms; " +
                    "replaying snapshot rev=${snapshot.revision}"
            )
            lastRenderContent = null
            lastVisualContentKey = null
            wakeProbe("stall-replay snapshot rev=${snapshot.revision}")
            onLyricSnapshot(snapshot)
            rootRef.get()?.let { pulseDrawWakeLock(it, DRAW_WAKE_LOCK_MS, "stall-replay") }
            return
        }
        // 恢复 3:投影缓存里已有更新的可见快照却没被本 surface 应用(应用链路在过渡窗口
        // 停摆)——重放投影最新可见快照,不等下一次 attach。
        val cachedVisible = SystemUiLyricProjectionRuntime.projection.cachedVisibleSnapshot()
        if (cachedVisible != null && cachedVisible.visible &&
            cachedVisible.revision > snapshot.revision
        ) {
            HookLogger.i(
                TAG,
                "Render stall watchdog: projection ahead " +
                    "rev=${cachedVisible.revision}>${snapshot.revision}; replaying"
            )
            lastRenderContent = null
            lastVisualContentKey = null
            wakeProbe("stall-replay cachedVisible rev=${cachedVisible.revision}")
            onLyricSnapshot(cachedVisible)
            rootRef.get()?.let { pulseDrawWakeLock(it, DRAW_WAKE_LOCK_MS, "stall-replay-cached") }
        }
    }

    private fun startInitialReveal(directSurface: View, durationMs: Long) {
        initialRevealPending = false
        initialRevealActive = true
        initialRevealStartedAt = SystemClock.elapsedRealtime()
        initialRevealDurationMs = durationMs.coerceIn(150L, 600L)
        directSurface.animate().cancel()
        directSurface.alpha = 0f
        mainHandler.removeCallbacks(initialRevealFrame)
        mainHandler.post(initialRevealFrame)
    }

    private fun finishInitialReveal() {
        mainHandler.removeCallbacks(initialRevealFrame)
        initialRevealActive = false
        initialRevealStartedAt = 0L
        initialRevealDurationMs = 0L
        surface?.alpha = 1f
    }

    /**
     * 「对齐锁屏歌词位置」的运行时落点:把息屏画布竖直平移到锁屏当前在唱歌词行的中心高度。
     * 编译期只复制宽/高配置,但锁屏多行栈的真实在唱行由 activeY 百分比决定(可能是屏幕
     * 中部),直接照抄 anchor(below_stock_clock) 会把息屏顶到时钟下方。这里用实测的
     * 目标行中心校正;非对齐模式恢复零位移。
     */
    private fun alignSurfaceToLockscreenActiveLine(directSurface: View) {
        val fullscreenLandscape = aodRotateWithDevice &&
            currentRotationStep != AodOrientationStep.PORTRAIT &&
            aodLandscapeFullscreen
        if (!currentAodProfile().aodAlignLockscreenLayout || fullscreenLandscape) {
            // 横屏全屏化使用整屏画布居中铺满,不能被锁屏纵向对齐的 translationY 推走。
            alignmentTranslationY = 0f
            if (directSurface.translationY != 0f) directSurface.translationY = 0f
            return
        }
        val targetCenterY = SurfaceAlignmentAnchor.lockscreenActiveLineCenterY ?: return
        val canvas = lyricCanvas ?: return
        val bounds = runCatching { canvas.activeLineBoundsInView() }.getOrNull() ?: return
        val lineRect = runCatching { viewRectOnScreen(canvas, bounds) }.getOrNull() ?: return
        var delta = targetCenterY - lineRect.centerY
        if (!delta.isFinite() || kotlin.math.abs(delta) < 0.5f) {
            alignmentTranslationY = directSurface.translationY
            return
        }
        val rootHeight = rootRef.get()?.height ?: directSurface.rootView.height
        if (rootHeight > 0) {
            // Keep the singing line on screen even when the canvas is taller than the screen.
            val minDelta = -lineRect.top
            val maxDelta = rootHeight - lineRect.bottom
            if (minDelta <= maxDelta) {
                delta = delta.coerceIn(minDelta, maxDelta)
            }
        }
        val next = directSurface.translationY + delta
        alignmentTranslationY = next
        if (kotlin.math.abs(next - directSurface.translationY) > 0.25f) {
            directSurface.translationY = next
        }
    }

    /**
     * Linkage transitions reset view transforms, but [surface.translationY] is also the
     * persistent align-to-lockscreen geometry. Zeroing it moved the AOD lyric to the top of
     * the screen, so the next handoff appeared to descend from the top.
     */
    private fun restoreAlignedTranslation() {
        val view = surface ?: return
        if (view.translationY != alignmentTranslationY) {
            view.translationY = alignmentTranslationY
        }
    }

    private fun buildSurface(root: ViewGroup): LinearLayout {
        alignmentTranslationY = 0f
        val density = root.resources.displayMetrics.density
        return LinearLayout(root.context).apply {
            tag = SURFACE_TAG
            orientation = LinearLayout.VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            setPadding((8f * density).roundToInt(), 0, (8f * density).roundToInt(), 0)
            val lyricContent = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                // 省电降帧是纯优化,attach 失败不得中断 surface 构建(真机 NPE 曾致 AOD 整段空白):
                // 后果只是降帧失效,由 isPowerSaverActive() 恒 false 兜底。
                // 降帧还受用户开关(CompiledCustomization.aodPowerSaver,缺省开启)门控:
                // 关闭时总闸恒 false,画布始终按帧上限渲染。
                runCatching { AodPowerStateMonitor.attach(context) }
                    .onFailure {
                        HookLogger.w(TAG, "Power state monitor attach failed; saver disabled", it)
                    }
                lyricCanvas = AodLyricCanvasView(
                    context,
                    useDozeHandlerCadence = true,
                    powerSaverProvider = {
                        isAodPowerSaverEffective(
                            customization?.aodPowerSaver,
                            AodPowerStateMonitor.isPowerSaverActive()
                        )
                    },
                    refreshRateCapProvider = { customization?.aodRefreshRateCap ?: 0 }
                ).also {
                    it.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    addView(it)
                }
                spicyAnimationView = AodSpicyAnimationView(context).apply {
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    addView(this)
                }
            }
            addView(lyricContent)
        }
    }

    private fun layoutSurface(
        root: ViewGroup,
        burnInContainer: ViewGroup,
        directSurface: View
    ): Boolean {
        if (!hasUsableAodRootSize(root.width, root.height)) {
            failClosedLayout(directSurface, "root=${root.width}x${root.height}")
            return false
        }
        val rootLocation = IntArray(2)
        root.getLocationInWindow(rootLocation)
        var stockTop = root.height
        var stockBottom = 0
        var foundStockContent = false
        val childLocation = IntArray(2)
        for (index in 0 until burnInContainer.childCount) {
            val child = burnInContainer.getChildAt(index)
            if (child.visibility == View.GONE) continue
            child.getLocationInWindow(childLocation)
            foundStockContent = true
            stockTop = minOf(stockTop, childLocation[1] - rootLocation[1])
            stockBottom = maxOf(
                stockBottom,
                stockBottomInRoot(rootLocation[1], childLocation[1], child.height)
            )
        }
        if (!foundStockContent) stockTop = 0
        val density = root.resources.displayMetrics.density
        val margin = (SURFACE_MARGIN_DP * density).roundToInt()
        val brightLinkage = isBrightClockMorphPhase(root)
        val physicalClockBounds = selectPhysicalAodClockBounds(
            systemUiClockBounds,
            aodControllerClockBounds
        )
        val nowElapsedMs = SystemClock.elapsedRealtime()
        if (physicalClockBounds != null && root.height > 0) {
            rememberedPhysicalClockBounds = physicalClockBounds
            rememberedPhysicalClockRootHeight = root.height
            rememberedPhysicalClockBoundsSinceElapsedMs = nowElapsedMs
        }
        // A remembered measurement only describes this layout and only for a short time. The
        // physical clock cannot be read while the panel is dark, but a stale raw sample (e.g. from
        // one transiently wrong probe) must not keep being reused as "fresh" evidence during later
        // read gaps — that is what locked the lyrics low in #38.
        val rememberedBounds = rememberedPhysicalClockBounds
            ?.takeIf { rememberedPhysicalClockRootHeight == root.height }
            ?.takeIf {
                nowElapsedMs - rememberedPhysicalClockBoundsSinceElapsedMs <= REMEMBERED_CLOCK_MAX_AGE_MS
            }
        val rawClockBounds = if (brightLinkage && physicalClockBounds == null) {
            brightLinkageClockBounds(root.height)
        } else {
            resolvedAodClockBounds(
                renderedClockBounds,
                controlledClockTop,
                controlledClockBottom,
                stockTop,
                stockBottom,
                physicalClockBounds,
                rememberedBounds
            )
        }
        // Stabilize against fast clock-bound oscillation (e.g. the media header toggling the AOD
        // layout). The anchor holds the outer clock extent so the lyric placement below/above the
        // clock no longer jumps; it only relocates on a genuinely sustained move.
        //
        // "aodClockFollow" (实时时钟跟随) 开启时,直接采用本次实际测得的时钟位置(rawClockBounds),
        // 跳过锚定防抖,让歌词布局立即跟上系统时钟的真实移动(不因长锚定而滞后错位)。
        //
        // 锚定模式:物理读数缺失是**瞬时缺口**,不是时钟真的移动了。此时沿用已锚定的稳定位置,
        // 不再用 (可能是过期的) remembered 值去喂锚定器——否则 stale 的低位值会被当成"下行"硬
        // 同步进锚、把歌词压到低位,且真实位置上行恢复又被 40s 防抖压住,长期锁死(#38)。
        val aodClockFollow = currentAodProfile().aodClockFollow
        // 「允许重叠」:歌词按锚点位置直接绘制,系统时钟不参与布局——不分区、不避让,也不因
        // 时钟范围(哪怕是整屏容器)而 fail-closed。
        val ignoresClock = aodLayoutIgnoresClock(currentAodProfile().collisionPolicy)
        val anchoredClockBounds = if (aodClockFollow) {
            rawClockBounds
        } else {
            val anchor = resolveAnchoredAodClockBounds(
                hasFreshPhysical = physicalClockBounds != null,
                previousAnchor = clockAnchor,
                rawClockBounds = rawClockBounds,
                nowElapsedMs = nowElapsedMs,
                seedSinceElapsedMs = droppedAnchorHoldSinceMs ?: -1L
            )
            droppedAnchorHoldSinceMs = null
            clockAnchor = anchor
            AodRenderedClockBounds(anchor.top, anchor.bottom)
        }
        // issue #275: bounds that cover the root are a container, not the clock, and leave no
        // room for lyrics on either side. Lay out against the top reserve instead of failing closed.
        val effectiveClockBounds = if (ignoresClock) {
            anchoredClockBounds
        } else {
            layoutAodClockBounds(anchoredClockBounds, root.height)
        }
        if (effectiveClockBounds != anchoredClockBounds &&
            effectiveClockBounds != lastClockReserveFallback
        ) {
            lastClockReserveFallback = effectiveClockBounds
            HookLogger.i(
                TAG,
                "Clock bounds ${anchoredClockBounds.top}..${anchoredClockBounds.bottom} cover " +
                    "the root ${root.height}; laying out against " +
                    "${effectiveClockBounds.top}..${effectiveClockBounds.bottom}"
            )
        }
        val effectiveClockTop = effectiveClockBounds.top
        val effectiveClockBottom = effectiveClockBounds.bottom
        val clockGeometryAuthority = when {
            systemUiClockBounds != null -> "physical-systemui"
            aodControllerClockBounds != null -> "physical-aod"
            brightLinkage -> "bright-fallback"
            rememberedBounds != null -> "physical-remembered"
            controlledClockTop != null && controlledClockBottom != null -> "managed"
            renderedClockBounds != null -> "rendered-fallback"
            else -> "measured-fallback"
        }
        if (clockGeometryAuthority != lastClockGeometryAuthority) {
            lastClockGeometryAuthority = clockGeometryAuthority
            HookLogger.i(
                TAG,
                "Clock geometry authority=$clockGeometryAuthority bounds=" +
                    "$effectiveClockTop..$effectiveClockBottom managed=" +
                    "${controlledClockTop ?: "?"}..${controlledClockBottom ?: "?"}"
            )
        }
        val layoutZone = if (ignoresClock) {
            AodSceneZone.CLOCK_TOP
        } else if (brightLinkage || physicalClockBounds != null) {
            resolveRenderedAodSceneZone(
                AodSceneZone.CLOCK_TOP,
                effectiveClockBounds,
                root.height,
                margin,
                (root.height * AOD_ZONE_FLIP_HYSTERESIS_FRACTION).toInt()
            )
        } else if (controlledClockTop != null && controlledClockBottom != null &&
            sceneZone != AodSceneZone.STOCK
        ) {
            sceneZone
        } else {
            resolveRenderedAodSceneZone(
                sceneZone,
                effectiveClockBounds,
                root.height,
                margin,
                (root.height * AOD_ZONE_FLIP_HYSTERESIS_FRACTION).toInt()
            )
        }
        val profile = currentAodProfile()
        // 横屏全屏激活时,placement 借用「自定义位置」的整屏自由几何路径并居中,使画布 rect 覆盖
        // 整屏(不再受 maxHeightFraction 限制),内容在画布内经旋转+自适应缩放铺满(issue #49)。
        // 仅影响 placement rect;渲染内容继续用用户原始 profile,竖屏/普通横屏行为不变。
        val fullscreenPlacement =
            aodRotateWithDevice &&
            currentRotationStep != AodOrientationStep.PORTRAIT &&
            aodLandscapeFullscreen
        val layoutProfile = if (fullscreenPlacement) {
            profile.copy(
                maxHeightFraction = 1f,
                anchor = "custom_vertical_bias",
                verticalBias = 0.5f
            )
        } else {
            profile
        }
        val metadataHeight = if (layoutProfile.metadataVisible &&
            layoutProfile.widgets.any { it.type == "metadata" }
        ) {
            // 歌曲信息内容(per-surface):高度预算按本面 profile 的 parts/separators 推导,
            // 与画布按面组装的口径一致(改一面不再影响另一面的布局预算)。
            val extraLines = metadataExpectedExtraLines(
                layoutProfile.metadataParts,
                layoutProfile.metadataSeparators
            )
            // 歌曲图片槽边长(dp):关闭自适应时取固定自定义边长,静态高度预算需按图片入账,
            // 否则大尺寸图片会被元数据组件裁切。
            val artworkHeightDp = if (layoutProfile.artworkVisible) {
                artworkSideDp(
                    layoutProfile.metadataSizePercent,
                    root.resources.displayMetrics.scaledDensity /
                        density.coerceAtLeast(0.1f),
                    layoutProfile.artworkAdaptiveScale,
                    layoutProfile.artworkSizeDp
                )
            } else {
                0f
            }
            metadataWidgetHeightDp(
                layoutProfile.metadataSizePercent,
                extraLines,
                artworkHeightDp
            ) * density
        } else {
            0f
        }
        val desiredHeight = root.height * layoutProfile.maxHeightFraction
        val spectrumHeight = if (layoutProfile.spectrum.enabled &&
            !layoutProfile.spectrum.background &&
            layoutProfile.widgets.any { it.type == "spectrum" }
        ) {
            spectrumWidgetHeightDp(layoutProfile.spectrum.heightPercent) * density
        } else {
            0f
        }
        val measurements = profile.widgets.mapNotNull { widget ->
            when (widget.type) {
                "lyrics" -> WidgetMeasurement(
                    widget,
                    (desiredHeight - metadataHeight - spectrumHeight)
                        .coerceAtLeast(MIN_LYRIC_HEIGHT_DP * density)
                )
                "metadata" -> WidgetMeasurement(widget, metadataHeight)
                "spectrum" -> WidgetMeasurement(widget, spectrumHeight)
                else -> null
            }
        }
        // The custom bias anchor is user-controlled and should roam the entire screen Y range,
        // including above the stock clock and mid-screen, so give it a full-screen canvas.
        val safeCanvas = if (layoutProfile.anchor == "custom_vertical_bias") {
            PlacementRect(0f, 0f, root.width.toFloat(), root.height.toFloat())
        } else {
            aodSceneSafeCanvas(
                root.width,
                root.height,
                effectiveClockTop,
                minOf(controlledLyricTopSafe ?: margin, effectiveClockTop).coerceAtLeast(0),
                margin,
                layoutZone
            )
        }
        val placement = PlacementEngine.resolve(
            layoutProfile.copy(
                maxHeightFraction = aodPlacementMaxHeightFraction(
                    layoutProfile.maxHeightFraction,
                    layoutZone
                )
            ),
            PlacementEnvironment(
                safeCanvas = safeCanvas,
                stockClockBottom = if (layoutZone == AodSceneZone.CLOCK_BOTTOM) {
                    safeCanvas.top
                } else {
                    (effectiveClockBottom + margin).toFloat()
                },
                bottomReserveTop = if (layoutZone == AodSceneZone.CLOCK_BOTTOM) {
                    safeCanvas.bottom
                } else {
                    ((environment.safeBottom ?: root.height) - margin)
                        .coerceAtLeast(0).toFloat()
                }
            ),
            measurements,
            minimumLyricHeight = MIN_LYRIC_HEIGHT_DP * density
        )
        val placed = placement.contentRect
        if (placed != null) {
            val visibleTypes = placement.visibleWidgets.mapTo(HashSet()) { it.type }
            val nextRuntimeProfile = profile.copy(
                widgets = profile.widgets.filter { it.type in visibleTypes },
                metadataVisible = profile.metadataVisible && "metadata" in visibleTypes
            )
            if (runtimeProfile != nextRuntimeProfile) {
                runtimeProfile = nextRuntimeProfile
                lastRenderContent = null
        lastVisualContentKey = null
                latestSnapshot?.takeIf {
                    !it.metadata.startsWith("AOD DEMO")
                }?.let {
                    logRenderProfileProbe("layout-replay", it, nextRuntimeProfile)
                    lyricCanvas?.setContent(
                        it.toAodCanvasContent(nextRuntimeProfile, duet = true)
                    )
                    lastRenderContent = it.renderContent()
                }
            }
        }
        val horizontalShift = environment.burnInTranslationX.roundToInt()
        val placedWidth = placed?.width?.roundToInt() ?: 0
        val maxLeft = (root.width - placedWidth).coerceAtLeast(0)
        val shiftedLeft = ((placed?.left?.roundToInt() ?: 0) + horizontalShift).coerceIn(0, maxLeft)
        val placedRect = AodSurfaceRect(
            shiftedLeft,
            placed?.top?.roundToInt() ?: 0,
            shiftedLeft + placedWidth,
            placed?.bottom?.roundToInt() ?: 0
        )
        // 横屏(非全屏):交换画布 rect 宽高,使横持视角下的画布呈横宽形(否则旋转 90° 后
        // 用户看到的画布仍沿竖屏放置的「宽>高」变成「高>宽」,长宽没有交换)。交换先于
        // 时钟避让,让交换后更高的 rect 仍能被整体下推出时钟区;全屏横屏已是整屏画布,无需交换。
        val landscapeRectSwap =
            aodRotateWithDevice &&
                currentRotationStep != AodOrientationStep.PORTRAIT &&
                !fullscreenPlacement
        val orientedRect = if (landscapeRectSwap) {
            swapAodSurfaceRectForLandscape(placedRect, root.width, root.height)
        } else {
            placedRect
        }
        // 自定义位置由用户通过 verticalBias 主动设定(全屏画布)。此模式下歌词应无视系统时钟的
        // 下移,固定在用户选择的位置,不做硬避让("自定义位置"即用户已按自身喜好摆放)。
        // 「允许重叠」同理:时钟不参与布局,歌词留在锚点位置。
        val rect = if (profile.anchor == "custom_vertical_bias" || ignoresClock) {
            orientedRect
        } else {
            avoidStockClockOverlap(
                orientedRect,
                physicalClockBounds,
                margin,
                root.height
            )
        }
        if (rect.width <= 0 || rect.height <= 0) {
            failClosedLayout(
                directSurface,
                "invalid-rect=$rect stock=$effectiveClockTop..$effectiveClockBottom " +
                    "zone=$layoutZone managed=$sceneZone placed=$placed"
            )
            return false
        }
        if (lastLayoutBlockTrace != null) {
            HookLogger.i(
                TAG,
                "Layout ready after=$lastLayoutBlockTrace rect=$rect zone=$layoutZone"
            )
            lastLayoutBlockTrace = null
        }
        directSurface.measure(
            View.MeasureSpec.makeMeasureSpec(rect.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(rect.height, View.MeasureSpec.EXACTLY)
        )
        directSurface.layout(rect.left, rect.top, rect.right, rect.bottom)
        val placedTrace = "rect=${rect.left}..${rect.bottom} " +
            "stock=$effectiveClockTop..$effectiveClockBottom zone=$layoutZone " +
            "rot=$currentRotationStep fs=$fullscreenPlacement " +
            "w=${rect.width} h=${rect.height} mhf=${layoutProfile.maxHeightFraction}"
        if (placedTrace != lastPlacedTrace) {
            lastPlacedTrace = placedTrace
            HookLogger.i(TAG, "Lyric surface placed $placedTrace")
        }
        if (stockMotionRevealPending) {
            stockMotionRevealPending = false
            directSurface.alpha = 0f
            startStockMotionAlphaAnimation(
                targetAlpha = 1f,
                durationMs = STOCK_MOTION_FADE_IN_MS,
                completesTransition = true
            )
        }
        if (!handoffActive && !initialRevealActive && !stockMotionTransitionActive) {
            directSurface.alpha = 1f
        }
        val snapshot = latestSnapshot
        // 到点后任何路径都不得再显示歌词面（attach/几何刷新/自定义更新都会重走这里）：
        // 统一在唯一显示点收口，避免「消失后又被 layout 重放顶回来」的闪烁。
        val windowEnded = lyricsWindowEnded ||
            snapshot?.keepAliveExpired == true ||
            AodPowerCoordinator.isKeepAliveExpired()
        val visible = !windowEnded && snapshot != null && canRenderAod(snapshot)
        directSurface.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible && !snapshot.metadata.startsWith("AOD DEMO") &&
            lyricCanvas?.visibility != View.VISIBLE
        ) {
            logRenderProfileProbe("reveal", snapshot, effectiveAodProfile())
            lyricCanvas?.setContent(
                    snapshot.toAodCanvasContent(effectiveAodProfile(), duet = true)
                )
            lyricCanvas?.visibility = View.VISIBLE
        }
        if (visible && initialRevealPending && !handoffActive) {
            startInitialReveal(
                directSurface,
                effectiveAodProfile().transition.durationMs.toLong()
            )
        }
        environment = environment.copy(
            rootWidth = root.width,
            rootHeight = root.height,
            stockBottom = effectiveClockBottom
        )
        updateLifetimeGuard()
        alignSurfaceToLockscreenActiveLine(directSurface)
        if (visible) LinkageTransitionCoordinator.onSurfaceReady(LyricSurfaceKind.AOD)
        return true
    }

    /**
     * Guards against the stock AOD clock drifting over the lyric surface. MIUI translates the
     * clock to a rotating burn-in position roughly 10s after AOD entry; when the follow-up
     * chain misses that move the lyric rect ends up underneath the clock. If the rect overlaps
     * the physically measured clock bounds, relocate it below the clock when there is room.
     */
    private fun avoidStockClockOverlap(
        rect: AodSurfaceRect,
        physicalClockBounds: AodRenderedClockBounds?,
        margin: Int,
        rootHeight: Int
    ): AodSurfaceRect {
        val clock = physicalClockBounds ?: return rect
        if (clock.height <= 0) return rect
        val overlaps = rect.top < clock.bottom && rect.bottom > clock.top
        if (!overlaps) return rect
        val belowTop = clock.bottom + margin
        val height = rect.height
        if (belowTop + height > rootHeight - margin) return rect
        HookLogger.i(
            TAG,
            "Stock clock overlap avoided: clock=${clock.top}..${clock.bottom} " +
                "lyric=${rect.top}..${rect.bottom} -> below@$belowTop"
        )
        return AodSurfaceRect(rect.left, belowTop, rect.right, belowTop + height)
    }

    private fun renderedStockClockBounds(
        root: ViewGroup,
        burnInContainer: ViewGroup,
        previous: AodRenderedClockBounds?
    ): AodRenderedClockBounds? {
        root.getLocationInWindow(renderedClockRootLocation)
        renderedClockUnion.setEmpty()
        var found = false
        for (index in 0 until burnInContainer.childCount) {
            found = collectRenderedClockBounds(
                burnInContainer.getChildAt(index),
                burnInContainer.alpha,
                root
            ) || found
        }
        if (!found || renderedClockUnion.bottom <= renderedClockUnion.top) return null
        return previous?.takeIf {
            it.top == renderedClockUnion.top && it.bottom == renderedClockUnion.bottom
        } ?: AodRenderedClockBounds(renderedClockUnion.top, renderedClockUnion.bottom)
    }

    private fun collectRenderedClockBounds(
        view: View,
        inheritedAlpha: Float,
        root: ViewGroup
    ): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        val effectiveAlpha = inheritedAlpha * view.alpha
        if (effectiveAlpha <= MIN_RENDERED_CLOCK_ALPHA) return false
        if (view is ViewGroup && view.childCount > 0) {
            var childRendered = false
            for (index in 0 until view.childCount) {
                childRendered = collectRenderedClockBounds(
                    view.getChildAt(index),
                    effectiveAlpha,
                    root
                ) || childRendered
            }
            if (childRendered) return true
            if (view.background == null && view.willNotDraw()) return false
        }
        if (!view.getGlobalVisibleRect(renderedClockScratch) ||
            renderedClockScratch.height() <= 0
        ) return false
        renderedClockScratch.offset(
            -renderedClockRootLocation[0],
            -renderedClockRootLocation[1]
        )
        if (!renderedClockScratch.intersect(0, 0, root.width, root.height)) return false
        if (renderedClockUnion.isEmpty) {
            renderedClockUnion.set(renderedClockScratch)
        } else {
            renderedClockUnion.union(renderedClockScratch)
        }
        return true
    }

    private fun traceLayoutBlock(reason: String) {
        if (!HookLogger.traceEnabled) return
        if (lastLayoutBlockTrace == reason) return
        lastLayoutBlockTrace = reason
        HookLogger.i(TAG, "Layout blocked reason=$reason snapshot=${latestSnapshot?.revision}")
    }

    private fun failClosedLayout(directSurface: View, reason: String) {
        traceLayoutBlock(reason)
        directSurface.visibility = View.GONE
        lyricCanvas?.stop()
        lyricCanvas?.visibility = View.GONE
        spicyAnimationView?.stop()
        spicyAnimationView?.visibility = View.GONE
        lastRenderContent = null
        lastVisualContentKey = null
        updateLifetimeGuard()
    }

    private fun fadeForStockMotion() {
        if (surface == null) return
        stockMotionTransitionActive = true
        startStockMotionAlphaAnimation(
            targetAlpha = 0f,
            durationMs = STOCK_MOTION_FADE_OUT_MS,
            completesTransition = false
        )
    }

    private fun startStockMotionAlphaAnimation(
        targetAlpha: Float,
        durationMs: Long,
        completesTransition: Boolean
    ) {
        val directSurface = surface ?: return
        mainHandler.removeCallbacks(stockMotionAlphaFrame)
        stockMotionAlphaFrom = directSurface.alpha
        stockMotionAlphaTo = targetAlpha.coerceIn(0f, 1f)
        stockMotionAlphaStartedAt = SystemClock.elapsedRealtime()
        stockMotionAlphaDurationMs = durationMs.coerceAtLeast(1L)
        stockMotionAlphaCompletesTransition = completesTransition
        stockMotionAlphaAnimationActive = true
        mainHandler.post(stockMotionAlphaFrame)
    }

    private fun cancelStockMotionTransition(resetAlpha: Boolean) {
        mainHandler.removeCallbacks(stockMotionAlphaFrame)
        stockMotionTransitionActive = false
        stockMotionAlphaAnimationActive = false
        stockMotionAlphaCompletesTransition = false
        stockMotionAlphaStartedAt = 0L
        stockMotionAlphaDurationMs = 0L
        if (resetAlpha) surface?.alpha = 1f
    }

    override fun transitionRectInWindow(): TransitionRect? =
        if (awaitingInitialManagedLinkageGeometry()) null else transitionRectInWindow(surface)

    override fun presentationRectInWindow(): TransitionRect? =
        presentationRectInWindow(surface)

    override fun setSceneRole(role: LinkageSceneRole) {
        if (sceneRole == role) return
        sceneRole = role
        lyricCanvas?.setSceneActive(isSceneActive())
        if (!isSceneActive()) {
            pendingStockMotionUpdate = null
            stockMotionRevealPending = false
            mainHandler.removeCallbacks(stockMotionSettleTimeout)
            setStockWidgetControlActive(false)
            resetLinkageView(surface)
            restoreAlignedTranslation()
            hideSurfaceOnly(pulse = false)
        }
        updateLifetimeGuard()
    }

    override fun setHandoffActive(active: Boolean) {
        val wasActive = handoffActive
        handoffActive = active
        if (active) {
            initialRevealPending = false
            finishInitialReveal()
            // Destination AOD: the keyguard window disappears as soon as the display enters
            // AOD, so the destination cannot start at alpha=0 (that leaves a black screen with
            // only the travelling line for several hundred ms). Keep its non-line content
            // visible from the first frame and mask only the active-line band.
            if (sceneRole == LinkageSceneRole.TRANSITION_TARGET) {
                surface?.alpha = 1f
                lyricCanvas?.setHandoffMaskActiveLine(true)
                lyricCanvas?.prepareHandoffContentIntro()
            } else {
                lyricCanvas?.clearHandoffContentIntro()
            }
        } else {
            lyricCanvas?.setHandoffMaskActiveLine(false)
            lyricCanvas?.clearHandoffContentIntro()
        }
        lyricCanvas?.setHandoffActive(active)
        if (wasActive && !active && isSceneActive()) schedulePostHandoffDiagnostics()
    }

    override fun revealHandoffLine() {
        lyricCanvas?.setHandoffMaskActiveLine(false)
        lyricCanvas?.startHandoffContentIntro()
    }

    override fun animateFrom(
        source: TransitionRect?,
        fadeIn: Boolean,
        preserveAlpha: Boolean,
        durationMs: Long,
        token: Long,
        onComplete: (Long) -> Unit
    ) {
        val preserveStockLinkageAlpha = AodPositionHook.isLinkageMode()
        animateLinkageView(
            surface,
            source,
            fadeIn,
            preserveAlpha || preserveStockLinkageAlpha,
            durationMs,
            token,
            onComplete
        )
    }

    override fun fadeOut(durationMs: Long) {
        fadeOutLinkageView(surface, durationMs)
    }

    override fun fadeIn(durationMs: Long, token: Long, onComplete: (Long) -> Unit) {
        val instant = durationMs <= 0L
        fadeInLinkageView(
            view = surface,
            durationMs = if (instant) 0L else durationMs.coerceAtMost(AOD_HANDOFF_FADE_MAX_MS),
            token = token,
            onComplete = onComplete,
            startAlpha = if (instant) 1f else AOD_HANDOFF_FADE_START_ALPHA
        )
    }

    override fun captureActiveLineSnapshot(): LinkageLineSnapshot? {
        val canvas = lyricCanvas ?: return null
        val bounds = canvas.activeLineBoundsInView() ?: return null
        return captureViewRect(canvas, bounds)
    }

    override fun activeLineCount(): Int = lyricCanvas?.activeLineCount() ?: 0

    override fun activeLineGlyphsOnScreen(): List<LinkageGlyphOnScreen>? {
        val canvas = lyricCanvas ?: return null
        val local = runCatching { canvas.activeLineGlyphsInView() }.getOrNull() ?: return null
        val result = ArrayList<LinkageGlyphOnScreen>(local.size)
        for (glyph in local) {
            val rect = viewRectOnScreen(canvas, glyph.rect) ?: return null
            result += LinkageGlyphOnScreen(glyph.char, rect)
        }
        return result
    }

    override fun activeLineRectOnScreen(): TransitionRect? {
        val canvas = lyricCanvas ?: return null
        val bounds = canvas.activeLineBoundsInView() ?: return null
        return viewRectOnScreen(canvas, bounds)
    }

    override fun overlayHost(): ViewGroup? = rootRef.get()

    override fun resetTransition() {
        transitionFailedHidden = false
        lyricCanvas?.setHandoffMaskActiveLine(false)
        lyricCanvas?.clearHandoffContentIntro()
        resetLinkageView(surface)
        restoreAlignedTranslation()
    }

    override fun hideForFailedTransition() {
        transitionFailedHidden = true
        lyricCanvas?.setHandoffMaskActiveLine(false)
        lyricCanvas?.clearHandoffContentIntro()
        hideSurfaceOnly()
    }

    override fun applyTransitionSnapshot(snapshot: LyricSnapshot) {
        onLyricSnapshot(snapshot)
        // Destination alignment also depends on the current lockscreen active-row centre and
        // must be refreshed even when onLyricSnapshot takes its content-equal fast path;
        // otherwise the target AOD line can stay on the previous anchor after a wrap change.
        // Never re-align the leaving source here: its current translation is the pixel origin
        // the handoff overlay must match.
        if (sceneRole == LinkageSceneRole.TRANSITION_TARGET) {
            surface?.let(::alignSurfaceToLockscreenActiveLine)
        }
    }

    override fun isTransitionTargetReady(): Boolean = handoffLayoutReady

    private fun aodProfile() = customization?.profiles?.get(SceneCompiler.SURFACE_AOD)

    private fun currentAodProfile(): CompiledSurfaceProfile =
        aodProfile() ?: DEFAULT_AOD_PROFILE

    private fun effectiveAodProfile(): CompiledSurfaceProfile =
        runtimeProfile ?: currentAodProfile()

    private var lastRenderProbeKey = ""

    /**
     * 诊断探针(配置下发排查):渲染时实际读到的 profile 档位与快照自带档位。
     * 只在值变化时留痕,与快照侧 `AodProjectionProbe`、画布侧 `Render mode` 日志配对,
     * 定位「配置已 applied 但画布仍渲染旧档」断点在哪一跳。
     */
    private fun logRenderProfileProbe(
        source: String,
        snapshot: LyricSnapshot,
        profile: CompiledSurfaceProfile
    ) {
        val key = "$source custNull=${customization == null} rtNull=${runtimeProfile == null} " +
            "profileAnim=${profile.animation} profileGlow=${profile.glow} " +
            "snapAnim=${snapshot.animationMode} snapGlow=${snapshot.glowMode}"
        if (key == lastRenderProbeKey) return
        lastRenderProbeKey = key
        HookLogger.w(TAG, "Render profile probe: $key")
    }

    private fun canRenderAod(snapshot: LyricSnapshot): Boolean =
        XiaomiCapabilityResolver.hasCapability(XiaomiCapability.AOD_SURFACE) &&
            shouldRenderAodSnapshot(
                sceneActive = isSceneActive(),
                snapshotVisible = snapshot.visible,
                spotifyAuthorized = snapshot.isAuthorizedForPresentation(),
                featureEnabled = snapshot.aodEnabled,
                profileEnabled = aodProfile()?.enabled != false,
                transitionFailed = transitionFailedHidden
            )

    private fun requestGeometryUpdate() {
        enqueueGeometryUpdate(
            AodPositionUpdate(
                attachmentGeneration,
                environment.burnInTranslationX,
                environment.burnInTranslationY,
                environment.safeBottom,
                controlledClockTop,
                controlledClockBottom,
                controlledLyricTopSafe,
                sceneZone
            )
        )
    }

    private fun observeDisplayState(root: ViewGroup) {
        displayManager?.unregisterDisplayListener(displayListener)
        displayManager = root.context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        observedDisplayId = root.display?.displayId ?: -1
        lastObservedDisplayState = root.display?.state ?: -1
        displayManager?.registerDisplayListener(displayListener, mainHandler)
        HookLogger.i(
            TAG,
            "AOD root display observer registered displayId=$observedDisplayId " +
                "state=$lastObservedDisplayState"
        )
        LinkageTransitionCoordinator.onAodDisplayState(lastObservedDisplayState)
        AodPowerCoordinator.onAodDisplayState(lastObservedDisplayState)
    }

    private fun enqueueGeometryUpdate(
        translationX: Float,
        translationY: Float,
        safeBottom: Int?
    ) = enqueueGeometryUpdate(
        AodPositionUpdate(
            attachmentGeneration,
            translationX,
            translationY,
            safeBottom,
            controlledClockTop,
            controlledClockBottom,
            controlledLyricTopSafe,
            sceneZone
        )
    )

    private fun enqueueGeometryUpdate(update: AodPositionUpdate) {
        if (surface == null || rootRef.get() == null) return
        val shouldSchedule = positionUpdates.offer(update)
        if (shouldSchedule) mainHandler.post(geometryUpdate)
    }

    private fun findBurnInContainer(root: ViewGroup): ViewGroup? {
        // Walk the class hierarchy: the field may be declared on AODView or a superclass,
        // and HyperOS may have renamed it. Try the canonical name first. HyperOS 3 declares
        // the field as plain android.view.View — the runtime instance is still the clock
        // container, so accept any ViewGroup (the surface attaches to root.overlay; the
        // container is only measured and observed).
        var klass: Class<*>? = root.javaClass
        while (klass != null && klass != Any::class.java) {
            val current = klass
            runCatching {
                current.getDeclaredField("mTableModeContainer").apply { isAccessible = true }
                    .get(root) as? ViewGroup
            }.getOrNull()?.let { return it }
            klass = current.superclass
        }
        // Type-based fallback: find the first ViewGroup-typed declared field that holds
        // a non-null value. Catches HyperOS renames where the type is preserved.
        klass = root.javaClass
        while (klass != null && klass != Any::class.java) {
            val current = klass
            runCatching {
                for (field in current.declaredFields) {
                    if (!ViewGroup::class.java.isAssignableFrom(field.type)) continue
                    field.isAccessible = true
                    val value = field.get(root) as? ViewGroup
                    if (value != null) {
                        HookLogger.i(
                            TAG,
                            "Burn-in container resolved via fallback field: ${field.name}"
                        )
                        return value
                    }
                }
            }
            klass = current.superclass
        }
        // Last resort: AODView typically extends FrameLayout. Use root itself so the
        // surface can still render; clock geometry falls back to measured bounds.
        if (root is FrameLayout) {
            HookLogger.i(TAG, "Burn-in container resolved via root fallback")
            return root
        }
        return null
    }

    private fun isSceneActive(): Boolean = sceneRole != LinkageSceneRole.INACTIVE

    private fun isBrightClockMorphPhase(root: ViewGroup): Boolean {
        val active = shouldUseBrightClockMorphGeometry(
            linkageMode = AodPositionHook.isLinkageMode(),
            morphingToAod = SystemUiClockMorphHook.isMorphingToAod(),
            linkageAwaitingDim = LinkageTransitionCoordinator.isAwaitingAodDimOwnership(),
            displayState = root.display?.state ?: -1
        )
        if (active != lastBrightClockMorphPhase) {
            lastBrightClockMorphPhase = active
            HookLogger.i(
                TAG,
                "Bright clock morph phase active=$active display=${root.display?.state ?: -1} " +
                    "physical=${SystemUiClockMorphHook.isMorphingToAod()} " +
                    "linkage=${LinkageTransitionCoordinator.isAwaitingAodDimOwnership()}"
            )
        }
        return active
    }

    private fun awaitingInitialManagedLinkageGeometry(): Boolean =
        stockWidgetControlActive &&
            AodPositionHook.isLinkageMode() &&
            (sceneZone == AodSceneZone.STOCK ||
                controlledClockTop == null || controlledClockBottom == null)

    private fun isSurfaceRenderActive(): Boolean {
        val directSurface = surface ?: return false
        if (!directSurface.isAttachedToWindow || directSurface.visibility != View.VISIBLE) return false
        if (lyricCanvas?.visibility != View.VISIBLE && spicyAnimationView?.visibility != View.VISIBLE) {
            return false
        }
        // Xiaomi can hide the whole AODView by ancestor alpha while our child stays VISIBLE.
        // Keep linkage handoff exception: transition alpha is intentionally zero during morph.
        // 只有 alpha 乘积恰为 0 才算隐藏;doze 期间的正常压暗/淡出(0 < a < 1)仍需
        // draw-wake 脉冲,否则 AodPositionHook 应用的时钟位移不会被合成渲染,
        // 表现为 AOD 位置固定失效(0.3.83 回归)。
        return handoffActive || effectiveSurfaceAlpha(directSurface) > 0f
    }

    private fun effectiveSurfaceAlpha(view: View): Float {
        var value = view.alpha * view.transitionAlpha
        var ancestor = view.parent as? View
        var depth = 0
        while (ancestor != null && depth++ < MAX_ALPHA_CHAIN_DEPTH) {
            value *= ancestor.alpha * ancestor.transitionAlpha
            if (value == 0f) return value
            ancestor = ancestor.parent as? View
        }
        return value
    }

    private fun surfaceAlphaChain(view: View): String {
        val parts = ArrayList<String>(MAX_ALPHA_CHAIN_DEPTH + 1)
        var current: View? = view
        var depth = 0
        while (current != null && depth++ < MAX_ALPHA_CHAIN_DEPTH) {
            parts += "${current.javaClass.simpleName}:${current.visibility}:${current.alpha}/${current.transitionAlpha}"
            current = current.parent as? View
        }
        if (current != null) parts += "…"
        return parts.joinToString(">")
    }

    private fun requestWakeIfAllowed(
        root: ViewGroup,
        directSurface: View,
        wakeRequired: Boolean,
        contentChanged: Boolean = false
    ) {
        val profile = currentWakeContentProfile()
        val continuous = !contentAwareWakeRenewalEnabled || profile.continuousAnimation
        val eligible = wakeRequired || contentChanged || continuous
        wakeProbe(
            "wake-request wakeRequired=$wakeRequired contentChanged=$contentChanged " +
                "continuous=$continuous eligible=$eligible " +
                "experiment=$contentAwareWakeRenewalEnabled content=[${profile.summary()}]"
        )
        if (!eligible) {
            wakeProbe("wake-skip reason=static-or-line-level-no-new-content")
            return
        }
        // While the primary display is still STATE_ON (lockscreen->AOD entry), pulsing the AOD
        // root draw wake lock keeps PowerManager/DisplayPowerController from completing the
        // OFF/DOZE transition, so the linkage overlay waits for dimmed ownership forever and the
        // panel stays awake. Defer until the display actually reaches doze; displayListener
        // calls updateLifetimeGuard() on that state edge and starts the renewal there.
        if (root.display?.state == Display.STATE_ON) {
            wakeProbe("wake-skip reason=display-on")
            return
        }
        // 有限时长保活到点后，内容脉冲与重唤醒都必须停：继续 acquire AOD root 的
        // mWakeLock 会把表面一直点亮到播放停止（只放行 smartHide 不够）。
        if (latestSnapshot?.keepAliveExpired == true ||
            AodPowerCoordinator.isKeepAliveExpired()
        ) {
            wakeProbe("wake-skip reason=keepalive-expired")
            return
        }
        if (!shouldRequestAodWake(
                attached = rootRef.get() === root,
                sceneActive = isSceneActive(),
                effectivelyVisible = isSurfaceRenderActive()
            )
        ) {
            wakeProbe(
                "wake-skip reason=not-authorized attached=${rootRef.get() === root} " +
                    "scene=${isSceneActive()} visible=${isSurfaceRenderActive()}"
            )
            return
        }
        val holdMs = when {
            wakeRequired -> DRAW_WAKE_LOCK_MS
            contentChanged && !continuous -> CONTENT_PULSE_WAKE_LOCK_MS
            else -> DRAW_WAKE_LOCK_MS
        }
        val reason = when {
            wakeRequired -> "wake-required"
            contentChanged && !continuous -> "content-change-pulse"
            contentChanged -> "content-change-continuous"
            else -> "continuous-animation"
        }
        if (wakeRequired) {
            wakeAodSurface(root, directSurface, holdMs, reason)
        } else {
            pulseDrawWakeLock(root, holdMs, reason)
        }
    }

    private fun pulseDrawWakeLock(
        root: ViewGroup,
        holdMs: Long = DRAW_WAKE_LOCK_MS,
        reason: String = "unspecified"
    ) {
        val profile = currentWakeContentProfile()
        wakeProbe(
            "pulse-begin reason=$reason holdMs=$holdMs experiment=$contentAwareWakeRenewalEnabled " +
                "content=[${profile.summary()}]"
        )
        if (root.display?.state == Display.STATE_ON) {
            wakeProbe("pulse-skip reason=display-on")
            return
        }
        val wakeLock = readHierarchyField(root, "mWakeLock")
        if (wakeLock == null) {
            wakeProbe("pulse-result reason=$reason result=missing_wake_lock")
            reportDrawWakePulse(AodDrawWakePulseResult.MISSING_WAKE_LOCK, "")
            return
        }
        val runtimeClass = wakeLock.javaClass.name
        val setMaximum = runCatching {
            wakeLock.javaClass.getMethod("setMaxAcquireTime", Long::class.javaPrimitiveType)
        }.getOrNull()
        val acquire = runCatching {
            wakeLock.javaClass.getMethod("acquire", String::class.java)
        }.getOrNull()
        if (setMaximum == null || acquire == null) {
            wakeProbe("pulse-result reason=$reason result=missing_method class=$runtimeClass")
            reportDrawWakePulse(AodDrawWakePulseResult.MISSING_METHOD, runtimeClass)
            return
        }
        try {
            setMaximum.invoke(wakeLock, holdMs)
            acquire.invoke(wakeLock, "HyperGlowUpdate")
            wakeProbe(
                "pulse-result reason=$reason result=success class=$runtimeClass holdMs=$holdMs"
            )
            reportDrawWakePulse(AodDrawWakePulseResult.SUCCESS, runtimeClass)
        } catch (error: Exception) {
            wakeProbe(
                "pulse-result reason=$reason result=invocation_failed class=$runtimeClass " +
                    "error=${error.javaClass.simpleName}:${error.message}"
            )
            reportDrawWakePulse(AodDrawWakePulseResult.INVOCATION_FAILED, runtimeClass, error)
        }
    }

    private fun releaseDrawWakeLock(root: ViewGroup) {
        val wakeLock = readHierarchyField(root, "mWakeLock") ?: return
        val release = runCatching {
            wakeLock.javaClass.getMethod("release", String::class.java)
        }.getOrNull() ?: return
        runCatching {
            release.invoke(wakeLock, "HyperGlowUpdate")
            wakeProbe("pulse-release reason=renewal-stopped result=success class=${wakeLock.javaClass.name}")
        }.onFailure {
            wakeProbe("pulse-release reason=renewal-stopped result=failed error=${it.javaClass.simpleName}")
        }
    }

    private fun reportDrawWakePulse(
        result: AodDrawWakePulseResult,
        runtimeClass: String,
        error: Exception? = null
    ) {
        if (!shouldLogDrawWakePulseResult(lastDrawWakePulseResult, result) &&
            runtimeClass == lastDrawWakeRuntimeClass
        ) return
        lastDrawWakePulseResult = result
        lastDrawWakeRuntimeClass = runtimeClass
        val message = "Draw wake pulse result=${result.name.lowercase()} " +
            "class=${runtimeClass.ifEmpty { "none" }}"
        if (result == AodDrawWakePulseResult.SUCCESS) HookLogger.i(TAG, message)
        else HookLogger.w(TAG, message, error)
    }

    private fun schedulePostHandoffDiagnostics() {
        postHandoffDiagnosticGeneration++
        postHandoffEarlyGeneration = postHandoffDiagnosticGeneration
        postHandoffLateGeneration = postHandoffDiagnosticGeneration
        mainHandler.removeCallbacks(postHandoffDiagnosticEarly)
        mainHandler.removeCallbacks(postHandoffDiagnosticLate)
        mainHandler.postDelayed(postHandoffDiagnosticEarly, POST_HANDOFF_EARLY_MS)
        mainHandler.postDelayed(postHandoffDiagnosticLate, POST_HANDOFF_LATE_MS)
    }

    private fun cancelPostHandoffDiagnostics() {
        postHandoffDiagnosticGeneration++
        postHandoffEarlyGeneration = -1L
        postHandoffLateGeneration = -1L
        mainHandler.removeCallbacks(postHandoffDiagnosticEarly)
        mainHandler.removeCallbacks(postHandoffDiagnosticLate)
    }

    /**
     * handoff(AOD→锁屏联动)结束瞬间是竞态高发点:锁屏侧接管、小米收表面、draw wake
     * 续期三件事在此交汇。+1s/+7s 两次快照把可见性、alpha 链、几何与 wake 结局一行
     * 打齐;generation 匹配保证只记录最近一次 handoff 的结论。
     */
    private fun logPostHandoffSurfaceState(label: String, generation: Long) {
        if (!HookLogger.traceEnabled || generation != postHandoffDiagnosticGeneration) return
        val root = rootRef.get()
        val directSurface = surface
        val canvas = lyricCanvas
        HookLogger.i(
            TAG,
            "Post-handoff $label role=$sceneRole handoff=$handoffActive " +
                "display=${root?.display?.state ?: -1} " +
                "root=${root?.width}x${root?.height} attached=${directSurface?.isAttachedToWindow} " +
                "surface=${directSurface?.visibility} alpha=${directSurface?.alpha}/" +
                "${directSurface?.transitionAlpha} rect=${directSurface?.left},${directSurface?.top}.." +
                "${directSurface?.right},${directSurface?.bottom} scale=${directSurface?.scaleX}/" +
                "${directSurface?.scaleY} translation=${directSurface?.translationX}/" +
                "${directSurface?.translationY} canvas=${canvas?.visibility} " +
                "effAlpha=${directSurface?.let(::effectiveSurfaceAlpha)} " +
                "alphaChain=${directSurface?.let(::surfaceAlphaChain)} " +
                "render=${latestSnapshot?.let(::canRenderAod)} wake=$lastDrawWakePulseResult"
        )
    }

    private fun wakeAodSurface(
        root: ViewGroup,
        directSurface: View,
        holdMs: Long = DRAW_WAKE_LOCK_MS,
        reason: String = "wake"
    ) {
        if (!isSceneActive() || surface !== directSurface) {
            wakeProbe("wake-surface-skip reason=$reason scene=${isSceneActive()} sameSurface=${surface === directSurface}")
            return
        }
        if (lyricsWindowEnded || latestSnapshot?.keepAliveExpired == true ||
            AodPowerCoordinator.isKeepAliveExpired()
        ) {
            wakeProbe("wake-surface-skip reason=$reason lyricsWindowEnded=$lyricsWindowEnded expired=true")
            return
        }
        directSurface.visibility = View.VISIBLE
        if (!handoffActive && !initialRevealActive) directSurface.alpha = 1f
        directSurface.invalidate()
        root.invalidate()
        wakeProbe("wake-surface-apply reason=$reason holdMs=$holdMs")
        pulseDrawWakeLock(root, holdMs, reason)
        HookLogger.i(TAG, "AOD wake signal applied")
    }

    /** wakeProbe 日志的测试包修订号：每次重打探针包递增，便于确认设备上跑的是哪一版。 */
    private const val WAKE_PROBE_REVISION = 6

    private const val DRAW_WAKE_LOCK_MS = 5_500L
    private const val DRAW_WAKE_RENEW_INTERVAL_MS = DRAW_WAKE_LOCK_MS / 2L
    /**
     * 静态/纯行级内容单次“内容变化脉冲”的持锁时长。明显短于 5.5s，允许两次内容变化
     * 之间出现无锁间隙；测试包用它验证小米 doze surface 是否在间隙里冻结。
     */
    private const val CONTENT_PULSE_WAKE_LOCK_MS = 900L
    /** 渲染停摆看门狗自检周期:足够频繁以在 stale 窗口内恢复,又不会喧宾夺主。 */
    private const val RENDER_STALL_WATCHDOG_INTERVAL_MS = 5_000L
    private const val POST_HANDOFF_EARLY_MS = 1_000L
    private const val POST_HANDOFF_LATE_MS = 7_000L
    /** 行级时间轴内容播放中超过该时长没有 onDraw 即视为画布停摆。 */
    private const val RENDER_STALL_THRESHOLD_MS = 8_000L
    private const val AOD_ANIMATION_FRAME_MS = 16L
    private const val SURFACE_MARGIN_DP = 12f
    private const val MIN_LYRIC_HEIGHT_DP = 96f
    private const val STOCK_MOTION_SETTLE_TIMEOUT_MS = 1_500L
    private const val STOCK_MOTION_FADE_OUT_MS = 150L
    private const val STOCK_MOTION_FADE_IN_MS = 180L
    private const val MIN_RENDERED_CLOCK_ALPHA = 0.02f
    private const val AOD_HANDOFF_FADE_MAX_MS = 240L
    private const val AOD_HANDOFF_FADE_START_ALPHA = 0.82f
    private const val MAX_ALPHA_CHAIN_DEPTH = 6
    private const val MANAGED_BURN_IN_RETRY_MS = 1_000L
    private const val MAX_MANAGED_POSITION_RETRIES = 5
    private val DEFAULT_AOD_PROFILE = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        .profiles.getValue(SceneCompiler.SURFACE_AOD)
}
