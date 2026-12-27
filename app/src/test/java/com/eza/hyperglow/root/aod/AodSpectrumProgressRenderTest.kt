package com.eza.hyperglow.root.aod

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 息屏频谱进度条的绘制冒烟测试：暂停态（波形为零）下 progressBar 仍应在三种样式上留下像素，
 * 且进度左侧（已播填充）比右侧（低透明度轨道）更亮；关闭开关时整帧为空。
 *
 * 原生光栅化需要 API 26+；不写 @Config 时 Robolectric 默认落在 API 23，Canvas 不会写入
 * Bitmap（像素恒为 0），因此这里固定与其它图像测试相同的 SDK 36 + NATIVE 组合。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AodSpectrumProgressRenderTest {

    private fun content(
        style: String,
        progressBar: Boolean,
        background: Boolean
    ): AodCanvasContent = AodCanvasContent(
        trackGeneration = 1L,
        metadata = "",
        original = "",
        romanized = "",
        translated = "",
        alignedRight = false,
        lineLevelSync = false,
        lineStartMs = 0L,
        lineEndMs = 0L,
        positionMs = 30_000L,
        durationMs = 60_000L,
        sampledAtElapsedMs = SystemClock.elapsedRealtime(),
        speed = 0f,
        words = emptyList(),
        ruby = emptyList(),
        layoutGroups = emptyList(),
        weight = "Medium",
        textSizeMode = "normal",
        textSizeCustom = 100,
        secondaryMode = "Main only",
        animationMode = "Gradient",
        glowMode = "Off",
        motionMode = "Fluid",
        lineSyncFillMode = "Top to bottom",
        overflowMode = "Wrap",
        transitionMode = "Fade up",
        fontFamily = "noto",
        alignmentMode = "auto",
        metadataVisible = false,
        metadataAnchor = "top",
        adaptiveSectioning = true,
        palette = emptyMap(),
        playbackActive = false,
        spectrum = AodCanvasSpectrum(
            enabled = true,
            style = style,
            barCount = 24,
            background = background,
            opacity = 100,
            progressBar = progressBar
        )
    )

    private fun render(content: AodCanvasContent): Bitmap {
        val context = RuntimeEnvironment.getApplication()
        val view = AodLyricCanvasView(context)
        view.layout(0, 0, 400, 300)
        view.setContent(content)
        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private fun alphaSum(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Long {
        // Robolectric 原生光栅化下 getPixel 不可靠，统一用 getPixels 批量读取。
        val width = (right - left).coerceAtLeast(0)
        val height = (bottom - top).coerceAtLeast(0)
        if (width <= 0 || height <= 0) return 0L
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, left, top, width, height)
        var sum = 0L
        for (pixel in pixels) sum += (pixel ushr 24)
        return sum
    }

    @Test
    fun progressBarDrawsWhenWaveformIsSilentForAllStyles() {
        val failures = ArrayList<String>()
        for (style in listOf("bars", "mirror", "line")) {
            for (background in listOf(false, true)) {
                val bitmap = render(content(style, progressBar = true, background = background))
                val total = alphaSum(bitmap, 0, 0, bitmap.width, bitmap.height)
                val leftHalf = alphaSum(bitmap, 0, 0, bitmap.width / 2, bitmap.height)
                val rightHalf = alphaSum(bitmap, bitmap.width / 2, 0, bitmap.width, bitmap.height)
                if (total <= 0L) failures += "style=$style bg=$background total=0"
                // 进度 50%：左半（已播填充 + 游标）alpha 总和应明显高于右半（30% 轨道）。
                if (leftHalf <= rightHalf) {
                    failures += "style=$style bg=$background left=$leftHalf right=$rightHalf"
                }
            }
        }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    @Test
    fun progressBarDisabledDrawsNothingWhenWaveformIsSilent() {
        for (style in listOf("bars", "mirror", "line")) {
            val bitmap = render(content(style, progressBar = false, background = false))
            assertTrue(
                "style=$style 关闭进度条且无波形时不应有像素",
                alphaSum(bitmap, 0, 0, bitmap.width, bitmap.height) == 0L
            )
        }
    }
}
