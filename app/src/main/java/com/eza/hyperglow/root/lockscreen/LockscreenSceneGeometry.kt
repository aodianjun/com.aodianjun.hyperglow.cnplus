package com.eza.hyperglow.root.lockscreen

import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.spectrumWidgetHeightDp
import com.eza.hyperglow.root.aod.metadataWidgetHeightDp
import com.eza.hyperglow.root.aod.textSizeModeMultiplier
import com.eza.hyperglow.root.surface.PlacementRect
import kotlin.math.roundToInt

internal data class LockscreenSceneRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal const val TOP_MARGIN_DP = 16f

/**
 * 多行歌词栈可见时交给 OEM 的 notifY。HMC 的 ClockCollapse 用的是它自己探出的收缩 floor
 * (通常接近 0),而不是屏高比例;0 会让 OEM 把可变字体压到最小并只平移容器。
 */
internal const val CLOCK_COLLAPSE_Y_FRACTION = 0f

/** 音乐岛胶囊的尺寸/位置(仅 HMC 多行 profile 下显示)。 */
internal const val MINI_PLAYER_WIDTH_DP = 221f
internal const val MINI_PLAYER_HEIGHT_DP = 54f

/**
 * Where the two capsules of the shortcut row stand: the music pill and the notification count.
 * They are one centred group with [gap] between them; if the group does not fit, the media pill
 * gives width first (down to [minimumMedia]) and below that the count capsule is dropped.
 */
/**
 * The count capsule's label with the focus notifications folded in. The OEM line counts the
 * ordinary rows only; a focus notification is a notification too and has to be included.
 */
internal fun withFocusCountLabel(label: String, focusCount: Int): String {
    if (focusCount <= 0) return label
    val match = Regex("\\d+").find(label)
    if (match != null) {
        val total = match.value.toIntOrNull()?.plus(focusCount) ?: focusCount
        return label.replaceRange(match.range, total.toString())
    }
    return "$focusCount 个通知"
}

internal data class CapsuleRowLayout(
    val mediaWidth: Int,
    val mediaCenterX: Float,
    val noteLeft: Int,
    val showNote: Boolean,
)

internal fun resolveCapsuleRow(
    mediaWidth: Int,
    noteWidth: Int,
    leftLimit: Float,
    rightLimit: Float,
    preferredCenter: Float,
    gap: Float,
    minimumMedia: Int,
): CapsuleRowLayout {
    val rowWidth = (rightLimit - leftLimit).toInt()
    val bothWidth = mediaWidth + noteWidth + gap
    if (rowWidth > 0 && bothWidth <= rowWidth) {
        val start = (preferredCenter - bothWidth / 2f)
            .coerceIn(leftLimit, (rightLimit - bothWidth).coerceAtLeast(leftLimit))
        return CapsuleRowLayout(
            mediaWidth = mediaWidth,
            mediaCenterX = start + mediaWidth / 2f,
            noteLeft = (start + mediaWidth + gap).roundToInt(),
            showNote = true
        )
    }
    val shrunk = (rowWidth - noteWidth - gap).toInt()
    if (rowWidth > 0 && shrunk >= minimumMedia) {
        return CapsuleRowLayout(
            mediaWidth = shrunk,
            mediaCenterX = leftLimit + shrunk / 2f,
            noteLeft = (leftLimit + shrunk + gap).roundToInt(),
            showNote = true
        )
    }
    return CapsuleRowLayout(
        mediaWidth = mediaWidth,
        mediaCenterX = preferredCenter,
        noteLeft = 0,
        showNote = false
    )
}

internal const val NOTIFICATION_GAP_DP = 8f

/** 音乐卡与歌词卡之间的固定间距。 */
internal const val MEDIA_CARD_GAP_DP = 12f

internal const val BOTTOM_RESERVE_DP = 120f

internal const val MIN_WIDTH_DP = 160f

internal const val MIN_HEIGHT_DP = 72f

internal const val PROGRESS_HEIGHT_DP = 4f

internal const val PROGRESS_GAP_DP = 10f

