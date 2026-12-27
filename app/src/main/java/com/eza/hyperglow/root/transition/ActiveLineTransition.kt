package com.eza.hyperglow.root.transition

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * One active lyric line captured from the surface it is leaving, with the line's screen rect.
 * The bitmap is transparent around the text so only the singing line travels between AOD and
 * the lock screen while the remaining content of both surfaces cross-fades.
 */
internal data class LinkageLineSnapshot(
    val bitmap: Bitmap,
    val rect: TransitionRect
)

/** Translation/scale/alpha of the travelling line relative to the destination line's box. */
internal data class LineOverlayPose(
    val scaleX: Float,
    val scaleY: Float,
    val translationX: Float,
    val translationY: Float,
    val alpha: Float
)

internal fun lineOverlayPose(
    source: TransitionRect,
    target: TransitionRect,
    progress: Float
): LineOverlayPose {
    val t = progress.coerceIn(0f, 1f)
    // Preserve the captured line's aspect ratio: the destination profile can wrap the same
    // sentence into a taller block, and stretching the bitmap vertically would visibly deform
    // the glyphs mid-flight. Width leads the fit; the destination's own line cross-fades in.
    val startScale = if (target.width > 0.5f && source.width > 0.5f) {
        (source.width / target.width).coerceIn(0.5f, 2f)
    } else {
        1f
    }
    val startDx = source.centerX - target.centerX
    val startDy = source.centerY - target.centerY
    return LineOverlayPose(
        scaleX = lerp(startScale, 1f, t),
        scaleY = lerp(startScale, 1f, t),
        translationX = lerp(startDx, 0f, t),
        translationY = lerp(startDy, 0f, t),
        alpha = lineOverlayAlpha(t)
    )
}

/**
 * Opaque while the line travels, then cross-fades into the destination line across the
 * second half so the handoff is gradual instead of only happening at the very end.
 */
internal fun lineOverlayAlpha(progress: Float): Float {
    val t = progress.coerceIn(0f, 1f)
    val fadeStart = 0.42f
    if (t <= fadeStart) return 1f
    val u = ((t - fadeStart) / (1f - fadeStart)).coerceIn(0f, 1f)
    val smooth = u * u * (3f - 2f * u)
    return (1f - smooth).coerceIn(0f, 1f)
}

private fun lerp(from: Float, to: Float, fraction: Float): Float =
    from + (to - from) * fraction.coerceIn(0f, 1f)

/** Screen-space bounds of [local] (the view's own coordinates), including its draw transforms. */
internal fun viewRectOnScreen(view: View, local: RectF): TransitionRect? {
    if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
    if (local.width() <= 0f || local.height() <= 0f) return null
    val matrix = Matrix()
    view.transformMatrixToGlobal(matrix)
    val points = floatArrayOf(
        local.left, local.top,
        local.right, local.top,
        local.right, local.bottom,
        local.left, local.bottom
    )
    matrix.mapPoints(points)
    return TransitionRect(
        left = minOf(points[0], points[2], points[4], points[6]),
        top = minOf(points[1], points[3], points[5], points[7]),
        right = maxOf(points[0], points[2], points[4], points[6]),
        bottom = maxOf(points[1], points[3], points[5], points[7])
    )
}

/**
 * Views that normally skip drawing while AOD owns the screen can still render their current
 * lyric into a software snapshot for the shared handoff (the lockscreen stack's onDraw bails
 * out during doze/wake races, which otherwise produced a blank destination bitmap).
 */
internal interface TransitionSnapshotRenderable {
    fun drawForTransitionSnapshot(canvas: Canvas)
}

/**
 * Renders just [local] of [view] into a transparent bitmap. The whole lyric view is drawn with
 * the bitmap's clip narrowing it to the active line band; no view cloning or second renderer is
 * needed, so every font/shadow/glass/word-effect path matches the source surface exactly.
 */
