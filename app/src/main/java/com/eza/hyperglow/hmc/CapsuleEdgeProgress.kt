package com.eza.hyperglow.hmc

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import com.eza.hyperglow.root.aod.parseColorOrNull
import com.eza.hyperglow.customization.ISLAND_PROGRESS_STYLE_BOTTOM_BIDIRECTIONAL
import com.eza.hyperglow.customization.ISLAND_PROGRESS_STYLE_BOTTOM_CLOCKWISE
import com.eza.hyperglow.customization.ISLAND_PROGRESS_STYLE_LEFT_BIDIRECTIONAL
import com.eza.hyperglow.customization.ISLAND_PROGRESS_STYLE_LEFT_CLOCKWISE
import com.eza.hyperglow.customization.ISLAND_PROGRESS_STYLE_RIGHT_CLOCKWISE
import com.eza.hyperglow.customization.ISLAND_PROGRESS_STYLE_TOP_BIDIRECTIONAL
import com.eza.hyperglow.customization.ISLAND_PROGRESS_STYLE_TOP_CLOCKWISE
import com.eza.hyperglow.customization.normalizeIslandProgressStyle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * HyperLyric 风格的媒体胶囊边缘光效进度条:
 * 沿胶囊圆角轮廓画一条轨道，并按已播放比例点亮顶部/右侧/底部/左侧起点(顺时针或双向)；
 * 开启「边缘光效封面色」时从当前封面提取高亮色/渐变色与轨道色，否则使用默认蓝色。
 *
 * 状态由锁屏控制器每帧刷新，MiniPlayerView 在自己的 dispatchDraw 之后绘制；
 * 播放中通过 postInvalidateOnAnimation 平滑推进。
 */
internal object CapsuleEdgeProgress {
    private const val DEFAULT_PROGRESS_COLOR = 0xFF5B8CFF.toInt()
    private const val DEFAULT_TRACK_COLOR = 0x66757575
    private const val COVER_TRACK_ALPHA = 112
    private const val PROGRESS_ALPHA = 255
    private const val MAX_CACHED_ARTWORK = 4

    private data class Palette(val progress: IntArray, val track: Int)

    private var enabled = false
    private var coverColor = false
    private var gradient = false
    private var style = ISLAND_PROGRESS_STYLE_TOP_CLOCKWISE
    private var durationMs = 0L
    private var positionMs = 0L
    private var sampledAtElapsedMs = 0L
    private var speed = 0f
    private var playbackActive = false
    private var customColorArgb: Int? = null

    private val paletteCache = LinkedHashMap<String, Palette>()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val hotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trackPath = Path()
    private val progressPath = Path()
    private val materialPath = Path()
    private val pathMeasure = PathMeasure()
    private val arc = RectF()
    private val bounds = RectF()
    private var geometryKey = ""
    private var trackLength = 0f
    private var progressPathKey = ""
    private var progressShader: LinearGradient? = null
    private var shaderKey = ""
    private var nextInvalidateAtElapsedMs = 0L

    fun update(
        enabled: Boolean,
        coverColor: Boolean,
        gradient: Boolean,
        style: Int,
        durationMs: Long,
        positionMs: Long,
        sampledAtElapsedMs: Long,
        speed: Float,
        playbackActive: Boolean,
        artworkJpeg: ByteArray,
        artworkKey: String,
        customColor: String = ""
    ) {
        this.enabled = enabled
        this.coverColor = coverColor
        this.gradient = gradient
        this.style = normalizeIslandProgressStyle(style)
        this.durationMs = durationMs.coerceAtLeast(0L)
        this.positionMs = positionMs.coerceAtLeast(0L)
        this.sampledAtElapsedMs = sampledAtElapsedMs.coerceAtLeast(0L)
        this.speed = speed.takeIf { it.isFinite() && it >= 0f } ?: 0f
        this.playbackActive = playbackActive
        this.customColorArgb = parseColorOrNull(customColor)?.let { it or 0xFF000000.toInt() }
        resolvePalette(artworkJpeg, artworkKey)
    }

