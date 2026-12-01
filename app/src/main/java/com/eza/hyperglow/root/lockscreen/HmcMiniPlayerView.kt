package com.eza.hyperglow.root.lockscreen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.root.aod.AodResolvedPalette
import com.eza.hyperglow.root.aod.resolveAodPalette
import com.eza.hyperglow.root.projection.LyricSnapshot
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/**
 * The first cut of the music island: a compact capsule at the top of the lock screen with the
 * current artwork, title, artist and a playing indicator.
 *
 * This is display-only. HyperMusicCover's island is a 20k-line notification stack with gestures,
 * expand/collapse and grouping; that is not what this view claims to be. It is the visible
 * "current track" capsule that the rest of the island work can grow from.
 *
 * Artwork comes from the projection snapshot (`artworkJpeg`/`artworkKey`), so no extra binder
 * payload is introduced. Decoding happens once per artwork key on a worker; the view only
 * invalidates when the bitmap lands.
 */
internal class HmcMiniPlayerView(context: Context) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private var profile: CompiledSurfaceProfile? = null
    private var palette: AodResolvedPalette = resolveAodPalette(emptyMap())

    private var title = ""
    private var artist = ""
    private var playing = false
    private var artworkKey = ""
    private var artwork: Bitmap? = null
    /** Average cover colour; the capsule's material is mixed from it, as HMC's island is. */
    private var artTint: Int = DEFAULT_TINT
    /** A skip turns the cover once round, the way the swipe went. */
    private var artSpin = 0f
    private var spinAnimator: android.animation.ValueAnimator? = null
    private var framePosted = false
    private var onTogglePlayback: (() -> Unit)? = null
    private var onExpand: (() -> Unit)? = null
    private var onCollapse: (() -> Unit)? = null
    private var onSkip: ((next: Boolean) -> Unit)? = null
    private var gesturesEnabled = true
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastEventTime = 0L
    private var downAt = 0L
    private var downOnIcon = false
    private var moved = false
    private var expandedDuringDrag = false
    private var iconPressed = false

    private val decodeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HmcIslandArt").apply { isDaemon = true }
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    // HMC's pill sets both lines in bold (title 15sp, artist 12sp at 0.8 alpha).
    // HMC's MiniPlayerView: title 12.8sp bold, artist 12sp bold at alpha 0.8.
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12.8f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.create(
            "sans-serif", android.graphics.Typeface.BOLD
        )
    }
    private val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.create(
            "sans-serif", android.graphics.Typeface.BOLD
        )
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
    }
    private val artPath = Path()
    private val artRect = RectF()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            framePosted = false
            if (!playing || !isAttachedToWindow) return
            invalidate()
            scheduleFrame()
        }
    }

    /** The glass itself; HMC's MaterialElement sits under every other piece. */
    /** The island's own corner; the blend tries to put the card's 24dp one on it. */
    private val shapeProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
        }
    }

    private val material = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        outlineProvider = shapeProvider
        clipToOutline = true
    }
    private var glassApplied = false

    init {
        isClickable = true
        isLongClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
        addView(material, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        drawContent(canvas)
    }

    /** The right-hand play/pause icon. */
    fun setOnTogglePlayback(listener: (() -> Unit)?) {
        onTogglePlayback = listener
    }

    /** A tap anywhere else on the capsule opens the media card, as HMC's island does. */
    fun setOnExpandRequest(listener: (() -> Unit)?) {
        onExpand = listener
    }

    fun setOnCollapseRequest(listener: (() -> Unit)?) {
        onCollapse = listener
    }

    /** Sideways swipe on the capsule: the next or previous track, as HMC's pill does. */
    fun setOnSkipRequest(listener: ((next: Boolean) -> Unit)?) {
        onSkip = listener
    }

    fun setGestureNavigationEnabled(enabled: Boolean) {
        gesturesEnabled = enabled
        if (!enabled) {
            springBack()
            scaleX = 1f
            scaleY = 1f
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        handleTouch(event.actionMasked, event.rawX, event.rawY, event.eventTime)

    /**
     * HMC's appearance: the pill grows out of a circle at its left end, rightward, the content
     * coming in over it - not switched on in one frame.
     */
    fun appear() {
        if (width <= 0 || height <= 0) {
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
            return
        }
        animate().cancel()
        pivotX = 0f
        pivotY = height / 2f
        scaleX = 0.12f
        scaleY = 0.72f
        alpha = 0f
        animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(APPEAR_MS)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.05f))
            .start()
    }

    /** The way back into that circle; [onGone] runs when it has arrived. */
    fun disappear(onGone: () -> Unit) {
        if (width <= 0 || height <= 0 || visibility != VISIBLE) {
            onGone()
            return
        }
        animate().cancel()
        pivotX = 0f
        pivotY = height / 2f
        animate()
            .scaleX(0.12f)
            .scaleY(0.72f)
            .alpha(0f)
            .setDuration(DISAPPEAR_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction {
                alpha = 1f
                scaleX = 1f
                scaleY = 1f
                pivotX = width / 2f
                onGone()
            }
            .start()
    }

    /** Abort any appear/disappear and leave the pill at rest in [visibility]. */
    fun settle(visibility: Int) {
        animate().cancel()
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
        pivotX = width / 2f
        translationX = 0f
        translationY = 0f
        iconPressed = false
        this.visibility = visibility
    }

    /** Whether a raw screen point is inside the pill; the shade-dispatch router asks this. */
    fun containsRaw(rawX: Float, rawY: Float): Boolean {
        if (visibility != View.VISIBLE || !isAttachedToWindow || width <= 0 || height <= 0) {
            return false
        }
        val loc = locationOnScreen()
        return rawX >= loc[0] && rawX < loc[0] + width &&
            rawY >= loc[1] && rawY < loc[1] + height
    }

    /**
     * The pill's whole gesture, in raw screen coordinates. The shade-dispatch router calls this;
     * raw coordinates are used because a drag translates the pill itself, so a local hit test
     * taken after the first move would slide away from the finger.
     *
     * Semantics copied from HyperMusicCover's mini player:
     * - tap the right-hand button: play/pause;
     * - tap anywhere else: open the card (HMC opens the cover page; the card is our equivalent);
     * - pull up past 72dp: open the card, the pill following the finger until then;
     * - flick sideways: previous/next track;
     * - anything shorter springs home and does nothing (a tap is decided only on UP).
     */
    fun handleTouch(action: Int, rawX: Float, rawY: Float, eventTime: Long): Boolean {
        val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                // Settle first: getLocationOnScreen includes translation, and a spring still
                // running would otherwise shift the icon hit test.
                animate().cancel()
                translationX = 0f
                translationY = 0f
                val loc = locationOnScreen()
                downRawX = rawX
                downRawY = rawY
                lastRawX = rawX
                lastEventTime = eventTime
                downAt = SystemClock.uptimeMillis()
                downOnIcon = rawX - loc[0] >= width - ICON_HIT_DP * density
                moved = false
                expandedDuringDrag = false
                setPressedVisual(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = rawX - downRawX
                val dy = rawY - downRawY
                if (!moved && kotlin.math.hypot(dx, dy) > slop) moved = true
                if (moved && gesturesEnabled && !expandedDuringDrag) {
                    if (abs(dy) >= abs(dx)) {
                        translationX = 0f
                        if (dy < 0f) {
                            if (-dy >= DRAG_OPEN_DP * density) {
                                // The pull has become the card; let go of the pill so the card
                                // opens from its resting place rather than from under the finger.
                                expandedDuringDrag = true
                                translationY = 0f
                                onExpand?.invoke()
                            } else {
                                translationY = -rubber(-dy, DRAG_FOLLOW_DP * density)
                            }
                        } else {
                            translationY = rubber(dy, DRAG_BACK_DP * density)
                        }
                    } else {
                        translationY = 0f
                        translationX = rubber(dx, DRAG_SIDE_DP * density)
                    }
                }
                lastRawX = rawX
                lastEventTime = eventTime
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = rawX - downRawX
                val dy = rawY - downRawY
                val dt = (eventTime - lastEventTime).coerceAtLeast(1L)
                val vx = (rawX - lastRawX) / dt * 1000f
                val brief = SystemClock.uptimeMillis() - downAt < TAP_MS
                setPressedVisual(false)
                if (!moved && brief) {
                    if (downOnIcon) onTogglePlayback?.invoke() else onExpand?.invoke()
                } else if (gesturesEnabled && !expandedDuringDrag) {
                    val sideways = abs(dx) > abs(dy)
                    val swipeDistance = maxOf(SWIPE_DP * density, width * 0.15f)
                    val fling = FLING_DP * density
                    when {
                        sideways && (abs(dx) >= swipeDistance || abs(vx) > fling) -> {
                            // HMC: left for the next track, anticlockwise.
                            spinArtwork(dx < 0f)
                            onSkip?.invoke(dx < 0f)
                        }
                        !sideways && -dy >= DRAG_OPEN_DP * density -> onExpand?.invoke()
                    }
                    springBack()
                } else {
                    springBack()
                }
                moved = false
                expandedDuringDrag = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                setPressedVisual(false)
                springBack()
                moved = false
                expandedDuringDrag = false
                return true
            }
        }
        return true
    }

    /** A skip turns the artwork once round, slowing to a stop - HMC's pill does the same. */
    private fun spinArtwork(next: Boolean) {
        if (artwork == null) return
        spinAnimator?.cancel()
        val animator = android.animation.ValueAnimator.ofFloat(0f, if (next) -360f else 360f)
        animator.duration = SPIN_MS
        animator.interpolator = android.view.animation.DecelerateInterpolator(1.6f)
        animator.addUpdateListener {
            artSpin = it.animatedValue as Float
            invalidate()
        }
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                artSpin = 0f
                invalidate()
            }
        })
        spinAnimator = animator
        animator.start()
    }

    private fun setPressedVisual(pressed: Boolean) {
        iconPressed = pressed && downOnIcon
        animate().scaleX(if (pressed) PRESS_SCALE else 1f)
            .scaleY(if (pressed) PRESS_SCALE else 1f)
            .setDuration(PRESS_MS).start()
        invalidate()
    }

    private fun springBack() {
        animate().translationX(0f).translationY(0f)
            .setDuration(SPRING_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .start()
        animate().scaleX(1f).scaleY(1f).setDuration(PRESS_MS).start()
        iconPressed = false
        invalidate()
    }

    /** HMC's rubber band: the pill follows, but never as far as the finger. */
    private fun rubber(delta: Float, limit: Float): Float =
        if (limit <= 0f || delta == 0f) 0f else limit * delta / (limit + abs(delta))

    /** getLocationOnScreen needs a ViewRoot; a detached view (unit tests) reads 0,0. */
    private fun locationOnScreen(): IntArray {
        val loc = IntArray(2)
        runCatching { getLocationOnScreen(loc) }
        return loc
    }

    fun setSnapshot(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        this.profile = profile
        palette = resolveAodPalette(profile.palette)
        title = snapshot.title.ifBlank { snapshot.original }
        artist = snapshot.artist
        playing = snapshot.playbackActive && snapshot.speed > 0f

        if (snapshot.artworkKey != artworkKey) {
            artworkKey = snapshot.artworkKey
            artwork = null
            artTint = DEFAULT_TINT
            val bytes = snapshot.artworkJpeg
            if (bytes.isNotEmpty()) {
                decodeExecutor.execute {
                    val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                    val bitmap = runCatching {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    }.getOrNull()
                    // HMC's material: the pill is tinted by the cover, not a fixed grey.
                    val tint = bitmap?.let(::averageColor) ?: DEFAULT_TINT
                    post {
                        if (artworkKey == snapshot.artworkKey) {
                            artwork = bitmap
                            artTint = tint
                            invalidate()
                        }
                    }
                }
            }
        }
        invalidate()
    }

    fun stop() {
        playing = false
        if (framePosted) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            framePosted = false
        }
        // A gesture may have been interrupted by the surface going away; leave the pill at rest.
        spinAnimator?.cancel()
        spinAnimator = null
        artSpin = 0f
        animate().cancel()
        translationX = 0f
        translationY = 0f
        scaleX = 1f
        scaleY = 1f
        iconPressed = false
        moved = false
        expandedDuringDrag = false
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

    /** The row reduced this pill to its circle: the album picture only, HMC's small island. */
    private var circleMode = false

    fun setCircleMode(value: Boolean) {
        if (value == circleMode) return
        circleMode = value
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        material.invalidateOutline()
        // HMC dresses the island only once it has a size: a material applied at 0x0 draws
        // nothing (and the blend keeps a shape from that pass). Apply on the first real size.
        if (!glassApplied && w > 1 && h > 1) {
            glassApplied = IslandGlass.apply(material, this, media = true)
            // applyElementViewBlend replaces the view's outline with the notification card's
            // 24dp round rect; HMC's MaterialElement wins that fight. Restore ours.
            material.outlineProvider = shapeProvider
            material.clipToOutline = true
            material.invalidateOutline()
        }
    }

    fun isCircleMode(): Boolean = circleMode

    private fun drawContent(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (circleMode) {
            drawCircleIsland(canvas, w, h)
            return
        }
        // HMC's MiniPlayerView.updateGeometry: horizontal padding is max(10dp, height/7) and
        // the picture is a circle at 0.62 of the height, not a plate filling the pill.
        val pad = (10f * density).coerceAtLeast(h / 7f)

        // The pill can be squeezed into a narrow slot beside the notification disc; the cover
        // gives way then, not the play/pause button.
        val artSize = minOf(h - pad * 2f, h * ICON_SHARE, w - 26f * density - 12f * density)
            .coerceAtLeast(0f)
        artRect.set(pad, pad, pad + artSize, pad + artSize)
        val bitmap = artwork
        if (bitmap != null && !bitmap.isRecycled) {
            canvas.save()
            artPath.reset()
            artPath.addCircle(artRect.centerX(), artRect.centerY(), artSize / 2f, Path.Direction.CW)
            canvas.clipPath(artPath)
            if (artSpin != 0f) {
                canvas.rotate(artSpin, artRect.centerX(), artRect.centerY())
            }
            drawCenterCrop(canvas, bitmap, artRect)
            canvas.restore()
        } else {
            artPaint.color = withAlpha(palette.accent, 0.35f)
            canvas.drawCircle(artRect.centerX(), artRect.centerY(), artSize / 2f, artPaint)
        }

        val barsWidth = 26f * density
        // HMC: the text column starts at artwork + max(10dp, height/8).
        val textLeft = artRect.right + (10f * density).coerceAtLeast(h / 8f)
        val textRight = w - barsWidth - 12f * density
        if (textRight > textLeft) {
            titlePaint.color = Color.WHITE
            artistPaint.color = Color.argb(204, 255, 255, 255)
            val available = textRight - textLeft
            val titleText = TextUtils.ellipsize(title, titlePaint, available, TextUtils.TruncateAt.END)
            val artistText = TextUtils.ellipsize(artist, artistPaint, available, TextUtils.TruncateAt.END)
            val hasArtist = artistText.isNotEmpty()
            val titleY = if (hasArtist) h * 0.44f else h * 0.56f
            canvas.drawText(titleText.toString(), textLeft, titleY, titlePaint)
            if (hasArtist) {
                canvas.drawText(artistText.toString(), textLeft, h * 0.72f, artistPaint)
            }
        }

        drawPlaybackIcon(canvas, w - barsWidth - 2f * density, h / 2f)
    }

    /**
     * HMC's small island: the same glass and the cover's picture at [ICON_SHARE] of the height,
     * cut to a circle. No words and no button - the disc is a place, not a control surface; a
     * tap hands it the big place and a sweep is the row's.
     */
    private fun drawCircleIsland(canvas: Canvas, w: Float, h: Float) {
        val radius = min(w, h) / 2f
        val cx = w / 2f
        val cy = h / 2f
        val side = min(w, h) * ICON_SHARE
        artRect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
        val bitmap = artwork
        if (bitmap != null && !bitmap.isRecycled) {
            canvas.save()
            artPath.reset()
            artPath.addCircle(cx, cy, side / 2f, Path.Direction.CW)
            canvas.clipPath(artPath)
            if (artSpin != 0f) canvas.rotate(artSpin, cx, cy)
            drawCenterCrop(canvas, bitmap, artRect)
            canvas.restore()
        } else {
            artPaint.color = withAlpha(palette.accent, 0.35f)
            canvas.drawCircle(cx, cy, side / 2f, artPaint)
        }
    }

    /**
     * The pill's right end: a pause icon while playing, a play triangle while paused - the
     * same affordance HyperMusicCover's mini player shows, and the whole pill is the tap target.
     */
    private fun drawPlaybackIcon(canvas: Canvas, right: Float, centerY: Float) {
        if (iconPressed) {
            // The button answers the finger: a pressed disc behind it, the way HMC's toggle
            // ImageView swells while it is held.
            barPaint.color = Color.argb(46, 255, 255, 255)
            canvas.drawCircle(right - 8f * density, centerY, 17f * density, barPaint)
        }
        barPaint.color = Color.WHITE
        val h = 14f * density
        if (playing) {
            val barWidth = 3.2f * density
            val gap = 3.6f * density
            val left = right - (barWidth * 2f + gap)
            val r1 = RectF(left, centerY - h / 2f, left + barWidth, centerY + h / 2f)
            val r2 = RectF(left + barWidth + gap, centerY - h / 2f,
                left + barWidth * 2f + gap, centerY + h / 2f)
            val radius = barWidth / 2f
            canvas.drawRoundRect(r1, radius, radius, barPaint)
            canvas.drawRoundRect(r2, radius, radius, barPaint)
        } else {
            val path = Path()
            val w = 12f * density
            val left = right - w
            path.moveTo(left, centerY - h / 2f)
            path.lineTo(left + w, centerY)
            path.lineTo(left, centerY + h / 2f)
            path.close()
            canvas.drawPath(path, barPaint)
        }
    }

    private fun drawCenterCrop(canvas: Canvas, bitmap: Bitmap, dst: RectF) {
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val scale = maxOf(dst.width() / bw, dst.height() / bh)
        val sw = dst.width() / scale
        val sh = dst.height() / scale
        val sx = (bw - sw) / 2f
        val sy = (bh - sh) / 2f
        canvas.drawBitmap(
            bitmap,
            android.graphics.Rect(sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt()),
            dst,
            artPaint
        )
    }

    /** A coarse average of the cover, sampled on a grid - enough to tint the pill. */
    private fun averageColor(bitmap: Bitmap): Int {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return DEFAULT_TINT
        val stepX = maxOf(1, w / 16)
        val stepY = maxOf(1, h / 16)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0L
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val c = bitmap.getPixel(x, y)
                r += (c ushr 16) and 0xFF
                g += (c ushr 8) and 0xFF
                b += c and 0xFF
                n++
                x += stepX
            }
            y += stepY
        }
        if (n == 0L) return DEFAULT_TINT
        return Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    private fun blend(base: Int, tint: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        fun channel(shift: Int): Int {
            val a = (base ushr shift) and 0xFF
            val b = (tint ushr shift) and 0xFF
            return (a + (b - a) * f).toInt().coerceIn(0, 255)
        }
        return Color.rgb(channel(16), channel(8), channel(0))
    }

    private fun withAlpha(color: Int, factor: Float): Int {
        val a = ((color ushr 24) and 0xFF) * factor.coerceIn(0f, 1f)
        return (a.toInt().coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
    }
    private companion object {
        val DEFAULT_TINT: Int = Color.rgb(24, 24, 26)
        /** HMC's MiniPlayerView: the picture is 0.62 of the pill's height, a circle. */
        const val ICON_SHARE = 0.62f
        const val PRESS_SCALE = 0.97f
        const val PRESS_MS = 90L
        const val SPRING_MS = 180L
        const val APPEAR_MS = 260L
        const val DISAPPEAR_MS = 170L
        const val SPIN_MS = 520L
        const val TAP_MS = 450L
        const val ICON_HIT_DP = 44f
        const val DRAG_OPEN_DP = 72f
        const val DRAG_FOLLOW_DP = 48f
        const val DRAG_BACK_DP = 28f
        const val DRAG_SIDE_DP = 24f
        const val SWIPE_DP = 48f
        const val FLING_DP = 900f
    }

}
