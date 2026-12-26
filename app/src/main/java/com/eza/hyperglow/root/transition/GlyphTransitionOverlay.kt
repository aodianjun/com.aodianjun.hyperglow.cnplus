package com.eza.hyperglow.root.transition

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import com.eza.hyperglow.root.HookLogger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Common handle for the travelling-line overlays owned by LinkageTransitionCoordinator. */
internal interface LinkageLineOverlay {
    fun start(): Boolean
    fun cancel()
}

/** Per-character active-line box in screen coordinates, used for reflow movement. */
internal data class LinkageGlyphOnScreen(
    val char: Char,
    val rect: TransitionRect
)

private data class GlyphCrop(
    val srcCrop: Rect,
    val dstCrop: Rect,
    val fromBox: RectF,
    val toBox: RectF
)

/**
 * Character-level reflow overlay: every glyph cell of the source line moves/scales to its
 * destination cell while the source rendering cross-fades into the destination rendering.
 * When lockscreen wrapping changes the row count the characters physically travel into the new
 * line arrangement instead of only cross-fading two whole-line bitmaps.
 */
internal class GlyphLineOverlay(
    private val host: ViewGroup,
    private val source: LinkageLineSnapshot,
    private var destination: LinkageLineSnapshot,
    private val sourceGlyphs: List<LinkageGlyphOnScreen>,
    private var targetGlyphs: List<LinkageGlyphOnScreen>,
    durationMs: Long,
    handoffDurationMs: Long = 0L,
    private val finishLayoutBlendEarlier: Boolean = false,
    private val wholeLineLayout: Boolean = false,
    private val captureSource: (() -> LinkageLineSnapshot?)? = null,
    private val captureTarget: (() -> LinkageLineSnapshot?)? = null,
    private val captureTargetGlyphs: (() -> List<LinkageGlyphOnScreen>?)? = null,
    private val onTravelComplete: (() -> Unit)? = null,
    private val onFirstDraw: (() -> Unit)? = null,
    private val onFinished: () -> Unit
) : LinkageLineOverlay {
    private var firstDrawNotified = false
    private val view = GlyphTransitionView(host.context)
    private var frameRunnable: Runnable? = null
    private var tickScheduler: View? = null
    private var highSurface: HighLayerLineSurface? = null
    private var usingHighSurface = false
    private val hostLoc = IntArray(2)
    private var finished = false
    private var started = false
    private var liveSourceBitmap: Bitmap = source.bitmap
    private var liveTargetBitmap: Bitmap = destination.bitmap
    private var ownsSourceBitmap = false
    private var ownsTargetBitmap = false
    private var loggedLiveRefresh = false
    private var loggedLayoutSkip = false
    private var liveRefreshCount = 0
    private var refreshSequence = 0L
    private var travelCompleteNotified = false
    private var nextLiveRefreshAtMs = 0L
    private val retiredBitmaps = ArrayList<Pair<Bitmap, Long>>()
    private val totalDurationMs = durationMs.coerceIn(150L, 1400L)
    private val handoffMs = handoffDurationMs.coerceIn(
        0L,
        (totalDurationMs - 120L).coerceAtLeast(0L)
    )
    private val travelMs = (totalDurationMs - handoffMs).coerceAtLeast(120L)
    private val actualTotalMs = travelMs + handoffMs

    override fun start(): Boolean {
        if (!host.isAttachedToWindow || sourceGlyphs.isEmpty() ||
            sourceGlyphs.size != targetGlyphs.size
        ) {
            HookLogger.w(
                TAG,
                "skip reason=not-ready attached=${host.isAttachedToWindow} " +
                    "src=${sourceGlyphs.size} dst=${targetGlyphs.size}"
            )
            return false
        }
        host.getLocationOnScreen(hostLoc)
        val crops = ArrayList<GlyphCrop>(sourceGlyphs.size)
        for (index in sourceGlyphs.indices) {
            val sourceGlyph = sourceGlyphs[index]
            val targetGlyph = targetGlyphs[index]
            if (sourceGlyph.char != targetGlyph.char) {
                HookLogger.w(
                    TAG,
                    "skip reason=char-mismatch index=$index " +
                        "src=${sourceGlyph.char} dst=${targetGlyph.char}"
                )
                return false
            }
            if (sourceGlyph.char.isWhitespace()) continue
            val srcCrop = cropFor(sourceGlyph.rect, source)
            val dstCrop = cropFor(targetGlyph.rect, destination)
            if (srcCrop == null || dstCrop == null) {
                HookLogger.w(
                    TAG,
                    "skip reason=crop-null index=$index char=${sourceGlyph.char} " +
                        "srcRect=${sourceGlyph.rect} dstRect=${targetGlyph.rect} " +
                        "srcSnap=${source.rect} dstSnap=${destination.rect}"
                )
                return false
            }
            crops += GlyphCrop(
                srcCrop,
                dstCrop,
                hostBox(sourceGlyph.rect, hostLoc),
                hostBox(targetGlyph.rect, hostLoc)
            )
        }
        if (crops.isEmpty()) {
            HookLogger.w(TAG, "skip reason=no-visible-glyphs")
            return false
        }
        view.configure(
            source.bitmap,
            destination.bitmap,
            crops,
            wholeLineLayout,
            hostBox(source.rect, hostLoc),
            hostBox(destination.rect, hostLoc)
        )
        usingHighSurface = attachHighSurface(crops)
        if (!usingHighSurface && runCatching { host.overlay.add(view) }.isFailure) {
            HookLogger.w(TAG, "skip reason=overlay-add-failed")
            return false
        }
        val width = host.width.coerceAtLeast(1)
        val height = host.height.coerceAtLeast(1)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
        HookLogger.w(
            TAG,
            "start crops=${crops.size} host=${host.width}x${host.height} " +
                "hostLoc=${hostLoc[0]},${hostLoc[1]} srcRect=${source.rect} dstRect=${destination.rect}"
        )
        started = true
        tickScheduler = if (usingHighSurface) host else view
        startFrames()
        return true
    }

    private fun attachHighSurface(crops: List<GlyphCrop>): Boolean {
        if (ScreenFadeLayerCapture.container() == null || crops.isEmpty()) return false
        var minLeft = Float.MAX_VALUE
        var minTop = Float.MAX_VALUE
        var maxRight = -Float.MAX_VALUE
        var maxBottom = -Float.MAX_VALUE
        for (crop in crops) {
            minLeft = minOf(minLeft, crop.fromBox.left, crop.toBox.left)
            minTop = minOf(minTop, crop.fromBox.top, crop.toBox.top)
            maxRight = maxOf(maxRight, crop.fromBox.right, crop.toBox.right)
            maxBottom = maxOf(maxBottom, crop.fromBox.bottom, crop.toBox.bottom)
        }
        if (wholeLineLayout) {
            // Whole-line fast path draws the complete line bitmaps, not per-glyph crops.
            // Include the full source/destination line rects so ascenders/descenders and
            // padding are not clipped by the surface buffer bounds.
            val sourceBox = hostBox(source.rect, hostLoc)
            val targetBox = hostBox(destination.rect, hostLoc)
            minLeft = minOf(minLeft, sourceBox.left, targetBox.left)
            minTop = minOf(minTop, sourceBox.top, targetBox.top)
            maxRight = maxOf(maxRight, sourceBox.right, targetBox.right)
            maxBottom = maxOf(maxBottom, sourceBox.bottom, targetBox.bottom)
        }
        val screenWidth = hostLoc[0] + host.width
        val screenHeight = hostLoc[1] + host.height
        val left = (floor(minLeft).toInt() + hostLoc[0] - HIGH_SURFACE_PADDING)
            .coerceIn(0, (screenWidth - 1).coerceAtLeast(0))
        val top = (floor(minTop).toInt() + hostLoc[1] - HIGH_SURFACE_PADDING)
            .coerceIn(0, (screenHeight - 1).coerceAtLeast(0))
        val right = (ceil(maxRight).toInt() + hostLoc[0] + HIGH_SURFACE_PADDING)
            .coerceIn(left + 1, screenWidth.coerceAtLeast(left + 1))
        val bottom = (ceil(maxBottom).toInt() + hostLoc[1] + HIGH_SURFACE_PADDING)
            .coerceIn(top + 1, screenHeight.coerceAtLeast(top + 1))
        val renderer = HighLayerLineSurface(
            left,
            top,
            right - left,
            bottom - top,
            "HyperGlowGlyphLine"
        )
        if (!renderer.start()) return false
        highSurface = renderer
        return true
    }

    private fun renderHighSurface() {
        val renderer = highSurface ?: return
        renderer.draw { canvas ->
            val save = canvas.save()
            canvas.translate(hostLoc[0].toFloat(), hostLoc[1].toFloat())
            view.drawGlyphs(canvas)
            canvas.restoreToCount(save)
        }
    }

    private fun scheduleNext(tick: Runnable) {
        tickScheduler?.postOnAnimation(tick)
    }

    private fun startFrames() {
        val blendLead = if (finishLayoutBlendEarlier) 0.58f else 1f
        var lastFrameNanos = System.nanoTime()
        var elapsedMs = 0L
        lateinit var tick: Runnable
        tick = Runnable {
            if (finished) return@Runnable
            val nowNanos = System.nanoTime()
            val deltaMs = ((nowNanos - lastFrameNanos) / 1_000_000L)
                .coerceIn(0L, GLYPH_MAX_FRAME_STEP_MS)
            if (usingHighSurface && deltaMs < HIGH_SURFACE_MIN_FRAME_MS) {
                scheduleNext(tick)
                return@Runnable
            }
            lastFrameNanos = nowNanos
            refreshLiveBitmaps()
            elapsedMs = (elapsedMs + deltaMs).coerceAtMost(actualTotalMs)
            val timeT = (elapsedMs.toFloat() / actualTotalMs).coerceIn(0f, 1f)
            val travelShare = travelMs.toFloat() / actualTotalMs
            if (timeT <= travelShare) {
                val raw = (timeT / travelShare).coerceIn(0f, 1f)
                val eased = LINKAGE_GLYPH_INTERPOLATOR.getInterpolation(raw)
                val blendT = (raw / blendLead).coerceIn(0f, 1f)
                val blend = blendT * blendT * (3f - 2f * blendT)
                val sourceAlpha = if (blend >= 0.72f) {
                    (1f - (blend - 0.72f) / 0.28f).coerceIn(0f, 1f)
                } else {
                    1f
                }
                view.setFrame(sourceAlpha, blend, eased, handoff = false)
            } else {
                if (!travelCompleteNotified) {
                    travelCompleteNotified = true
                    onTravelComplete?.invoke()
                }
                val handoffT = if (handoffMs > 0L) {
                    ((timeT - travelShare) / (1f - travelShare)).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val targetAlpha = if (handoffMs > 0L) {
                    if (handoffT <= 0.35f) {
                        1f
                    } else {
                        val fadeT = ((handoffT - 0.35f) / 0.65f).coerceIn(0f, 1f)
                        val smooth = fadeT * fadeT * (3f - 2f * fadeT)
                        1f - smooth
                    }
                } else {
                    1f
                }
                view.setFrame(0f, targetAlpha, 1f, handoff = true)
            }
            if (usingHighSurface) renderHighSurface()
            if (!firstDrawNotified) {
                firstDrawNotified = true
                onFirstDraw?.invoke()
            }
            if (elapsedMs < actualTotalMs) {
                scheduleNext(tick)
            } else {
                frameRunnable = null
                removeView()
                if (!finished) {
                    finished = true
                    onFinished()
                }
            }
        }
        frameRunnable = tick
        scheduleNext(tick)
    }

    override fun cancel() {
        if (finished) return
        finished = true
        frameRunnable?.let { runnable -> runCatching { tickScheduler?.removeCallbacks(runnable) } }
        frameRunnable = null
        removeView()
    }

    private fun removeView() {
        if (!started) return
        started = false
        if (usingHighSurface) {
            highSurface?.release()
            highSurface = null
            usingHighSurface = false
        } else {
            runCatching { host.overlay.remove(view) }
        }
        tickScheduler = null
        view.releaseBitmaps()
        releaseOwnedBitmaps()
    }

    private fun releaseOwnedBitmaps() {
        if (ownsSourceBitmap) {
            if (!liveSourceBitmap.isRecycled) runCatching { liveSourceBitmap.recycle() }
            ownsSourceBitmap = false
        }
        if (ownsTargetBitmap) {
            if (!liveTargetBitmap.isRecycled) runCatching { liveTargetBitmap.recycle() }
            ownsTargetBitmap = false
        }
        val retired = ArrayList(retiredBitmaps)
        retiredBitmaps.clear()
        for ((bitmap, _) in retired) {
            if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
    }

    private fun retireBitmap(bitmap: Bitmap) {
        retiredBitmaps += bitmap to (SystemClock.elapsedRealtime() + BITMAP_RETIRE_DELAY_MS)
    }

    private fun recycleRetiredBitmaps(now: Long) {
        if (retiredBitmaps.isEmpty()) return
        val iterator = retiredBitmaps.iterator()
        while (iterator.hasNext()) {
            val (bitmap, readyAt) = iterator.next()
            if (now < readyAt) continue
            iterator.remove()
            if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
        }
    }

    /**
     * Re-render the source/destination line bitmaps while the song keeps advancing. A
     * transition lasts ~0.9s, enough for the karaoke-highlighted character to move; a one-shot
     * snapshot froze the old sung character and then visibly mismatched the live surface at
     * handoff. Geometry/crops stay from the frozen layout; only pixels are refreshed.
     */
    private fun refreshLiveBitmaps() {
        val now = SystemClock.elapsedRealtime()
        if (nextLiveRefreshAtMs == 0L) {
            nextLiveRefreshAtMs = now + LIVE_BITMAP_REFRESH_MS
            return
        }
        if (now < nextLiveRefreshAtMs) return
        nextLiveRefreshAtMs = now + LIVE_BITMAP_REFRESH_MS
        recycleRetiredBitmaps(now)
        refreshSequence++
        var changed = false
        var sourceUpdated = liveSourceBitmap
        // Handoff only shows the destination bitmap (source alpha is 0). During travel,
        // alternate source/destination refreshes so a frame never captures both views
        // (two software captures + bitmap allocations in one vsync were dropping frames).
        val refreshTargetNow = travelCompleteNotified || (refreshSequence and 1L) == 0L
        val refreshSourceNow = !travelCompleteNotified && !refreshTargetNow
        if (refreshSourceNow) captureSource?.let { capture ->
            val captureStartedNs = System.nanoTime()
            val fresh = runCatching(capture).getOrNull()
            val captureMs = (System.nanoTime() - captureStartedNs) / 1_000_000f
            if (refreshSequence <= 4 || captureMs >= 12f) {
                HookLogger.w(
                    TAG,
                    "Live source capture seq=$refreshSequence ms=${"%.1f".format(captureMs)} " +
                        "fresh=${fresh?.bitmap?.width}x${fresh?.bitmap?.height}"
                )
            }
            if (fresh != null && matchesLayout(fresh, source, liveSourceBitmap)) {
                val previous = liveSourceBitmap
                sourceUpdated = fresh.bitmap
                if (ownsSourceBitmap && previous !== fresh.bitmap) {
                    // HWUI's in-flight frame may still reference the previous bitmap; retire
                    // it briefly instead of recycling it under RenderThread.
                    retireBitmap(previous)
                }
                ownsSourceBitmap = true
                changed = true
            } else {
                if (fresh != null && !loggedLayoutSkip) {
                    loggedLayoutSkip = true
                    HookLogger.w(
                        TAG,
                        "Live source refresh skipped (layout shifted) " +
                            "fresh=${fresh.bitmap.width}x${fresh.bitmap.height}@${fresh.rect} " +
                            "initial=${source.bitmap.width}x${source.bitmap.height}@${source.rect}"
                    )
                }
                fresh?.bitmap?.takeUnless { it.isRecycled }?.let { runCatching { it.recycle() } }
            }
        }
        var targetUpdated = liveTargetBitmap
        if (refreshTargetNow) captureTarget?.let { capture ->
            val captureStartedNs = System.nanoTime()
            val fresh = runCatching(capture).getOrNull()
            val captureMs = (System.nanoTime() - captureStartedNs) / 1_000_000f
            if (refreshSequence <= 4 || captureMs >= 12f) {
                HookLogger.w(
                    TAG,
                    "Live target capture seq=$refreshSequence ms=${"%.1f".format(captureMs)} " +
                        "fresh=${fresh?.bitmap?.width}x${fresh?.bitmap?.height}"
                )
            }
            if (fresh != null && matchesLayout(fresh, destination, liveTargetBitmap)) {
                val previous = liveTargetBitmap
                targetUpdated = fresh.bitmap
                if (ownsTargetBitmap && previous !== fresh.bitmap) {
                    retireBitmap(previous)
                }
                ownsTargetBitmap = true
                changed = true
            } else if (fresh != null && tryRebaseTarget(fresh)) {
                targetUpdated = liveTargetBitmap
                changed = true
            } else {
                if (fresh != null && !loggedLayoutSkip) {
                    loggedLayoutSkip = true
                    HookLogger.w(
                        TAG,
                        "Live target refresh skipped (layout shifted) " +
                            "fresh=${fresh.bitmap.width}x${fresh.bitmap.height}@${fresh.rect} " +
                            "initial=${destination.bitmap.width}x${destination.bitmap.height}@${destination.rect}"
                    )
                }
                fresh?.bitmap?.takeUnless { it.isRecycled }?.let { runCatching { it.recycle() } }
            }
        }
        liveSourceBitmap = sourceUpdated
        liveTargetBitmap = targetUpdated
        if (changed) {
            liveRefreshCount++
            if (!loggedLiveRefresh) {
                loggedLiveRefresh = true
                HookLogger.w(
                    TAG,
                    "Live glyph refresh active src=${sourceUpdated.width}x${sourceUpdated.height} " +
                        "dst=${targetUpdated.width}x${targetUpdated.height} " +
                        "owned=$ownsSourceBitmap/$ownsTargetBitmap"
                )
            }
            if (liveRefreshCount == 12) {
                HookLogger.w(TAG, "Live glyph refresh count=$liveRefreshCount")
            }
            view.updateBitmaps(liveSourceBitmap, liveTargetBitmap)
        }
    }

    private fun matchesLayout(
        fresh: LinkageLineSnapshot,
        initial: LinkageLineSnapshot,
        current: Bitmap
    ): Boolean =
        fresh.bitmap.width == initial.bitmap.width &&
            fresh.bitmap.height == initial.bitmap.height &&
            abs(fresh.rect.left - initial.rect.left) <= 0.75f &&
            abs(fresh.rect.top - initial.rect.top) <= 0.75f &&
            abs(fresh.rect.right - initial.rect.right) <= 0.75f &&
            abs(fresh.rect.bottom - initial.rect.bottom) <= 0.75f &&
            fresh.bitmap !== current

    /**
     * The destination row can finish laying out a few frames after the handoff starts
     * (font metrics settle, active-canvas reflow, notification rows restore). Keeping the
     * first destination rect frozen left the overlay ending several px away from the real
     * lyric line. Rebase the target geometry/bitmap to the settled snapshot when it is still
     * the same lyric line, so the travel and hand-off land exactly on the visible row.
     */
    private fun tryRebaseTarget(fresh: LinkageLineSnapshot): Boolean {
        val freshGlyphs = if (wholeLineLayout) {
            targetGlyphs
        } else {
            runCatching { captureTargetGlyphs?.invoke() }.getOrNull() ?: return false
        }
        if (wholeLineLayout) {
            if (fresh.bitmap.width != destination.bitmap.width) return false
            val shift = maxOf(
                abs(fresh.rect.left - destination.rect.left),
                abs(fresh.rect.top - destination.rect.top),
                abs(fresh.rect.right - destination.rect.right),
                abs(fresh.rect.bottom - destination.rect.bottom)
            )
            if (shift > REBASE_WHOLE_LINE_MAX_SHIFT_PX) return false
        }
        val newCrops = if (wholeLineLayout) {
            null
        } else {
            buildCrops(fresh, freshGlyphs) ?: return false
        }
        val previousSnapshot = destination
        val previousBitmap = liveTargetBitmap
        if (ownsTargetBitmap && previousBitmap !== fresh.bitmap) {
            retireBitmap(previousBitmap)
        }
        ownsTargetBitmap = true
        destination = fresh
        targetGlyphs = freshGlyphs
        liveTargetBitmap = fresh.bitmap
        view.updateTarget(
            fresh.bitmap,
            hostBox(fresh.rect, hostLoc),
            newCrops
        )
        HookLogger.w(
            TAG,
            "Live target rebased to settled layout " +
                "fresh=${fresh.bitmap.width}x${fresh.bitmap.height}@${fresh.rect} " +
                "previous=${previousSnapshot.bitmap.width}x${previousSnapshot.bitmap.height}" +
                "@${previousSnapshot.rect}"
        )
        return true
    }

    private fun buildCrops(
        targetSnapshot: LinkageLineSnapshot,
        glyphs: List<LinkageGlyphOnScreen>
    ): List<GlyphCrop>? {
        if (glyphs.size != sourceGlyphs.size) return null
        val result = ArrayList<GlyphCrop>(glyphs.size)
        for (index in sourceGlyphs.indices) {
            val sourceGlyph = sourceGlyphs[index]
            val targetGlyph = glyphs[index]
            if (sourceGlyph.char != targetGlyph.char) return null
            if (sourceGlyph.char.isWhitespace()) continue
            val srcCrop = cropFor(sourceGlyph.rect, source) ?: return null
            val dstCrop = cropFor(targetGlyph.rect, targetSnapshot) ?: return null
            result += GlyphCrop(
                srcCrop,
                dstCrop,
                hostBox(sourceGlyph.rect, hostLoc),
                hostBox(targetGlyph.rect, hostLoc)
            )
        }
        return result.ifEmpty { null }
    }

    private fun hostBox(rect: TransitionRect, hostLoc: IntArray): RectF = RectF(
        rect.left - hostLoc[0],
        rect.top - hostLoc[1],
        rect.right - hostLoc[0],
        rect.bottom - hostLoc[1]
    )

    private fun cropFor(rect: TransitionRect, snapshot: LinkageLineSnapshot): Rect? {
        val lineRect = snapshot.rect
        if (lineRect.width <= 0.5f || lineRect.height <= 0.5f) return null
        val bitmap = snapshot.bitmap
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val scaleX = bitmap.width / lineRect.width
        val scaleY = bitmap.height / lineRect.height
        val left = floor((rect.left - lineRect.left) * scaleX)
            .toInt().coerceIn(0, bitmap.width - 1)
        val top = floor((rect.top - lineRect.top) * scaleY)
            .toInt().coerceIn(0, bitmap.height - 1)
        val right = ceil((rect.right - lineRect.left) * scaleX)
            .toInt().coerceIn(left + 1, bitmap.width)
        val bottom = ceil((rect.bottom - lineRect.top) * scaleY)
            .toInt().coerceIn(top + 1, bitmap.height)
        return Rect(left, top, right, bottom)
    }

}

private const val TAG = "GlyphTransitionOverlay"

private class GlyphTransitionView(context: Context) : View(context) {
    private var sourceBitmap: Bitmap? = null
    private var targetBitmap: Bitmap? = null
    private var crops: List<GlyphCrop> = emptyList()
    private var sourceAlpha = 1f
    private var targetAlpha = 0f
    private var progress = 0f
    private var handoff = false
    private var wholeLineLayout = false
    private val sourceBox = RectF()
    private val targetBox = RectF()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val boxScratch = RectF()

    fun configure(
        source: Bitmap,
        target: Bitmap,
        crops: List<GlyphCrop>,
        wholeLine: Boolean,
        sourceBox: RectF,
        targetBox: RectF
    ) {
        sourceBitmap = source
        targetBitmap = target
        this.crops = crops
        wholeLineLayout = wholeLine
        this.sourceBox.set(sourceBox)
        this.targetBox.set(targetBox)
    }

    fun updateBitmaps(source: Bitmap, target: Bitmap) {
        sourceBitmap = source
        targetBitmap = target
        invalidate()
    }

    fun updateTarget(target: Bitmap, targetBox: RectF, newCrops: List<GlyphCrop>?) {
        targetBitmap = target
        this.targetBox.set(targetBox)
        if (newCrops != null) crops = newCrops
        invalidate()
    }

    fun setFrame(sourceAlpha: Float, targetAlpha: Float, progress: Float, handoff: Boolean) {
        this.sourceAlpha = sourceAlpha.coerceIn(0f, 1f)
        this.targetAlpha = targetAlpha.coerceIn(0f, 1f)
        this.progress = progress.coerceIn(0f, 1f)
        this.handoff = handoff
        if (isAttachedToWindow) invalidate()
    }

    fun releaseBitmaps() {
        sourceBitmap = null
        targetBitmap = null
        crops = emptyList()
    }

    private var loggedFirstDraw = false

    override fun onDraw(canvas: Canvas) {
        drawGlyphs(canvas)
    }

    fun drawGlyphs(canvas: Canvas) {
        val source = sourceBitmap ?: return
        val target = targetBitmap ?: return
        if (!loggedFirstDraw) {
            loggedFirstDraw = true
            HookLogger.w(
                "GlyphTransitionOverlay",
                "firstDraw view=${width}x${height} canvas=${canvas.width}x${canvas.height} " +
                    "crops=${crops.size} srcAlpha=$sourceAlpha dstAlpha=$targetAlpha"
            )
        }
        val sourceAlpha = sourceAlpha
        val targetAlpha = targetAlpha
        val progress = progress
        val scratch = boxScratch
        if (wholeLineLayout) {
            val box = if (handoff) {
                scratch.set(targetBox)
                scratch
            } else {
                lerpBoxInto(sourceBox, targetBox, progress, scratch)
            }
            if (sourceAlpha > 0.01f) {
                bitmapPaint.alpha = (sourceAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawBitmap(source, null, box, bitmapPaint)
            }
            if (targetAlpha > 0.01f) {
                bitmapPaint.alpha = (targetAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawBitmap(target, null, box, bitmapPaint)
            }
            return
        }
        for (crop in crops) {
            val box = if (handoff) {
                scratch.set(crop.toBox)
                scratch
            } else {
                lerpBoxInto(crop.fromBox, crop.toBox, progress, scratch)
            }
            if (sourceAlpha > 0.01f) {
                bitmapPaint.alpha = (sourceAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawBitmap(source, crop.srcCrop, box, bitmapPaint)
            }
            if (targetAlpha > 0.01f) {
                bitmapPaint.alpha = (targetAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawBitmap(target, crop.dstCrop, box, bitmapPaint)
            }
        }
    }

    private fun lerpBoxInto(from: RectF, to: RectF, t: Float, out: RectF): RectF {
        val p = t.coerceIn(0f, 1f)
        out.set(
            from.left + (to.left - from.left) * p,
            from.top + (to.top - from.top) * p,
            from.right + (to.right - from.right) * p,
            from.bottom + (to.bottom - from.bottom) * p
        )
        return out
    }
}

private val LINKAGE_GLYPH_INTERPOLATOR = PathInterpolator(0.4f, 0f, 0.2f, 1f)
private const val GLYPH_MAX_FRAME_STEP_MS = 32L
private const val LIVE_BITMAP_REFRESH_MS = 96L
private const val HIGH_SURFACE_MIN_FRAME_MS = 13L
private const val BITMAP_RETIRE_DELAY_MS = 96L
private const val HIGH_SURFACE_PADDING = 96
private const val REBASE_WHOLE_LINE_MAX_SHIFT_PX = 64f

/**
 * Fast-path predicate: when the destination glyph cells are just an affine rescale/reposition of
 * the source cells (same rows/alignment, same line aspect), two whole-line bitmap draws are
 * pixel-equivalent to per-glyph draws and avoid ~2 * glyphCount bitmap draws per frame.
 * Any wrap/row-count/alignment change returns false so the per-glyph reflow path still runs.
 */
internal fun glyphLayoutMatchesWholeLine(
    sourceGlyphs: List<LinkageGlyphOnScreen>,
    targetGlyphs: List<LinkageGlyphOnScreen>,
    sourceRect: TransitionRect,
    targetRect: TransitionRect,
    tolerance: Float = 0.04f,
    aspectTolerance: Float = 0.08f
): Boolean {
    if (sourceGlyphs.isEmpty() || sourceGlyphs.size != targetGlyphs.size) return false
    if (sourceRect.width <= 0.5f || sourceRect.height <= 0.5f) return false
    if (targetRect.width <= 0.5f || targetRect.height <= 0.5f) return false
    val sourceAspect = sourceRect.width / sourceRect.height
    val targetAspect = targetRect.width / targetRect.height
    if (!sourceAspect.isFinite() || !targetAspect.isFinite()) return false
    val aspectDiff = abs(sourceAspect - targetAspect) / maxOf(sourceAspect, targetAspect)
    if (aspectDiff > aspectTolerance) return false
    var compared = 0
    for (index in sourceGlyphs.indices) {
        val sourceGlyph = sourceGlyphs[index]
        val targetGlyph = targetGlyphs[index]
        if (sourceGlyph.char != targetGlyph.char) return false
        if (sourceGlyph.char.isWhitespace()) continue
        val sourceLeft = (sourceGlyph.rect.left - sourceRect.left) / sourceRect.width
        val sourceTop = (sourceGlyph.rect.top - sourceRect.top) / sourceRect.height
        val sourceRight = (sourceGlyph.rect.right - sourceRect.left) / sourceRect.width
        val sourceBottom = (sourceGlyph.rect.bottom - sourceRect.top) / sourceRect.height
        val targetLeft = (targetGlyph.rect.left - targetRect.left) / targetRect.width
        val targetTop = (targetGlyph.rect.top - targetRect.top) / targetRect.height
        val targetRight = (targetGlyph.rect.right - targetRect.left) / targetRect.width
        val targetBottom = (targetGlyph.rect.bottom - targetRect.top) / targetRect.height
        if (abs(sourceLeft - targetLeft) > tolerance ||
            abs(sourceTop - targetTop) > tolerance ||
            abs(sourceRight - targetRight) > tolerance ||
            abs(sourceBottom - targetBottom) > tolerance
        ) {
            return false
        }
        compared++
    }
    return compared > 0
}
