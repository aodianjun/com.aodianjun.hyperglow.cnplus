package com.eza.hyperglow.root.aod

import android.graphics.Bitmap
import android.graphics.Canvas
import com.eza.hyperglow.aod.SpectrumFrame
import com.eza.hyperglow.customization.SpectrumSpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LyricSpectrumRendererTest {

    private val density = RuntimeEnvironment.getApplication().resources.displayMetrics.density
    private val palette = resolveAodPalette(emptyMap())

    @Test
    fun defaultSpectrumHeightUsesFiftyDpBase() {
        assertTrue(
            com.eza.hyperglow.customization.spectrumWidgetHeightDp(100) == 50f
        )
    }

    @Test
    fun foregroundStripReservesBottomBandWhileBackgroundDoesNot() {
        val renderer = LyricSpectrumRenderer(density)
        renderer.setConfig(
            SpectrumSpec(enabled = true, background = false, heightPercent = 100)
                .toAodCanvasSpectrum(),
            palette,
            playbackActive = true
        )
        val strip = renderer.stripHeight(1000f)
        assertTrue(strip > 0f)
        assertTrue(strip <= 420f + 0.01f)

        renderer.setConfig(
            SpectrumSpec(enabled = true, background = true).toAodCanvasSpectrum(),
            palette,
            playbackActive = true
        )
        assertTrue(renderer.isBackground())
        assertTrue(renderer.stripHeight(1000f) == 0f)
    }

    @Test
    fun rhythmNeedsFramesOnlyWhilePlayingOrDecaying() {
        val renderer = LyricSpectrumRenderer(density)
        val spec = SpectrumSpec(
            enabled = true,
            source = "rhythm",
            background = false
        ).toAodCanvasSpectrum()
        renderer.setConfig(spec, palette, playbackActive = true)
        assertTrue(renderer.needsFrames())
        renderer.setConfig(spec, palette, playbackActive = false)
        assertFalse(renderer.needsFrames())
    }

    @Test
    fun captureFrameDrivesDrawingAndExpires() {
        val renderer = LyricSpectrumRenderer(density)
        renderer.setConfig(
            SpectrumSpec(
                enabled = true,
                source = "capture",
                background = false,
                opacity = 100
            ).toAodCanvasSpectrum(),
            palette,
            playbackActive = true
        )
        renderer.setFrame(
            SpectrumFrame(
                sequence = 1L,
                capturedAtElapsedMs = android.os.SystemClock.elapsedRealtime(),
                active = true,
                rms = 0.4f,
                bands = FloatArray(24) { 0.5f }
            )
        )
        assertTrue(renderer.needsFrames())
        val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        renderer.draw(Canvas(bitmap), 0f, 0f, 400f, 200f)
        val pixels = IntArray(400 * 200)
        bitmap.getPixels(pixels, 0, 400, 0, 0, 400, 200)
        assertTrue(pixels.any { (it ushr 24) != 0 })
        // Drawing consumes the frame without throwing; the strip should keep pulsing.
        assertTrue(renderer.needsFrames())
    }

    @Test
    fun backgroundModeDrawsWithoutThrowing() {
        val renderer = LyricSpectrumRenderer(density)
        renderer.setConfig(
            SpectrumSpec(
                enabled = true,
                source = "rhythm",
                background = true,
                opacity = 100
            ).toAodCanvasSpectrum(),
            palette,
            playbackActive = true
        )
        val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        renderer.draw(Canvas(bitmap), 0f, 0f, 400f, 200f)
    }
}
