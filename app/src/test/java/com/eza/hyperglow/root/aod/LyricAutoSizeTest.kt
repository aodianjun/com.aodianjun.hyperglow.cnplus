package com.eza.hyperglow.root.aod

import com.eza.hyperglow.customization.CustomizationDocument
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.SurfaceProfile
import com.eza.hyperglow.root.customization.SystemUiCustomizationValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricAutoSizeTest {

    private fun probe(lines: Int, fit: Boolean = true, lastChars: Int = 5) =
        LyricAutoSizeProbe(lineCount = lines, fitsWidth = fit, lastLineVisibleChars = lastChars)

    @Test
    fun targetLinesFollowsOverflowAndLineLimit() {
        assertEquals(1, lyricAutoSizeTargetLines("Clip", 3))
        assertEquals(1, lyricAutoSizeTargetLines("Wrap", 1))
        assertEquals(3, lyricAutoSizeTargetLines("Wrap", 3))
        assertEquals(5, lyricAutoSizeTargetLines("Wrap", 5))
        // 不限制行数:没有行数上限可适配,不介入。
        assertEquals(0, lyricAutoSizeTargetLines("Wrap", 0))
    }

    @Test
    fun fitScaleReturnsUpperBoundWhenItAlreadyFits() {
        // 默认上限 100:装得下保持基准字号(既有呈现零变化)。
        assertEquals(
            1f,
            adaptiveLyricFitScale(true, 70, 100, 1) { probe(1) },
            0.0001f
        )
        // 上限调到 150:短句在允许范围内放大到 150。
        assertEquals(
            1.5f,
            adaptiveLyricFitScale(true, 70, 150, 1) { scale ->
                if (scale <= 1.5f) probe(1) else probe(2)
            },
            0.0001f
        )
    }

    @Test
    fun fitScaleShrinksToLargestScaleThatFitsTargetLines() {
        // 只有 <= 120% 能放进目标行数:二分收敛到 1.2(含精确临界)。
        assertEquals(
            1.2f,
            adaptiveLyricFitScale(true, 70, 150, 2) { scale ->
                if (scale <= 1.2f) probe(2) else probe(3)
            },
            0.01f
        )
        // 只有 <= 80% 能放进目标行数。
        assertEquals(
            0.8f,
            adaptiveLyricFitScale(true, 50, 100, 1) { scale ->
                if (scale <= 0.8f) probe(1) else probe(2)
            },
            0.01f
        )
    }

    @Test
    fun fitScaleFloorsAtMinimumWhenNothingFits() {
        assertEquals(
            0.7f,
            adaptiveLyricFitScale(true, 70, 100, 1) { probe(2, lastChars = 1) },
            0.0001f
        )
    }

    @Test
    fun fitScaleDoesNothingWhenDisabledOrNoTarget() {
        assertEquals(1f, adaptiveLyricFitScale(false, 50, 200, 1) { probe(2) }, 0.0001f)
        assertEquals(1f, adaptiveLyricFitScale(true, 50, 200, 0) { probe(2) }, 0.0001f)
    }

    @Test
    fun orphanLastLineShrinksToFitFewerLinesWithinRange() {
        // 目标 2 行:100% 时是「一行满 + 末尾孤字」;在 <=90% 时能凑成单行完整一行。
        // 应在允许范围内选到 90% 左右,而不是停在 100% 留下孤字。
        val scale = adaptiveLyricFitScale(true, 70, 100, 2) { candidate ->
            if (candidate <= 0.9f) probe(1, lastChars = 10) else probe(2, lastChars = 1)
        }
        assertEquals(0.9f, scale, 0.01f)
    }

    @Test
    fun orphanInLastLinePrefersBalancedFewerLines() {
        // 目标 3 行:100% 时 3 行且末行孤字;<=95% 时 2 行较满(末行 5 字)。
        val scale = adaptiveLyricFitScale(true, 70, 100, 3) { candidate ->
            when {
                candidate <= 0.95f -> probe(2, lastChars = 5)
                else -> probe(3, lastChars = 1)
            }
        }
        assertEquals(0.95f, scale, 0.01f)
    }

    @Test
    fun nonOrphanMultiLineKeepsUpperBound() {
        // 两行排版但末行不是孤字(5 字):不需要为了排版额外缩小。
        assertEquals(
            1f,
            adaptiveLyricFitScale(true, 70, 100, 2) { probe(2, lastChars = 5) },
            0.0001f
        )
    }

    @Test
    fun settingsCompileValidateAndSurviveCanonicalizeRoundTrip() {
        val document = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    lyricAutoSize = true,
                    lyricAutoSizeMinPercent = 65,
                    lyricAutoSizeMaxPercent = 135
                )
            )
        )
        val compiled = SceneCompiler.compile(document)
        val aod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(aod.lyricAutoSize)
        assertEquals(65, aod.lyricAutoSizeMinPercent)
        assertEquals(135, aod.lyricAutoSizeMaxPercent)
        // 验证器与编译器同源归一(不改写,wire hash 校验通过)。
        assertEquals(compiled, SystemUiCustomizationValidator.validate(compiled))

        val canonical = com.eza.hyperglow.customization.CustomizationRepository
            .canonicalizeDocument(document)!!
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(canonical.lyricAutoSize)
        assertEquals(65, canonical.lyricAutoSizeMinPercent)
        assertEquals(135, canonical.lyricAutoSizeMaxPercent)

        // per-surface 独立 + 默认关闭。
        val lockscreen = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertFalse(lockscreen.lyricAutoSize)
        assertEquals(70, lockscreen.lyricAutoSizeMinPercent)
        assertEquals(100, lockscreen.lyricAutoSizeMaxPercent)
    }

    @Test
    fun outOfRangePercentsClampIdenticallyOnBothSides() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        lyricAutoSize = true,
                        lyricAutoSizeMinPercent = 0,
                        lyricAutoSizeMaxPercent = 999
                    )
                )
            )
        )
        val validated = SystemUiCustomizationValidator.validate(compiled)!!
        assertEquals(compiled.hash, validated.hash)
        val aod = validated.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals(50, aod.lyricAutoSizeMinPercent)
        assertEquals(200, aod.lyricAutoSizeMaxPercent)
    }
}
