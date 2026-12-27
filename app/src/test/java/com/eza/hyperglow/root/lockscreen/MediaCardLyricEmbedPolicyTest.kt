package com.eza.hyperglow.root.lockscreen

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaCardLyricEmbedPolicyTest {
    @Test
    fun anchorBottomTakesLowerOfAlbumAndArtist() {
        assertEquals(120, MediaCardEmbedPolicy.contentAnchorBottom(100, 120))
        assertEquals(100, MediaCardEmbedPolicy.contentAnchorBottom(100, 80))
        assertEquals(100, MediaCardEmbedPolicy.contentAnchorBottom(100, -4))
    }

    @Test
    fun lyricTopAddsGapAndClampsNegativeInputs() {
        assertEquals(137, MediaCardEmbedPolicy.lyricTop(120, 17))
        assertEquals(17, MediaCardEmbedPolicy.lyricTop(-10, 17))
        assertEquals(5, MediaCardEmbedPolicy.lyricTop(5, 0))
    }

    @Test
    fun cardHeightKeepsNativeHeightOrGrowsForLyrics() {
        // 歌词装得下:保持原生卡高,不缩短卡片。
        assertEquals(300, MediaCardEmbedPolicy.requiredCardHeight(300, 200, 21))
        // 歌词超出:按「歌词底 + 底部留白」长高。
        assertEquals(341, MediaCardEmbedPolicy.requiredCardHeight(300, 320, 21))
    }

    @Test
    fun lyricsSitBelowAlbumOrArtistRow() {
        assertEquals(117, MediaCardEmbedPolicy.lyricTop(100, 17))
        assertEquals(17, MediaCardEmbedPolicy.lyricTop(-10, 17))
    }

    @Test
    fun lyricsBelowNativeControlsStartUnderTheProgressBar() {
        // 显示控制按钮:歌词让开进度条底边 469 + 间距 28。
        assertEquals(497, MediaCardEmbedPolicy.lyricTopBelowNative(469, 28))
        // 进度条隐藏时让开按钮行底边 356。
        assertEquals(384, MediaCardEmbedPolicy.lyricTopBelowNative(356, 28))
        // 负值输入按 0 兜底。
        assertEquals(28, MediaCardEmbedPolicy.lyricTopBelowNative(-10, 28))
    }

    @Test
    fun contentIsCappedAboveTheBottomSectionAndBelowLimitedGrowth() {
        // 原生卡高 513、歌词从 236 开始、底部控件区顶边 362、间距 30、最多再长 110:
        // 可用 = 362 + 110 - 30 - 236 = 206。
        assertEquals(206, MediaCardEmbedPolicy.maxContentHeightAboveBottomSection(236, 362, 30, 110))
        // 没有底部控件区时容量为 1(调用方会走 maxContentHeight 旧口径)。
        assertEquals(1, MediaCardEmbedPolicy.maxContentHeightAboveBottomSection(236, -1, 30, 110))
        // 内容高度 205 时歌词底 441,越过底部控件区顶边 362 + 间距 30 → 需加高 441+30-362 = 109。
        assertEquals(109, MediaCardEmbedPolicy.bottomSectionGrowth(441, 30, 362))
        // 歌词底未越过底部控件区(441 + 30 <= 471)不加高。
        assertEquals(0, MediaCardEmbedPolicy.bottomSectionGrowth(441, 30, 471))
        assertEquals(0, MediaCardEmbedPolicy.bottomSectionGrowth(441, 30, -1))
        // 卡片目标高 = 原生 513 + 109 = 622,且不小于「歌词底 + 留白」。
        assertEquals(622, MediaCardEmbedPolicy.requiredCardHeightAboveBottomSection(513, 441, 63, 362, 30))
        // 装得下时保持原生高度。
        assertEquals(513, MediaCardEmbedPolicy.requiredCardHeightAboveBottomSection(513, 300, 63, 362, 30))
    }

    @Test
    fun horizontalMarginsAlignWithAlbumLeftAndMirrorOnRight() {
        // player 与卡片同宽:左右边距都等于封面左缘 + 额外缩进。
        val sameCard = MediaCardEmbedPolicy.horizontalMargins(
            playerWidth = 1000,
            cardLeft = 0,
            cardRight = 1000,
            albumLeft = 40,
            extraInset = 2
        )
        assertEquals(42, sameCard.left)
        assertEquals(42, sameCard.right)
    }

    @Test
    fun horizontalMarginsIncludeCardInsetInsideWiderPlayer() {
        // 卡片比 player 窄(卡片左右各内缩 20):边距加上卡片内缩量。
        val insetCard = MediaCardEmbedPolicy.horizontalMargins(
            playerWidth = 1000,
            cardLeft = 20,
            cardRight = 980,
            albumLeft = 60,
            extraInset = 0
        )
        assertEquals(60, insetCard.left)
        assertEquals(60, insetCard.right)
    }

    @Test
    fun horizontalMarginsClampInsetToHalfCard() {
        val clamped = MediaCardEmbedPolicy.horizontalMargins(
            playerWidth = 400,
            cardLeft = 0,
            cardRight = 400,
            albumLeft = 500,
            extraInset = 100
        )
        assertEquals(200, clamped.left)
        assertEquals(200, clamped.right)
    }
}
