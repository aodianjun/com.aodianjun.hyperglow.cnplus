package com.eza.hyperglow.root.lockscreen

import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.ImageView
import android.widget.TextView
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.aod.AodCanvasContent
import com.eza.hyperglow.root.aod.AodCanvasVerticalAlignment
import com.eza.hyperglow.root.aod.AodLyricCanvasView
import com.eza.hyperglow.root.aod.toAodCanvasContent
import com.eza.hyperglow.root.projection.LyricSnapshot
import com.eza.hyperglow.root.projection.LyricSurfaceKind
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 把当前歌词内嵌进系统锁屏原生媒体卡(`MiuiMediaHeaderView` 内的 `player` ConstraintLayout,
 * `album_art` / `header_title` / `header_artist` / `media_bg`)。
 *
 * 宿主适配参考 HyperLyrics Enhanced 的锁屏 AOD 媒体卡方案(Copyright 2026 juren233,
 * Apache-2.0):歌词作为 `ConstraintLayout` 子视图锚在封面下方,按封面左缘算左右边距,
 * 通过改 `player` 与 `media_bg` 的 LayoutParams 高度(并同步 `MiuiMediaHeaderView` 的
 * `mediaLockScreenHeight`)让卡片随歌词伸展;显示期间隐藏 `action0..4` 按钮,退出时恢复。
 * 歌词放在封面/歌手行下方、底部控件区(进度条、时间标签,HyperOS 4 上位于卡片最底部,
 * 在隐藏后的按钮行之下)之上;装不下时按超出部分拉高卡片,底部控件区跟着下移。
 *
 * 内容与绘制复用 HyperGlow 自己的 `LyricSnapshot -> AodCanvasContent -> AodLyricCanvasView`,
 * 因此内嵌页的字体/字号/字重、逐字效果、发光、动画、阴影、辅助文字、对唱、颜色与频谱等
 * 全部与独立歌词同源生效;卡片本身(封面、歌名、进度条)保持系统原生。
 * 所有方法必须在主线程调用(由 [LockscreenSurfaceController] 的 mainHandler 驱动)。
 */
internal object MediaCardLyricEmbedController {
    private const val TAG = "MediaCardEmbed"
    private const val CONSTRAINT_LAYOUT_PARAMS =
        "androidx.constraintlayout.widget.ConstraintLayout\$LayoutParams"
    private const val SYSTEMUI_PACKAGE = "com.android.systemui"

    /** ConstraintLayout.LayoutParams.UNSET / PARENT_ID。 */
    private const val CONSTRAINT_UNSET = -1
    private const val CONSTRAINT_PARENT = 0

    private data class Parts(
        val player: ViewGroup,
        val preferredAnchor: View,
        val constraintAnchor: View,
        val album: View?,
        val title: View?,
        val artist: View?,
        val background: View?,
        val actions: List<View>,
        /** `player` 里除封面/歌名/歌手/背景以外的直接子视图(进度条、时间、按钮等)。 */
        val controls: List<View>,
        /** 卡片最底部的原生控件区:进度条与时间标签(歌词不得压上去)。 */
        val bottomSection: List<View>,
        /** 本页到 header 之间的全部祖先(ViewPager2 翻页视口、页面容器等),渲染裁切常来自它们。 */
        val viewportAncestors: List<View>
    )

    /** 底部控件区某个视图的原始约束,歌词退出或不需要让位时据此恢复。 */
    private class BottomShiftState(
        val view: WeakReference<View>,
        val topToBottom: Int,
        val topToTop: Int,
        val bottomToBottom: Int,
        val bottomToTop: Int,
        val verticalBias: Float,
        val topMargin: Int,
        /** 首次原生布局时该视图的顶边(player 坐标),钉位时作为最高优先级基准。 */
        var nativeTop: Int = -1
    )

    private class ConstraintFields(
        val topToBottom: Field?,
        val topToTop: Field?,
        val bottomToBottom: Field?,
        val bottomToTop: Field?,
        val verticalBias: Field?
    )

    private var overlay: AodLyricCanvasView? = null
    private var playerRef: WeakReference<ViewGroup>? = null
    private var albumRef: WeakReference<View>? = null
    private var artistRef: WeakReference<View>? = null
    private var constraintAnchorId: Int = View.NO_ID
    private var backgroundRef: WeakReference<View>? = null
    private var headerRef: WeakReference<View>? = null
    private var actionVisibilities: MutableMap<View, Int> = linkedMapOf()
    private var bottomStates: MutableList<BottomShiftState> = arrayListOf()
    private var bottomIds: Set<Int> = emptySet()
    private var bottomMoved = false

    /**
     * 原生布局下底部控件区(进度条)的顶边,挂载后第一次原生布局时记下。必须用这个稳定基准:
     * 进度条同时锚 action 行下沿和父容器底边(verticalBias 居中),卡片加高只会让它下移一半,
     * 每帧重测当前顶边会变成「长高 → 它移一半 → 再按新顶边少长一点」的振荡,最后仍压住歌词。
     */
    private var bottomBaseTop = 0
    private var bottomBaseBottom = 0
    private var actionsBaseBottom = 0
    private val bottomVisibilities: MutableMap<View, Int> = linkedMapOf()
    private val constraintFields = HashMap<Class<*>, ConstraintFields>()
    private val viewportOriginals: MutableList<Pair<WeakReference<View>, Int>> = arrayListOf()

    private var originalPlayerLayoutHeight = ViewGroup.LayoutParams.WRAP_CONTENT
    private var originalPlayerMinHeight = 0
    private var playerBaseHeight = 0
    private var originalBackgroundLayoutHeight = ViewGroup.LayoutParams.MATCH_PARENT
    private var originalBackgroundMinHeight = 0
    private var headerOriginalLockScreenHeight: Int? = null
    private var headerOriginalMinHeight = 0
    private var headerOriginalLayoutHeight = ViewGroup.LayoutParams.WRAP_CONTENT
    private var headerHeightField: java.lang.reflect.Field? = null
    private var headerSetAnimateHeight: java.lang.reflect.Method? = null
    private var headerSetActualHeight: java.lang.reflect.Method? = null

    private var appliedCardHeight: Int? = null
    private var headerTreeLoggedHash = 0

    /** AOD→锁屏亮屏交接期间整张内嵌画布压成 INVISIBLE(保留布局),交接结束恢复。 */
    private var handoffCanvasHidden = false
    /** 背景自动压暗层:插在 media_bg 之上、其余卡片内容之下的圆角黑色 scrim。 */
    private var scrimRef: WeakReference<View>? = null
    private var scrimRadiusPx = -1f
    private var lastContrastLog = ""
    /** 本轮对比度策略得出的调色板(含自动反转结果);过渡快照同步也用它。 */
    private var effectivePalette: Map<String, String>? = null
    private var lastContent: AodCanvasContent? = null
    private var lastApplySignature: String = ""
    private var layoutRetryScheduled = false
    private var loggedUnavailable = false

    private data class ContrastState(
        val palette: Map<String, String>,
        val dimAlpha: Float
    )