private const val PRIMARY_BLOCK_HEIGHT_DP = 80f

private const val SECONDARY_BLOCK_HEIGHT_DP = 48f

internal const val REVERSE_ANCHOR_MINIMUM_DELAY_MS = 48L

internal const val REVERSE_ANCHOR_QUIET_PERIOD_MS = 32L

internal const val REVERSE_ANCHOR_FALLBACK_DEADLINE_MS = 240L

internal const val REVERSE_ANCHOR_PROBE_MS = 16L

internal const val LOCKSCREEN_ENTRY_SLIDE_DP = 20f

internal data class LockscreenLayoutResult(
    val rect: LockscreenSceneRect,
    val profile: CompiledSurfaceProfile,
    val progressVisible: Boolean,
    val mediaHeaderBottom: Int? = null,
    /** 媒体卡本身的位移(负=上移);下方模式用它把媒体卡顶上去给歌词让位。 */
    val mediaHeaderOffsetPx: Int = 0,
    /** 媒体卡之后的通知位移;下方模式按歌词实际高度单独下移。 */
    val notificationOffsetPx: Int = 0
)

internal fun largestLockscreenFreeRegion(
    rootWidth: Int,
    rootHeight: Int,
    clockBottom: Int,
    margin: Int,
    bottomReserve: Int,
    notificationBounds: LockscreenNotificationBounds?
): PlacementRect {
    val safeTop = (clockBottom + margin).coerceIn(0, rootHeight)
    val safeBottom = (rootHeight - bottomReserve).coerceIn(safeTop, rootHeight)
    if (notificationBounds == null) {
        return PlacementRect(0f, safeTop.toFloat(), rootWidth.toFloat(), safeBottom.toFloat())
    }
    val above = PlacementRect(
        0f,
        safeTop.toFloat(),
        rootWidth.toFloat(),
        (notificationBounds.top - margin).coerceIn(safeTop, safeBottom).toFloat()
    )
    val below = PlacementRect(
        0f,
        (notificationBounds.bottom + margin).coerceIn(safeTop, safeBottom).toFloat(),
        rootWidth.toFloat(),
        safeBottom.toFloat()
    )
    return if (below.height > above.height) below else above
}

/**
 * 媒体卡上方可用区的通知避让计划。
 *
 * `above_media` 的语义是「歌词贴在媒体卡上方」,但锁屏通知栈同样会占用这段区域:
 * 通知变多时媒体卡被顶高,通知行也会盖在歌词卡上(歌词 surface 插在原生子视图之前,
 * 被盖住就等于不显示)。这里把 [时钟底部+边距, 媒体卡顶部-间距] 按实测通知块切成
 * 不含通知的窄带(通知块上/下各一条,由调用方按可容纳高度选择)。
 *
 * 通知几何只有 fail-closed 全屏占位(没有实测左右边界)时视为未知,不参与切分,
 * 避免把歌词区域整块挤没。
 */
internal data class AboveMediaRegionPlan(
    val regions: List<PlacementRect>,
    val notificationAdjusted: Boolean
)

internal fun planAboveMediaRegions(
    rootWidth: Int,
    clockBottom: Int,
    topMargin: Int,
    mediaCardTop: Int,
    mediaCardGap: Int,
    notificationGap: Int,
    notificationBounds: LockscreenNotificationBounds?
): AboveMediaRegionPlan {
    val top = clockBottom + topMargin
    val bottom = mediaCardTop - mediaCardGap
    if (bottom <= top) return AboveMediaRegionPlan(emptyList(), false)
    val full = PlacementRect(0f, top.toFloat(), rootWidth.toFloat(), bottom.toFloat())
    val bounds = notificationBounds?.takeIf { it.right > it.left }
        ?: return AboveMediaRegionPlan(listOf(full), false)
    if (bounds.bottom <= top || bounds.top >= bottom) {
        return AboveMediaRegionPlan(listOf(full), false)
    }
    val regions = buildList {
        val belowNotificationTop = maxOf(top, bounds.bottom + notificationGap)
        if (belowNotificationTop < bottom) {
            add(
                PlacementRect(
                    0f,
                    belowNotificationTop.toFloat(),
                    rootWidth.toFloat(),
                    bottom.toFloat()
                )
            )
        }
        val aboveNotificationBottom = minOf(bottom, bounds.top - notificationGap)
        if (top < aboveNotificationBottom) {
            add(
                PlacementRect(
                    0f,
                    top.toFloat(),
                    rootWidth.toFloat(),
                    aboveNotificationBottom.toFloat()
                )
            )
        }
    }
    return AboveMediaRegionPlan(regions, true)
}