internal fun captureViewRect(view: View, local: RectF): LinkageLineSnapshot? {
    if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
    val left = floor(local.left).toInt().coerceIn(0, view.width - 1)
    val top = floor(local.top).toInt().coerceIn(0, view.height - 1)
    val right = ceil(local.right).toInt().coerceIn(left + 1, view.width)
    val bottom = ceil(local.bottom).toInt().coerceIn(top + 1, view.height)
    val clipped = RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
    val screenRect = viewRectOnScreen(view, clipped) ?: return null
    val bitmap = runCatching {
        Bitmap.createBitmap(right - left, bottom - top, Bitmap.Config.ARGB_8888)
    }.getOrNull() ?: return null
    val canvas = Canvas(bitmap)
    canvas.translate(-left.toFloat(), -top.toFloat())
    runCatching {
        val renderable = view as? TransitionSnapshotRenderable
        if (renderable != null) renderable.drawForTransitionSnapshot(canvas) else view.draw(canvas)
    }
        .onFailure {
            bitmap.recycle()
            return null
        }
    return LinkageLineSnapshot(bitmap, screenRect)
}

/**
 * Two aligned transparent ImageViews in the destination window's ViewGroupOverlay: the source
 * line rendering starts exactly on the source pixels and continuously moves/scales toward the
 * destination geometry while cross-fading into the destination's own line rendering. There is no
 * hard swap at either end; the final frame matches the destination line pixel-for-pixel.
 */