    /**
     * 刷新内嵌歌词。
     *
     * @param header 当前可见的 `MiuiMediaHeaderView`;null 或不可见时隐藏并恢复卡片
     * @param visible 业务上是否应显示内嵌歌词(锁屏可见/非 bouncer/非通知面板展开等)
     * @param onNeedsRefresh 宿主暂未完成布局时预约下一次刷新(防抖,只排一次)
     */
    fun update(
        header: View?,
        snapshot: LyricSnapshot?,
        profile: CompiledSurfaceProfile,
        visible: Boolean,
        keepScreenOn: Boolean = false,
        onNeedsRefresh: () -> Unit
    ) {
        // 真无歌词(视频等呈 lyricKind NONE 的媒体)不内嵌,保持卡片原生外观。
        // 纯音乐标记曲目(歌词源给了「纯音乐，请欣赏」标记行,pureMusic=true 且 noLyrics=false)
        // 仍内嵌,继续按「纯音乐显示」设置呈现占位。
        if (!visible || snapshot == null || snapshot.noLyrics ||
            header == null || !header.isShown
        ) {
            hide()
            return
        }
        val parts = resolveParts(header, snapshot) ?: run {
            if (!loggedUnavailable) {
                loggedUnavailable = true
                HookLogger.w(
                    TAG,
                    "media card parts unavailable header=${header.javaClass.name} " +
                        "tree=${describeTree(header, 0)}"
                )
            }
            hide()
            return
        }
        loggedUnavailable = false
        // 轮播当前显示的不是歌词所属页(例如已滑到视频页)时,恢复原生高度并隐藏歌词:
        // 视频页自身只有原生 513 高,若外框/视口还停在歌词撑高的 642,卡片下面就会悬空一截。
        // 滑回音乐页后下一次刷新重新撑高并显示。
        if (!isPageOnScreen(parts.player, header)) {
            hide()
            return
        }
        if (playerRef?.get() !== parts.player || constraintAnchorId != parts.constraintAnchor.id) {
            release()
            if (!attach(parts)) return
        }
        val player = parts.player
        if (!player.isAttachedToWindow || !player.isShown) {
            hide()
            return
        }
        // 媒体切换后新卡片第一次挂载时可能还没完成 layout(width/height 都是 0):此时
        // captureOriginalSizes 会把基准高度记成 0,后续「原生高度 + 底部控件区」全错,
        // 卡片只按歌词底 + 留白算高,进度条正好压在歌词上。等宿主完成首次布局再定基准。
        val width = player.width.takeIf { it > 0 } ?: player.measuredWidth
        val height = player.height.takeIf { it > 0 } ?: player.measuredHeight
        if (width <= 0 || height <= 0) {
            // 卡片视图还没完成布局:保持隐藏,等宿主布局后再刷新一次。
            overlay?.visibility = View.GONE
            if (!layoutRetryScheduled) {
                layoutRetryScheduled = true
                player.post {
                    layoutRetryScheduled = false
                    onNeedsRefresh()
                }
            }
            return
        }
        if (playerBaseHeight <= 0 && appliedCardHeight == null) {
            playerBaseHeight = height
            originalPlayerLayoutHeight =
                player.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
            originalPlayerMinHeight = player.minimumHeight
        }
        val canvas = overlay ?: return
        val density = player.resources.displayMetrics.density
        val albumBottom = parts.album?.let { bottomInPlayer(it, player) } ?: 0
        val artistBottom = parts.artist?.let { bottomInPlayer(it, player) } ?: 0
        val anchorBottom = MediaCardEmbedPolicy.contentAnchorBottom(albumBottom, artistBottom)
        val topGap = (MediaCardEmbedPolicy.TOP_GAP_DP * density).roundToInt()
        val bottomGap = (MediaCardEmbedPolicy.BOTTOM_GAP_DP * density).roundToInt()
        val controlGap = (MediaCardEmbedPolicy.CONTROL_GAP_DP * density).roundToInt()
        // 先用原生布局量一次底部控件区(进度条/时间)与按钮行的位置做稳定基准,再按选项显隐。
        captureBaseLayoutOnce(parts, player)
        val showProgress = profile.embedShowProgressBar
        val showControls = profile.embedShowControls
        setBottomSectionHidden(!showProgress)
        setActionsHidden(!showControls)
        val bottomTop = bottomBaseTop.takeIf { it > 0 && showProgress } ?: -1
        // 显示控制按钮时,歌词整体移到原生控件下方:进度条显示则让开进度条(底边),
        // 否则让开按钮行;歌词因此在下、卡片按歌词高度继续向下伸展。
        val lyricTop = if (showControls) {
            val aboveBottom = if (showProgress) {
                bottomBaseBottom.takeIf { it > 0 } ?: actionsBaseBottom
            } else {
                actionsBaseBottom.takeIf { it > 0 } ?: anchorBottom
            }
            MediaCardEmbedPolicy.lyricTopBelowNative(aboveBottom, controlGap)
        } else {
            MediaCardEmbedPolicy.lyricTop(anchorBottom, topGap)
        }

        val margins = resolveHorizontalMargins(player, parts, width, density)
        val contentWidth = (width - margins.left - margins.right).coerceAtLeast(1)
        // 背景自动压暗 + 文字颜色随媒体卡默认文本自动反转(白字↔黑字)。
        val contrast = resolveContrast(parts, profile)
        // 卡片本身已经有封面/歌名/歌手与进度条;画布内容关掉歌曲信息与封面槽位,避免重复。
        val embedProfile = profile.copy(
            metadataVisible = false,
            artworkVisible = false,
            multiLineLyrics = false,
            palette = contrast.palette
        )
        val content = snapshot.toAodCanvasContent(embedProfile, duet = true)
        val measured = canvas.measureContentStack(content, contentWidth)
        // 可用高度 = 底部控件区顶边之前(或卡片底边之前),最多允许卡片再伸展 MAX_EXTRA_GROWTH_DP。
        val maxExtra = (MediaCardEmbedPolicy.MAX_EXTRA_GROWTH_DP * density).roundToInt()
        val maxContent = if (bottomTop > 0 && !showControls) {
            MediaCardEmbedPolicy.maxContentHeightAboveBottomSection(lyricTop, bottomTop, controlGap, maxExtra)
        } else {
            MediaCardEmbedPolicy.maxContentHeight(playerBaseHeight, lyricTop, maxExtra)
        }
        val contentHeight = ceil(measured.stackHeightPx).toInt().coerceIn(1, maxContent)

        if (content != lastContent) {
            lastContent = content
            canvas.setContent(content)
        }

        val anchorBottomInPlayer = bottomInPlayer(parts.constraintAnchor, player)
        val topMargin = (lyricTop - anchorBottomInPlayer).coerceAtLeast(0)
        val params = canvas.layoutParams as? ViewGroup.MarginLayoutParams
        if (params != null) {
            val changed = params.height != contentHeight ||
                params.topMargin != topMargin ||
                params.leftMargin != margins.left ||
                params.rightMargin != margins.right ||
                params.marginStart != margins.left ||
                params.marginEnd != margins.right
            if (changed) {
                params.height = contentHeight
                params.topMargin = topMargin
                params.leftMargin = margins.left
                params.rightMargin = margins.right
                params.marginStart = margins.left
                params.marginEnd = margins.right
                canvas.layoutParams = params
            }
        }
        val lyricBottom = lyricTop + contentHeight
        val targetCardHeight = if (bottomTop > 0 && !showControls) {
            MediaCardEmbedPolicy.requiredCardHeightAboveBottomSection(
                nativeCardHeight = playerBaseHeight,
                lyricBottom = lyricBottom,
                bottomPadding = bottomGap,
                bottomSectionTop = bottomTop,
                gap = controlGap
            )
        } else {
            MediaCardEmbedPolicy.requiredCardHeight(
                nativeCardHeight = playerBaseHeight,
                lyricBottom = lyricBottom,
                bottomPadding = bottomGap
            )
        }
        applyCardHeight(targetCardHeight)
        when {
            // 歌词在进度条下方:把进度条/时间钉在原生位置,卡片向下长高时它们不跟着漂。
            showControls && showProgress -> {
                restoreBottomSection()
                pinBottomSectionAtNative()
            }
            // 歌词在上、进度条在下:需要加高时进度条挂到歌词下沿。
            bottomTop > 0 && !showControls -> applyBottomSectionShift(
                growth = targetCardHeight - playerBaseHeight,
                overlayId = canvas.id,
                gap = controlGap
            )
            else -> restoreBottomSection()
        }
        val wantVisible = if (handoffCanvasHidden) View.INVISIBLE else View.VISIBLE
        if (canvas.visibility != wantVisible) {
            canvas.visibility = wantVisible
            canvas.invalidate()
        }
        // 锁屏常亮:全屏歌词容器在 embed 模式下是 GONE(窗口不认它的 keepScreenOn),
        // 真正的可见视图是这张内嵌画布,常亮标志要挂在它身上。
        if (canvas.keepScreenOn != keepScreenOn) canvas.keepScreenOn = keepScreenOn
        // 独立锁屏画布由 LinkageTransition 调 setSceneActive;内嵌画布没有那条链路,
        // 但画布的帧循环(cadence)以 sceneActive 为必要条件 —— 不置真时只有
        // setContent 的偶发 invalidate,逐字/发光/过渡会掉到快照帧率(表现为帧率很低)。
        canvas.setSceneActive(true)
        applyAutoDimScrim(parts, contrast.dimAlpha, density)
        val signature = "w=$width,top=$lyricTop,bot=$bottomTop,ch=$contentHeight," +
            "m=${margins.left}/${margins.right},card=$targetCardHeight/base=$playerBaseHeight"
        if (signature != lastApplySignature) {
            lastApplySignature = signature
            HookLogger.i(TAG, "embed layout $signature")
        }
        HookLogger.iThrottled("embedGeometry", 5000L, TAG) {
            describeGeometry(parts, player, headerRef?.get())
        }
        // 头部子树诊断:每换一个 header 实例打一次,写进节流日志(挂载时的日志容易被冲掉)。
        val treeHeader = headerRef?.get()
        if (treeHeader != null && treeHeader.hashCode() != headerTreeLoggedHash) {
            headerTreeLoggedHash = treeHeader.hashCode()
            HookLogger.i(TAG, "embed header tree(" + treeHeader.hashCode() + "): " + describeTree(treeHeader, 0))
        }
        HookLogger.iThrottled("embedBottom", 5000L, TAG) {
            "bottom=" + describeBottomSection()
        }
    }

