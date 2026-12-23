package com.eza.hyperglow.root.aod

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.SurfaceProfile
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 歌词文字投影与玻璃字体的共享 Paint/绘制辅助。
 *
 * - 字幕投影:用 BlurMaskFilter 单独画一遍偏移的暗色文字作为柔光投影,随后正常文字覆盖在上面。
 *   不复用 Paint.setShadowLayer,避免与扫光/发光 shader 同置时硬件加速下丢阴影/丢发光。
 * - 玻璃字体:纵向半透明高光渐变填充 + 细亮边(FILL_AND_STROKE),保留调色板透明度。
 *
 * 两效果都可以和逐字扫光/发光叠加:扫光路径仍使用自己的 shader,玻璃只补描边风格。
 */
internal object LyricTextEffects {

    private const val GLASS_STROKE_FRACTION = 0.038f
    private const val GLASS_HALO_BLUR_FRACTION = 0.13f
    private const val GLASS_HALO_ALPHA = 104
    private const val SHADOW_BLUR_FRACTION = 0.085f
    private const val SHADOW_OFFSET_FRACTION = 0.032f

    /**
     * 字体投影参数(均以默认效果为 100% 的缩放口径):
     * - [opacityPercent]: 0..100,默认 59(约 0x96,保持历史默认观感)
     * - [blurPercent]: 0..200,默认 100;0 = 无模糊硬投影
     * - [offsetXPercent]/[offsetYPercent]: -100..200/300,默认 0/100(向下 3.2% 字号)
     */
    data class TextShadowStyle(
        val opacityPercent: Int = 59,
        val blurPercent: Int = 100,
        val offsetXPercent: Int = 0,
        val offsetYPercent: Int = 100
    ) {
        val opacity: Int
            get() = (255f * opacityPercent.coerceIn(0, 100) / 100f).roundToInt().coerceIn(0, 255)
        val blurScale: Float
            get() = blurPercent.coerceIn(0, 200) / 100f
        val offsetXScale: Float
            get() = offsetXPercent.coerceIn(-100, 200) / 100f
        val offsetYScale: Float
            get() = offsetYPercent.coerceIn(-100, 300) / 100f
    }

    private val blurFilterCache = HashMap<Int, BlurMaskFilter>()

    private fun blurFilter(radius: Float): BlurMaskFilter {
        val key = (radius.coerceAtLeast(1f) * 100f).toInt()
        return blurFilterCache.getOrPut(key) {
            BlurMaskFilter(key / 100f, BlurMaskFilter.Blur.NORMAL)
        }
    }

    fun resetTextStyle(paint: Paint) {
        if (paint.style != Paint.Style.FILL) paint.style = Paint.Style.FILL
        if (paint.strokeWidth != 0f) paint.strokeWidth = 0f
    }

    /** 玻璃字体只补描边(用于自身已挂 sweep/发光 shader 的路径)。 */
    fun applyGlassStroke(paint: Paint, glass: Boolean) {
        if (glass) {
            paint.style = Paint.Style.FILL_AND_STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = (paint.textSize * GLASS_STROKE_FRACTION)
                .coerceAtLeast(1f)
        } else {
            resetTextStyle(paint)
        }
    }

    /**
     * 在当前 Paint 的 color/alpha(及可能的 shader)基础上应用玻璃填充。
     * 调用方已经设置好文字颜色/透明度;没有已有 shader 时生成竖向玻璃高光渐变。
     */
    fun applyGlassFill(paint: Paint, baseline: Float, glass: Boolean) {
        applyGlassStroke(paint, glass)
        if (!glass) {
            paint.shader = null
            return
        }
        val alpha = minOf(Color.alpha(paint.color), paint.alpha)
        if (alpha <= 0) {
            paint.shader = null
            return
        }
        paint.shader = glassGradient(paint.color, alpha, baseline, paint.textSize)
        // 渐变各档自带 alpha;Paint.alpha 置 255 避免二次相乘。
        paint.alpha = 255
    }

