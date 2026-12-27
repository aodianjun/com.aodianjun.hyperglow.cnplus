package com.eza.hyperglow.root.lockscreen

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.eza.hyperglow.root.aod.resolveAodPalette
import kotlin.math.pow

/**
 * 内嵌媒体卡对比度策略(纯函数为主,可 JVM 单测)。
 *
 * 1) 背景自动压暗:采样媒体卡背景(`media_bg`)的平均相对亮度,按亮度曲线叠黑色压暗层:
 *    暗底(≤[DIM_START_LUMINANCE])不压,越亮压得越深,纯白最高 [DIM_MAX_ALPHA]。
 * 2) 颜色自动反转:读取媒体卡默认文本(歌名/歌手)的当前文字色,与歌词调色板主色比较明暗
 *    极性——系统把媒体卡默认文字反成深色时歌词也翻成深色,默认文字是浅色时歌词保持浅色;
 *    读不到默认文字色时按压暗后的背景亮度反推(暗底→浅字,亮底→深字)。反转保留各色 alpha。
 */
internal object MediaCardEmbedContrast {
    /** 目标有效背景亮度:高于它的亮底按需叠黑层压到这个亮度附近,让浅色歌词保持对比度。 */
    const val DIM_TARGET_LUMINANCE = 0.22f
    /** 背景亮到纯白时的黑色压暗层上限(0..1)。 */
    const val DIM_MAX_ALPHA = 0.60f
    /** 文字明暗分界:相对亮度 ≥ 该值判为浅色。 */
    const val TEXT_LIGHT_THRESHOLD = 0.5f
    /** 背景亮度采样网格边长。 */
    const val SAMPLE_SIZE = 16

    /** sRGB → WCAG 相对亮度(0..1),忽略 alpha。 */
    fun relativeLuminance(argb: Int): Float {
        val r = linearize((argb ushr 16) and 0xFF)
        val g = linearize((argb ushr 8) and 0xFF)
        val b = linearize(argb and 0xFF)
        return (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
    }

    private fun linearize(channel: Int): Float {
        val c = channel.coerceIn(0, 255) / 255f
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    /** 该颜色是否判为浅色(白/黑文字极性)。 */
    fun isLight(color: Int): Boolean = relativeLuminance(color) >= TEXT_LIGHT_THRESHOLD

    /**
     * 背景亮度 → 自动压暗黑层 alpha(0..[DIM_MAX_ALPHA])。
     * 按「目标亮度」反推:刚好把背景压到 [DIM_TARGET_LUMINANCE] 附近所需黑层,暗底不压;
     * 很亮的封面封顶 [DIM_MAX_ALPHA],压后有效亮度仍高于 0.5 的极端情况不靠压暗硬扛。
     */
    fun dimAlphaForLuminance(luminance: Float): Float {
        val l = luminance.coerceIn(0f, 1f)
        if (l <= DIM_TARGET_LUMINANCE) return 0f
        val needed = 1f - DIM_TARGET_LUMINANCE / l
        return needed.coerceIn(0f, DIM_MAX_ALPHA)
    }

    /** 压暗后的有效背景亮度。 */
    fun effectiveLuminance(luminance: Float, dimAlpha: Float): Float =
        luminance.coerceIn(0f, 1f) * (1f - dimAlpha.coerceIn(0f, 1f))

    /** RGB 反转,保留 alpha。 */
    fun invertColor(argb: Int): Int =
        (argb and 0xFF000000.toInt()) or (argb.inv() and 0x00FFFFFF)

    /**
     * 歌词调色板是否需要反转:
     * - 优先跟随媒体卡默认文字色([cardTextColor])的明暗极性;
     * - 读不到文字色时按压暗后的背景亮度反推(暗底要浅字,亮底要深字);
     * - 调色板主色取 sungText 的解析结果。
     */
    fun shouldInvertPalette(
        cardTextColor: Int?,
        palette: Map<String, String>,
        effectiveBackgroundLuminance: Float?
    ): Boolean {
        val paletteLight = isLight(resolveAodPalette(palette).sungText)
        val wantLight = cardTextColor
            ?.takeIf { ((it ushr 24) and 0xFF) >= 0x40 }
            ?.let(::isLight)
            ?: effectiveBackgroundLuminance?.let { it < TEXT_LIGHT_THRESHOLD }
            ?: return false
        return wantLight != paletteLight
    }

    /** 把整套歌词调色板解析后逐色反转(保留 alpha),输出 hex token 映射。 */
    fun invertPalette(palette: Map<String, String>): Map<String, String> {
        val resolved = resolveAodPalette(palette)
        return mapOf(
            "sungText" to hexColor(invertColor(resolved.sungText)),
            "unsungText" to hexColor(invertColor(resolved.unsungText)),
            "nextLineText" to hexColor(invertColor(resolved.nextLineText)),
            "metadataText" to hexColor(invertColor(resolved.metadataText)),
            "secondaryText" to hexColor(invertColor(resolved.secondaryText)),
            "glow" to hexColor(invertColor(resolved.glow)),
            "accent" to hexColor(invertColor(resolved.accent))
        )
    }

    fun hexColor(argb: Int): String = if (((argb ushr 24) and 0xFF) == 0xFF) {
        "#%06X".format(argb and 0xFFFFFF)
    } else {
        "#%08X".format(argb)
    }

    fun argbHex(color: Int?): String = if (color == null) "?" else "#%08X".format(color)

    /** 小图网格采样平均相对亮度;空图/全透明返回 null。 */
    fun averageLuminance(bitmap: Bitmap?): Float? {
        val bmp = bitmap ?: return null
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val cols = minOf(SAMPLE_SIZE, w)
        val rows = minOf(SAMPLE_SIZE, h)
        var sum = 0f
        var count = 0
        for (row in 0 until rows) {
            val y = ((row + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
            for (col in 0 until cols) {
                val x = ((col + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                val pixel = runCatching { bmp.getPixel(x, y) }.getOrNull() ?: continue
                if (((pixel ushr 24) and 0xFF) < 32) continue
                sum += relativeLuminance(pixel)
                count++
            }
        }
        return if (count > 0) sum / count else null
    }

    fun sampleDrawableLuminance(drawable: Drawable?): Float? = when (drawable) {
        null -> null
        is BitmapDrawable -> averageLuminance(drawable.bitmap)
        is ColorDrawable -> relativeLuminance(drawable.color)
        is LayerDrawable -> {
            val layers = (0 until drawable.numberOfLayers)
                .mapNotNull { sampleDrawableLuminance(drawable.getDrawable(it)) }
            if (layers.isEmpty()) null else layers.average().toFloat()
        }
        is GradientDrawable -> drawable.color?.defaultColor?.let(::relativeLuminance)
        is DrawableWrapper -> sampleDrawableLuminance(drawable.drawable)
        else -> null
    }

    /** 媒体卡背景(`media_bg` ImageView 的图片或背景 drawable)平均亮度;取不到返回 null。 */
    fun sampleBackgroundLuminance(background: View?): Float? {
        val drawable = (background as? ImageView)?.drawable ?: background?.background
        return sampleDrawableLuminance(drawable)
    }

    /** 媒体卡默认文本当前色:歌名与歌手取其一(系统按主题/浅色壁纸下发的默认文字色)。 */
    fun cardDefaultTextColor(title: View?, artist: View?): Int? {
        (title as? TextView)?.currentTextColor?.let { return it }
        return (artist as? TextView)?.currentTextColor
    }
}