    /**
     * 背景自动压暗 + 文字颜色自动反转(同媒体卡默认文本):
     * - 采样 media_bg 平均亮度 → 亮度曲线给出黑色压暗层 alpha;
     * - 读媒体卡默认文字色(歌名/歌手 currentTextColor),与歌词调色板主色极性不一致时反转整套调色板;
     * - 读不到默认文字色时按压暗后的背景亮度反推。
     */
    private fun resolveContrast(parts: Parts, profile: CompiledSurfaceProfile): ContrastState {
        val bgView = parts.background
        val bgDrawable = (bgView as? ImageView)?.drawable ?: bgView?.background
        val bgLum = MediaCardEmbedContrast.sampleBackgroundLuminance(bgView)
        val dimAlpha = bgLum?.let(MediaCardEmbedContrast::dimAlphaForLuminance) ?: 0f
        val effective = bgLum?.let { MediaCardEmbedContrast.effectiveLuminance(it, dimAlpha) }
        val cardText = MediaCardEmbedContrast.cardDefaultTextColor(parts.title, parts.artist)
        val invert = MediaCardEmbedContrast.shouldInvertPalette(cardText, profile.palette, effective)
        val palette = if (invert) MediaCardEmbedContrast.invertPalette(profile.palette) else profile.palette
        effectivePalette = palette
        val logKey = "bgLum=${bgLum?.let { "%.2f".format(it) } ?: "?"} " +
            "dim=${"%.2f".format(dimAlpha)} cardText=${MediaCardEmbedContrast.argbHex(cardText)} " +
            "invert=$invert bg=${bgDrawable?.javaClass?.simpleName ?: "null"}"
        if (logKey != lastContrastLog) {
            lastContrastLog = logKey
            HookLogger.i(TAG, "embed contrast $logKey")
        }
        return ContrastState(palette, dimAlpha)
    }

