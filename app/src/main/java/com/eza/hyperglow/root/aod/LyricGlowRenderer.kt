package com.eza.hyperglow.root.aod

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import kotlin.math.roundToInt

/**
 * 歌词扫光/发光的共享渲染核心 —— 预览(PreviewAnimatedLyric)与实机
 * (AodLyricCanvasView,同时服务 AOD 与锁屏两个表面)调用同一实现,
 * 一致性由构造保证:光带占比、缓动曲线、光晕半径、dim 底透明度、渐变 stops
 * 与三层绘制顺序只在此定义一次,彻底消除"两份手工同步的拷贝"造成的漂移。
 *
 * 三层绘制(整块进度按行宽加权分摊到各行,splitContinuousFill):
 * Pass 1 未唱 dim 底 —— sung 色 30% 不透明度整块绘制;
 * Pass 2 光晕 —— clip 到各行已扫区域,sung 色文字 + glow 色阴影,光从文字背后透出;
 * Pass 3 扫光亮部 —— 每行 LinearGradient[sung→sung→白色峰值高光→dim 拖尾→transparent,
 *          CLAMP],band 左侧常亮(已唱),光锋带白色峰值高亮,后缘长拖尾,行首/行尾
 *          easeInOut 减速。
 */
internal class LyricGlowRow(
    val left: Float,
    val width: Float,
    val baseline: Float,
    val drawText: (Canvas, Paint) -> Unit
)

internal object LyricGlowRenderer {
    /** 扫光带宽度占行宽比例(相对含 band 余量的总推进距离)。 */
    const val SWEEP_BAND_FRACTION = 0.28f

    /** 光晕阴影半径占字号比例。 */
    const val HALO_RADIUS_FRACTION = 0.36f

    /** 未唱 dim 底不透明度(sung 色自身 alpha 通道)。 */
    const val DIM_BASE_ALPHA = (255 * 0.30f).toInt()

    /** Pass 3 扫光拖尾(渐隐前缘)的过渡不透明度。 */
    private const val SWEEP_TAIL_ALPHA = 150

    /** 扫光渐变缓存容量:键只有 sung 色,正常 ≤2-3 个;超限整表清空保持有界。 */
    private const val SWEEP_SHADER_CACHE_CAPACITY = 8

    /** 5 段渐变 stop 位置:常亮区→高光峰→拖尾→渐隐。 */
    private val SWEEP_STOPS = floatArrayOf(0f, 0.30f, 0.48f, 0.72f, 1f)

    /**
     * 扫光渐变按 sung 色缓存(键覆盖全部构造输入:颜色数组与 stops 均由 sung 色/常量决定)。
     * 逐行几何(位置/边界)不进入构造,而由 [sweepMatrix] 的 localMatrix 逐帧表达:
     * 规范化渐变 (0→1) 经 scale(band)+translate(sweepStart) 映射到 [sweepStart, sweepStart+band],
     * 与旧式「按 sweepStart/sweepEnd 逐行新建 LinearGradient」逐像素等价,但每帧零 shader 分配。
     * Android 16 语义已核实:setLocalMatrix 丢弃 native 实例、下次使用重建(Paint.getNativeInstance
     * 重取),已录制绘制指令持有旧 native shader 不受影响。仅绘制线程(主线程)访问。
     */
    private val sweepShaderCache = HashMap<Int, LinearGradient>(SWEEP_SHADER_CACHE_CAPACITY)

    /** 逐帧复用的 localMatrix:M = T(sweepStart) · S(band)。 */
    private val sweepMatrix = Matrix()

    private fun sweepShader(sungColor: Int): LinearGradient {
        sweepShaderCache[sungColor]?.let { return it }
        if (sweepShaderCache.size >= SWEEP_SHADER_CACHE_CAPACITY) sweepShaderCache.clear()
        val red = Color.red(sungColor)
        val green = Color.green(sungColor)
        val blue = Color.blue(sungColor)
        // 渐变各档 alpha 跟随 sung 色自身 alpha,透明歌词的扫光/拖尾也一起变淡。
        val baseAlpha = Color.alpha(sungColor)
        val transparent = Color.argb(0, red, green, blue)
        val tail = Color.argb((baseAlpha * SWEEP_TAIL_ALPHA / 255f).roundToInt(), red, green, blue)
        val peak = Color.argb(
            baseAlpha,
            (red + 255 * 3) / 4,
            (green + 255 * 3) / 4,
            (blue + 255 * 3) / 4
        )
        val shader = LinearGradient(
            0f, 0f, 1f, 0f,
            intArrayOf(sungColor, sungColor, peak, tail, transparent),
            SWEEP_STOPS,
            Shader.TileMode.CLAMP
        )
        sweepShaderCache[sungColor] = shader
        return shader
    }

