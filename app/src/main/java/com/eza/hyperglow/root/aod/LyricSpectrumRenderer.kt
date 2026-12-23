package com.eza.hyperglow.root.aod

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import com.eza.hyperglow.aod.SpectrumContract
import com.eza.hyperglow.aod.SpectrumFrame
import com.eza.hyperglow.aod.resampleSpectrumBands
import com.eza.hyperglow.customization.MAX_SPECTRUM_BARS
import com.eza.hyperglow.customization.MIN_SPECTRUM_BARS
import com.eza.hyperglow.customization.spectrumWidgetHeightDp
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 锁屏多行歌词栈的频谱绘制器。
 *
 * 与 [AodLyricCanvasView] 的频谱逻辑同源：rhythm 源按播放态合成确定性律动，capture/loopback
 * 消费外部帧并在过期后衰减；background=true 铺在歌词背后，false 占底部独立条带。
 * 多行栈自己负责绘制，因此复用同一套参数与配色，而不是把频谱配置清空。
 */
internal class LyricSpectrumRenderer(private val density: Float) {

    private var spec = AodCanvasSpectrum()
    private var palette = resolveAodPalette(emptyMap())
    private var playbackActive = false

    private var bands = FloatArray(0)
    private var frameActive = false
    private var frameReceivedAt = 0L
    private var display = FloatArray(0)
    private var peaks = FloatArray(0)

    private val spectrumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val spectrumPeakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val spectrumLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val spectrumPath = Path()
    private val spectrumBarRect = RectF()
    private var spectrumShader: Shader? = null
    private var spectrumShaderKey = ""

    fun setConfig(
        spectrum: AodCanvasSpectrum,
        palette: AodResolvedPalette,
        playbackActive: Boolean,
    ) {
        spec = spectrum
        this.palette = palette
        this.playbackActive = playbackActive
        val bars = spectrum.barCount.coerceIn(MIN_SPECTRUM_BARS, MAX_SPECTRUM_BARS)
        if (display.size != bars) {
            display = FloatArray(bars)
            peaks = FloatArray(bars)
        }
    }

    fun setPlaybackActive(active: Boolean) {
        playbackActive = active
    }

    fun setFrame(frame: SpectrumFrame) {
        bands = frame.bands.copyOf()
        frameActive = frame.active
        frameReceivedAt = SystemClock.elapsedRealtime()
    }

    fun clear() {
        bands = FloatArray(0)
        frameActive = false
        frameReceivedAt = SystemClock.elapsedRealtime()
    }

    fun isEnabled(): Boolean = spec.enabled

    fun isBackground(): Boolean = spec.background

    fun wantsLoopback(): Boolean = spec.enabled && spec.source == "loopback"

    /** 独立条带模式占用的高度；背景层不占高度。 */
    fun stripHeight(availableHeightPx: Float): Float {
        if (!spec.enabled || spec.background) return 0f
        if (availableHeightPx <= 0f) return 0f
        val desired = spectrumWidgetHeightDp(spec.heightPercent) * density
        return minOf(desired, availableHeightPx * 0.42f)
    }

    /** 是否还需要继续出帧：播放中的合成律动、新鲜帧，或柱体/峰值尚未衰减到零。 */
    fun needsFrames(): Boolean {
        if (!spec.enabled) return false
        val now = SystemClock.elapsedRealtime()
        val rhythmFallback = spec.source == "rhythm" ||
            spec.source == "loopback" && frameReceivedAt == 0L
        if (rhythmFallback) {
            if (playbackActive) return true
        } else if (frameActive && frameReceivedAt > 0L &&
            now - frameReceivedAt <= SpectrumContract.MAX_FRAME_AGE_MS
        ) {
            return true
        }
        for (value in display) if (value > 0.008f) return true
        for (value in peaks) if (value > 0.008f) return true
        return false
    }