    /** 单独绘制一遍柔光投影(不修改调用方 Paint 的最终状态)。 */
    fun drawShadow(
        canvas: Canvas,
        paint: Paint,
        style: TextShadowStyle = TextShadowStyle(),
        draw: () -> Unit
    ) {
        val shadowAlpha = style.opacity
        if (shadowAlpha <= 0) return
        val savedStyle = paint.style
        val savedShader = paint.shader
        val savedColor = paint.color
        val savedAlpha = paint.alpha
        val savedMaskFilter = paint.maskFilter
        // 暗色投影层:默认黑色约 59% 不透明度 + 高斯模糊,向下偏移约 3.2% 字号;
        // 参数由 SurfaceProfile.lyricTextShadow* 配置,未设置时与历史默认逐值一致。
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.clearShadowLayer()
        paint.color = Color.BLACK
        paint.alpha = shadowAlpha
        val blurRadius = paint.textSize * SHADOW_BLUR_FRACTION * style.blurScale
        paint.maskFilter = if (blurRadius > 0.05f) blurFilter(max(0.5f, blurRadius)) else null
        canvas.save()
        canvas.translate(
            paint.textSize * SHADOW_OFFSET_FRACTION * style.offsetXScale,
            paint.textSize * SHADOW_OFFSET_FRACTION * style.offsetYScale
        )
        try {
            draw()
        } finally {
            canvas.restore()
            paint.maskFilter = savedMaskFilter
            paint.style = savedStyle
            paint.shader = savedShader
            paint.color = savedColor
            paint.alpha = savedAlpha
            paint.clearShadowLayer()
        }
    }

    /**
     * 玻璃字体的整行柔光:给所有字形统一加一层浅色模糊光晕,不再只有正在唱的单个字有辉光。
     * 不修改调用方 Paint 的最终状态。
     */
    fun drawGlassHalo(
        canvas: Canvas,
        paint: Paint,
        glowColor: Int,
        draw: () -> Unit
    ) {
        val savedStyle = paint.style
        val savedShader = paint.shader
        val savedColor = paint.color
        val savedAlpha = paint.alpha
        val savedMaskFilter = paint.maskFilter
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.clearShadowLayer()
        paint.maskFilter = blurFilter(
            max(3f, paint.textSize * GLASS_HALO_BLUR_FRACTION)
        )
        val r = (Color.red(glowColor) + 255 * 3) / 4
        val g = (Color.green(glowColor) + 255 * 3) / 4
        val b = (Color.blue(glowColor) + 255 * 3) / 4
        paint.color = Color.argb(GLASS_HALO_ALPHA, r, g, b)
        try {
            draw()
        } finally {
            paint.maskFilter = savedMaskFilter
            paint.style = savedStyle
            paint.shader = savedShader
            paint.color = savedColor
            paint.alpha = savedAlpha
            paint.clearShadowLayer()
        }
    }

    private fun glassGradient(
        color: Int,
        alpha: Int,
        baseline: Float,
        textSize: Float
    ): LinearGradient {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        fun mix(channel: Int, target: Int, amount: Float): Int =
            (channel + (target - channel) * amount).roundToInt().coerceIn(0, 255)
        fun stop(alphaFactor: Float, whiteAmount: Int, darkAmount: Int = 0): Int =
            Color.argb(
                (alpha * alphaFactor).roundToInt().coerceIn(0, 255),
                mix(r, 255, whiteAmount / 100f).let { if (darkAmount > 0) it * (100 - darkAmount) / 100 else it },
                mix(g, 255, whiteAmount / 100f).let { if (darkAmount > 0) it * (100 - darkAmount) / 100 else it },
                mix(b, 255, whiteAmount / 100f).let { if (darkAmount > 0) it * (100 - darkAmount) / 100 else it }
            )
        return LinearGradient(
            0f,
            baseline - textSize * 0.90f,
            0f,
            baseline + textSize * 0.26f,
            intArrayOf(
                // 玻璃字保留顶部高光与底部压暗的方向感,但整体不透明度保持接近实心,
                // 避免已唱字/正在唱的字因渐变底部过透而显得只有当前字是亮的。
                stop(1.00f, 82),
                stop(1.00f, 38),
                stop(0.97f, 12, 6),
                stop(0.92f, 0, 18)
            ),
            floatArrayOf(0f, 0.30f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
    }
}


internal fun CompiledSurfaceProfile.lyricTextShadowStyle(): LyricTextEffects.TextShadowStyle =
    LyricTextEffects.TextShadowStyle(
        opacityPercent = lyricTextShadowOpacityPercent,
        blurPercent = lyricTextShadowBlurPercent,
        offsetXPercent = lyricTextShadowOffsetXPercent,
        offsetYPercent = lyricTextShadowOffsetYPercent
    )

internal fun SurfaceProfile.lyricTextShadowStyle(): LyricTextEffects.TextShadowStyle =
    LyricTextEffects.TextShadowStyle(
        opacityPercent = lyricTextShadowOpacityPercent,
        blurPercent = lyricTextShadowBlurPercent,
        offsetXPercent = lyricTextShadowOffsetXPercent,
        offsetYPercent = lyricTextShadowOffsetYPercent
    )
