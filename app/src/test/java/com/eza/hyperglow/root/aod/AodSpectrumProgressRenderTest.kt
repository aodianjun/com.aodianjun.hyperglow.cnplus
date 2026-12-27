package com.eza.hyperglow.root.aod

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import com.eza.hyperglow.aod.SpectrumFrame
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
        background: Boolean,
        opacity: Int = 100,
        source: String = "rhythm"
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
            opacity = opacity,
            source = source,
            progressBar = progressBar
        )
    )

    private fun render(content: AodCanvasContent, frame: SpectrumFrame? = null): Bitmap {
        val context = RuntimeEnvironment.getApplication()
        val view = AodLyricCanvasView(context)
        view.layout(0, 0, 400, 300)
        view.setContent(content)
        if (frame != null) view.setSpectrum(frame)
        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private fun captureFrame(): SpectrumFrame = SpectrumFrame(
        sequence = 1L,
        capturedAtElapsedMs = SystemClock.elapsedRealtime(),
        active = true,
        rms = 0.5f,
        bands = FloatArray(24) { 0.5f }
    )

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
    fun progressDrawsNoExtraCursorWhenWaveformIsSilent() {
        // 进度只由波形自身高亮表达：没有波形时不应再画圆点、横线或光柱。
        for (style in listOf("bars", "mirror", "line")) {
            for (background in listOf(false, true)) {
                val bitmap = render(content(style, progressBar = true, background = background))
                assertTrue(
                    "style=$style bg=$background 静默态不应有额外进度标记",
                    alphaSum(bitmap, 0, 0, bitmap.width, bitmap.height) == 0L
                )
            }
        }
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

    @Test
    fun barsAndMirrorHighlightPassedBarsAtLowOpacity() {
        // opacity=40% 下：开启进度条后左半（已走过柱）高亮增亮应远大于右半（未走过柱），
        // 且右半只多一条轨道（bars/mirror 都有）。
        val failures = ArrayList<String>()
        for (style in listOf("bars", "mirror")) {
            val withProgress = render(
                content(style, progressBar = true, background = false, opacity = 40, source = "capture"),
                captureFrame()
            )
            val withoutProgress = render(
                content(style, progressBar = false, background = false, opacity = 40, source = "capture"),
                captureFrame()
            )
            val leftWith = alphaSum(withProgress, 0, 0, 200, 300)
            val leftWithout = alphaSum(withoutProgress, 0, 0, 200, 300)
            val rightWith = alphaSum(withProgress, 200, 0, 400, 300)
            val rightWithout = alphaSum(withoutProgress, 200, 0, 400, 300)
            if (leftWith <= leftWithout * 1.5) {
                failures += "$style leftWith=$leftWith leftWithout=$leftWithout"
            }
            if (leftWith - leftWithout <= (rightWith - rightWithout) * 2) {
                failures += "$style leftDelta=${leftWith - leftWithout} " +
                    "rightDelta=${rightWith - rightWithout}"
            }
        }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    @Test
    fun lineHighlightMarksPlayedSegmentWithGlowAndNoBaseline() {
        val bitmap = render(
            content("line", progressBar = true, background = false, opacity = 40, source = "capture"),
            captureFrame()
        )
        val pixels = IntArray(400 * 300)
        bitmap.getPixels(pixels, 0, 400, 0, 0, 400, 300)
        // 400x300、density=1：strip=50 → areaTop=255、areaBottom=293、areaHeight=38；
        // 首帧 display=0.5×0.55=0.275 → 曲线 y=293-0.275×38≈282.5、进度 x=6+388×0.5=200。
        // 已播区 x=100 曲线行：高亮 alpha≈212；未播区 x=300 曲线行：原透明度 alpha≈102。
        val played = pixels[282 * 400 + 100] ushr 24
        val unplayed = pixels[282 * 400 + 300] ushr 24
        assertTrue("played=$played", played > 150)
        assertTrue("unplayed=$unplayed", unplayed in 60..140)
        // 外发光：已播区曲线下方约 2.5px 处有柔和辉光（宽描边），非高亮细线覆盖区。
        val glow = pixels[285 * 400 + 100] ushr 24
        assertTrue("glow=$glow", glow in 20..150)
        // 不再画圆点/光柱：边界 x=200 上方（y=270）应无像素。
        val aboveBoundary = pixels[270 * 400 + 200] ushr 24
        assertTrue("aboveBoundary=$aboveBoundary", aboveBoundary == 0)
        // 基线 y=293 右侧（未播区）无任何像素：已取消底部进度线。
        val baselineRight = pixels[293 * 400 + 300] ushr 24
        assertTrue("baselineRight=$baselineRight", baselineRight == 0)
    }
}
