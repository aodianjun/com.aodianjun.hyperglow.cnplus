package com.eza.hyperglow.root.lockscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The lock screen's notification island: the round disc HyperMusicCover puts beside the media
 * pill (its row's "small island", a ShortcutDisc as tall as the pill).
 *
 * HyperMusicCover folds the OEM stack into that disc and shows the newest notification's app
 * icon in it - no "N 个通知" line, no title. This is the same idea in miniature: the OEM
 * `NotificationNumStateView` is hidden and the rows are folded while this disc stands in the
 * row, the icon carries the identity, and the folded count rides as a badge.
 */
internal class HmcNotificationCapsuleView(context: Context) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private var icon: Drawable? = null

    /** Material's filled `notifications` glyph in its 24x24 viewport. */
    private val filledBellPath = Path().apply {
        // clapper
        moveTo(12f, 22f)
        cubicTo(13.1f, 22f, 14f, 21.1f, 14f, 20f)
        lineTo(10f, 20f)
        cubicTo(10f, 21.1f, 10.9f, 22f, 12f, 22f)
        close()
        // body + skirt
        moveTo(18f, 16f)
        lineTo(18f, 11f)
        cubicTo(18f, 7.93f, 16.37f, 5.36f, 13.5f, 4.68f)
        lineTo(13.5f, 4f)
        cubicTo(13.5f, 3.17f, 12.83f, 2.5f, 12f, 2.5f)
        cubicTo(11.17f, 2.5f, 10.5f, 3.17f, 10.5f, 4f)
        lineTo(10.5f, 4.68f)
        cubicTo(7.63f, 5.36f, 6f, 7.93f, 6f, 11f)
        lineTo(6f, 16f)
        lineTo(4f, 18f)
        lineTo(4f, 19f)
        lineTo(20f, 19f)
        lineTo(20f, 18f)
        close()
    }
    private val bellMatrix = Matrix()

    private var badgeCount = 0
    private var label = ""
    /** The big place: a pill with the icon at the left and the count/title beside it. */
    private var big = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12.8f * scaledDensity
        color = Color.WHITE
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * scaledDensity
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
    }
    private val iconPath = Path()
    private val drawRect = Rect()
    private val iconRect = RectF()

    /** The glass; HMC's ShortcutDisc wears the same material as the pill. */
    /** The island's own corner; the blend tries to put the card's 24dp one on it. */
    private val shapeProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            // A pill and a disc are both height/2 rounded (the disc is a square).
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
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
        addView(material, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        material.invalidateOutline()
        // HMC's ShortcutDisc dresses only once the shape has a size; applying at 0x0 left the
        // disc without material (2026-11-25).
        if (!glassApplied && w > 1 && h > 1) {
            glassApplied = IslandGlass.apply(material, this, media = true)
            // applyElementViewBlend replaces the view's outline with the notification card's
            // 24dp round rect; HMC's MaterialElement wins that fight. Restore ours.
            material.outlineProvider = shapeProvider
            material.clipToOutline = true
            material.invalidateOutline()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        drawContent(canvas)
    }

    fun setContent(newIcon: Drawable?, count: Int, text: String = "") {
        val clean = count.coerceIn(0, 99)
        val cleanText = text.trim()
        if (newIcon === icon && clean == badgeCount && cleanText == label) return
        icon = newIcon
        badgeCount = clean
        label = cleanText
        requestLayout()
        invalidate()
    }

    /** Whether the row gave this island the big place; the drawing follows the layout width. */
    fun setBig(value: Boolean) {
        if (value == big) return
        big = value
        invalidate()
    }

    fun isBigMode(): Boolean = big

    fun isSmallMode(): Boolean = !big

    /** A disc as tall as the media pill; the controller lays it out to the pill's height. */
    fun desiredWidthPx(): Int = (DISC_DP * density).roundToInt()

    fun desiredHeightPx(): Int = (DISC_DP * density).roundToInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Honor an EXACTLY spec: the controller gives the disc the pill's height, and a view
        // that measured itself at its preferred size ignored that (p53).
        val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(widthMeasureSpec)
        } else {
            desiredWidthPx()
        }
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            desiredHeightPx()
        }
        // Go through FrameLayout so the material child is measured with us. Setting the
        // dimension alone left the glass 0x0 inside the disc - the notification island drew
        // its icon over the wallpaper with no material (2026-11-25).
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
    }

    private fun drawContent(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (big) {
            drawBig(canvas, w, h)
            return
        }
        val cx = w / 2f
        val cy = h / 2f

        val bitmap = icon
        if (bitmap != null) {
            // HyperMusicCover's disc shows the picture at 62% of the height; the same share
            // here, cut to a circle.
            val side = min(w, h) * ICON_SHARE
            iconRect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
            canvas.save()
            iconPath.reset()
            iconPath.addCircle(cx, cy, side / 2f, Path.Direction.CW)
            canvas.clipPath(iconPath)
            bitmap.setBounds(
                iconRect.left.roundToInt(), iconRect.top.roundToInt(),
                iconRect.right.roundToInt(), iconRect.bottom.roundToInt()
            )
            bitmap.draw(canvas)
            canvas.restore()
            bitmap.setBounds(drawRect)
        } else {
            drawFilledBell(canvas, cx, cy, min(w, h) * ICON_SHARE)
        }

        if (badgeCount > 0) {
            val r = (BADGE_DP / 2f) * density
            val bx = w - r - 1.5f * density
            val by = h - r - 1.5f * density
            badgePaint.color = Color.rgb(230, 66, 58)
            canvas.drawCircle(bx, by, r, badgePaint)
            canvas.drawText(
                badgeCount.toString(),
                bx,
                by + badgeTextPaint.textSize * 0.36f,
                badgeTextPaint
            )
        }
    }

    /**
     * The big place: a pill in the media pill's own glass, the app icon at the left and the
     * count (or the focus notification's title) beside it - HMC's stack island as the pill.
     */
    private fun drawBig(canvas: Canvas, w: Float, h: Float) {
        val pad = (10f * density).coerceAtLeast(h / 7f)
        val side = h * ICON_SHARE
        val iconCx = pad + side / 2f
        val cy = h / 2f
        val bitmap = icon
        if (bitmap != null) {
            iconRect.set(iconCx - side / 2f, cy - side / 2f, iconCx + side / 2f, cy + side / 2f)
            canvas.save()
            iconPath.reset()
            iconPath.addCircle(iconCx, cy, side / 2f, Path.Direction.CW)
            canvas.clipPath(iconPath)
            bitmap.setBounds(
                iconRect.left.roundToInt(), iconRect.top.roundToInt(),
                iconRect.right.roundToInt(), iconRect.bottom.roundToInt()
            )
            bitmap.draw(canvas)
            canvas.restore()
            bitmap.setBounds(drawRect)
        } else {
            drawFilledBell(canvas, iconCx, cy, side)
        }
        val text = label.ifBlank {
            if (badgeCount > 0) "$badgeCount 个通知" else "通知"
        }
        val textLeft = pad + side + (10f * density).coerceAtLeast(h / 8f)
        val available = (w - textLeft - pad).coerceAtLeast(0f)
        val shown = TextUtils.ellipsize(
            text, textPaint, available, TextUtils.TruncateAt.END
        )
        canvas.drawText(
            shown, 0, shown.length, textLeft,
            cy + textPaint.textSize * 0.35f, textPaint
        )
    }

    /**
     * The default notification mark: the control centre's filled bell (Material
     * `notifications`: solid dome plus the small clapper), drawn as a vector path because the
     * themed tile glyph is not exposed as a usable SystemUI drawable. `ic_notifications_alert`
     * was the outline bell with sound arcs, not this one (2026-11-27).
     */
    private fun drawFilledBell(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        val scale = size / 24f
        bellMatrix.reset()
        bellMatrix.setScale(scale, scale)
        bellMatrix.postTranslate(cx - size / 2f, cy - size / 2f)
        val save = canvas.save()
        canvas.concat(bellMatrix)
        iconPaint.color = Color.WHITE
        canvas.drawPath(filledBellPath, iconPaint)
        canvas.restoreToCount(save)
    }

    private companion object {
        /** Default disc diameter; the controller lays it out to the pill's height instead. */
        const val DISC_DP = 54f
        /** HyperMusicCover's `ShortcutDisc.ICON_SHARE` / `MiniCardMorph.CIRCLE_ICON_SHARE`. */
        const val ICON_SHARE = 0.62f
        const val BADGE_DP = 19f
    }
}
