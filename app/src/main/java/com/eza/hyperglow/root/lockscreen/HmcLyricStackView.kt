package com.eza.hyperglow.root.lockscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.view.Choreographer
import android.view.View
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.auxShowsReading
import com.eza.hyperglow.customization.auxShowsTranslation
import com.eza.hyperglow.root.aod.AodCanvasSpectrum
import com.eza.hyperglow.root.aod.AodCanvasVerticalAlignment
import com.eza.hyperglow.root.aod.AodLyricCanvasView
import com.eza.hyperglow.root.aod.AodResolvedPalette
import com.eza.hyperglow.root.aod.resolveAodPalette
import com.eza.hyperglow.root.aod.toAodCanvasContent
import com.eza.hyperglow.root.projection.LyricSnapshot
import com.eza.hyperglow.root.projection.LyricSurfaceKind
import com.eza.hyperglow.root.projection.LyricWord
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * AMLL-style multi-line lock-screen lyrics: previous lines above, the active line at the
 * anchor, the next line below, all sliding through one spring.
 *
 * This is the look HyperMusicCover's `LyricView` has, drawn against HyperGlow's existing
 * `LyricSnapshot` instead of that module's `LockLyrics`. The projection wire only carries the
 * active line and the next one, so previous lines are kept here as history (three at most).
 * That means the first lines of a track start with an empty stack; no wire change is needed.
 *
 * The active line is filled left-to-right by position; the others are dim and slightly
 * smaller. Translation/romanisation come from the profile's auxiliary mode. HDR, background
 * vocals and the duet companion line are not drawn here (the canvas renderer still owns
 * those on the AOD side).
 */
internal class HmcLyricStackView(context: Context) : View(context) {

    private data class StackLine(
        val text: String,
        val translated: String,
        val romanized: String,
        val startMs: Long,
        val endMs: Long,
        val alignedRight: Boolean,
        val words: List<LyricWord>,
    )

    private val density = resources.displayMetrics.density
    private val history = ArrayDeque<StackLine>()
    private var active: StackLine? = null
    private var next: StackLine? = null

    private var profile: CompiledSurfaceProfile? = null
    private var palette: AodResolvedPalette = resolveAodPalette(emptyMap())
    private var coverArtworkKey = ""
    private var coverPalette: AodResolvedPalette? = null
    private var baseSp = 24f
    private var showTranslation = true
    private var showRoma = false

    private var trackGeneration = 0L
    private var positionMs = 0L
    private var sampledAtElapsedMs = 0L
    private var speed = 0f
    private var playing = false

    private var scrollOffset = 0f
    private var framePosted = false

