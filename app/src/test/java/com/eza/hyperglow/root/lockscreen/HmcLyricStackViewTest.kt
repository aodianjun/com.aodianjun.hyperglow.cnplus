package com.eza.hyperglow.root.lockscreen

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import com.eza.hyperglow.aod.SpectrumFrame
import com.eza.hyperglow.customization.CustomizationDocument
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.SpectrumSpec
import com.eza.hyperglow.customization.SurfaceProfile
import com.eza.hyperglow.root.projection.LyricDuetLine
import com.eza.hyperglow.root.projection.LyricSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HmcLyricStackViewTest {

    private fun profileWithMultiLine(): com.eza.hyperglow.customization.CompiledSurfaceProfile {
        val document = CustomizationDocument(
            id = "test_hmc",
            name = "test",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = true
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
            )
        )
        return SceneCompiler.compile(document).profiles.getValue(
            SceneCompiler.SURFACE_LOCKSCREEN
        )
    }

    @Test
    fun multiLineFlagSurvivesCompilation() {
        assertTrue(profileWithMultiLine().multiLineLyrics)
    }

    @Test
    fun stackRowCentersKeepsUniformGapAroundActiveBlock() {
        // active 块含辅助行/并发行时上下沿不对称(top=-25,bottom=+55);并发同伴(上方历史)
        // 与下一行都应各留统一行距 8px,不能被活动块高度整体推远/拉近。
        val heights = floatArrayOf(40f, 50f, 50f, 44f)
        val centers = stackRowCenters(
            anchor = 300f,
            activeTop = 275f,
            activeBottom = 355f,
            activeIndex = 1,
            rowHeights = heights,
            rowGap = 8f
        )
        assertEquals(300f, centers[1], 0.01f)
        val companionBottom = centers[0] + heights[0] / 2f
        assertEquals(275f, companionBottom + 8f, 0.01f)
        val nextTop = centers[2] - heights[2] / 2f
        assertEquals(355f, nextTop - 8f, 0.01f)
        val fourthTop = centers[3] - heights[3] / 2f
        assertEquals(centers[2] + heights[2] / 2f + 8f, fourthTop, 0.01f)
    }

    @Test
    fun distinctStackRowMaskHidesDuplicateVisibleLines() {
        // 历史里两句同名「乐鸣东方」(前一句 + 并发同伴),当前行是「万物皆有声」:
        // 只保留并发同伴(同伴)那一句同名行,前一句同文历史被隐藏,避免同屏重复。
        val keys = listOf("乐鸣东方", "咚咚流水", "乐鸣东方", "咚咚金石", "万物皆有声")
        val mask = distinctStackRowMask(keys, activeIndex = 4, companionIndex = 2)
        assertEquals(false, mask[0])
        assertEquals(true, mask[1])
        assertEquals(true, mask[2])
        assertEquals(true, mask[3])
        assertEquals(true, mask[4])

        // 未唱行与当前行同文:当前行优先,重复的下一行不显示。
        val nextDup = distinctStackRowMask(listOf("a", "b", "b"), activeIndex = 1, companionIndex = -1)
        assertEquals(true, nextDup[0])
        assertEquals(true, nextDup[1])
        assertEquals(false, nextDup[2])
    }

    @Test
    fun stackRowCentersWithExtentsHandlesAsymmetricCompanionBlock() {
        // 同伴画布块在槽位中心上方 25、下方 60(带自己的辅助行);上方其它历史行应贴住
        // 同伴块顶(而不是槽位对称高度),下方行贴住活动块底。
        val top = floatArrayOf(25f, 0f, 20f)
        val bottom = floatArrayOf(60f, 0f, 20f)
        val centers = stackRowCentersWithExtents(
            anchor = 130f,
            activeTop = 100f,
            activeBottom = 180f,
            activeIndex = 1,
            rowTopExtents = top,
            rowBottomExtents = bottom,
            rowGap = 8f
        )
        assertEquals(130f, centers[1], 0.01f)
        assertEquals(32f, centers[0], 0.01f) // 100 - 8 - 60
        assertEquals(208f, centers[2], 0.01f) // 180 + 8 + 20
    }

    @Test
    fun drawsConcurrentCompanionWithoutDuplicatingOrThrowing() {
        val context = RuntimeEnvironment.getApplication()
        val document = CustomizationDocument(
            id = "test_hmc_concurrent",
            name = "test",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = true,
                    multiLineHistoryLines = 2,
                    multiLineNextLines = 4,
                    multiLineActiveYPercent = 35,
                    duetConcurrent = true
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
            )
        )
        val profile = SceneCompiler.compile(document).profiles.getValue(
            SceneCompiler.SURFACE_LOCKSCREEN
        )
        val view = HmcLyricStackView(context)
        view.layout(0, 0, 1080, 720)
        val now = SystemClock.elapsedRealtime()
        val first = LyricSnapshot(
            trackGeneration = 2L,
            playbackActive = true,
            original = "first",
            lineStartMs = 0L,
            lineEndMs = 10_000L,
            positionMs = 5_000L,
            sampledAtElapsedMs = now,
            speed = 1f
        )
        view.setSnapshot(first, profile)
        // 第二句并发开唱:第一句仍在唱,并发行候选指回第一句;栈应把它留在历史槽位点亮,
        // 画布不再重复画一行(不得抛异常,后续 draw 正常)。
        val second = first.copy(
            original = "second",
            lineStartMs = 4_000L,
            lineEndMs = 9_000L,
            positionMs = 6_000L,
            duetLine = LyricDuetLine(
                text = "first",
                lineStartMs = 0L,
                lineEndMs = 10_000L
            ),
            upcomingLines = listOf("third", "fourth", "fifth", "sixth")
        )
        view.setSnapshot(second, profile)
        val bitmap = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
    }

    @Test
    fun drawsForegroundSpectrumStripInMultiLineStack() {
        val context = RuntimeEnvironment.getApplication()
        val document = CustomizationDocument(
            id = "test_hmc_spectrum_strip",
            name = "test",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = true,
                    spectrum = SpectrumSpec(
                        enabled = true,
                        source = "rhythm",
                        background = false,
                        opacity = 100,
                        customColor = "#FF0000"                    )
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
            )
        )
        val profile = SceneCompiler.compile(document).profiles.getValue(
            SceneCompiler.SURFACE_LOCKSCREEN
        )
        val view = HmcLyricStackView(context)
        view.visibility = android.view.View.VISIBLE
        view.layout(0, 0, 1080, 720)
        val now = SystemClock.elapsedRealtime()
        val snapshot = LyricSnapshot(
            trackGeneration = 3L,
            playbackActive = true,
            original = "first line",
            lineStartMs = 0L,
            lineEndMs = 10_000L,
            positionMs = 5_000L,
            sampledAtElapsedMs = now,
            speed = 1f,
            upcomingLines = listOf("second line", "third line")
        )
        view.setSnapshot(snapshot, profile)
        view.setSpectrum(
            SpectrumFrame(
                sequence = 1L,
                capturedAtElapsedMs = now,
                active = true,
                rms = 0.5f,
                bands = FloatArray(24) { 0.5f }
            )
        )
        val bitmap = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val pixels = IntArray(1080 * 720)
        bitmap.getPixels(pixels, 0, 1080, 0, 0, 1080, 720)
        // 前景频谱必须画在预留的底部条带里；上方行锚点已按条带高度收缩。
        val bottomNonZero = (680 until 720).sumOf { y ->
            (0 until 1080).count { x -> (pixels[y * 1080 + x] ushr 24) != 0 }
        }
        assertTrue(bottomNonZero > 0)
    }

    @Test
    fun drawsBackgroundSpectrumInMultiLineStack() {
        val context = RuntimeEnvironment.getApplication()
        val document = CustomizationDocument(
            id = "test_hmc_spectrum_bg",
            name = "test",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = true,
                    spectrum = SpectrumSpec(
                        enabled = true,
                        source = "rhythm",
                        background = true,
                        opacity = 80
                    )
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
            )
        )
        val profile = SceneCompiler.compile(document).profiles.getValue(
            SceneCompiler.SURFACE_LOCKSCREEN
        )
        val view = HmcLyricStackView(context)
        view.layout(0, 0, 1080, 720)
        val now = SystemClock.elapsedRealtime()
        val snapshot = LyricSnapshot(
            trackGeneration = 4L,
            playbackActive = true,
            original = "first line",
            lineStartMs = 0L,
            lineEndMs = 10_000L,
            positionMs = 5_000L,
            sampledAtElapsedMs = now,
            speed = 1f
        )
        view.setSnapshot(snapshot, profile)
        view.draw(Canvas(Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)))
    }

    @Test
    fun drawsGlassFontWithTextShadowWithoutThrowing() {
        val context = RuntimeEnvironment.getApplication()
        val document = CustomizationDocument(
            id = "test_hmc_glass_shadow",
            name = "test",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = true,
                    lyricTextShadow = true,
                    lyricGlassFont = true
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
            )
        )
        val profile = SceneCompiler.compile(document).profiles.getValue(
            SceneCompiler.SURFACE_LOCKSCREEN
        )
        val view = HmcLyricStackView(context)
        view.visibility = android.view.View.VISIBLE
        view.layout(0, 0, 1080, 720)
        val now = SystemClock.elapsedRealtime()
        val snapshot = LyricSnapshot(
            trackGeneration = 5L,
            playbackActive = true,
            original = "glass shadow test",
            lineStartMs = 0L,
            lineEndMs = 10_000L,
            positionMs = 5_000L,
            sampledAtElapsedMs = now,
            speed = 1f,
            upcomingLines = listOf("next line")
        )
        view.setSnapshot(snapshot, profile)
        val bitmap = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
    }

    @Test
    fun drawsAfterTwoSnapshotsWithoutThrowing() {
        val context = RuntimeEnvironment.getApplication()
        val view = HmcLyricStackView(context)
        val profile = profileWithMultiLine()
        view.layout(0, 0, 1080, 720)

        val now = SystemClock.elapsedRealtime()
        val first = LyricSnapshot(
            trackGeneration = 1L,
            playbackActive = true,
            original = "first line",
            translated = "第一行",
            romanized = "first line",
            lineStartMs = 0L,
            lineEndMs = 1_000L,
            positionMs = 500L,
            sampledAtElapsedMs = now,
            speed = 1f
        )
        view.setSnapshot(first, profile)

        val second = first.copy(
            original = "second line",
            translated = "第二行",
            romanized = "second line",
            lineStartMs = 1_000L,
            lineEndMs = 2_000L,
            positionMs = 1_500L
        )
        view.setSnapshot(second, profile)

        val bitmap = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
    }
}