    /** 把自动压暗 alpha 与圆角同步到 scrim。 */
    private fun applyAutoDimScrim(parts: Parts, dimAlpha: Float, density: Float) {
        val scrim = scrimRef?.get() ?: return
        if (scrimRadiusPx < 0f) {
            scrimRadiusPx = resolveScrimCornerRadius(parts.background) ?: (20f * density)
        }
        val alpha = (dimAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
        val drawable = scrim.background as? GradientDrawable
        if (drawable != null) {
            if (drawable.cornerRadius != scrimRadiusPx) drawable.cornerRadius = scrimRadiusPx
            drawable.setColor(Color.argb(alpha, 0, 0, 0))
        } else {
            scrim.setBackgroundColor(Color.argb(alpha, 0, 0, 0))
        }
        val target = if (alpha > 0) View.VISIBLE else View.GONE
        if (scrim.visibility != target) scrim.visibility = target
    }

    /** 读 media_bg 的圆角(outline provider 的 round rect 半径),取不到返回 null。 */
    private fun resolveScrimCornerRadius(background: View?): Float? {
        val bg = background ?: return null
        return runCatching {
            val provider = bg.outlineProvider ?: return@runCatching null
            val outline = Outline()
            provider.getOutline(bg, outline)
            if (outline.canClip()) outline.radius.takeIf { it > 0f } else null
        }.getOrNull()
    }

    /** 在 media_bg 之上、其余内容之下插入压暗层;media_bg 不是 player 直接子视图时跳过。 */
    private fun attachAutoDimScrim(parts: Parts) {
        scrimRef = null
        val player = parts.player
        val bgView = parts.background
        val bgIndex = bgView?.let { player.indexOfChild(it) } ?: -1
        if (bgIndex < 0) {
            HookLogger.w(
                TAG,
                "embed scrim unavailable bg=${bgView?.javaClass?.name ?: "null"} " +
                    "parent=${bgView?.parent?.javaClass?.name}"
            )
            return
        }
        val density = player.resources.displayMetrics.density
        val scrim = View(player.context).apply {
            id = View.generateViewId()
            visibility = View.GONE
            isClickable = false
            isLongClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.TRANSPARENT)
                cornerRadius = 20f * density
            }
        }
        val fillParams = createFillLayoutParams(player)
        if (fillParams == null) {
            scrimRef = null
            return
        }
        player.addView(scrim, bgIndex + 1, fillParams)
        scrimRef = WeakReference(scrim)
        scrimRadiusPx = -1f
        HookLogger.i(
            TAG,
            "embed scrim attached index=${bgIndex + 1} bg=${bgView?.javaClass?.simpleName} " +
                "player=${player.javaClass.simpleName} children=${player.childCount}"
        )
    }

    /** ConstraintLayout 全铺满父容器的 LayoutParams(四边锚 parent)。 */
    private fun createFillLayoutParams(player: ViewGroup): ViewGroup.LayoutParams? =
        runCatching {
            val loader = player.javaClass.classLoader
            val paramsClass = loader.loadClass(CONSTRAINT_LAYOUT_PARAMS)
            val params = paramsClass
                .getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance(0, 0) as ViewGroup.MarginLayoutParams
            for (name in listOf(
                "startToStart", "endToEnd", "topToTop", "bottomToBottom",
                "leftToLeft", "rightToRight"
            )) {
                runCatching { paramsClass.getField(name).setInt(params, 0) }
            }
            params as ViewGroup.LayoutParams
        }.onFailure {
            HookLogger.w(TAG, "create fill LayoutParams failed", it)
        }.getOrNull()

    /** 卡片内部几何(player 坐标)与卡片外层高度,用来核对阵列/裁切问题。 */
    private fun describeGeometry(parts: Parts, player: ViewGroup, header: View?): String {
        fun name(view: View): String =
            runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() ?: "anon"
        fun span(view: View): String = "${name(view)}=[${topInPlayer(view, player)},${bottomInPlayer(view, player)}]"
        val rows = buildList {
            parts.album?.let { add(span(it)) }
            parts.artist?.let { add(span(it)) }
            parts.controls.filter { it.visibility != View.GONE }.forEach { add(span(it)) }
        }
        val headerText = header?.let {
            val anim = runCatching {
                it.javaClass.getDeclaredField("mAnimateHeight").apply { isAccessible = true }.getInt(it)
            }.getOrNull()
            val intr = runCatching {
                it.javaClass.getMethod("getIntrinsicHeight").invoke(it)
            }.getOrNull()
            "header=${it.height}/${it.measuredHeight}/lp${it.layoutParams?.height}/min${it.minimumHeight}" +
                "/anim=$anim/intr=$intr/parent=${(it.parent as? View)?.height}"
        } ?: "header=null"
        return "native=$playerBaseHeight player=${player.height}/${player.measuredHeight} $headerText " +
            rows.joinToString(" ")
    }

    /** 底部控件区各视图当前的约束与边距(排查它是否锚在父容器底边、是否被改挂)。 */
    private fun describeBottomSection(): String = bottomStates.joinToString(" ; ") { state ->
        val view = state.view.get() ?: return@joinToString "gone"
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams
        val fields = params?.let { constraintFieldsOf(it.javaClass) }
        "${idName(view)} ttb=${fields?.topToBottom?.getInt(params)} ttt=${fields?.topToTop?.getInt(params)} " +
            "bbb=${fields?.bottomToBottom?.getInt(params)} bbt=${fields?.bottomToTop?.getInt(params)} " +
            "tm=${params?.topMargin} bm=${params?.bottomMargin}"
    }

    private fun idName(view: View): String =
        runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() ?: "anon"

    /**
     * 内嵌画布(过渡采样用);未挂载、已隐藏或所在轮播页已滑出屏幕时为 null。
     * 亮屏交接的 reverse 隐藏态([handoffCanvasHidden])除外:画布压成 INVISIBLE 但布局仍在,
     * 目标几何/字形仍需从它采样(同样要求它所在的轮播页在屏内)。
     */
    fun currentCanvas(): AodLyricCanvasView? {
        val canvas = overlay ?: return null
        if (!canvas.isAttachedToWindow || canvas.width <= 0 || canvas.height <= 0) return null
        if (!handoffCanvasHidden) {
            if (canvas.visibility != View.VISIBLE) return null
            // 轮播是横向多页:歌词页滑出屏幕后画布仍在父页里(GONE 前/未刷新时甚至还是
            // VISIBLE),直接采样会拿到屏外坐标(负 x),灭屏飞行行从屏幕外起飞。
            val visible = android.graphics.Rect()
            if (canvas.getGlobalVisibleRect(visible)) {
                return if (visible.height() > 0 && visible.width() * 2 >= canvas.width) canvas else null
            }
            // 被父级裁切但仍在屏内(如轮播滑动中):退回按屏幕重叠判断。
        }
        val dm = canvas.resources.displayMetrics
        val matrix = android.graphics.Matrix()
        canvas.transformMatrixToGlobal(matrix)
        val pts = floatArrayOf(
            0f, 0f, canvas.width.toFloat(), 0f,
            canvas.width.toFloat(), canvas.height.toFloat(), 0f, canvas.height.toFloat()
        )
        matrix.mapPoints(pts)
        val left = minOf(pts[0], pts[2], pts[4], pts[6])
        val right = maxOf(pts[0], pts[2], pts[4], pts[6])
        val top = minOf(pts[1], pts[3], pts[5], pts[7])
        val bottom = maxOf(pts[1], pts[3], pts[5], pts[7])
        val overlapW = minOf(right, dm.widthPixels.toFloat()) - maxOf(left, 0f)
        val overlapH = minOf(bottom, dm.heightPixels.toFloat()) - maxOf(top, 0f)
        return if (overlapW * 2 >= canvas.width && overlapH > 0f) canvas else null
    }

    /**
     * 触摸点(屏幕坐标)是否落在内嵌媒体卡的可见区域上。
     * 供锁屏上拉拦截 [MediaCardPullUpGuard] 判断:在媒体卡(歌词/占位/压暗层)上起手的拖动
     * 不再交给通知栈滚动,避免一把把隐藏的通知卡带出来。
     */
    fun isTouchOnEmbeddedCard(rawX: Float, rawY: Float): Boolean {
        val canvas = overlay ?: return false
        if (handoffCanvasHidden) return false
        if (canvas.visibility != View.VISIBLE) return false
        val header = headerRef?.get() ?: playerRef?.get() ?: return false
        if (!header.isShown || header.width <= 0 || header.height <= 0) return false
        val loc = IntArray(2)
        header.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX < loc[0] + header.width &&
            rawY >= loc[1] && rawY < loc[1] + header.height
    }

    /**
     * AOD↔锁屏过渡交接态转发到内嵌画布:
     * - 作为源(灭屏):画布隐藏活动行,由飞行字形接管;
     * - 作为目标(亮屏,[reverse]=true):整张画布压成 INVISIBLE(保留布局,目标几何/字形
     *   仍可采集),交接结束由 setHandoffActive(false) 恢复。
     */
    fun setHandoffActive(active: Boolean, reverse: Boolean = false) {
        handoffCanvasHidden = active && reverse
        overlay?.let { canvas ->
            canvas.setHandoffActive(active)
            if (active && reverse) {
                // 亮屏交接目标:布局保留(几何/字形仍可采集),但整张画布必须隐藏,
                // 直到飞行行落位、交接结束由 setHandoffActive(false) 放出来。
                if (canvas.visibility != View.INVISIBLE) canvas.visibility = View.INVISIBLE
            } else if (!active && canvas.visibility == View.INVISIBLE) {
                canvas.visibility = View.VISIBLE
                canvas.invalidate()
            }
        }
        HookLogger.i(
            TAG,
            "embed handoff active=$active reverse=$reverse hidden=$handoffCanvasHidden " +
                "canvas=${overlay?.let { "${it.visibility}/${it.width}x${it.height}" } ?: "null"}"
        )
    }

    /** 过渡冻结快照同步推进内嵌画布(目标字形几何按它算)。 */
    fun applyTransitionSnapshot(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        val canvas = overlay ?: return
        val content = snapshot.toAodCanvasContent(
            profile.copy(
                metadataVisible = false,
                artworkVisible = false,
                multiLineLyrics = false,
                palette = effectivePalette ?: profile.palette
            ),
            duet = true
        )
        lastContent = content
        canvas.setContent(content)
    }

    /** 隐藏歌词并恢复原生媒体卡尺寸与按钮(保留挂在媒体卡上的子视图,便于下次复用)。 */
    fun hide() {
        overlay?.let { canvas ->
            if (canvas.visibility != View.GONE) canvas.visibility = View.GONE
            if (canvas.keepScreenOn) canvas.keepScreenOn = false
            canvas.setSceneActive(false)
            canvas.stop()
        }
        scrimRef?.get()?.let { scrim ->
            if (scrim.visibility != View.GONE) scrim.visibility = View.GONE
        }
        setActionsHidden(false)
        setBottomSectionHidden(false)
        restoreBottomSection()
        restoreCardSize()
        lastContent = null
        lastApplySignature = ""
    }

    /** 完整释放:恢复尺寸/按钮并移除内嵌视图(关闭开关 / 宿主变更 / 锁屏表面 detach)。 */
    fun release() {
        hide()
        // 交接隐藏态不在这里清:亮屏交接途中卡片/页面换实例会 release→attach,
        // 若清了 flag 新画布会立刻 VISIBLE,飞行行还没到位锁屏歌词就先露出来。
        // 只由 link 结束时的 setHandoffActive(false)/resetTransition 或卸载时显式复位。
        overlay?.let { canvas -> (canvas.parent as? ViewGroup)?.removeView(canvas) }
        overlay = null
        scrimRef?.get()?.let { scrim -> (scrim.parent as? ViewGroup)?.removeView(scrim) }
        scrimRef = null
        scrimRadiusPx = -1f
        lastContrastLog = ""
        effectivePalette = null
        playerRef = null
        albumRef = null
        artistRef = null
        constraintAnchorId = View.NO_ID
        backgroundRef = null
        headerRef = null
        actionVisibilities.clear()
        bottomStates.clear()
        bottomIds = emptySet()
        bottomMoved = false
        bottomBaseTop = 0
        viewportOriginals.clear()
        bottomVisibilities.clear()
        bottomBaseBottom = 0
        actionsBaseBottom = 0
        headerHeightField = null
        headerSetAnimateHeight = null
        headerSetActualHeight = null
        headerOriginalLockScreenHeight = null
        playerBaseHeight = 0
        layoutRetryScheduled = false
        loggedUnavailable = false
    }

    private fun attach(parts: Parts): Boolean {
        val player = parts.player
        val anchor = parts.constraintAnchor
        if (anchor.id == View.NO_ID) anchor.id = View.generateViewId()
        val canvas = AodLyricCanvasView(
            player.context,
            useDozeHandlerCadence = true,
            surfaceKind = LyricSurfaceKind.LOCKSCREEN
        ).apply {
            id = View.generateViewId()
            visibility = View.GONE
            isClickable = false
            isLongClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setVerticalAlignment(AodCanvasVerticalAlignment.TOP)
            setPadding(0, 0, 0, 0)
        }
        val params = createOverlayLayoutParams(player, anchor) ?: return false
        player.addView(canvas, params)
        // 背景压暗层放在 media_bg 之上、画布与原生控件之下(先加 scrim,画布随后加在顶层)。
        attachAutoDimScrim(parts)
        overlay = canvas
        playerRef = WeakReference(player)
        albumRef = parts.album?.let { WeakReference<View>(it) }
        artistRef = parts.artist?.let { WeakReference<View>(it) }
        constraintAnchorId = anchor.id
        backgroundRef = parts.background?.let { WeakReference<View>(it) }
        val headerAncestor = mediaHeaderAncestor(player)
        captureHeader(headerAncestor)
        captureOriginalSizes(player, parts.background)
        captureBottomSection(parts)
        captureViewport(parts)
        actionVisibilities.clear()
        parts.actions.forEach { actionVisibilities[it] = it.visibility }
        HookLogger.i(
            TAG,
            "embed attached player=${player.javaClass.simpleName} anchor=${anchor.id} " +
                "album=${parts.album != null} artist=${parts.artist != null} " +
                "bg=${parts.background?.javaClass?.simpleName} playerH=$playerBaseHeight " +
                "actions=${parts.actions.size} " +
                "header=${headerAncestor?.javaClass?.name ?: "null"} " +
                "parent=${player.parent?.javaClass?.name}"
        )
        // 头部子树只在挂载时打一次(诊断行高为什么没跟着长):每层的类名、实际/测量高、lp 高。
        headerAncestor?.let { ancestor ->
            HookLogger.i(TAG, "embed header tree: " + describeTree(ancestor, 0))
        }
        return true
    }

    /**
     * `MiuiMediaHeaderView` 不一定是 `player` 的直接父视图:它内部经 `miui_media_header` 的
     * 容器再放 `mi_media_controls`。只在直接父级找会漏掉,header 保持原生高度,卡片加高后
     * 底部进度条/时间被卡片底边裁掉。沿父链向上找。
     */
    private fun mediaHeaderAncestor(player: View): View? {
        var parent = player.parent
        var depth = 0
        while (parent is View && depth < 8) {
            if (parent.javaClass.name.contains("MiuiMediaHeaderView")) return parent
            parent = parent.parent
            depth++
        }
        return null
    }

    private fun setActionsHidden(hidden: Boolean) {
        actionVisibilities.forEach { (action, original) ->
            val target = if (hidden) View.INVISIBLE else original
            if (action.visibility != target) action.visibility = target
        }
    }

    private fun viewIdOf(header: View, name: String): Int {
        val res = header.resources
        val pkg = header.context.packageName.takeIf { it.isNotBlank() } ?: SYSTEMUI_PACKAGE
        return res.getIdentifier(name, "id", pkg)
    }

    /**
     * 解析要挂歌词的那一页。HyperOS 4 的锁屏媒体卡是横向轮播:`MiuiMediaHeaderView` 里一个
     * 横向 `LinearLayout` 并排放着多张 `mi_media_controls`(视频页/音乐页各一张)。`findViewById`
     * 只取第一个(第一张媒体卡),所以必须先把所有页收集出来,再按歌词的歌名/歌手挑出音乐页。
     */
    private fun resolveParts(header: View, snapshot: LyricSnapshot?): Parts? {
        val albumId = viewIdOf(header, "album_art")
        val pages = collectPages(header, albumId)
        val page = pickPage(header, pages, snapshot) ?: return null
        fun findView(name: String): View? =
            viewIdOf(header, name).takeIf { it != 0 }?.let { page.findViewById<View>(it) }
        val album = findView("album_art")
        val title = findView("header_title")
        val artist = findView("header_artist")
        val background = findView("media_bg")
        val seed = album ?: title ?: artist ?: return null
        val player = findPlayer(header, seed) ?: return null
        val preferenceAnchor = album ?: title ?: artist ?: return null
        val constraintAnchor = climbToDirectChild(preferenceAnchor, player) ?: return null
        val actions = (0..4).mapNotNull { findView("action$it") }
        // 封面、歌名、歌手、背景与自动压暗 scrim 各自有归属,其余直接子视图都算可能被歌词占到的控件。
        val reserved = listOfNotNull<View>(background, title, artist, constraintAnchor, scrimRef?.get())
        val controls = (0 until player.childCount)
            .mapNotNull { player.getChildAt(it) }
            .filter { it !in reserved }
        val bottomSection = listOf("media_progress_bar", "media_elapsed_time", "media_total_time")
            .mapNotNull(::findView)
            .distinct()
        val viewportAncestors = collectViewportAncestors(page, header)
        return Parts(
            player = player,
            preferredAnchor = preferenceAnchor,
            constraintAnchor = constraintAnchor,
            album = album,
            title = title,
            artist = artist,
            background = background,
            actions = actions,
            controls = controls,
            bottomSection = bottomSection,
            viewportAncestors = viewportAncestors
        )
    }

    /** header 下每个 `album_art` 所在的媒体页(`mi_media_controls` 之类的 ConstraintLayout),按树序去重。 */
    private fun collectPages(header: View, albumId: Int): List<ViewGroup> {
        val pages = ArrayList<ViewGroup>()
        if (albumId == 0) return pages
        fun visit(view: View) {
            if (view.id == albumId) {
                findPlayer(header, view)?.let { if (it !in pages) pages += it }
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(header)
        return pages
    }

    /** 按歌词歌名/歌手给每一页自己的歌名/歌手打分;都对不上时退回当前可见页,再退回第一页。 */
    private fun pickPage(header: View, pages: List<ViewGroup>, snapshot: LyricSnapshot?): ViewGroup? {
        if (pages.isEmpty()) return null
        if (pages.size == 1) return pages[0]
        val titleId = viewIdOf(header, "header_title")
        val artistId = viewIdOf(header, "header_artist")
        val title = snapshot?.title.orEmpty()
        val artist = snapshot?.artist.orEmpty()
        var best: ViewGroup? = null
        var bestScore = 0
        for (page in pages) {
            val label = MediaCardLabel(
                titleId.takeIf { it != 0 }?.let { page.findViewById<TextView>(it)?.text?.toString() },
                artistId.takeIf { it != 0 }?.let { page.findViewById<TextView>(it)?.text?.toString() }
            )
            val score = MediaCardMatcher.score(label, title, artist)
            if (score > bestScore) {
                bestScore = score
                best = page
            }
        }
        if (best != null) return best
        return visiblePage(pages, header) ?: pages.first()
    }

    /** page 是否正摆在 header 的可见范围内(横向重叠不少于一半);未完成布局时按 true 处理。 */
    private fun isPageOnScreen(page: View, header: View): Boolean {
        if (page.width <= 0 || header.width <= 0) return true
        val headerLoc = IntArray(2)
        header.getLocationOnScreen(headerLoc)
        val pageLoc = IntArray(2)
        page.getLocationOnScreen(pageLoc)
        val left = maxOf(headerLoc[0], pageLoc[0])
        val right = minOf(headerLoc[0] + header.width, pageLoc[0] + page.width)
        val overlap = (right - left).coerceAtLeast(0)
        return overlap * 2 >= minOf(page.width, header.width)
    }

    /** 与 header 水平范围重叠最多的那一页(轮播里当前摆在屏幕上的页)。 */
    private fun visiblePage(pages: List<ViewGroup>, header: View): ViewGroup? {
        val headerLoc = IntArray(2)
        header.getLocationOnScreen(headerLoc)
        val left = headerLoc[0]
        val right = left + header.width.coerceAtLeast(0)
        var best: ViewGroup? = null
        var bestOverlap = 0
        for (page in pages) {
            if (page.width <= 0) continue
            val loc = IntArray(2)
            page.getLocationOnScreen(loc)
            val overlap = (minOf(right, loc[0] + page.width) - maxOf(left, loc[0])).coerceAtLeast(0)
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                best = page
            }
        }
        return best
    }

    /**
     * 本页到 header 之间的全部 ViewGroup 祖先(轮播是 ViewPager2:视口 + 内部页面容器):
     * 只把内容页长高不会让它们变高,渲染就被它们裁在旧高度(「实际高度没问题但渲染被裁切」)。
     * 这里不再按当前 lp.height 过滤:ViewPager2 挂载时是 wrap_content,宿主随后才把它定成
     * 原生高度(如 513),只收「当时已是固定高度」的祖先会正好漏掉它;加高时一律改设目标高,
     * 隐藏时按挂载时的原值恢复。
     */
    private fun collectViewportAncestors(page: ViewGroup, header: View): List<View> {
        val result = ArrayList<View>()
        var parent = page.parent
        var guard = 0
        while (parent is View && parent !== header && guard < 12) {
            if (parent.layoutParams != null) result += parent
            parent = parent.parent
            guard++
        }
        return result
    }

    private fun captureViewport(parts: Parts) {
        viewportOriginals.clear()
        for (view in parts.viewportAncestors) {
            val height = view.layoutParams?.height ?: continue
            viewportOriginals += WeakReference(view) to height
        }
    }

    /**
     * 首次拿到有效布局时量一次原生基准:底部控件区(进度条/时间)的顶边、底边,按钮行的底边。
     * 必须在按选项隐藏控件之前量,否则选项关闭时量不到进度条位置。
     */
    private fun captureBaseLayoutOnce(parts: Parts, player: View) {
        if (bottomBaseTop > 0) return
        val visibleBottom = parts.bottomSection.filter { it.visibility != View.GONE }
        val top = visibleBottom.minOfOrNull { topInPlayer(it, player) } ?: 0
        if (top <= 0) return
        bottomBaseTop = top
        bottomBaseBottom = visibleBottom.maxOfOrNull { bottomInPlayer(it, player) } ?: 0
        actionsBaseBottom = parts.actions.filter { it.visibility != View.GONE }
            .maxOfOrNull { bottomInPlayer(it, player) } ?: 0
        for (state in bottomStates) {
            val view = state.view.get() ?: continue
            if (view.visibility != View.GONE) state.nativeTop = topInPlayer(view, player)
        }
    }

    /** 按选项隐藏/恢复底部控件区(进度条与时间标签);隐藏用 GONE 以把空间让给歌词。 */
    private fun setBottomSectionHidden(hidden: Boolean) {
        bottomVisibilities.forEach { (view, original) ->
            val target = if (hidden) View.GONE else original
            if (view.visibility != target) view.visibility = target
        }
    }

    /**
     * 显示控制按钮(歌词在进度条下方)时,把底部控件区钉在原生顶边:topToTop=父容器 +
     * 原生顶边距,清掉底边锚点与居中 bias,卡片向下加高时进度条不跟着漂移。
     * 挂在进度条上的时间标签保持原约束,随进度条走。
     */
    private fun pinBottomSectionAtNative() {
        val baseTop = bottomBaseTop
        if (baseTop <= 0) return
        for (state in bottomStates) {
            val view = state.view.get() ?: continue
            if (view.visibility == View.GONE) continue
            val followsSibling = state.topToBottom != CONSTRAINT_UNSET &&
                state.topToBottom != view.id && state.topToBottom in bottomIds
            if (followsSibling) continue
            val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            val fields = constraintFieldsOf(params.javaClass)
            val topMargin = state.nativeTop.takeIf { it >= 0 } ?: baseTop
            val already = fields.topToTop?.getInt(params) == CONSTRAINT_PARENT &&
                params.topMargin == topMargin &&
                fields.bottomToBottom?.getInt(params) == CONSTRAINT_UNSET &&
                fields.bottomToTop?.getInt(params) == CONSTRAINT_UNSET &&
                fields.verticalBias?.getFloat(params) == 0f
            if (already) continue
            fields.topToBottom?.setInt(params, CONSTRAINT_UNSET)
            fields.topToTop?.setInt(params, CONSTRAINT_PARENT)
            fields.bottomToBottom?.setInt(params, CONSTRAINT_UNSET)
            fields.bottomToTop?.setInt(params, CONSTRAINT_UNSET)
            fields.verticalBias?.setFloat(params, 0f)
            params.topMargin = topMargin
            view.layoutParams = params
            bottomMoved = true
        }
    }

    /**
     * 挂载时(卡片仍是原生尺寸)记下底部控件区(进度条、时间标签)的原始约束;歌词让位时只改
     * 最上面的头(挂在别的底部控件下的时间标签跟着那个控件走)。
     */
    private fun captureBottomSection(parts: Parts) {
        bottomStates.clear()
        bottomMoved = false
        bottomBaseTop = 0
        bottomBaseBottom = 0
        actionsBaseBottom = 0
        bottomVisibilities.clear()
        parts.bottomSection.forEach { bottomVisibilities[it] = it.visibility }
        bottomIds = parts.bottomSection.map { it.id }.filter { it != View.NO_ID }.toSet()
        for (view in parts.bottomSection) {
            val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            val fields = constraintFieldsOf(params.javaClass)
            bottomStates += BottomShiftState(
                view = WeakReference(view),
                topToBottom = fields.topToBottom?.getInt(params) ?: CONSTRAINT_UNSET,
                topToTop = fields.topToTop?.getInt(params) ?: CONSTRAINT_UNSET,
                bottomToBottom = fields.bottomToBottom?.getInt(params) ?: CONSTRAINT_UNSET,
                bottomToTop = fields.bottomToTop?.getInt(params) ?: CONSTRAINT_UNSET,
                verticalBias = fields.verticalBias?.getFloat(params) ?: 0.5f,
                topMargin = params.topMargin
            )
        }
        HookLogger.i(
            TAG,
            "embed bottom section=" + bottomStates.joinToString {
                "${it.view.get()?.let(::idName) ?: "gone"}:" +
                    "ttb=${it.topToBottom},ttt=${it.topToTop},bbb=${it.bottomToBottom},bbt=${it.bottomToTop}," +
                    "bias=${it.verticalBias}"
            }
        )
    }

    /**
     * 卡片因歌词加高 [growth] 时让底部控件区跟着下移:
     * - 锚在父容器底边(bottomToBottom/bottomToTop=parent)的控件随卡片加高自动下移;
     * - 挂在别的底部控件之下的(时间标签挂进度条)跟着那个控件走;
     * - 其余:挂在歌词上方控件下沿的改挂歌词画布下沿,锚父容器顶边的顶边距加 [growth]。
     */
    private fun applyBottomSectionShift(growth: Int, overlayId: Int, gap: Int) {
        if (growth <= 0) {
            restoreBottomSection()
            return
        }
        for (state in bottomStates) {
            val view = state.view.get() ?: continue
            if (view.visibility == View.GONE) continue
            val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            val fields = constraintFieldsOf(params.javaClass)
            val bottomAnchored = state.bottomToBottom == CONSTRAINT_PARENT ||
                state.bottomToTop == CONSTRAINT_PARENT
            val followsSibling = state.topToBottom != CONSTRAINT_UNSET &&
                state.topToBottom != view.id && state.topToBottom in bottomIds
            if (followsSibling) continue
            when {
                // 有 top 锚点(包括「action 行下沿 + 父容器底边」被 verticalBias 居中的进度条):
                // 改挂歌词画布下沿并压到顶,使它稳定贴在歌词下方;居中约束下卡片加高只走一半。
                state.topToBottom != CONSTRAINT_UNSET -> {
                    val wantedMargin = max(state.topMargin, gap)
                    val wantedBias = 0f
                    val already = state.topToBottom == overlayId &&
                        params.topMargin == wantedMargin &&
                        fields.verticalBias?.getFloat(params) == wantedBias
                    if (already) continue
                    fields.topToBottom?.setInt(params, overlayId)
                    fields.verticalBias?.setFloat(params, wantedBias)
                    params.topMargin = wantedMargin
                }
                // 纯底边锚定(无 top 锚点):随卡片加高自动下移。
                bottomAnchored -> continue
                state.topToTop == CONSTRAINT_PARENT -> {
                    val wantedMargin = state.topMargin + growth
                    if (params.topMargin == wantedMargin) continue
                    params.topMargin = wantedMargin
                }
                else -> continue
            }
            view.layoutParams = params
            bottomMoved = true
        }
    }

    /** 把底部控件区恢复到挂载时的约束与边距。 */
    private fun restoreBottomSection() {
        if (!bottomMoved) return
        for (state in bottomStates) {
            val view = state.view.get() ?: continue
            val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            val fields = constraintFieldsOf(params.javaClass)
            fields.topToBottom?.setInt(params, state.topToBottom)
            fields.topToTop?.setInt(params, state.topToTop)
            fields.bottomToBottom?.setInt(params, state.bottomToBottom)
            fields.bottomToTop?.setInt(params, state.bottomToTop)
            fields.verticalBias?.setFloat(params, state.verticalBias)
            params.topMargin = state.topMargin
            view.layoutParams = params
        }
        bottomMoved = false
    }

    private fun constraintFieldsOf(paramsClass: Class<*>): ConstraintFields =
        constraintFields.getOrPut(paramsClass) {
            fun field(name: String): Field? = runCatching { paramsClass.getField(name) }.getOrNull()
            ConstraintFields(
                topToBottom = field("topToBottom"),
                topToTop = field("topToTop"),
                bottomToBottom = field("bottomToBottom"),
                bottomToTop = field("bottomToTop"),
                verticalBias = field("verticalBias")
            )
        }

    private fun describeTree(view: View, depth: Int): String {
        if (depth > 12) return "…"
        val id = runCatching { view.resources.getResourceEntryName(view.id) }
            .getOrNull() ?: view.id.toString()
        val lp = view.layoutParams
        val self = "${"  ".repeat(depth)}${view.javaClass.simpleName}#$id" +
            "(${view.width}x${view.height},m=${view.measuredHeight},vis=${view.visibility}," +
            "lp=${lp?.width}x${lp?.height})"
        if (view !is ViewGroup || view.childCount == 0) return self
        val children = (0 until view.childCount).joinToString("\n") { index ->
            describeTree(view.getChildAt(index), depth + 1)
        }
        return "$self\n$children"
    }

    private fun findPlayer(header: View, seed: View): ViewGroup? {
        var parent: ViewParent? = seed.parent
        while (parent is View && parent !== header) {
            if (parent is ViewGroup && parent.javaClass.name.contains("ConstraintLayout")) {
                return parent
            }
            parent = parent.parent
        }
        return null
    }

    private fun climbToDirectChild(view: View, player: ViewGroup): View? {
        var current: View = view
        var guard = 0
        while (current.parent !== player && guard < 8) {
            current = current.parent as? View ?: return null
            guard++
        }
        return current.takeIf { it.parent === player }
    }

    private fun createOverlayLayoutParams(player: ViewGroup, anchor: View): ViewGroup.LayoutParams? =
        runCatching {
            val loader = player.javaClass.classLoader
            val paramsClass = loader.loadClass(CONSTRAINT_LAYOUT_PARAMS)
            val params = paramsClass
                .getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance(0, ViewGroup.LayoutParams.WRAP_CONTENT) as ViewGroup.MarginLayoutParams
            paramsClass.getField("startToStart").setInt(params, 0)
            paramsClass.getField("endToEnd").setInt(params, 0)
            paramsClass.getField("topToBottom").setInt(params, anchor.id)
            params as ViewGroup.LayoutParams
        }.onFailure {
            HookLogger.w(TAG, "create ConstraintLayout.LayoutParams failed", it)
        }.getOrNull()

    private fun bottomInPlayer(view: View, player: View): Int {
        val viewLoc = IntArray(2)
        val playerLoc = IntArray(2)
        view.getLocationOnScreen(viewLoc)
        player.getLocationOnScreen(playerLoc)
        val height = view.height.takeIf { it > 0 } ?: view.measuredHeight
        return viewLoc[1] - playerLoc[1] + height
    }

    private fun topInPlayer(view: View, player: View): Int {
        val viewLoc = IntArray(2)
        val playerLoc = IntArray(2)
        view.getLocationOnScreen(viewLoc)
        player.getLocationOnScreen(playerLoc)
        return viewLoc[1] - playerLoc[1]
    }

    private fun resolveHorizontalMargins(
        player: View,
        parts: Parts,
        playerWidth: Int,
        density: Float
    ): MediaCardEmbedMargins {
        val albumView = parts.album ?: parts.preferredAnchor
        val playerLoc = IntArray(2)
        val albumLoc = IntArray(2)
        player.getLocationOnScreen(playerLoc)
        albumView.getLocationOnScreen(albumLoc)
        val albumLeft = albumLoc[0] - playerLoc[0]
        val background = parts.background
        val backgroundWidth = background?.width?.takeIf { it > 0 } ?: 0
        var cardLeft = 0
        var cardRight = playerWidth
        if (background != null && backgroundWidth > 0) {
            val backgroundLoc = IntArray(2)
            background.getLocationOnScreen(backgroundLoc)
            cardLeft = backgroundLoc[0] - playerLoc[0]
            cardRight = cardLeft + backgroundWidth
        }
        val extra = (MediaCardEmbedPolicy.SIDE_EXTRA_DP * density).roundToInt()
        return MediaCardEmbedPolicy.horizontalMargins(
            playerWidth = playerWidth,
            cardLeft = cardLeft,
            cardRight = cardRight,
            albumLeft = albumLeft,
            extraInset = extra
        )
    }

    private fun captureOriginalSizes(player: ViewGroup, background: View?) {
        originalPlayerLayoutHeight =
            player.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
        originalPlayerMinHeight = player.minimumHeight
        playerBaseHeight = player.height.takeIf { it > 0 } ?: player.measuredHeight
        if (background != null) {
            originalBackgroundLayoutHeight =
                background.layoutParams?.height ?: ViewGroup.LayoutParams.MATCH_PARENT
            originalBackgroundMinHeight = background.minimumHeight
        }
    }

    private fun applyCardHeight(target: Int) {
        val player = playerRef?.get() ?: return
        var changed = false
        val playerParams = player.layoutParams
        if (playerParams != null && playerParams.height != target) {
            playerParams.height = target
            player.layoutParams = playerParams
            changed = true
        }
        val background = backgroundRef?.get()
        val backgroundParams = background?.layoutParams
        if (background != null && backgroundParams != null && backgroundParams.height != target) {
            backgroundParams.height = target
            background.layoutParams = backgroundParams
            changed = true
        }
        // 轮播的翻页视口等固定高度祖先也要一起来长高,否则内容页长高了渲染仍被它们裁在旧高度。
        for ((viewRef, _) in viewportOriginals) {
            val view = viewRef.get() ?: continue
            val lp = view.layoutParams ?: continue
            if (lp.height != target) {
                lp.height = target
                view.layoutParams = lp
                view.requestLayout()
                changed = true
            }
        }
        // 宿主重新绑定媒体时可能把高度改回去(HLE 同样有这段兜底):每帧核对,不一致就重新套用。
        val header = headerRef?.get()
        val heightField = headerHeightField
        val headerDrifted = header != null && heightField != null &&
            (header.minimumHeight != target ||
                header.layoutParams?.height != target ||
                runCatching { heightField.getInt(header) != target }.getOrDefault(false))
        if (appliedCardHeight != target || headerDrifted) {
            applyHeaderHeight(target)
            changed = true
        }
        if (changed) {
            player.requestLayout()
            background?.requestLayout()
            (player.parent as? View)?.requestLayout()
        }
        appliedCardHeight = target
    }

    private fun restoreCardSize() {
        val player = playerRef?.get() ?: return
        if (appliedCardHeight == null) return
        for ((viewRef, originalHeight) in viewportOriginals) {
            val view = viewRef.get() ?: continue
            val lp = view.layoutParams ?: continue
            if (lp.height != originalHeight) {
                lp.height = originalHeight
                view.layoutParams = lp
                view.requestLayout()
            }
        }
        val playerParams = player.layoutParams
        if (playerParams != null && playerParams.height != originalPlayerLayoutHeight) {
            playerParams.height = originalPlayerLayoutHeight
            player.layoutParams = playerParams
        }
        if (player.minimumHeight != originalPlayerMinHeight) {
            player.minimumHeight = originalPlayerMinHeight
        }
        val background = backgroundRef?.get()
        val backgroundParams = background?.layoutParams
        if (background != null && backgroundParams != null &&
            backgroundParams.height != originalBackgroundLayoutHeight
        ) {
            backgroundParams.height = originalBackgroundLayoutHeight
            background.layoutParams = backgroundParams
        }
        if (background != null && background.minimumHeight != originalBackgroundMinHeight) {
            background.minimumHeight = originalBackgroundMinHeight
        }
        restoreHeaderHeight()
        player.requestLayout()
        background?.requestLayout()
        (player.parent as? View)?.requestLayout()
        appliedCardHeight = null
    }

    private fun captureHeader(header: View?) {
        headerRef = header?.let { WeakReference<View>(it) }
        headerOriginalLockScreenHeight = null
        headerOriginalLayoutHeight = ViewGroup.LayoutParams.WRAP_CONTENT
        headerHeightField = null
        headerSetAnimateHeight = null
        headerSetActualHeight = null
        if (header == null) return
        headerOriginalMinHeight = header.minimumHeight
        headerOriginalLayoutHeight =
            header.layoutParams?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
        headerHeightField = runCatching {
            header.javaClass.getDeclaredField("mediaLockScreenHeight").apply { isAccessible = true }
        }.getOrNull()
        headerSetAnimateHeight = runCatching {
            val cls = header.javaClass
            val method = runCatching {
                cls.getDeclaredMethod("setAnimateHeight", Int::class.javaPrimitiveType)
            }.getOrElse {
                cls.getMethod("setAnimateHeight", Int::class.javaPrimitiveType)
            }
            method.apply { isAccessible = true }
        }.getOrNull()
        headerSetActualHeight = runCatching {
            header.javaClass
                .getMethod(
                    "setActualHeight",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                .apply { isAccessible = true }
        }.getOrNull()
        headerOriginalLockScreenHeight = runCatching {
            headerHeightField?.getInt(header)
        }.getOrNull()
        if (headerHeightField == null) {
            HookLogger.w(TAG, "mediaLockScreenHeight field missing on ${header.javaClass.name}")
        }
        HookLogger.i(
            TAG,
            "embed header hooks class=${header.javaClass.name} field=${headerHeightField != null} " +
                "animate=${headerSetAnimateHeight != null} actual=${headerSetActualHeight != null} " +
                "origH=$headerOriginalLockScreenHeight origMin=$headerOriginalMinHeight"
        )
    }

    /** setAnimateHeight 调用的结果:失败只记一次(用来排查行高覆盖是否生效)。 */
    private var headerAnimateFailureLogged = false

    /**
     * 把卡片外层(`MiuiMediaHeaderView`,通知栈里的一行)调到 [target] 高。
     *
     * 关键是 `setAnimateHeight(target)` 而不是 0:它把 `mAnimateHeight` 记成目标高并
     * `notifyHeightChanged` 通知通知栈;通知栈算行高的 `getIntrinsicHeight()` 在
     * `mAnimateHeight != 0` 时直接返回它。之前传 0 等于告诉通知栈「没有高度覆盖」,
     * 行高永远停在原生 513,内部拉高后的进度条底部就被卡片底边裁掉。
     * MIUI 自己的 full-AOD 媒体卡(`NotifiFullAodController.finishForMediaNotificationAnim`)
     * 也是用这个 setter 调行高的。`mediaLockScreenHeight`(getMinHeight)同步设成目标值。
     */
    private fun applyHeaderHeight(target: Int) {
        val header = headerRef?.get() ?: return
        if (headerHeightField == null) return
        // 通知栈用 UNSPECIFIED 的 heightSpec 量每个子行(ViewGroup.measureChild),行高只认
        // 子视图 LayoutParams.height(固定值 → EXACTLY(target))或自身测量结果;直接把行的
        // lp.height 设成目标高,是最稳的一刀(ExpandableView.onMeasure 会按 EXACTLY 量)。
        val headerParams = header.layoutParams
        if (headerParams != null && headerParams.height != target) {
            headerParams.height = target
            header.layoutParams = headerParams
        }
        runCatching { headerHeightField?.setInt(header, target) }
        val animateResult = runCatching { headerSetAnimateHeight?.invoke(header, target) }
        if (animateResult.isFailure && !headerAnimateFailureLogged) {
            headerAnimateFailureLogged = true
            HookLogger.w(TAG, "setAnimateHeight($target) failed", animateResult.exceptionOrNull())
        }
        runCatching { headerSetActualHeight?.invoke(header, target, false) }
        if (header.minimumHeight != target) header.minimumHeight = target
        header.requestLayout()
    }

    private fun restoreHeaderHeight() {
        val header = headerRef?.get() ?: return
        if (headerHeightField == null) return
        val original = headerOriginalLockScreenHeight
        if (original != null) {
            runCatching { headerHeightField?.setInt(header, original) }
        }
        runCatching { headerSetAnimateHeight?.invoke(header, 0) }
        if (original != null) {
            runCatching { headerSetActualHeight?.invoke(header, original, false) }
        }
        if (header.minimumHeight != headerOriginalMinHeight) {
            header.minimumHeight = headerOriginalMinHeight
        }
        val headerParams = header.layoutParams
        if (headerParams != null && headerParams.height != headerOriginalLayoutHeight) {
            headerParams.height = headerOriginalLayoutHeight
            header.layoutParams = headerParams
        }
        header.requestLayout()
    }
}