    fun clear() {
        enabled = false
        durationMs = 0L
        positionMs = 0L
        sampledAtElapsedMs = 0L
        speed = 0f
        playbackActive = false
        progressPathKey = ""
    }

    fun isActive(): Boolean = enabled

    /** Convenience wrapper used by tests: draws in the capsule view's own coordinate space. */
    fun draw(view: View, canvas: Canvas) {
        val radius = if (view is MiniPlayerView) view.capsuleCornerRadius() else view.height / 2f
        draw(
            canvas = canvas,
            width = view.width,
            height = view.height,
            capsuleRadius = radius,
            density = view.resources.displayMetrics.density,
            scheduleView = view
        )
    }

    /**
     * Draws around a capsule whose top-left is the current canvas origin. The caller
     * ([CapsuleEdgeOverlayView]) owns a larger canvas so the outer glow is not clipped to the
     * capsule's own view bounds.
     */
    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        capsuleRadius: Float,
        density: Float,
        scheduleView: View,
        alphaMultiplier: Float = 1f
    ) {
        if (!enabled) return
        if (width <= 0 || height <= 0) return
        val alphaFactor = alphaMultiplier.coerceIn(0f, 1f)
        if (alphaFactor <= 0.001f) return
        val fraction = currentFraction() ?: return
        // 细亮线 + 外层柔光带:HMC 胶囊本身没有超级岛的原生描边,直接用粗线会变成「一圈」,
        // 这里用多层贴合边缘的细线叠出光效线,轨道只留非常淡的底。
        val lineWidth = (min(width, height) * 0.04f)
            .coerceAtLeast(1.8f * density)
            .coerceAtMost(3.4f * density)
        // 光效线整条画在胶囊材质外侧:路径中心贴着材质外沿再向外扩,再用 clipOutPath 把材质
        // 内部排除,避免看起来像给胶囊描了一圈边。
        val expansion = lineWidth * 0.6f
        val left = -expansion
        val top = -expansion
        val right = width + expansion
        val bottom = height + expansion
        val cornerRadius = capsuleRadius.coerceIn(0f, min(width, height) / 2f)
        val radius = cornerRadius + expansion
        updateTrackPath(left, top, right, bottom, radius)

        materialPath.reset()
        materialPath.addRoundRect(
            0f,
            0f,
            width.toFloat(),
            height.toFloat(),
            cornerRadius.coerceAtLeast(0f),
            cornerRadius.coerceAtLeast(0f),
            Path.Direction.CW
        )

        val palette = paletteForCurrentConfig()
        trackPaint.strokeWidth = lineWidth * 0.45f
        trackPaint.color = palette.track
        trackPaint.alpha = (Color.alpha(palette.track) * 0.45f * alphaFactor)
            .roundToInt().coerceIn(0, 255)
        updateProgressPaint(left, right, palette.progress)

        val clipSave = canvas.save()
        // Robolectric 的软件 Canvas 可能没有 clipOutPath;实机 API 33+ 硬件画布可用。
        runCatching { canvas.clipOutPath(materialPath) }
        try {
            if (fraction <= 0f) {
                canvas.drawPath(trackPath, trackPaint)
                maybeScheduleFrame(scheduleView)
                return
            }
            // 轨道保留很淡的轮廓(只在材质外沿之外)。
            canvas.drawPath(trackPath, trackPaint)
            if (fraction >= 1f) {
                drawGlowLine(canvas, trackPath, lineWidth, palette.progress, alphaFactor)
            } else {
                updateProgressPath(fraction)
                drawGlowLine(canvas, progressPath, lineWidth, palette.progress, alphaFactor)
            }
            maybeScheduleFrame(scheduleView)
        } finally {
            canvas.restoreToCount(clipSave)
        }
    }

    private fun drawGlowLine(
        canvas: Canvas,
        path: Path,
        lineWidth: Float,
        colors: IntArray,
        alphaFactor: Float = 1f
    ) {
        val shader = progressPaint.shader
        val color = progressPaint.color
        // 由外到内多层描边叠出柔光边缘(不依赖硬件的 BlurMaskFilter)。
        glowPaint.shader = shader
        glowPaint.color = color
        val layers = GLOW_LAYERS
        for ((index, layer) in layers.withIndex()) {
            glowPaint.strokeWidth = lineWidth * layer.first
            glowPaint.alpha = (layer.second * alphaFactor).roundToInt().coerceIn(0, 255)
            canvas.drawPath(path, glowPaint)
        }
        corePaint.shader = shader
        corePaint.color = color
        corePaint.alpha = (PROGRESS_ALPHA * alphaFactor).roundToInt().coerceIn(0, 255)
        corePaint.strokeWidth = lineWidth
        canvas.drawPath(path, corePaint)

        val first = colors.firstOrNull() ?: DEFAULT_PROGRESS_COLOR
        hotCorePaint.shader = null
        hotCorePaint.color = lighten(first, 0.62f)
        hotCorePaint.alpha = (200 * alphaFactor).roundToInt().coerceIn(0, 255)
        hotCorePaint.strokeWidth = lineWidth * 0.32f
        canvas.drawPath(path, hotCorePaint)
    }

    private fun lighten(color: Int, amount: Float): Int {
        val r = (Color.red(color) + (255 - Color.red(color)) * amount).roundToInt()
        val g = (Color.green(color) + (255 - Color.green(color)) * amount).roundToInt()
        val b = (Color.blue(color) + (255 - Color.blue(color)) * amount).roundToInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }

    private fun maybeScheduleFrame(view: View) {
        if (!view.isAttachedToWindow) return
        if (!playbackActive || speed <= 0f) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextInvalidateAtElapsedMs) return
        // 进度条 30fps 足够顺滑;避免每帧重绘整个玻璃胶囊把 SystemUI 主线程拖慢。
        nextInvalidateAtElapsedMs = now + 33L
        view.postDelayed({
            if (view.isAttachedToWindow) view.invalidate()
        }, 33L)
    }

    private fun currentFraction(): Float? {
        if (durationMs <= 0L) return null
        val elapsed = if (playbackActive && speed > 0f && sampledAtElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - sampledAtElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val projected = positionMs + (elapsed * speed).toLong()
        return (projected.toFloat() / durationMs).coerceIn(0f, 1f)
    }

    private fun paletteForCurrentConfig(): Palette {
        val custom = customColorArgb
        if (custom != null) {
            val first = custom or 0xFF000000.toInt()
            val progress = if (gradient) {
                intArrayOf(first, shiftHue(first, 34f))
            } else {
                intArrayOf(first)
            }
            return Palette(
                progress = progress,
                track = (first and 0x00FFFFFF) or (COVER_TRACK_ALPHA shl 24)
            )
        }
        val base = if (coverColor) currentPalette else null
        if (base == null) {
            return Palette(
                progress = intArrayOf(DEFAULT_PROGRESS_COLOR),
                track = DEFAULT_TRACK_COLOR
            )
        }
        if (!gradient && base.progress.size > 1) {
            return Palette(intArrayOf(base.progress[0]), base.track)
        }
        if (gradient && base.progress.size == 1) {
            return Palette(
                intArrayOf(base.progress[0], shiftHue(base.progress[0], 34f)),
                base.track
            )
        }
        return base
    }

    private var cachedArtworkKey = ""
    private var currentPalette: Palette? = null

    private fun resolvePalette(artworkJpeg: ByteArray, artworkKey: String) {
        if (!coverColor) {
            cachedArtworkKey = ""
            currentPalette = null
            return
        }
        if (artworkJpeg.isEmpty()) {
            cachedArtworkKey = ""
            currentPalette = null
            return
        }
        val key = artworkKey.ifEmpty { "bytes:${artworkJpeg.size}" }
        if (key == cachedArtworkKey && currentPalette != null) return
        cachedArtworkKey = key
        paletteCache[key]?.let {
            currentPalette = it
            return
        }
        val extracted = runCatching { extractPalette(artworkJpeg) }.getOrNull() ?: return
        if (paletteCache.size >= MAX_CACHED_ARTWORK) paletteCache.clear()
        paletteCache[key] = extracted
        currentPalette = extracted
    }

    private fun extractPalette(bytes: ByteArray): Palette? {
        val options = BitmapFactory.Options().apply { inSampleSize = 8 }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val bins = 12
        val sumR = FloatArray(bins)
        val sumG = FloatArray(bins)
        val sumB = FloatArray(bins)
        val weight = FloatArray(bins)
        val stepX = max(1, bitmap.width / 48)
        val stepY = max(1, bitmap.height / 48)
        val hsv = FloatArray(3)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if ((pixel ushr 24) > 16) {
                    Color.colorToHSV(pixel, hsv)
                    if (hsv[2] > 0.12f) {
                        val w = 0.15f + hsv[1] * hsv[2] + hsv[2] * 0.35f
                        if (hsv[1] > 0.12f) {
                            val bin = (hsv[0] / 30f).toInt().coerceIn(0, bins - 1)
                            sumR[bin] += Color.red(pixel) * w
                            sumG[bin] += Color.green(pixel) * w
                            sumB[bin] += Color.blue(pixel) * w
                            weight[bin] += w
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }
        val ranked = (0 until bins)
            .filter { weight[it] > 0.01f }
            .sortedByDescending { weight[it] }
        bitmap.recycle()
        if (ranked.isEmpty()) return null
        val colors = ArrayList<Int>(2)
        for (bin in ranked) {
            val w = weight[bin]
            val r = (sumR[bin] / w).roundToInt().coerceIn(0, 255)
            val g = (sumG[bin] / w).roundToInt().coerceIn(0, 255)
            val b = (sumB[bin] / w).roundToInt().coerceIn(0, 255)
            val color = vividColor(r, g, b)
            if (colors.isEmpty()) {
                colors += color
            } else if (hueDistance(colors[0], color) >= 45f) {
                colors += color
                break
            }
        }
        if (colors.isEmpty()) return null
        val first = colors[0]
        val progress = if (colors.size > 1) {
            intArrayOf(first, colors[1])
        } else {
            intArrayOf(first, shiftHue(first, 34f))
        }
        return Palette(
            progress = progress,
            track = (first and 0x00FFFFFF) or (COVER_TRACK_ALPHA shl 24)
        )
    }

    private fun vividColor(r: Int, g: Int, b: Int): Int {
        val hsv = FloatArray(3)
        Color.RGBToHSV(r, g, b, hsv)
        hsv[1] = hsv[1].coerceAtLeast(0.45f).coerceAtMost(0.92f)
        hsv[2] = hsv[2].coerceAtLeast(0.76f).coerceAtMost(1f)
        return Color.HSVToColor(hsv)
    }

    private fun hueDistance(first: Int, second: Int): Float {
        val a = FloatArray(3)
        val b = FloatArray(3)
        Color.colorToHSV(first, a)
        Color.colorToHSV(second, b)
        val diff = abs(a[0] - b[0])
        return if (diff > 180f) 360f - diff else diff
    }

    private fun shiftHue(color: Int, degrees: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[0] = (hsv[0] + degrees) % 360f
        hsv[1] = max(hsv[1], 0.5f)
        hsv[2] = max(hsv[2], 0.8f)
        return Color.HSVToColor(hsv)
    }

    private fun updateTrackPath(left: Float, top: Float, right: Float, bottom: Float, radius: Float) {
        val key = "$left|$top|$right|$bottom|$radius"
        if (key == geometryKey) return
        geometryKey = key
        trackPath.reset()
        val centerX = (left + right) / 2f
        trackPath.moveTo(centerX, top)
        trackPath.lineTo(right - radius, top)
        arc.set(right - radius * 2f, top, right, top + radius * 2f)
        trackPath.arcTo(arc, -90f, 90f, false)
        trackPath.lineTo(right, bottom - radius)
        arc.set(right - radius * 2f, bottom - radius * 2f, right, bottom)
        trackPath.arcTo(arc, 0f, 90f, false)
        trackPath.lineTo(left + radius, bottom)
        arc.set(left, bottom - radius * 2f, left + radius * 2f, bottom)
        trackPath.arcTo(arc, 90f, 90f, false)
        trackPath.lineTo(left, top + radius)
        arc.set(left, top, left + radius * 2f, top + radius * 2f)
        trackPath.arcTo(arc, 180f, 90f, false)
        trackPath.close()
        bounds.set(left, top, right, bottom)
        pathMeasure.setPath(trackPath, false)
        trackLength = pathMeasure.length
        progressPathKey = ""
        progressPath.reset()
        progressShader = null
        shaderKey = ""
    }

    private fun updateProgressPath(fraction: Float) {
        val key = "$geometryKey|$fraction|$style"
        if (key == progressPathKey) return
        progressPathKey = key
        progressPath.reset()
        if (trackLength <= 0f) return
        when (style) {
            ISLAND_PROGRESS_STYLE_LEFT_BIDIRECTIONAL -> {
                appendBidirectionalSegment(0.75f, fraction)
            }

            ISLAND_PROGRESS_STYLE_TOP_BIDIRECTIONAL -> {
                appendBidirectionalSegment(0f, fraction)
            }

            ISLAND_PROGRESS_STYLE_BOTTOM_BIDIRECTIONAL -> {
                appendBidirectionalSegment(0.5f, fraction)
            }

            else -> {
                val startFraction = when (style) {
                    ISLAND_PROGRESS_STYLE_RIGHT_CLOCKWISE -> 0.25f
                    ISLAND_PROGRESS_STYLE_BOTTOM_CLOCKWISE -> 0.5f
                    ISLAND_PROGRESS_STYLE_LEFT_CLOCKWISE -> 0.75f
                    else -> 0f
                }
                appendWrappedSegment(trackLength * startFraction, trackLength * fraction)
            }
        }
    }

    private fun appendBidirectionalSegment(startFraction: Float, fraction: Float) {
        val branchLength = trackLength * 0.5f * fraction
        appendWrappedSegment(
            startDistance = trackLength * startFraction - branchLength,
            segmentLength = branchLength * 2f
        )
    }

    private fun appendWrappedSegment(startDistance: Float, segmentLength: Float) {
        if (trackLength <= 0f || segmentLength <= 0f) return
        val normalizedStart = ((startDistance % trackLength) + trackLength) % trackLength
        val clampedLength = segmentLength.coerceAtMost(trackLength)
        val endDistance = normalizedStart + clampedLength
        if (endDistance <= trackLength) {
            pathMeasure.getSegment(normalizedStart, endDistance, progressPath, true)
        } else {
            val hasFirst = pathMeasure.getSegment(normalizedStart, trackLength, progressPath, true)
            pathMeasure.getSegment(0f, endDistance - trackLength, progressPath, !hasFirst)
        }
    }

    private fun updateProgressPaint(left: Float, right: Float, colors: IntArray) {
        val first = colors.firstOrNull() ?: DEFAULT_PROGRESS_COLOR
        if (colors.size == 1 || colors.all { it == first } || right <= left) {
            progressPaint.shader = null
            progressPaint.color = first
            return
        }
        val key = "$left|$right|${colors.joinToString(",")}"
        if (key != shaderKey || progressShader == null) {
            progressShader = LinearGradient(
                left,
                0f,
                right,
                0f,
                colors,
                null,
                Shader.TileMode.CLAMP
            )
            shaderKey = key
        }
        progressPaint.color = Color.WHITE
        progressPaint.shader = progressShader
    }

    /** 外层柔光到内层亮线的宽度倍数与透明度(由外向内叠出光效线)。 */
    private val GLOW_LAYERS = arrayOf(
        4.4f to 18,
        3.2f to 28,
        2.2f to 46,
        1.5f to 74,
        1.05f to 118
    )
}
