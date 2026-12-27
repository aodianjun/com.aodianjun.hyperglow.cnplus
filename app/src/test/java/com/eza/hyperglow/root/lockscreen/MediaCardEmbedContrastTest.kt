package com.eza.hyperglow.root.lockscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCardEmbedContrastTest {
    private val lightPalette = mapOf(
        "sungText" to "#FFFFFF",
        "unsungText" to "#B7B7B7",
        "nextLineText" to "#DADADA",
        "glow" to "#FFFFFF",
        "accent" to "#ABF9FF"
    )

    @Test
    fun luminanceOrdersBlackGrayWhite() {
        val black = MediaCardEmbedContrast.relativeLuminance(0xFF000000.toInt())
        val gray = MediaCardEmbedContrast.relativeLuminance(0xFF808080.toInt())
        val white = MediaCardEmbedContrast.relativeLuminance(0xFFFFFFFF.toInt())
        assertEquals(0f, black, 1e-4f)
        assertTrue(gray in 0.15f..0.35f)
        assertEquals(1f, white, 1e-4f)
        assertFalse(MediaCardEmbedContrast.isLight(0xFF101010.toInt()))
        assertTrue(MediaCardEmbedContrast.isLight(0xFFF5F5F5.toInt()))
    }

    @Test
    fun dimAlphaIsZeroOnDarkAndGrowsOnBright() {
        assertEquals(0f, MediaCardEmbedContrast.dimAlphaForLuminance(0f), 1e-6f)
        assertEquals(0f, MediaCardEmbedContrast.dimAlphaForLuminance(0.2f), 1e-6f)
        val mid = MediaCardEmbedContrast.dimAlphaForLuminance(0.4f)
        val bright = MediaCardEmbedContrast.dimAlphaForLuminance(1f)
        assertTrue(mid > 0f && mid < bright)
        // 0.4 亮度压到 ~0.22 目标:1 - 0.22/0.4 = 0.45
        assertEquals(0.45f, mid, 1e-3f)
        assertEquals(MediaCardEmbedContrast.DIM_MAX_ALPHA, bright, 1e-4f)
    }

    @Test
    fun effectiveLuminanceDropsWithDim() {
        assertEquals(0.5f, MediaCardEmbedContrast.effectiveLuminance(1f, 0.5f), 1e-6f)
        assertEquals(0.98f, MediaCardEmbedContrast.effectiveLuminance(1f, 0.02f), 1e-6f)
    }

    @Test
    fun invertColorKeepsAlphaAndFlipsRgb() {
        assertEquals(0xFF000000.toInt(), MediaCardEmbedContrast.invertColor(0xFFFFFFFF.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), MediaCardEmbedContrast.invertColor(0xFF000000.toInt()))
        assertEquals(0x80112233.toInt(), MediaCardEmbedContrast.invertColor(0x80EEDDCC.toInt()))
    }

    @Test
    fun lightPaletteNotInvertedWhenCardTextIsLight() {
        // 卡片默认文字浅色(白),调色板主色也是浅色 → 不反转。
        assertFalse(
            MediaCardEmbedContrast.shouldInvertPalette(
                0xFFFFFFFF.toInt(), lightPalette, effectiveBackgroundLuminance = 0.35f
            )
        )
    }

    @Test
    fun lightPaletteInvertedWhenCardTextIsDark() {
        // 卡片默认文字变深色(浅色壁纸/亮底自动反色)→ 歌词调色板跟着反转。
        assertTrue(
            MediaCardEmbedContrast.shouldInvertPalette(
                0xFF101010.toInt(), lightPalette, effectiveBackgroundLuminance = 0.8f
            )
        )
    }

    @Test
    fun fallbackUsesBackgroundWhenCardTextUnavailable() {
        assertFalse(MediaCardEmbedContrast.shouldInvertPalette(null, lightPalette, 0.3f))
        assertTrue(MediaCardEmbedContrast.shouldInvertPalette(null, lightPalette, 0.8f))
        assertFalse(MediaCardEmbedContrast.shouldInvertPalette(null, lightPalette, null))
    }

    @Test
    fun invertPaletteFlipsWhiteToBlackAndPreservesAlpha() {
        val inverted = MediaCardEmbedContrast.invertPalette(
            lightPalette + mapOf("metadataText" to "#80B3B3B3")
        )
        assertEquals("#000000", inverted["sungText"])
        assertEquals("#484848", inverted["unsungText"])
        assertEquals("#252525", inverted["nextLineText"])
        assertEquals("#540600", inverted["accent"])
        // 保留 alpha(0x80)并反转 RGB。
        assertEquals("#804C4C4C", inverted["metadataText"])
    }
}