    /**
     * 在 [left, top, right, bottom] 的歌词内容框内绘制频谱。背景层铺满整框；
     * 条带模式使用框底部的 [stripHeight] 高度。
     */
    fun draw(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        if (!spec.enabled) return
        val bars = display.size
        if (bars == 0) return
        val background = spec.background
        val frameHeight = (bottom - top).coerceAtLeast(1f)
        val strip = if (background) 0f else stripHeight(frameHeight)
        if (!background && strip <= 0f) return

        val now = SystemClock.elapsedRealtime()
        val age = if (frameReceivedAt == 0L) Long.MAX_VALUE else now - frameReceivedAt
        val captureSource = spec.source == "capture" || spec.source == "loopback"
        val freshCapture = captureSource &&
            frameActive && bands.isNotEmpty() &&
            age <= SpectrumContract.MAX_FRAME_AGE_MS
        // loopback 一帧都没收到时用合成律动兜底。
        val loopbackFallback = spec.source == "loopback" &&
            playbackActive && frameReceivedAt == 0L
        val target = when {
            spec.source == "rhythm" ->
                if (playbackActive) syntheticBands(bars) else null
            freshCapture -> resampleSpectrumBands(bands, bars)
            loopbackFallback -> syntheticBands(bars)
            else -> null
        }
        val gain = spec.sensitivity / 100f
        var maxDisplay = 0f
        for (index in 0 until bars) {
            val value = ((target?.get(index) ?: 0f) * gain).coerceIn(0f, 1f)
            val current = display[index]
            val next = if (value > current) {
                current + (value - current) * SPECTRUM_ATTACK
            } else {
                current + (value - current) * SPECTRUM_RELEASE
            }
            display[index] = next
            peaks[index] = maxOf(peaks[index] - SPECTRUM_PEAK_DECAY, next)
            if (next > maxDisplay) maxDisplay = next
        }
        if (maxDisplay < 0.004f) return

        val fade = when {
            spec.source == "rhythm" -> 1f
            freshCapture -> 1f
            loopbackFallback -> 1f
            age <= SpectrumContract.MAX_FRAME_AGE_MS -> 1f
            age <= SpectrumContract.MAX_FRAME_AGE_MS + SPECTRUM_FADE_MS.toLong() ->
                ((SpectrumContract.MAX_FRAME_AGE_MS + SPECTRUM_FADE_MS - age) /
                    SPECTRUM_FADE_MS).coerceIn(0f, 1f)
            else -> 0f
        }
        if (fade <= 0f) return

        val edgeInset = SPECTRUM_EDGE_INSET_DP * density
        val contentLeft = left + edgeInset
        val contentRight = right - edgeInset
        if (contentRight <= contentLeft) return
        val baseBottom = bottom - if (background) 2f * density else density
        val baseTop = if (background) {
            top + 2f * density
        } else {
            baseBottom - strip
        }
        val areaTop = baseTop + edgeInset
        val areaBottom = baseBottom - edgeInset
        val areaHeight = (areaBottom - areaTop).coerceAtLeast(1f)
        val width = contentRight - contentLeft
        val gap = (width * 0.35f / bars).coerceIn(1f * density, 3f * density)
        val barWidth = ((width - gap * (bars - 1)) / bars).coerceAtLeast(0.8f * density)
        val totalWidth = barWidth * bars + gap * (bars - 1)
        val startX = contentLeft + (width - totalWidth) / 2f

        val customColor = spec.customColor
            .takeIf { it.isNotBlank() }
            ?.let(::parseColorOrNull)
        val startColor = customColor ?: when (spec.color) {
            "primary" -> palette.sungText
            else -> palette.accent
        }
        val endColor = customColor ?: if (spec.color == "gradient") {
            palette.sungText
        } else {
            startColor
        }
        val shaderKey = "$startColor|$endColor|${areaBottom.roundToInt()}|${areaTop.roundToInt()}"
        if (shaderKey != spectrumShaderKey) {
            spectrumShader = LinearGradient(
                0f,
                areaBottom,
                0f,
                areaTop,
                startColor,
                endColor,
                Shader.TileMode.CLAMP
            )
            spectrumShaderKey = shaderKey
        }
        val alpha = (255f * (spec.opacity / 100f) * fade).roundToInt().coerceIn(0, 255)
        if (alpha == 0) return
        spectrumPaint.shader = spectrumShader
        spectrumPaint.alpha = alpha
        spectrumPeakPaint.shader = spectrumShader
        spectrumPeakPaint.alpha = (alpha * 0.55f).roundToInt().coerceIn(0, 255)
        val amplitudeFactor = if (background) 0.85f else 1f
        val yShift = frameHeight * (spec.yOffsetPercent.coerceIn(-50, 50) / 100f)
        canvas.save()
        try {
            canvas.clipRect(left, top, right, bottom)
            canvas.translate(0f, yShift)
            when (spec.style) {
                "mirror" -> {
                    val center = (areaTop + areaBottom) / 2f
                    spectrumLinePaint.shader = null
                    spectrumLinePaint.color = startColor
                    spectrumLinePaint.alpha = (alpha * 0.35f).roundToInt().coerceIn(0, 255)
                    spectrumLinePaint.strokeWidth = 1f * density
                    canvas.drawLine(contentLeft, center, contentRight, center, spectrumLinePaint)
                    for (index in 0 until bars) {
                        val half = (display[index].coerceIn(0f, 1f) *
                            areaHeight * 0.45f).coerceAtLeast(0.8f * density)
                        val x = startX + index * (barWidth + gap)
                        spectrumBarRect.set(x, center - half, x + barWidth, center + half)
                        canvas.drawRoundRect(
                            spectrumBarRect,
                            barWidth / 2f,
                            barWidth / 2f,
                            spectrumPaint
                        )
                    }
                }

                "line" -> {
                    spectrumPath.reset()
                    val step = if (bars <= 1) 0f else width / (bars - 1)
                    for (index in 0 until bars) {
                        val x = contentLeft + index * step
                        val y = areaBottom - display[index].coerceIn(0f, 1f) *
                            areaHeight * amplitudeFactor
                        if (index == 0) spectrumPath.moveTo(x, y) else spectrumPath.lineTo(x, y)
                    }
                    spectrumLinePaint.shader = spectrumShader
                    spectrumLinePaint.alpha = alpha
                    spectrumLinePaint.strokeWidth = 2f * density
                    canvas.drawPath(spectrumPath, spectrumLinePaint)
                }

                else -> {
                    for (index in 0 until bars) {
                        val value = display[index].coerceIn(0f, 1f)
                        val height = (value * areaHeight * amplitudeFactor)
                            .coerceAtLeast(1.2f * density)
                        val x = startX + index * (barWidth + gap)
                        spectrumBarRect.set(x, areaBottom - height, x + barWidth, areaBottom)
                        canvas.drawRoundRect(
                            spectrumBarRect,
                            barWidth / 2f,
                            barWidth / 2f,
                            spectrumPaint
                        )
                        val peak = (peaks[index] * areaHeight * amplitudeFactor)
                            .coerceIn(0f, areaHeight)
                        if (peak > 1f) {
                            canvas.drawRect(
                                x,
                                areaBottom - peak - density,
                                x + barWidth,
                                areaBottom - peak,
                                spectrumPeakPaint
                            )
                        }
                    }
                }
            }
        } finally {
            canvas.restore()
        }
    }