/**
 * 上方模式被通知挤到没有可用区时的退路:媒体卡/通知块下方的空带。
 *
 * 锁屏通知栈会把媒体卡顶到时钟下方(甚至压过时钟底边),这时「媒体卡上方」已经
 * 放不下最小歌词高度;只要媒体卡或通知块下方还有空间,就把歌词降到它们下面,
 * 避免歌词整块消失。返回 null 表示下方也没有可用空间(交给 fail-closed)。
 */
internal fun belowMediaFallbackRegion(
    rootWidth: Int,
    rootHeight: Int,
    mediaCardTop: Int,
    mediaCardBottom: Int?,
    notificationGap: Int,
    bottomReserve: Int,
    notificationBounds: LockscreenNotificationBounds?
): PlacementRect? {
    val measuredBottom = notificationBounds
        ?.takeIf { it.right > it.left && it.bottom > mediaCardTop }
        ?.bottom
    val contentBottom = mediaCardBottom ?: measuredBottom ?: return null
    val top = (maxOf(contentBottom, measuredBottom ?: contentBottom) + notificationGap)
        .coerceIn(0, rootHeight)
    val bottom = (rootHeight - bottomReserve).coerceIn(top, rootHeight)
    if (bottom <= top) return null
    return PlacementRect(0f, top.toFloat(), rootWidth.toFloat(), bottom.toFloat())
}

internal fun lockscreenCardRegionAfterNotifications(
    rootWidth: Int,
    rootHeight: Int,
    clockBottom: Int,
    topMargin: Int,
    notificationGap: Int,
    bottomReserve: Int,
    notificationBounds: LockscreenNotificationBounds?
): PlacementRect {
    val safeTop = (clockBottom + topMargin).coerceIn(0, rootHeight)
    val safeBottom = (rootHeight - bottomReserve).coerceIn(safeTop, rootHeight)
    val contentTop = notificationBounds?.bottom?.plus(notificationGap)
        ?.coerceIn(safeTop, safeBottom)
        ?: safeTop
    return PlacementRect(
        0f,
        contentTop.toFloat(),
        rootWidth.toFloat(),
        safeBottom.toFloat()
    )
}

internal fun estimatedLockscreenSceneHeight(
    profile: CompiledSurfaceProfile,
    density: Float,
    fontScale: Float = 1f,
    metadataExtraLines: Int = 0,
    /** 歌曲图片槽边长(dp);与 [metadataWidgetHeightDp] 的图片入账同源,0=无图片。 */
    artworkHeightDp: Float = 0f
): Float {
    val textScale = textSizeModeMultiplier(profile.textSize, profile.textSizeCustom) *
        fontScale.coerceIn(0.8f, 1.5f)
    // 辅助文字行数估算:模式行(音译/翻译)+「辅助文字显示第二行歌词」的一行。
    val secondaryRows = (when (profile.secondaryMode) {
        "Both" -> 2
        "Transliteration", "Translation" -> 1
        else -> 0
    }) + if (profile.secondaryNextLine) 1 else 0
    val metadataHeight = if (profile.metadataVisible &&
        profile.widgets.any { it.type == "metadata" }
    ) {
        metadataWidgetHeightDp(profile.metadataSizePercent, metadataExtraLines, artworkHeightDp)
    } else {
        0f
    }
    val progressHeight = if (profile.widgets.any { it.type == "media_progress" }) {
        PROGRESS_HEIGHT_DP + PROGRESS_GAP_DP
    } else {
        0f
    }
    val spectrumHeight = if (profile.spectrum.enabled &&
        !profile.spectrum.background &&
        profile.widgets.any { it.type == "spectrum" }
    ) {
        spectrumWidgetHeightDp(profile.spectrum.heightPercent)
    } else {
        0f
    }
    val cardPadding = if (profile.backgroundStyle == "card") 24f else 0f
    val primaryBlockHeight = if (profile.lyricLineLimit == 0) {
        Float.POSITIVE_INFINITY
    } else {
        PRIMARY_BLOCK_HEIGHT_DP * profile.lyricLineLimit.coerceIn(1, 5) / 3f
    }
    return (primaryBlockHeight * textScale +
        SECONDARY_BLOCK_HEIGHT_DP * secondaryRows * textScale.coerceAtMost(1.25f) +
        metadataHeight + progressHeight + spectrumHeight + cardPadding) * density
}

