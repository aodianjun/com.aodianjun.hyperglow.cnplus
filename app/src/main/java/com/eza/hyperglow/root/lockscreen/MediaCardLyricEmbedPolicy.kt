package com.eza.hyperglow.root.lockscreen

/**
 * 锁屏歌词内嵌原生媒体卡的纯几何策略(无 Android 依赖,可单测)。
 *
 * 数值口径参考 HyperLyrics Enhanced 的锁屏 AOD 媒体卡方案
 * (Copyright 2026 juren233, Apache-2.0),按 HyperGlow 锁屏媒体卡
 * (`player` ConstraintLayout / `mediaBg` 背景)适配:歌词从封面/歌手行下方开始,
 * 卡片高度取「原生高度」与「歌词底部 + 底部留白」的较大值,左右边距与封面左缘对齐。
 */
internal data class MediaCardEmbedMargins(val left: Int, val right: Int)

internal object MediaCardEmbedPolicy {
    /** 歌词顶部到封面/歌手底边的间距(dp)。 */
    const val TOP_GAP_DP = 17f

    /** 歌词底部到卡片底边的留白(dp)。 */
    const val BOTTOM_GAP_DP = 21f

    /** 歌词左缘相对封面左缘的额外缩进(dp),与右缘对称。 */
    const val SIDE_EXTRA_DP = 1f

    /** 歌词顶边与底部控件区(进度条、时间标签)顶边之间的最小间距(dp)。 */
    const val CONTROL_GAP_DP = 10f

    /** 歌词超出底部控件区之上可用空间时,允许卡片额外拉高的上限(dp);再高的内容在歌词内部裁掉。 */
    const val MAX_EXTRA_GROWTH_DP = 110f

    /** 内容锚点底边 = 封面容器与歌手行的较大底边(任一缺失按 0)。 */
    fun contentAnchorBottom(albumBottom: Int, artistBottom: Int): Int =
        maxOf(albumBottom.coerceAtLeast(0), artistBottom.coerceAtLeast(0))

    /** 歌词顶边:封面/歌手行下方 [topGap](底部控件区的让位由卡片拉高与底部控件区下移完成)。 */
    fun lyricTop(anchorBottom: Int, topGap: Int): Int =
        anchorBottom.coerceAtLeast(0) + topGap.coerceAtLeast(0)

    /** 显示控制按钮时歌词整体放到原生控件下方:歌词顶 = 原生控件底边 + 间距 [gap]。 */
    fun lyricTopBelowNative(nativeBottom: Int, gap: Int): Int =
        nativeBottom.coerceAtLeast(0) + gap.coerceAtLeast(0)

    /** 歌词可用高度 = 卡片原生高度里歌词下方的剩余空间 + 允许的额外拉高,最小 1px。 */
    fun maxContentHeight(nativeCardHeight: Int, lyricTop: Int, maxExtraGrowth: Int): Int =
        (nativeCardHeight - lyricTop + maxExtraGrowth.coerceAtLeast(0)).coerceAtLeast(1)

    /**
     * 底部控件区(进度条、时间标签)顶边之上的歌词容量:歌词底 + [gap] 不得越过底部控件区,
     * 最多允许卡片再长 [maxExtraGrowth];[bottomSectionTop] <= 0 表示没有这类控件。
     */
    fun maxContentHeightAboveBottomSection(
        lyricTop: Int,
        bottomSectionTop: Int,
        gap: Int,
        maxExtraGrowth: Int
    ): Int = if (bottomSectionTop <= 0) {
        1
    } else {
        (bottomSectionTop + maxExtraGrowth.coerceAtLeast(0) - gap.coerceAtLeast(0) - lyricTop.coerceAtLeast(0))
            .coerceAtLeast(1)
    }

    /**
     * 歌词越过底部控件区时要给卡片加高的量:歌词底 + [gap] 超出 [bottomSectionTop] 的部分。
     * [bottomSectionTop] <= 0 时不加高。
     */
    fun bottomSectionGrowth(lyricBottom: Int, gap: Int, bottomSectionTop: Int): Int =
        if (bottomSectionTop <= 0) {
            0
        } else {
            (lyricBottom.coerceAtLeast(0) + gap.coerceAtLeast(0) - bottomSectionTop).coerceAtLeast(0)
        }

    /**
     * 有底部控件区时卡片的目标高度:原生高度 + [bottomSectionGrowth],且不小于旧口径
     * 「歌词底 + 底部留白」。
     */
    fun requiredCardHeightAboveBottomSection(
        nativeCardHeight: Int,
        lyricBottom: Int,
        bottomPadding: Int,
        bottomSectionTop: Int,
        gap: Int
    ): Int = maxOf(
        requiredCardHeight(nativeCardHeight, lyricBottom, bottomPadding),
        nativeCardHeight.coerceAtLeast(0) +
            bottomSectionGrowth(lyricBottom, gap, bottomSectionTop)
    )

    fun requiredCardHeight(
        nativeCardHeight: Int,
        lyricBottom: Int,
        bottomPadding: Int
    ): Int = maxOf(
        nativeCardHeight.coerceAtLeast(0),
        lyricBottom.coerceAtLeast(0) + bottomPadding.coerceAtLeast(0)
    )

    fun horizontalMargins(
        playerWidth: Int,
        cardLeft: Int,
        cardRight: Int,
        albumLeft: Int,
        extraInset: Int = 0
    ): MediaCardEmbedMargins {
        val safePlayerWidth = playerWidth.coerceAtLeast(0)
        val safeCardLeft = cardLeft.coerceIn(0, safePlayerWidth)
        val safeCardRight = cardRight.coerceIn(safeCardLeft, safePlayerWidth)
        val cardWidth = safeCardRight - safeCardLeft
        val inset = (albumLeft - safeCardLeft + extraInset.coerceAtLeast(0))
            .coerceIn(0, cardWidth / 2)
        return MediaCardEmbedMargins(
            left = safeCardLeft + inset,
            right = safePlayerWidth - safeCardRight + inset
        )
    }
}
