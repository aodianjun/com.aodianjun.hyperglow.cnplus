package com.eza.hyperglow.aod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AodRenderPreferencesTest {
    @Test
    fun storedAutoValuesMigrateToConcreteDefaults() {
        assertEquals("Main only", normalizeAodSecondary("auto"))
        // 辅助文字内容档「和声」必须原样通过:归一化把它压回 Main only 会让 wire 的
        // validate_rewrote_fields 拒收整份配置(实机表现为「设置页正常、实机毫无变化」)。
        assertEquals("BackgroundVocal", normalizeAodSecondary("BackgroundVocal"))
        assertEquals("Wrap", normalizeAodOverflow("Scroll with lyric"))
        assertEquals("hide", normalizeAodMetadataVisible("auto"))
        assertEquals("top", normalizeAodMetadataAnchor("fixed"))
        assertEquals("Medium", normalizeAodWeight("auto"))
        assertEquals("normal", normalizeAodTextSize("auto"))
        assertEquals("spotify", normalizeAodFontFamily("auto"))
        assertEquals("noto", normalizeAodFontFamily("noto"))
        assertEquals("show", normalizeAodMetadataVisible("show"))
        assertEquals("Off", normalizeAodGlow("auto"))
        assertEquals("On", normalizeAodGlow("Word only"))
        assertEquals("On", normalizeAodGlow("Subtle line"))
    }

    @Test
    fun customFontFamiliesPassThroughAndUnsafeTokensFallBack() {
        // 自定义字体令牌必须原样通过:同一函数用于 wire 快照的拒收校验,任何改写都会
        // 让整帧被拒或被钳成 spotify —— 前端表现即"字体只在预览生效"。
        assertEquals("noto-sc", normalizeAodFontFamily("noto-sc"))
        // 「跟随系统」令牌必须原样通过:被钳回 spotify 会让设置页选项在实机变回 Spotify Mix。
        assertEquals("system", normalizeAodFontFamily("system"))
        assertEquals("custom", normalizeAodFontFamily("custom"))
        assertEquals("custom:yzzqdbtb", normalizeAodFontFamily("custom:yzzqdbtb"))
        // id 白名单之外的令牌一律回落内置默认,避免令牌变成路径片段。
        assertEquals("spotify", normalizeAodFontFamily("custom:../x"))
        assertEquals("spotify", normalizeAodFontFamily("custom:"))
        assertEquals("spotify", normalizeAodFontFamily("custom:" + "a".repeat(33)))
        assertEquals("spotify", normalizeAodFontFamily("custom:字体"))
    }

    @Test
    fun legacyAnimationNamesMigrateToGradient() {
        assertEquals("Gradient", normalizeAodAnimation("Spotlight word"))
        assertEquals("Gradient", normalizeAodAnimation("Karaoke fill"))
        assertEquals("Minimal", normalizeAodAnimation("Minimal"))
    }

    @Test
    fun betterLyricsAnimationNameSurvivesNormalization() {
        // 「BetterLyrics」档原样通过:同一函数用于 wire 快照的拒收校验,任何改写都会让
        // 整帧被拒或新档静默失效。
        assertEquals("BetterLyrics", normalizeAodAnimation("BetterLyrics"))
        assertEquals("Gradient", normalizeAodAnimation(null))
    }

    @Test
    fun burnInControlsNormalizeToBoundedPatternsAndIntervals() {
        assertEquals("static_bottom", normalizeAodBurnInPattern("unknown"))
        assertEquals("static_top", normalizeAodBurnInPattern("static_top"))
        assertEquals("static_bottom", normalizeAodBurnInPattern("static_bottom"))
        assertEquals("six_zone", normalizeAodBurnInPattern("six_zone"))
        assertEquals("four_corner", normalizeAodBurnInPattern("four_corner"))
        assertEquals("vertical_swap", normalizeAodBurnInPattern("vertical_swap"))
        assertEquals(30_000L, normalizeAodBurnInInterval(1L))
        assertEquals(60_000L, normalizeAodBurnInInterval(60_000L))
        assertEquals(120_000L, normalizeAodBurnInInterval(150_000L))
        assertEquals(300_000L, normalizeAodBurnInInterval(Long.MAX_VALUE))
    }

    @Test
    fun pauseLingerAllowsOnlyClosedSharedDurations() {
        assertEquals(-1L, normalizePauseLingerMs(-1L))
        assertEquals(0L, normalizePauseLingerMs(0L))
        assertEquals(5_000L, normalizePauseLingerMs(5_000L))
        assertEquals(10_000L, normalizePauseLingerMs(10_000L))
        assertEquals(30_000L, normalizePauseLingerMs(30_000L))
        assertEquals(5_000L, normalizePauseLingerMs(1_000L))
    }

    @Test
    fun refreshRateCapAllowsOnlyOfferedSteps() {
        assertEquals(0, normalizeAodRefreshRateCap(0))
        assertEquals(30, normalizeAodRefreshRateCap(30))
        assertEquals(60, normalizeAodRefreshRateCap(60))
        assertEquals(90, normalizeAodRefreshRateCap(90))
        assertEquals(120, normalizeAodRefreshRateCap(120))
        assertEquals(0, normalizeAodRefreshRateCap(144))
        assertEquals(0, normalizeAodRefreshRateCap(-1))
    }

    @Test
    fun keepAwakeDurationAcceptsPresetsAndCustomRange() {
        assertEquals(-1L, normalizeKeepAwakeDurationMs(-1L))
        assertEquals(300_000L, normalizeKeepAwakeDurationMs(300_000L))
        assertEquals(600_000L, normalizeKeepAwakeDurationMs(600_000L))
        assertEquals(1_800_000L, normalizeKeepAwakeDurationMs(1_800_000L))
        assertEquals(3_600_000L, normalizeKeepAwakeDurationMs(3_600_000L))
        assertEquals(7_200_000L, normalizeKeepAwakeDurationMs(7_200_000L))
        // 自定义时长：1 分钟 ~ 24 小时内的任意值都保留。
        assertEquals(90_000L, normalizeKeepAwakeDurationMs(90_000L))
        assertEquals(1_234_000L, normalizeKeepAwakeDurationMs(1_234_000L))
        assertEquals(86_400_000L, normalizeKeepAwakeDurationMs(86_400_000L))
        // 范围外回落不限时。
        assertEquals(-1L, normalizeKeepAwakeDurationMs(0L))
        assertEquals(-1L, normalizeKeepAwakeDurationMs(45_000L))
        assertEquals(-1L, normalizeKeepAwakeDurationMs(86_400_001L))
    }

    @Test
    fun configDefaultsAreConcreteExceptAlignment() {
        val config = AodRenderConfig()

        assertEquals(true, config.aodEnabled)
        assertEquals(false, config.lockscreenEnabled)
        assertEquals("auto", config.alignment)
        assertEquals("Main only", config.secondaryMode)
        assertEquals("Wrap", config.overflowMode)
        assertEquals("hide", config.metadataVisible)
        assertEquals("top", config.metadataAnchor)
        assertEquals(100, config.metadataSizePercent)
        assertEquals("Medium", config.weight)
        assertEquals("normal", config.textSize)
        assertEquals("spotify", config.fontFamily)
        assertEquals("Gradient", config.animation)
        assertEquals("Off", config.glow)
        assertEquals(true, config.adaptiveSectioning)
        assertFalse(config.keepAwakeUnsynced)
        assertEquals(-1L, config.keepAwakeDurationMs)
        assertEquals(false, config.experimentalPositionFollowing)
        assertEquals("static_bottom", config.burnInPattern)
        assertEquals(60_000L, config.burnInIntervalMs)
        assertEquals(5_000L, config.pauseLingerMs)
        assertFalse(config.lockscreenKeepAwake)
        assertFalse(config.raiseToAod)
        assertFalse(config.suppressLockscreenEditorLongPress)
        assertFalse(config.experimentalMode)
        assertEquals(true, config.aodBrightnessBoost)
        assertEquals(0, config.aodRefreshRateCap)
        assertEquals(true, config.aodPowerSaver)
    }

    @Test
    fun effectiveRotationModeTreatsPortraitAsAutoWhenRotationOn() {
        // issue #29:开关开启而模式仍未设置(portrait)时,读取联动视作 auto,旋转才会生效。
        assertEquals(
            AOD_ROTATION_MODE_AUTO,
            effectiveAodRotationMode(true, AOD_ROTATION_MODE_PORTRAIT)
        )
        assertEquals(
            AOD_ROTATION_MODE_AUTO,
            effectiveAodRotationMode(true, AOD_ROTATION_MODE_AUTO)
        )
        // 开关关闭:无论模式为何都保留(不影响旋转),portrait 保持不变。
        assertEquals(
            AOD_ROTATION_MODE_PORTRAIT,
            effectiveAodRotationMode(false, AOD_ROTATION_MODE_PORTRAIT)
        )
        // 用户显式选定的横屏模式不被联动改写。
        assertEquals(
            AOD_ROTATION_MODE_LANDSCAPE,
            effectiveAodRotationMode(true, AOD_ROTATION_MODE_LANDSCAPE)
        )
        assertEquals(
            AOD_ROTATION_MODE_LANDSCAPE_REVERSE,
            effectiveAodRotationMode(true, AOD_ROTATION_MODE_LANDSCAPE_REVERSE)
        )
    }
}