internal class LineTransitionOverlay(
    private val host: ViewGroup,
    private val snapshot: LinkageLineSnapshot,
    private val target: TransitionRect,
    private val origin: TransitionRect = snapshot.rect,
    private val durationMs: Long,
    private val handoffDurationMs: Long = 0L,
    private val sourceSnapshot: LinkageLineSnapshot? = null,
    private val finishLayoutBlendEarlier: Boolean = false,
    private val onTravelComplete: (() -> Unit)? = null,
    private val onFirstDraw: (() -> Unit)? = null,
    private val onFinished: () -> Unit
) : LinkageLineOverlay {
    private var firstDrawNotified = false
    private val imageView = ImageView(host.context)
    private val sourceImageView = ImageView(host.context)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var highSurface: HighLayerLineSurface? = null
    private var usingHighSurface = false
    private var currentSourcePose: LineOverlayPose? = null
    private var currentSourceAlpha = 0f
    private var currentTargetPose: LineOverlayPose = LineOverlayPose(1f, 1f, 0f, 0f, 1f)
    private var currentTargetAlpha = 1f
    private var frameRunnable: Runnable? = null
    private var finished = false
    private var hasSourceView = false
    private var travelCompleteNotified = false

    private fun configureImageView(view: ImageView) {
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.isClickable = false
        view.isFocusable = false
        view.scaleType = ImageView.ScaleType.FIT_XY
    }

    override fun start(): Boolean {
        if (!host.isAttachedToWindow || target.width <= 0.5f || target.height <= 0.5f) {
            onFinished()
            return false
        }
        val hostLoc = IntArray(2)
        host.getLocationOnScreen(hostLoc)
        val left = target.left - hostLoc[0]
        val top = target.top - hostLoc[1]
        val width = target.width.toInt().coerceAtLeast(1)
        val height = target.height.toInt().coerceAtLeast(1)
        if (ScreenFadeLayerCapture.container() != null) {
            val boundsLeft = (floor(minOf(origin.left, target.left)).toInt() -
                TRANSITION_SURFACE_PADDING).coerceAtLeast(0)
            val boundsTop = (floor(minOf(origin.top, target.top)).toInt() -
                TRANSITION_SURFACE_PADDING).coerceAtLeast(0)
            val boundsRight = ceil(maxOf(origin.right, target.right)).toInt() +
                TRANSITION_SURFACE_PADDING
            val boundsBottom = ceil(maxOf(origin.bottom, target.bottom)).toInt() +
                TRANSITION_SURFACE_PADDING
            val renderer = HighLayerLineSurface(
                boundsLeft,
                boundsTop,
                (boundsRight - boundsLeft).coerceAtLeast(1),
                (boundsBottom - boundsTop).coerceAtLeast(1),
                "HyperGlowLineTransition"
            )
            if (renderer.start()) {
                highSurface = renderer
                usingHighSurface = true
            }
        }
        if (!usingHighSurface) {
            configureImageView(imageView)
            imageView.apply {
                setImageBitmap(snapshot.bitmap)
                pivotX = width / 2f
                pivotY = height / 2f
            }
            if (runCatching { host.overlay.add(imageView) }.isFailure) {
                onFinished()
                return false
            }
            imageView.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            val leftPx = left.toInt()
            val topPx = top.toInt()
            imageView.layout(leftPx, topPx, leftPx + width, topPx + height)
            applyTargetPose(lineOverlayPose(origin, target, 0f), 1f)
        } else {
            currentTargetPose = lineOverlayPose(origin, target, 0f)
            currentTargetAlpha = 1f
        }
        val totalDurationMs = durationMs.coerceIn(150L, 1400L)
        val handoffMs = handoffDurationMs.coerceIn(
            0L,
            (totalDurationMs - 120L).coerceAtLeast(0L)
        )
        val travelMs = (totalDurationMs - handoffMs).coerceAtLeast(120L)
        val actualTotalMs = travelMs + handoffMs
        val sourceLine = sourceSnapshot
        if (sourceLine != null) {
            if (usingHighSurface) {
                hasSourceView = true
            } else {
                configureImageView(sourceImageView)
                sourceImageView.setImageBitmap(sourceLine.bitmap)
                val sLeft = (origin.left - hostLoc[0]).toInt()
                val sTop = (origin.top - hostLoc[1]).toInt()
                val sWidth = origin.width.toInt().coerceAtLeast(1)
                val sHeight = origin.height.toInt().coerceAtLeast(1)
                if (runCatching { host.overlay.add(sourceImageView) }.isSuccess) {
                    hasSourceView = true
                    sourceImageView.pivotX = sWidth / 2f
                    sourceImageView.pivotY = sHeight / 2f
                    sourceImageView.measure(
                        View.MeasureSpec.makeMeasureSpec(sWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(sHeight, View.MeasureSpec.EXACTLY)
                    )
                    sourceImageView.layout(sLeft, sTop, sLeft + sWidth, sTop + sHeight)
                    sourceImageView.alpha = 1f
                }
            }
            if (hasSourceView) {
                currentSourcePose = LineOverlayPose(scaleX = 1f, scaleY = 1f, translationX = 0f, translationY = 0f, alpha = 1f)
                currentSourceAlpha = 1f
                // Start the destination rendering exactly over the source box, invisible.
                applyTargetPose(
                    LineOverlayPose(
                        scaleX = origin.width / target.width,
                        scaleY = origin.width / target.width,
                        translationX = origin.centerX - target.centerX,
                        translationY = origin.centerY - target.centerY,
                        alpha = 0f
                    ),
                    0f
                )
            }
        }
        if (!hasSourceView) {
            applyTargetPose(lineOverlayPose(origin, target, 0f), 1f)
        }
        if (usingHighSurface) renderHighSurface()
        val blendLead = if (finishLayoutBlendEarlier) 0.58f else 1f
        var lastFrameNanos = System.nanoTime()
        var elapsedMs = 0L
        lateinit var tick: Runnable
        tick = Runnable {
            if (finished) return@Runnable
            val nowNanos = System.nanoTime()
            // Clamp frame advance like HyperAlive: SystemUI often stalls while AOD/keyguard
            // layouts attach; skipping the elapsed time would make the line jump abruptly.
            val deltaMs = ((nowNanos - lastFrameNanos) / 1_000_000L)
                .coerceIn(0L, MAX_FRAME_STEP_MS)
            if (usingHighSurface && deltaMs < HIGH_SURFACE_MIN_FRAME_MS) {
                host.postOnAnimation(tick)
                return@Runnable
            }
            lastFrameNanos = nowNanos
            elapsedMs = (elapsedMs + deltaMs).coerceAtMost(actualTotalMs)
            val timeT = (elapsedMs.toFloat() / actualTotalMs).coerceIn(0f, 1f)
            val travelShare = travelMs.toFloat() / actualTotalMs
            val handoffShare = if (handoffMs > 0L) handoffMs.toFloat() / actualTotalMs else 0f
            if (timeT <= travelShare) {
                val raw = (timeT / travelShare).coerceIn(0f, 1f)
                val eased = LINKAGE_LINE_INTERPOLATOR.getInterpolation(raw)
                if (hasSourceView) {
                    val sourceScaleX = lerp(1f, target.width / origin.width, eased)
                    val sourceTransX = lerp(0f, target.centerX - origin.centerX, eased)
                    val sourceTransY = lerp(0f, target.centerY - origin.centerY, eased)
                    val blendT = (raw / blendLead).coerceIn(0f, 1f)
                    val blend = blendT * blendT * (3f - 2f * blendT)
                    // Keep the source line fully opaque until the destination rendering is
                    // dominant; cross-fading two different layouts at 50% each made the line
                    // wash out / briefly disappear in the middle of the trip.
                    val sourceAlpha = if (blend >= 0.72f) {
                        (1f - (blend - 0.72f) / 0.28f).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                    applySourcePose(
                        LineOverlayPose(
                            sourceScaleX,
                            sourceScaleX,
                            sourceTransX,
                            sourceTransY,
                            sourceAlpha
                        ),
                        sourceAlpha
                    )
                    val targetScaleX = lerp(origin.width / target.width, 1f, eased)
                    val targetTransX = lerp(origin.centerX - target.centerX, 0f, eased)
                    val targetTransY = lerp(origin.centerY - target.centerY, 0f, eased)
                    applyTargetPose(
                        LineOverlayPose(
                            targetScaleX,
                            targetScaleX,
                            targetTransX,
                            targetTransY,
                            blend
                        ),
                        blend
                    )
                } else {
                    applyTargetPose(lineOverlayPose(origin, target, eased), 1f)
                }
            } else {
                if (!travelCompleteNotified) {
                    travelCompleteNotified = true
                    onTravelComplete?.invoke()
                }
                if (hasSourceView) {
                    currentSourceAlpha = 0f
                    if (!usingHighSurface && sourceImageView.alpha != 0f) {
                        sourceImageView.alpha = 0f
                    }
                }
                val handoffT = if (handoffShare > 0f) {
                    ((timeT - travelShare) / handoffShare).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val targetAlpha = if (handoffMs > 0L) {
                    // Hold the overlay opaque while the destination surface fades in underneath,
                    // then fade the overlay only in the last part of the handoff (no dip to
                    // transparent between the two layers).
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
                applyTargetPose(LineOverlayPose(1f, 1f, 0f, 0f, 1f), targetAlpha)
            }
            if (usingHighSurface) renderHighSurface()
            if (!firstDrawNotified) {
                firstDrawNotified = true
                onFirstDraw?.invoke()
            }
            if (elapsedMs < actualTotalMs) {
                host.postOnAnimation(tick)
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
        host.postOnAnimation(tick)
        return true
    }

    override fun cancel() {
        if (finished) return
        finished = true
        frameRunnable?.let { runnable -> runCatching { host.removeCallbacks(runnable) } }
        frameRunnable = null
        removeView()
    }

    private fun applySourcePose(pose: LineOverlayPose, alpha: Float) {
        currentSourcePose = pose
        currentSourceAlpha = alpha.coerceIn(0f, 1f)
        if (!usingHighSurface) {
            applyPose(sourceImageView, pose, currentSourceAlpha)
        }
    }

    private fun applyTargetPose(pose: LineOverlayPose, alpha: Float) {
        currentTargetPose = pose
        currentTargetAlpha = alpha.coerceIn(0f, 1f)
        if (!usingHighSurface) {
            applyPose(imageView, pose, currentTargetAlpha)
        }
    }

    private fun applyPose(view: ImageView, pose: LineOverlayPose, alpha: Float) {
        view.scaleX = pose.scaleX
        view.scaleY = pose.scaleY
        view.translationX = pose.translationX
        view.translationY = pose.translationY
        view.alpha = alpha.coerceIn(0f, 1f)
    }

    private fun renderHighSurface() {
        val renderer = highSurface ?: return
        renderer.draw { canvas ->
            val sourceLine = sourceSnapshot
            val sourcePose = currentSourcePose
            if (hasSourceView && sourceLine != null && sourcePose != null &&
                currentSourceAlpha > 0.01f
            ) {
                drawBitmapPose(
                    canvas,
                    sourceLine.bitmap,
                    origin,
                    sourcePose,
                    currentSourceAlpha
                )
            }
            if (currentTargetAlpha > 0.01f) {
                drawBitmapPose(
                    canvas,
                    snapshot.bitmap,
                    target,
                    currentTargetPose,
                    currentTargetAlpha
                )
            }
        }
    }

    private fun drawBitmapPose(
        canvas: Canvas,
        bitmap: Bitmap,
        rect: TransitionRect,
        pose: LineOverlayPose,
        alpha: Float
    ) {
        val centerX = (rect.left + rect.right) / 2f
        val centerY = (rect.top + rect.bottom) / 2f
        val dest = RectF(rect.left, rect.top, rect.right, rect.bottom)
        bitmapPaint.alpha = (alpha.coerceIn(0f, 1f) * 255f).toInt()
        val save = canvas.save()
        canvas.translate(centerX + pose.translationX, centerY + pose.translationY)
        canvas.scale(pose.scaleX, pose.scaleY)
        canvas.translate(-centerX, -centerY)
        canvas.drawBitmap(bitmap, null, dest, bitmapPaint)
        canvas.restoreToCount(save)
    }

    private fun removeView() {
        if (usingHighSurface) {
            highSurface?.release()
            highSurface = null
            usingHighSurface = false
        } else {
            runCatching { host.overlay.remove(imageView) }
            runCatching { imageView.setImageDrawable(null) }
            if (hasSourceView) {
                runCatching { host.overlay.remove(sourceImageView) }
                runCatching { sourceImageView.setImageDrawable(null) }
            }
        }
        hasSourceView = false
    }
}

/**
 * Holds the leaving lyric line at its source position while the destination surface finishes
 * layout/scroll preparation. Without it the AOD scene leaves immediately on wake while the
 * travelling overlay waited for the lockscreen active row to settle, leaving an empty gap.
 */
internal class LineHoldOverlay(
    private val host: ViewGroup,
    private val snapshot: LinkageLineSnapshot,
    private val captureSource: (() -> LinkageLineSnapshot?)? = null
) : LinkageLineOverlay {
    private val imageView = ImageView(host.context)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var highSurface: HighLayerLineSurface? = null
    private var usingHighSurface = false
    private var started = false
    private val initialBitmap: Bitmap = snapshot.bitmap
    private var currentRect: TransitionRect = snapshot.rect
    private var liveBitmap: Bitmap = snapshot.bitmap
    private var ownsLiveBitmap = false
    private var tick: Runnable? = null
    private val retiredBitmaps = ArrayList<Pair<Bitmap, Long>>()

    override fun start(): Boolean {
        val rect = currentRect
        if (!host.isAttachedToWindow || rect.width <= 0.5f || rect.height <= 0.5f) return false
        if (attachHighSurface(rect)) {
            usingHighSurface = true
            started = true
            drawCurrentBitmap()
        } else {
            imageView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            imageView.isClickable = false
            imageView.isFocusable = false
            imageView.scaleType = ImageView.ScaleType.FIT_XY
            imageView.alpha = 1f
            if (runCatching { host.overlay.add(imageView) }.isFailure) {
                imageView.setImageDrawable(null)
                return false
            }
            imageView.setImageBitmap(liveBitmap)
            layoutFallbackImage(rect)
            started = true
        }
        if (captureSource != null) {
            val frame = object : Runnable {
                override fun run() {
                    if (!started) return
                    val now = SystemClock.elapsedRealtime()
                    refreshLiveBitmap(now)
                    scheduleNext(this)
                }
            }
            tick = frame
            scheduleNext(frame)
        }
        return true
    }

    private fun attachHighSurface(rect: TransitionRect): Boolean {
        val renderer = createHighSurface(rect) ?: return false
        highSurface = renderer
        return true
    }

    private fun createHighSurface(rect: TransitionRect): HighLayerLineSurface? {
        if (ScreenFadeLayerCapture.container() == null) return null
        val left = (floor(rect.left).toInt() - HOLD_SURFACE_PADDING).coerceAtLeast(0)
        val top = (floor(rect.top).toInt() - HOLD_SURFACE_PADDING).coerceAtLeast(0)
        val width = (ceil(rect.right).toInt() + HOLD_SURFACE_PADDING - left).coerceAtLeast(1)
        val height = (ceil(rect.bottom).toInt() + HOLD_SURFACE_PADDING - top).coerceAtLeast(1)
        val renderer = HighLayerLineSurface(left, top, width, height, "HyperGlowLineHold")
        return if (renderer.start()) renderer else null
    }

    private fun layoutFallbackImage(rect: TransitionRect) {
        val hostLoc = IntArray(2)
        host.getLocationOnScreen(hostLoc)
        val left = (rect.left - hostLoc[0]).toInt()
        val top = (rect.top - hostLoc[1]).toInt()
        val width = rect.width.toInt().coerceAtLeast(1)
        val height = rect.height.toInt().coerceAtLeast(1)
        imageView.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        imageView.layout(left, top, left + width, top + height)
    }

    private fun drawCurrentBitmap() {
        val renderer = highSurface ?: return
        val rect = currentRect
        renderer.draw { canvas ->
            canvas.drawBitmap(
                liveBitmap,
                null,
                RectF(rect.left, rect.top, rect.right, rect.bottom),
                bitmapPaint
            )
        }
    }

    private fun scheduleNext(task: Runnable) {
        if (usingHighSurface) {
            host.postDelayed(task, HOLD_REFRESH_MS)
        } else {
            imageView.postDelayed(task, HOLD_REFRESH_MS)
        }
    }

    private fun refreshLiveBitmap(now: Long) {
        recycleRetired(now)
        val fresh = runCatching { captureSource?.invoke() }.getOrNull() ?: return
        val bitmap = fresh.bitmap
        if (bitmap === liveBitmap) {
            if (bitmap !== initialBitmap && !bitmap.isRecycled) runCatching { bitmap.recycle() }
            return
        }
        // Keep the geometry captured when the sleep hold started. During a lockscreen -> AOD
        // handoff the OEM lockscreen surface can be re-laid out to its fallback bottom row while
        // it is still fading out; following fresh.rect here slid the held lyric to the bottom
        // even though the visible lockscreen lyric sat higher. Only the pixels refresh.
        retirePreviousLive(previous = liveBitmap, now = now)
        liveBitmap = bitmap
        ownsLiveBitmap = true
        if (usingHighSurface) {
            drawCurrentBitmap()
        } else {
            imageView.setImageBitmap(liveBitmap)
        }
    }

    private fun retirePreviousLive(previous: Bitmap, now: Long) {
        if (ownsLiveBitmap && previous !== initialBitmap && !previous.isRecycled) {
            retiredBitmaps += previous to (now + HOLD_BITMAP_RETIRE_MS)
        }
    }

    private fun recycleRetired(now: Long) {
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
     * 停止周期性源画面刷新,保留当前位图继续显示。交接采用休眠 hold 快照作源行后调用:
     * doze 重排/释放锁屏表面后 captureSource 可能采到错位画面,冻结可避免 hold 图上跳变。
     */
    fun freeze() {
        tick?.let { runnable ->
            runCatching { host.removeCallbacks(runnable) }
            runCatching { imageView.removeCallbacks(runnable) }
        }
        tick = null
    }

    override fun cancel() {
        if (!started) return
        started = false
        tick?.let { runnable ->
            runCatching { host.removeCallbacks(runnable) }
            runCatching { imageView.removeCallbacks(runnable) }
        }
        tick = null
        if (usingHighSurface) {
            highSurface?.release()
            highSurface = null
            usingHighSurface = false
        } else {
            runCatching { host.overlay.remove(imageView) }
            runCatching { imageView.setImageDrawable(null) }
        }
        val toRecycle = ArrayList<Bitmap>()
        if (ownsLiveBitmap && liveBitmap !== initialBitmap && !liveBitmap.isRecycled) {
            toRecycle += liveBitmap
        }
        ownsLiveBitmap = false
        for ((bitmap, _) in retiredBitmaps) {
            if (!bitmap.isRecycled) toRecycle += bitmap
        }
        retiredBitmaps.clear()
        if (toRecycle.isNotEmpty()) {
            Handler(Looper.getMainLooper()).postDelayed({
                for (bitmap in toRecycle) {
                    if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
                }
            }, HOLD_BITMAP_RETIRE_MS)
        }
    }

    private companion object {
        private const val HOLD_REFRESH_MS = 64L
        private const val HOLD_BITMAP_RETIRE_MS = 96L
        private const val HOLD_SURFACE_PADDING = 4
    }
}

private val LINKAGE_LINE_INTERPOLATOR = PathInterpolator(0.4f, 0f, 0.2f, 1f)
private const val MAX_FRAME_STEP_MS = 32L
private const val HIGH_SURFACE_MIN_FRAME_MS = 13L
private const val TRANSITION_SURFACE_PADDING = 6

/** Fade the destination surface's remaining content in while the shared line travels above it. */
internal fun fadeInLinkageView(
    view: View?,
    durationMs: Long,
    token: Long,
    onComplete: (Long) -> Unit,
    startAlpha: Float = 0f
) {
    view ?: return onComplete(token)
    view.animate().cancel()
    if (durationMs <= 0L) {
        view.alpha = 1f
        onComplete(token)
        return
    }
    view.alpha = startAlpha.coerceIn(0f, 1f)
    view.animate()
        .alpha(1f)
        .setDuration(durationMs.coerceIn(150L, 1200L))
        .setInterpolator(PathInterpolator(0.4f, 0f, 0.2f, 1f))
        .withEndAction { onComplete(token) }
        .start()
}