    /**
     * The active line is rendered by the real canvas instead of the stack's simplified text
     * painter: font/size/weight, brightness, alignment, overflow, per-word progress, word
     * effects, auxiliary text (size/auto/bright/karaoke), duet lines and the interlude
     * countdown all come from the same code path as the single-line card. The stack keeps
     * ownership of line layout, history and scrolling.
     *
     * Lazy: a lockscreen in original-lyrics mode never draws the stack, so it must not pay
     * for a second canvas (paints + caches) or its layout work while the screen dozes.
     */
    private var activeCanvasView: AodLyricCanvasView? = null
    private val activeCanvas: AodLyricCanvasView
        get() = activeCanvasView ?: AodLyricCanvasView(
            context,
            surfaceKind = LyricSurfaceKind.LOCKSCREEN
        ).apply {
            setVerticalAlignment(AodCanvasVerticalAlignment.TOP)
        }.also { activeCanvasView = it }
    private var activeLineKey = ""
    private var activeCanvasHeight = 0f
    private var activeCanvasTop = 0f
    private var activeCanvasWidth = 0
    /**
     * 多行栈只在真正绘制时把快照喂给当前行画布。原先在 setSnapshot 里直接重建画布
     * 布局:息屏时锁屏宿主已经不可见,这批 StaticLayout/单词效果工作仍然每帧执行,
     * 和 AOD 画布抢主线程,表现为息屏歌词断断续续。
     */
    private var pendingActiveSnapshot: LyricSnapshot? = null
    private var pendingActiveProfile: CompiledSurfaceProfile? = null

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.LEFT
    }
    private val auxPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.LEFT
    }
    private val glowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.LEFT
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            framePosted = false
            if (!isAttachedToWindow) return
            scrollOffset *= SCROLL_DECAY
            if (abs(scrollOffset) < 0.5f) scrollOffset = 0f
            invalidate()
            if (playing || scrollOffset != 0f) scheduleFrame()
        }
    }

    init {
        isClickable = false
        isLongClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    /** Called from the lock-screen controller on the main thread. */
    fun setSnapshot(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        this.profile = profile
        palette = resolveAodPalette(profile.palette)
        baseSp = baseSpFor(profile)
        if (profile.palette.isEmpty()) {
            if (snapshot.artworkKey != coverArtworkKey) {
                coverArtworkKey = snapshot.artworkKey
                coverPalette = paletteFromArtwork(snapshot.artworkJpeg)
            }
            coverPalette?.let { palette = it }
        }
        showTranslation = auxShowsTranslation(profile.secondaryMode)
        showRoma = auxShowsReading(profile.secondaryMode)

        if (snapshot.trackGeneration != trackGeneration) {
            trackGeneration = snapshot.trackGeneration
            history.clear()
            active = null
            next = null
            scrollOffset = 0f
        }

        positionMs = snapshot.positionMs
        sampledAtElapsedMs = snapshot.sampledAtElapsedMs
        speed = snapshot.speed
        playing = snapshot.playbackActive && speed > 0f

        if (snapshot.original.isBlank()) {
            active = null
            next = null
            pendingActiveSnapshot = null
            pendingActiveProfile = null
            invalidate()
            return
        }

        val incoming = StackLine(
            text = snapshot.original,
            translated = snapshot.translated,
            romanized = snapshot.romanized,
            startMs = snapshot.lineStartMs,
            endMs = snapshot.lineEndMs,
            alignedRight = snapshot.alignedRight,
            words = snapshot.words,
        )
        val current = active
        if (current == null) {
            active = incoming
        } else if (current.startMs != incoming.startMs || current.text != incoming.text) {
            val oldIndex = history.size
            if (incoming.startMs + SEEK_BACK_TOLERANCE_MS < current.startMs) {
                // A backward seek: the history above the new line is from another part of the
                // song, and carrying it would show wrong lines until it scrolls out.
                history.clear()
            } else {
                history.addLast(current)
                // Offset is computed before trimming: the oldest line falls outside the drawn
                // window anyway, and using the pre-trim index keeps the slide continuous on
                // every line change once history is full.
                val newIndex = history.size
                scrollOffset += (newIndex - oldIndex) * slotHeight()
                while (history.size > MAX_HISTORY) history.removeFirst()
            }
            active = incoming
        } else {
            // Same line: refresh its timing/words (translation can arrive late).
            active = incoming
        }
        next = snapshot.nextLine.takeIf { it.isNotBlank() }?.let {
            StackLine(
                text = it,
                translated = snapshot.nextLineTranslated,
                romanized = snapshot.nextLineRomanized,
                startMs = 0L,
                endMs = 0L,
                alignedRight = false,
                words = emptyList(),
            )
        }
        pendingActiveSnapshot = snapshot
        pendingActiveProfile = profile
        invalidate()
        scheduleFrame()
    }

    /** Stops the frame loop; the next setSnapshot() starts it again. */
    fun stop() {
        playing = false
        pendingActiveSnapshot = null
        pendingActiveProfile = null
        activeCanvasView?.stop()
        if (framePosted) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            framePosted = false
        }
    }

    /**
     * Feed the active line to the shared canvas renderer. The stack changes lines by
     * scrolling its own slot list, so the canvas's own cross-line transition is suppressed
     * on a line change (otherwise the same change animates twice).
     */
    private fun updateActiveCanvas(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        val lineKey = "${snapshot.lineStartMs}:${snapshot.original}"
        if (lineKey != activeLineKey) {
            activeLineKey = lineKey
            activeCanvas.stop()
        }
        val content = snapshot.toAodCanvasContent(profile, duet = true).copy(
            metadataVisible = false,
            artworkVisible = false,
            spectrum = AodCanvasSpectrum(),
            nextLine = "",
            nextLineRomanized = "",
            nextLineTranslated = "",
            secondaryNextLine = false,
            nextLineAux = false,
            showNextLine = false
        )
        activeCanvas.setContent(content)
        activeCanvas.setPlaybackActive(snapshot.playbackActive)
        activeCanvasHeight = 0f
    }

    /**
     * Lay the canvas out for [width] and read back the content block it will draw. The first
     * run gives it a generous height so the canvas can build its rows; the second run sizes
     * the view to the measured content height, which is what the stack uses as the active
     * slot height.
     */
    private fun layoutActiveCanvas(width: Int) {
        if (width <= 0 || height <= 0) return
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val probeHeight = height.coerceAtLeast(1)
        activeCanvas.measure(
            widthSpec,
            View.MeasureSpec.makeMeasureSpec(probeHeight, View.MeasureSpec.AT_MOST)
        )
        activeCanvas.layout(0, 0, width, probeHeight)
        val measured = activeCanvas.contentBoundsHeightPx()
        if (measured <= 0f) {
            activeCanvasHeight = 0f
            activeCanvasWidth = width
            return
        }
        val slot = measured.toInt().coerceAtLeast(1)
        activeCanvas.measure(
            widthSpec,
            View.MeasureSpec.makeMeasureSpec(slot, View.MeasureSpec.EXACTLY)
        )
        activeCanvas.layout(0, 0, width, slot)
        activeCanvasHeight = activeCanvas.contentBoundsHeightPx()
            .takeIf { it > 0f } ?: measured
        activeCanvasTop = activeCanvas.contentBoundsTopPx()
        activeCanvasWidth = width
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    private fun scheduleFrame() {
        if (framePosted || !isAttachedToWindow) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onDraw(canvas: Canvas) {
        // 息屏由 AOD 画布接管:锁屏宿主即使还挂着也不能在这里重建当前行画布,否则
        // StaticLayout/单词效果会和 AOD 绘制抢主线程,息屏歌词表现为断断续续。
        if (com.eza.hyperglow.hmc.MiniPlayerScene.aodActive) return
        val current = active ?: return
        val rows = ArrayList<StackLine>(history.size + 2)
        rows.addAll(history)
        val activeIndex = rows.size
        rows.add(current)
        next?.let { rows.add(it) }
        if (rows.isEmpty()) return

        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val pendingSnapshot = pendingActiveSnapshot
        val pendingProfile = pendingActiveProfile
        if (pendingSnapshot != null && pendingProfile != null) {
            pendingActiveSnapshot = null
            pendingActiveProfile = null
            updateActiveCanvas(pendingSnapshot, pendingProfile)
        }
        if (contentWidth != activeCanvasWidth || activeCanvasHeight <= 0f) {
            layoutActiveCanvas(contentWidth)
        }
        val slot = max(slotHeight(), activeCanvasHeight).coerceAtLeast(1f)
        val anchor = height * ANCHOR
        val now = SystemClock.elapsedRealtime()
        val position = currentPosition(now)

        for (index in rows.indices) {
            val line = rows[index]
            val distance = abs(index - activeIndex)
            if (distance > MAX_DRAWN_DISTANCE) continue
            val centerY = anchor + (index - activeIndex) * slot + scrollOffset
            if (centerY < -slot || centerY > height + slot) continue
            val scale = 1f - min(distance, 3) * INACTIVE_SCALE_STEP
            val alpha = (1f - distance * INACTIVE_ALPHA_STEP).coerceIn(0f, 1f)
            if (index == activeIndex && activeCanvasHeight > 0f) {
                drawActiveCanvas(canvas, centerY)
            } else {
                drawLine(canvas, line, centerY, scale, alpha, index == activeIndex, position)
            }
        }
    }

    /** Draw the active line through the shared canvas renderer (all effects included). */
    private fun drawActiveCanvas(canvas: Canvas, centerY: Float) {
        val contentHeight = activeCanvasHeight
        if (contentHeight <= 0f) return
        canvas.save()
        canvas.translate(
            paddingLeft.toFloat(),
            centerY - contentHeight / 2f - activeCanvasTop
        )
        activeCanvas.draw(canvas)
        canvas.restore()
    }

    private fun drawLine(
        canvas: Canvas,
        line: StackLine,
        centerY: Float,
        scale: Float,
        alpha: Float,
        isActive: Boolean,
        position: Long,
    ) {
        val baseSize = baseSp * density * scale
        textPaint.textSize = baseSize
        textPaint.textScaleX = 1f
        textPaint.typeface = if (isActive) {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        } else {
            Typeface.create("sans-serif", Typeface.NORMAL)
        }
        // A soft shadow keeps the line readable over a bright wallpaper. Without it the dim
        // unsung colour and the inactive lines vanished into pale covers (user, 2026-11-23).
        textPaint.setShadowLayer(
            SHADOW_RADIUS_DP * density,
            0f,
            SHADOW_DY_DP * density,
            Color.argb(160, 0, 0, 0)
        )

        val maxWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val measured = textPaint.measureText(line.text)
        if (measured > maxWidth) textPaint.textScaleX = maxWidth / measured
        val textWidth = textPaint.measureText(line.text)
        val left = when {
            line.alignedRight -> width - paddingRight - textWidth
            else -> (width - textWidth) / 2f
        }
        val baseline = centerY + baseSize * 0.35f

        // The active line starts as a readable dim sung colour, then the sweep lights it; the
        // surrounding lines stay well behind it so the stack reads as one focus line.
        val baseColor = if (isActive) palette.sungText else palette.nextLineText
        textPaint.color = withAlpha(
            baseColor,
            alpha * if (isActive) UNSUNG_ALPHA else INACTIVE_TEXT_ALPHA
        )
        canvas.drawText(line.text, left, baseline, textPaint)

        if (isActive) {
            val progress = lineProgress(line, position)
            if (progress > 0f) {
                if (profile?.glow == "On") {
                    glowPaint.textSize = baseSize
                    glowPaint.textScaleX = textPaint.textScaleX
                    glowPaint.typeface = textPaint.typeface
                    glowPaint.color = withAlpha(palette.glow, alpha * GLOW_ALPHA)
                    glowPaint.setShadowLayer(GLOW_RADIUS_DP * density, 0f, 0f, palette.glow)
                    canvas.drawText(line.text, left, baseline, glowPaint)
                    glowPaint.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                }
                val wordTimed = line.words.isNotEmpty() &&
                    line.words.all { it.sourceStart >= 0 && it.sourceEnd > it.sourceStart }
                if (wordTimed) {
                    drawWordFill(canvas, line, left, baseline, baseSize, alpha, position)
                } else {
                    val clipRight = left + textWidth * progress
                    canvas.save()
                    canvas.clipRect(
                        left - 2f,
                        baseline - baseSize * 1.2f,
                        clipRight,
                        baseline + baseSize * 0.5f
                    )
                    textPaint.color = withAlpha(palette.sungText, alpha)
                    canvas.drawText(line.text, left, baseline, textPaint)
                    canvas.restore()
                }
            }
        }

        drawAux(canvas, line, left, baseline, baseSize, alpha, isActive)
    }

    /**
     * Per-word fill for word-timed sources. The line is drawn whole under a clip per word so
     * kerning and punctuation stay where the text layout put them; the clip is the word's
     * character range scaled by its own progress.
     */
    private fun drawWordFill(
        canvas: Canvas,
        line: StackLine,
        left: Float,
        baseline: Float,
        baseSize: Float,
        alpha: Float,
        position: Long,
    ) {
        val text = line.text
        val scaleX = textPaint.textScaleX
        textPaint.color = withAlpha(palette.sungText, alpha)
        for (word in line.words) {
            val start = word.sourceStart.coerceIn(0, text.length)
            val end = word.sourceEnd.coerceIn(start, text.length)
            if (end <= start) continue
            val progress = if (word.endMs <= word.startMs) {
                if (position >= word.startMs) 1f else 0f
            } else {
                ((position - word.startMs).toFloat() / (word.endMs - word.startMs))
                    .coerceIn(0f, 1f)
            }
            if (progress <= 0f) continue
            val wordLeft = left + textPaint.measureText(text.substring(0, start)) * scaleX
            val wordRight = left + textPaint.measureText(text.substring(0, end)) * scaleX
            val clipRight = wordLeft + (wordRight - wordLeft) * progress
            canvas.save()
            canvas.clipRect(
                wordLeft - 1f,
                baseline - baseSize * 1.2f,
                clipRight,
                baseline + baseSize * 0.5f
            )
            canvas.drawText(text, left, baseline, textPaint)
            canvas.restore()
        }
    }

    private fun drawAux(
        canvas: Canvas,
        line: StackLine,
        left: Float,
        baseline: Float,
        baseSize: Float,
        alpha: Float,
        isActive: Boolean,
    ) {
        if (!isActive) return
        val auxSize = baseSize * AUX_FRACTION
        auxPaint.textSize = auxSize
        auxPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        auxPaint.textScaleX = 1f
        auxPaint.setShadowLayer(
            SHADOW_RADIUS_DP * density,
            0f,
            SHADOW_DY_DP * density,
            Color.argb(160, 0, 0, 0)
        )
        var y = baseline + auxSize * 1.15f
        val auxAlpha = alpha * if (isActive) 0.9f else 0.6f
        if (showRoma && line.romanized.isNotBlank()) {
            auxPaint.color = withAlpha(palette.secondaryText, auxAlpha)
            val w = auxPaint.measureText(line.romanized)
            val x = when {
                line.alignedRight -> width - paddingRight - w
                else -> (width - w) / 2f
            }
            canvas.drawText(line.romanized, x, y, auxPaint)
            y += auxSize * 1.1f
        }
        if (showTranslation && line.translated.isNotBlank()) {
            auxPaint.color = withAlpha(palette.secondaryText, auxAlpha)
            val w = auxPaint.measureText(line.translated)
            val x = when {
                line.alignedRight -> width - paddingRight - w
                else -> (width - w) / 2f
            }
            canvas.drawText(line.translated, x, y, auxPaint)
        }
    }

    /**
     * The cover looked at the way HyperMusicCover's LyricPalette looks at it: one hue from the
     * artwork, low chroma, a light tone for the sung line and a dimmer one for the rest.
     */
    private fun paletteFromArtwork(bytes: ByteArray): AodResolvedPalette? {
        if (bytes.isEmpty()) return null
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = 4 }
            )
        }.getOrNull() ?: return null
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        val stepX = (bitmap.width / 12).coerceAtLeast(1)
        val stepY = (bitmap.height / 12).coerceAtLeast(1)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val c = bitmap.getPixel(x, y)
                if ((c ushr 24) > 16) {
                    r += (c ushr 16) and 0xFF
                    g += (c ushr 8) and 0xFF
                    b += c and 0xFF
                    n++
                }
                x += stepX
            }
            y += stepY
        }
        if (n == 0) return null
        val hsv = FloatArray(3)
        Color.colorToHSV(Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt()), hsv)
        hsv[1] = (hsv[1] * 0.45f).coerceIn(0.12f, 0.42f)
        fun tone(value: Float): Int {
            val v = hsv.copyOf().also { it[2] = value }
            return Color.HSVToColor(v)
        }
        val lit = tone(0.90f)
        val dim = tone(0.72f)
        return AodResolvedPalette(
            secondaryText = tone(0.82f),
            metadataText = tone(0.74f),
            nextLineText = tone(0.74f),
            sungText = lit,
            unsungText = dim,
            glow = lit,
            accent = lit,
        )
    }

    private fun lineProgress(line: StackLine, position: Long): Float {
        if (line.endMs <= line.startMs) return if (position >= line.startMs) 1f else 0f
        return ((position - line.startMs).toFloat() / (line.endMs - line.startMs))
            .coerceIn(0f, 1f)
    }

    private fun currentPosition(now: Long): Long {
        if (!playing || speed <= 0f || sampledAtElapsedMs <= 0L) return positionMs
        return positionMs + ((now - sampledAtElapsedMs) * speed).toLong()
    }

    private fun slotHeight(): Float {
        val hasAux = showTranslation || showRoma
        val main = baseSp * density * 1.35f
        val aux = if (hasAux) baseSp * density * AUX_FRACTION * 1.15f * 2f else 0f
        return main + aux + SLOT_GAP_DP * density
    }

    private fun baseSpFor(profile: CompiledSurfaceProfile): Float = when (profile.textSize) {
        "small" -> 20f
        "large" -> 28f
        "xlarge" -> 32f
        "custom" -> 24f * (profile.textSizeCustom.coerceIn(50, 200) / 100f)
        else -> 24f
    }

    private fun withAlpha(color: Int, factor: Float): Int {
        val a = ((color ushr 24) and 0xFF) * factor.coerceIn(0f, 1f)
        return (a.toInt().coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
    }

    private companion object {
        const val MAX_HISTORY = 1
        const val MAX_DRAWN_DISTANCE = 3
        const val ANCHOR = 0.55f
        const val AUX_FRACTION = 0.55f
        const val SLOT_GAP_DP = 8f
        const val INACTIVE_SCALE_STEP = 0.03f
        const val INACTIVE_ALPHA_STEP = 0.20f
        const val UNSUNG_ALPHA = 0.55f
        const val INACTIVE_TEXT_ALPHA = 0.36f
        const val GLOW_ALPHA = 0.55f
        const val GLOW_RADIUS_DP = 7f
        const val SHADOW_RADIUS_DP = 6f
        const val SHADOW_DY_DP = 1.5f
        const val SCROLL_DECAY = 0.72f
        const val SEEK_BACK_TOLERANCE_MS = 1_000L
    }
}