    /** 测试钩子:验证扫光渐变缓存键等价性(同色命中同一实例、异色 miss、容量有界)。 */
    internal fun sweepShaderForTest(sungColor: Int): LinearGradient = sweepShader(sungColor)

    fun draw(
        canvas: Canvas,
        paint: Paint,
        rows: List<LyricGlowRow>,
        progress: Float,
        sungColor: Int,
        glowColor: Int,
        glowEnabled: Boolean,
        fillMode: String = FILL_LEFT_TO_RIGHT_WHOLE_BLOCK,
        glassFont: Boolean = false,
        textShadow: Boolean = false,
        textShadowStyle: LyricTextEffects.TextShadowStyle =
            LyricTextEffects.TextShadowStyle(),
        /** 在唱歌词未唱部分不透明度(0..100%);null = 历史默认 30%。 */
        activeUnsungOpacityPercent: Int? = null,
        /** 已唱歌词/在唱扫光不透明度(0..100%,默认 100)。 */
        sungOpacityPercent: Int = 100
    ) {
        if (rows.isEmpty()) return
        val fm = paint.fontMetrics
        val haloRadius = paint.textSize * HALO_RADIUS_FRACTION
        if (glassFont) {
            LyricTextEffects.drawGlassHalo(canvas, paint, glowColor) {
                rows.forEach { it.drawText(canvas, paint) }
            }
        }
        if (textShadow) {
            LyricTextEffects.drawShadow(canvas, paint, textShadowStyle) {
                rows.forEach { it.drawText(canvas, paint) }
            }
        }
        // 行首/行尾 easeInOut 减速:与预览演示的扫光节奏一致。
        val eased = easeInOutCubic(progress.coerceIn(0f, 1f))
        val sungOpacity = sungOpacityPercent.coerceIn(0, 100) / 100f
        val effectiveSungColor = if (sungOpacity >= 0.999f) {
            sungColor
        } else {
            Color.argb(
                scaledAlpha(sungColor, sungOpacity),
                Color.red(sungColor),
                Color.green(sungColor),
                Color.blue(sungColor)
            )
        }
        val dimAlpha = if (activeUnsungOpacityPercent != null) {
            scaledAlpha(sungColor, activeUnsungOpacityPercent.coerceIn(0, 100) / 100f)
        } else {
            scaledAlpha(sungColor, DIM_BASE_ALPHA / 255f)
        }
        val dimColor = Color.argb(
            dimAlpha,
            Color.red(sungColor),
            Color.green(sungColor),
            Color.blue(sungColor)
        )

        // "None": 关闭进度效果 —— 整块静态全亮(不画 dim 底/光晕/扫光),
        // 与实机 Minimal 静态分支同观感;选项不再是摆设。
        if (fillMode == "None") {
            paint.shader = null
            paint.setShadowLayer(0f, 0f, 0f, 0)
            rows.forEach { row ->
                paint.color = effectiveSungColor
                paint.alpha = Color.alpha(effectiveSungColor)
                LyricTextEffects.applyGlassFill(paint, row.baseline, glassFont)
                row.drawText(canvas, paint)
            }
            return
        }

        // Pass 1: 未唱 dim 底 —— sung 色 30% 不透明度整块绘制(alpha 内嵌于 color)
        paint.shader = null
        paint.setShadowLayer(0f, 0f, 0f, 0)
        rows.forEach { row ->
            paint.color = dimColor
            LyricTextEffects.applyGlassFill(paint, row.baseline, glassFont)
            row.drawText(canvas, paint)
        }

        // "Top to bottom": 横向推进边自上而下扫过整块,边以上已亮、以下保持 dim 底。
        // 纵向几何唯一取共享纯函数 sharedBlockClipBottom,与预览同源。
        if (fillMode == "Top to bottom") {
            val blockTop = rows.minOf { it.baseline + fm.ascent } - haloRadius
            val blockBottom = rows.maxOf { it.baseline + fm.descent } + haloRadius
            val edge = sharedBlockClipBottom(eased, blockTop, blockBottom)
            val clipLeft = rows.minOf { it.left } - haloRadius
            val clipRight = rows.maxOf { it.left + it.width } + haloRadius
            if (glowEnabled) {
                val glowSave = canvas.save()
                canvas.clipRect(clipLeft, blockTop, clipRight, edge)
                paint.color = effectiveSungColor
                paint.alpha = Color.alpha(effectiveSungColor)
                paint.setShadowLayer(haloRadius, 0f, 0f, glowColor)
                LyricTextEffects.applyGlassStroke(paint, glassFont)
                rows.forEach { it.drawText(canvas, paint) }
                paint.setShadowLayer(0f, 0f, 0f, 0)
                canvas.restoreToCount(glowSave)
            }
            val litSave = canvas.save()
            canvas.clipRect(clipLeft, blockTop, clipRight, edge)
            paint.shader = null
            rows.forEach { row ->
                paint.color = effectiveSungColor
                paint.alpha = Color.alpha(effectiveSungColor)
                LyricTextEffects.applyGlassFill(paint, row.baseline, glassFont)
                row.drawText(canvas, paint)
            }
            canvas.restoreToCount(litSave)
            return
        }

        // "Left to right (main only)": 行级逐行扫光 —— 按顺序遍历各行累计宽度,各行依次
        // 从左到右扫光(与 ARCHITECTURE「行级的从左到右近似」一致);
        // "Left to right (whole block)": 整块兼容模式 —— 所有可见行同时 X 方向扫描。
        val rowProgress = if (fillMode == "Left to right (whole block)") {
            rows.map { eased }
        } else {
            splitContinuousFill(eased, rows.map { it.width })
        }

        // Pass 2: 光晕层 —— clip 到该行已扫区域,sung 文字 + glow 色阴影
        if (glowEnabled) {
            rows.forEachIndexed { index, row ->
                val lp = rowProgress[index]
                if (lp <= 0f) return@forEachIndexed
                val clip = haloClipRect(row, lp, fm.ascent, fm.descent, haloRadius)
                canvas.save()
                canvas.clipRect(
                    clip.left,
                    clip.top,
                    clip.right,
                    clip.bottom
                )
                paint.shader = null
                paint.color = effectiveSungColor
                paint.alpha = Color.alpha(effectiveSungColor)
                paint.setShadowLayer(paint.textSize * HALO_RADIUS_FRACTION, 0f, 0f, glowColor)
                LyricTextEffects.applyGlassStroke(paint, glassFont)
                row.drawText(canvas, paint)
                paint.setShadowLayer(0f, 0f, 0f, 0)
                canvas.restore()
            }
        }

        // Pass 3: 扫光亮部 —— band 左侧 CLAMP 常亮,白色峰值高光,后缘长拖尾渐隐
        val shader = sweepShader(effectiveSungColor)
        rows.forEachIndexed { index, row ->
            val lp = rowProgress[index]
            if (lp <= 0f) return@forEachIndexed
            val band = sweepBandWidth(row.width)
            val sweepStart = sweepGradientStart(row.left, row.width, lp)
            // local t∈[0,1] → device [sweepStart, sweepStart+band](等价旧式 sweepStart..sweepEnd)。
            sweepMatrix.setScale(band, 1f)
            sweepMatrix.postTranslate(sweepStart, 0f)
            shader.setLocalMatrix(sweepMatrix)
            paint.shader = shader
            paint.color = effectiveSungColor
            paint.alpha = Color.alpha(effectiveSungColor)
            LyricTextEffects.applyGlassStroke(paint, glassFont)
            row.drawText(canvas, paint)
            paint.shader = null
        }
        LyricTextEffects.resetTextStyle(paint)
    }

