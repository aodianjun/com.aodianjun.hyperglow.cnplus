package com.eza.hyperglow.root.aod

internal fun splitContinuousFill(progress: Float, lineWidths: List<Float>): List<Float> {
    val totalWidth = lineWidths.sumOf { it.coerceAtLeast(0f).toDouble() }.toFloat()
    if (totalWidth <= 0f) return lineWidths.map { 0f }
    var precedingWidth = 0f
    return lineWidths.map { width ->
        val safeWidth = width.coerceAtLeast(0f)
        val local = continuousFillAt(progress, totalWidth, precedingWidth, safeWidth)
        precedingWidth += safeWidth
        local
    }
}

/**
 * 横向进度档的行进度解析(与 LyricGlowRenderer.fillMode 同源,纯函数可单测):
 * - "Left to right (main only)"(行级):按累计宽度把整块进度分摊到各行 —— 各行依次
 *   从左到右扫光(ARCHITECTURE「行级的从左到右近似」);
 * - "Left to right (whole block)"(整块兼容):所有可见行同时以同一进度 X 方向扫描。
 * 其余取值(旧词表/未知值)落入行级逐行推进,与上游归一一致。
 */
internal fun horizontalRowProgress(
    fillMode: String,
    eased: Float,
    lineWidths: List<Float>
): List<Float> =
    if (fillMode == LyricGlowRenderer.FILL_LEFT_TO_RIGHT_WHOLE_BLOCK) {
        lineWidths.map { eased }
    } else {
        splitContinuousFill(eased, lineWidths)
    }

/**
 * 整块扫光总进度:行级时间有效时用行区间;纯逐字源回退到全局首词→末词范围。
 */
internal fun unifiedBlockProgress(
    positionMs: Long,
    lineStartMs: Long,
    lineEndMs: Long,
    words: List<AodCanvasWord>
): Float {
    if (lineEndMs > lineStartMs) return blockProgressNormalized(positionMs, lineStartMs, lineEndMs)
    var startMs = Long.MAX_VALUE
    var endMs = Long.MIN_VALUE
    words.forEach { word ->
        if (word.startMs >= 0L && word.endMs > word.startMs) {
            if (word.startMs < startMs) startMs = word.startMs
            if (word.endMs > endMs) endMs = word.endMs
        }
    }
    if (startMs != Long.MAX_VALUE && endMs > startMs) {
        return blockProgressNormalized(positionMs, startMs, endMs)
    }
    return blockProgressNormalized(positionMs, lineStartMs, lineEndMs)
}

private fun blockProgressNormalized(positionMs: Long, startMs: Long, endMs: Long): Float =
    if (endMs <= startMs) {
        if (positionMs >= endMs) 1f else 0f
    } else {
        ((positionMs - startMs).toFloat() / (endMs - startMs)).coerceIn(0f, 1f)
    }

internal fun continuousFillAt(
    progress: Float,
    totalWidth: Float,
    precedingWidth: Float,
    width: Float
): Float = if (width <= 0f || totalWidth <= 0f) {
    0f
} else {
    ((progress.coerceIn(0f, 1f) * totalWidth - precedingWidth) / width).coerceIn(0f, 1f)
}

/**
 * 频谱内音乐进度条的归一化进度（0..1）：用采样位置 + 挂钟外推（与画布/预览同源），
 * 时长未知（<=0）时返回 null，调用方据此不绘制进度条。
 */
internal fun spectrumProgressFraction(
    positionMs: Long,
    durationMs: Long,
    sampledAtElapsedMs: Long,
    speed: Float,
    nowElapsedMs: Long
): Float? {
    if (durationMs <= 0L) return null
    val projected = projectedPositionMs(
        positionMs = positionMs.coerceAtLeast(0L),
        sampledAtElapsedMs = sampledAtElapsedMs,
        speed = speed.takeIf { it.isFinite() && it > 0f } ?: 0f,
        nowElapsedMs = nowElapsedMs
    )
    return (projected.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
}

/** 进度高亮的最低强度：频谱 opacity 调得很低（常见 40%）时进度指示仍清晰可辨。 */
internal const val SPECTRUM_PROGRESS_MIN_STRENGTH = 0.72f
/** 曲线样式已播段的高亮线宽（dp）及外发光线宽（dp）/透明度比例。 */
internal const val SPECTRUM_PROGRESS_LINE_DP = 2.5f
internal const val SPECTRUM_PROGRESS_LINE_GLOW_DP = 6f
internal const val SPECTRUM_PROGRESS_LINE_GLOW_ALPHA = 0.30f

/**
 * 曲线样式的平滑折线（Catmull-Rom 转三次贝塞尔）：曲线经过每个采样点，控制点取相邻
 * 两点割线切向的 1/6；比直角折线柔和，又不会像中点二次样条那样偏离峰值。
 * 实机 AodLyricCanvasView 与设置页预览共用同一份，保证所见即所得。
 */
internal fun buildSmoothCurvePath(
    count: Int,
    xAt: (Int) -> Float,
    yAt: (Int) -> Float,
    moveTo: (Float, Float) -> Unit,
    cubicTo: (Float, Float, Float, Float, Float, Float) -> Unit
) {
    if (count <= 0) return
    moveTo(xAt(0), yAt(0))
    if (count == 1) return
    for (i in 0 until count - 1) {
        val p0x = xAt((i - 1).coerceAtLeast(0))
        val p0y = yAt((i - 1).coerceAtLeast(0))
        val p1x = xAt(i)
        val p1y = yAt(i)
        val p2x = xAt(i + 1)
        val p2y = yAt(i + 1)
        val p3x = xAt((i + 2).coerceAtMost(count - 1))
        val p3y = yAt((i + 2).coerceAtMost(count - 1))
        cubicTo(
            p1x + (p2x - p0x) / 6f,
            p1y + (p2y - p0y) / 6f,
            p2x - (p3x - p1x) / 6f,
            p2y - (p3y - p1y) / 6f,
            p2x,
            p2y
        )
    }
}