    /** 纯音乐律动：只用播放态做门控，不读音频；与画布端同公式。 */
    private fun syntheticBands(bars: Int): FloatArray {
        val time = SystemClock.elapsedRealtime() / 1000f
        val out = FloatArray(bars)
        val beat = 0.55f
        val pulse = exp(-((time % beat) / beat) * 5.5f)
        for (index in 0 until bars) {
            val phase = index * 0.55f
            val wave = 0.5f + 0.5f * sin(time * (1.3f + index * 0.04f) + phase)
            val lowBias = (1f - index.toFloat() / (bars * 1.4f)).coerceIn(0f, 1f)
            val noise = hashNoise(index, (time * 4f).toInt())
            out[index] = (0.08f + 0.50f * wave * lowBias + 0.32f * pulse +
                0.09f * noise).coerceIn(0f, 1f)
        }
        return out
    }

    private fun hashNoise(index: Int, tick: Int): Float {
        var value = index * 374761393 + tick * 668265263
        value = (value xor (value shr 13)) * 1274126177
        return ((value xor (value shr 16)) and 0xFFFF) / 65535f
    }

    private companion object {
        private const val SPECTRUM_ATTACK = 0.55f
        private const val SPECTRUM_RELEASE = 0.20f
        private const val SPECTRUM_PEAK_DECAY = 0.018f
        private const val SPECTRUM_FADE_MS = 500f
        private const val SPECTRUM_EDGE_INSET_DP = 6f
    }
}