/**
 * 锁屏卡片自适应高度(实测内容驱动):卡片场景高按实测内容堆叠高度定高——内容多高卡片就
 * 多高(含进度条与其上间距 [progressHeightWithGapPx]、卡片上下留白 [cardVerticalPaddingPx]),
 * 「高度」设置仍是上限 [maximumPx];实测缺失(无内容/未测量)时回落到
 * [estimatedSceneHeightPx] 的设置估算。只决定"要多高",溢出收敛继续由 PlacementEngine 的
 * 可选行移除、歌词有界最小高与失效关闭兜底。
 */
internal fun adaptiveLockscreenSceneHeight(
    measuredContentStackPx: Float,
    estimatedSceneHeightPx: Float,
    progressHeightWithGapPx: Float,
    cardVerticalPaddingPx: Float,
    maximumPx: Float
): Float {
    val natural = if (measuredContentStackPx > 0f) {
        measuredContentStackPx + progressHeightWithGapPx + cardVerticalPaddingPx
    } else {
        estimatedSceneHeightPx
    }
    return minOf(maximumPx, natural)
}

internal fun maximumLockscreenClockBottom(hostHeight: Int, candidates: List<Int>): Int =
    candidates.maxOrNull()?.coerceIn(0, hostHeight) ?: 0

internal fun preferredLockscreenClockBottom(
    hostHeight: Int,
    preferred: Int,
    fallbacks: List<Int>
): Int = preferred.takeIf { it > 0 }?.coerceIn(0, hostHeight)
    ?: maximumLockscreenClockBottom(hostHeight, fallbacks)

/**
 * 锁屏时钟锚点：`getClockBottom()` 可能落在字形下方的动画/布局内边距上（OS4 实测 573，
 * 可见时钟底边约 444）。可见底边与解析值偏差超过 [mismatchTolerancePx] 时以可见值为准；
 * 偏差在容差内（OS3 已验证路径）保留原解析值。OS4 传 0，即任何偏差都取可见值。
 */
internal fun adaptiveLockscreenClockBottom(
    resolved: Int,
    visibleCandidates: List<Int>,
    mismatchTolerancePx: Int
): Int {
    val visible = visibleCandidates.filter { it > 0 }.maxOrNull() ?: return resolved
    return if (kotlin.math.abs(visible - resolved) > mismatchTolerancePx) visible else resolved
}

/**
 * 媒体卡锚点：布局算式把 translationY 与父容器偏移叠加后得到 1719，而 getGlobalVisibleRect
 * 测到的真实底边是 1494（同一帧）。偏差超过容差时取可见值，否则保留布局算式（OS3 路径）。
 */
internal fun adaptiveMediaHeaderBottom(
    layoutBottom: Int?,
    visibleBottom: Int,
    mismatchTolerancePx: Int
): Int? {
    if (visibleBottom <= 0) return layoutBottom?.takeIf { it > 0 }
    if (layoutBottom == null || layoutBottom <= 0) return visibleBottom
    return if (kotlin.math.abs(layoutBottom - visibleBottom) > mismatchTolerancePx) {
        visibleBottom
    } else {
        layoutBottom
    }
}