    /** 进度效果词表的默认值(整块连续横向扫光):空串/未知值均落此档。 */
    const val FILL_LEFT_TO_RIGHT_WHOLE_BLOCK = "Left to right (whole block)"
}

/** easeInOut 三次缓动(与预览演示扫光同曲线):两端减速,中段加速。纯函数,可单测。 */
internal fun easeInOutCubic(p: Float): Float = if (p < 0.5f) {
    4f * p * p * p
} else {
    val v = -2f * p + 2f
    1f - v * v * v / 2f
}

/** 扫光几何纯函数的矩形返回值（四边浮点，避免在纯 JVM 单测中触碰 android.graphics.RectF）。 */
internal data class HaloClipBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/** 扫光带宽度：行宽 × 占比，下限 1px 保证极窄行也有可感知的渐变过渡。 */
internal fun sweepBandWidth(rowWidth: Float): Float =
    (rowWidth * LyricGlowRenderer.SWEEP_BAND_FRACTION).coerceAtLeast(1f)

/** 扫光渐变起点：band 从行左外沿起推进 (rowWidth + band) × lp，光锋落在已扫区右缘。 */
internal fun sweepGradientStart(rowLeft: Float, rowWidth: Float, rowProgress: Float): Float {
    val band = sweepBandWidth(rowWidth)
    return rowLeft - band + (rowWidth + band) * rowProgress
}

/** Pass 2 光晕裁剪矩形：已扫前缀（右侧到 left+(width+band)×lp）上下各外扩 haloRadius。 */
internal fun haloClipRect(
    row: LyricGlowRow,
    rowProgress: Float,
    ascent: Float,
    descent: Float,
    haloRadius: Float
): HaloClipBounds {
    val band = sweepBandWidth(row.width)
    return HaloClipBounds(
        left = row.left - band,
        top = row.baseline + ascent - haloRadius,
        right = row.left + (row.width + band) * rowProgress,
        bottom = row.baseline + descent + haloRadius
    )
}
