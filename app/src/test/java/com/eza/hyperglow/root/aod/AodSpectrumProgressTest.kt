package com.eza.hyperglow.root.aod

import com.eza.hyperglow.customization.SpectrumSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 息屏频谱内音乐进度条的纯函数测试：位置外推、暂停冻结、边界钳制、未知时长回退，
 * 以及 SpectrumSpec -> AodCanvasSpectrum 的字段透传。
 */
class AodSpectrumProgressTest {

    @Test
    fun zeroOrNegativeDurationHidesProgressBar() {
        assertNull(
            spectrumProgressFraction(
                positionMs = 10_000L,
                durationMs = 0L,
                sampledAtElapsedMs = 1_000L,
                speed = 1f,
                nowElapsedMs = 2_000L
            )
        )
        assertNull(
            spectrumProgressFraction(
                positionMs = 10_000L,
                durationMs = -5L,
                sampledAtElapsedMs = 1_000L,
                speed = 1f,
                nowElapsedMs = 2_000L
            )
        )
    }

    @Test
    fun progressExtrapolatesPositionWithSpeed() {
        // 60s 曲目：采样位置 10s，过去 2s（1x）→ 12s/60s = 20%
        assertEquals(
            0.2f,
            spectrumProgressFraction(10_000L, 60_000L, 1_000L, 1f, 3_000L)!!,
            1e-4f
        )
        // 2x 播放：10s + 2s × 2 = 14s → 23.33%
        assertEquals(
            14f / 60f,
            spectrumProgressFraction(10_000L, 60_000L, 1_000L, 2f, 3_000L)!!,
            1e-4f
        )
    }

    @Test
    fun pausedPlaybackFreezesAtSampledPosition() {
        // 暂停（speed=0）不随挂钟外推：15s/60s = 25%
        assertEquals(
            0.25f,
            spectrumProgressFraction(15_000L, 60_000L, 1_000L, 0f, 999_000L)!!,
            1e-4f
        )
    }

    @Test
    fun progressClampsAtBothEnds() {
        assertEquals(
            0f,
            spectrumProgressFraction(-1_000L, 60_000L, 1_000L, 1f, 1_000L)!!,
            0f
        )
        assertEquals(
            1f,
            spectrumProgressFraction(59_000L, 60_000L, 1_000L, 1f, 9_000L)!!,
            0f
        )
        assertEquals(
            1f,
            spectrumProgressFraction(60_000L, 60_000L, 1_000L, 1f, 9_000L)!!,
            0f
        )
    }

    @Test
    fun negativeOrNonFiniteSpeedDoesNotRewindProgress() {
        assertEquals(
            0.5f,
            spectrumProgressFraction(30_000L, 60_000L, 1_000L, -1f, 5_000L)!!,
            1e-4f
        )
        assertEquals(
            0.5f,
            spectrumProgressFraction(30_000L, 60_000L, 1_000L, Float.NaN, 5_000L)!!,
            1e-4f
        )
        assertEquals(
            0.5f,
            spectrumProgressFraction(30_000L, 60_000L, 1_000L, Float.POSITIVE_INFINITY, 5_000L)!!,
            1e-4f
        )
    }

    @Test
    fun spectrumSpecCarriesProgressBarIntoCanvasSpec() {
        val enabled = SpectrumSpec(enabled = true, progressBar = true).toAodCanvasSpectrum()
        assertTrue(enabled.enabled)
        assertTrue(enabled.progressBar)

        val defaults = SpectrumSpec(enabled = true).toAodCanvasSpectrum()
        assertFalse(defaults.progressBar)
    }

    @Test
    fun smoothCurveUsesCatmullRomCubicsThroughEverySample() {
        val moves = mutableListOf<Pair<Float, Float>>()
        val cubics = mutableListOf<FloatArray>()
        val ys = floatArrayOf(0f, 100f, 0f)
        buildSmoothCurvePath(
            count = ys.size,
            xAt = { it * 10f },
            yAt = { ys[it] },
            moveTo = { x, y -> moves += x to y },
            cubicTo = { x1, y1, x2, y2, x3, y3 ->
                cubics += floatArrayOf(x1, y1, x2, y2, x3, y3)
            }
        )
        assertEquals(listOf(0f to 0f), moves)
        assertEquals(2, cubics.size)
        // 每段终点都是下一个采样点，曲线经过每个采样点。
        assertEquals(10f, cubics[0][4], 0f)
        assertEquals(100f, cubics[0][5], 0f)
        assertEquals(20f, cubics[1][4], 0f)
        assertEquals(0f, cubics[1][5], 0f)
        // Catmull-Rom 切线：峰值处控制点保持峰值高度（不削峰），首段第一控制点取 1/6 斜率。
        assertEquals(16.6667f, cubics[0][1], 1e-3f)
        assertEquals(100f, cubics[1][1], 1e-4f)

        val emptyMoves = mutableListOf<Pair<Float, Float>>()
        buildSmoothCurvePath(
            0, { 0f }, { 0f },
            moveTo = { x, y -> emptyMoves += x to y },
            cubicTo = { _, _, _, _, _, _ -> }
        )
        assertTrue(emptyMoves.isEmpty())

        val singleMoves = mutableListOf<Pair<Float, Float>>()
        var singleCubics = 0
        buildSmoothCurvePath(
            1, { 5f }, { 7f },
            moveTo = { x, y -> singleMoves += x to y },
            cubicTo = { _, _, _, _, _, _ -> singleCubics++ }
        )
        assertEquals(listOf(5f to 7f), singleMoves)
        assertEquals(0, singleCubics)
    }
}