internal fun frameLayoutGeometryChanged(
    currentWidth: Int,
    currentHeight: Int,
    currentLeft: Int,
    currentTop: Int,
    width: Int,
    height: Int,
    left: Int,
    top: Int
): Boolean = currentWidth != width || currentHeight != height ||
    currentLeft != left || currentTop != top

internal class LockscreenAnchorStabilityGate(
    private val minimumDelayMs: Long,
    private val quietPeriodMs: Long,
    private val fallbackDeadlineMs: Long
) {
    private var startedAt = Long.MIN_VALUE
    private var changedAt = Long.MIN_VALUE
    private var candidate: LockscreenSceneRect? = null
    private var expected: LockscreenSceneRect? = null

    fun start(nowElapsedMs: Long, expectedRect: LockscreenSceneRect?) {
        startedAt = nowElapsedMs
        changedAt = nowElapsedMs
        candidate = null
        expected = expectedRect
    }

    fun observe(rect: LockscreenSceneRect, nowElapsedMs: Long): Boolean {
        val elapsed = nowElapsedMs - startedAt
        if (elapsed < minimumDelayMs) return false
        expected?.let {
            if (rect == it) return true
            if (elapsed < fallbackDeadlineMs) return false
        }
        if (candidate != rect) {
            candidate = rect
            changedAt = nowElapsedMs
        }
        return nowElapsedMs - changedAt >= quietPeriodMs || elapsed >= fallbackDeadlineMs
    }

    fun clear() {
        startedAt = Long.MIN_VALUE
        changedAt = Long.MIN_VALUE
        candidate = null
        expected = null
    }
}

internal class LockscreenSettledRectTracker(
    private val quietPeriodMs: Long
) {
    private var candidate: LockscreenSceneRect? = null
    private var changedAt = Long.MIN_VALUE
    private var settled: LockscreenSceneRect? = null

    fun observe(rect: LockscreenSceneRect, nowElapsedMs: Long) {
        if (candidate != rect) {
            candidate = rect
            changedAt = nowElapsedMs
            return
        }
        promote(nowElapsedMs)
    }

    fun settledRect(nowElapsedMs: Long): LockscreenSceneRect? {
        promote(nowElapsedMs)
        return settled
    }

    fun clear() {
        candidate = null
        changedAt = Long.MIN_VALUE
        settled = null
    }

    private fun promote(nowElapsedMs: Long) {
        val current = candidate ?: return
        if (nowElapsedMs - changedAt >= quietPeriodMs) settled = current
    }
}

internal fun calculateLockscreenSceneRect(
    rootWidth: Int,
    rootHeight: Int,
    clockBottom: Int,
    topMargin: Int,
    bottomReserve: Int,
    desiredWidth: Int,
    notificationTop: Int? = null,
    anchor: String = "below_stock_clock",
    verticalBias: Float = 0.5f,
    maximumHeight: Int? = null
): LockscreenSceneRect {
    val width = desiredWidth.coerceIn(0, rootWidth.coerceAtLeast(0))
    val left = ((rootWidth - width) / 2).coerceAtLeast(0)
    val safeTop = (clockBottom + topMargin).coerceIn(0, rootHeight.coerceAtLeast(0))
    val normalBottom = (rootHeight - bottomReserve).coerceAtLeast(0)
    val collisionBottom = notificationTop?.minus(topMargin) ?: normalBottom
    val safeBottom = minOf(normalBottom, collisionBottom).coerceAtLeast(safeTop)
    val availableHeight = safeBottom - safeTop
    val height = (maximumHeight ?: availableHeight).coerceIn(0, availableHeight)
    val top = when (anchor) {
        "screen_center" -> safeTop + (availableHeight - height) / 2
        "screen_bottom_safe" -> safeBottom - height
        "custom_vertical_bias" -> safeTop +
            ((availableHeight - height) * verticalBias.coerceIn(0f, 1f)).roundToInt()
        else -> safeTop
    }
    val bottom = top + height
    return LockscreenSceneRect(left, top, left + width, bottom)
}
