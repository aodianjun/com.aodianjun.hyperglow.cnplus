package com.eza.hyperglow.root.aod

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextPaint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LyricTextEffectsTest {

    @Test
    fun glassFillAddsGradientStrokeAndResetClearsIt() {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 48f
            color = Color.WHITE
            alpha = 180
        }
        LyricTextEffects.applyGlassFill(paint, baseline = 100f, glass = true)
        assertEquals(Paint.Style.FILL_AND_STROKE, paint.style)
        assertTrue(paint.strokeWidth >= 1f)
        assertNotNull(paint.shader)
        assertEquals(255, paint.alpha)

        paint.color = Color.WHITE
        paint.alpha = 255
        paint.shader = null
        LyricTextEffects.applyGlassFill(paint, baseline = 100f, glass = false)
        assertEquals(Paint.Style.FILL, paint.style)
        assertEquals(0f, paint.strokeWidth, 0.001f)
        assertNull(paint.shader)
    }

    @Test
    fun shadowPassRestoresPaintState() {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 40f
            color = 0xFFAA3344.toInt()
            alpha = 190
            style = Paint.Style.FILL
            shader = null
        }
        val canvas = Canvas(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888))
        var drew = 0
        LyricTextEffects.drawShadow(canvas, paint) { drew++ }
        assertEquals(1, drew)
        assertEquals(0xFFAA3344.toInt(), paint.color)
        assertEquals(190, paint.alpha)
        assertEquals(Paint.Style.FILL, paint.style)
        assertNull(paint.shader)
        assertNull(paint.maskFilter)
    }

    @Test
    fun shadowStyleControlsOpacityAndAllowsZeroOpacitySkip() {
        val style = LyricTextEffects.TextShadowStyle(
            opacityPercent = 100,
            blurPercent = 0,
            offsetXPercent = -100,
            offsetYPercent = 300
        )
        assertEquals(255, style.opacity)
        assertEquals(0f, style.blurScale, 0.001f)
        assertEquals(-1f, style.offsetXScale, 0.001f)
        assertEquals(3f, style.offsetYScale, 0.001f)
        val transparent = style.copy(opacityPercent = 0)
        assertEquals(0, transparent.opacity)

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 40f; color = Color.WHITE }
        val canvas = Canvas(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888))
        var drew = 0
        LyricTextEffects.drawShadow(canvas, paint, transparent) { drew++ }
        assertEquals(0, drew)
        LyricTextEffects.drawShadow(canvas, paint, style) { drew++ }
        assertEquals(1, drew)
    }
}
