package com.eza.hyperglow.hmc

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.view.View
import kotlin.math.roundToInt

/**
 * Full-window layer that draws the media capsule's edge progress glow. A View's own draw canvas
 * is clipped to its bounds, so [MiniPlayerView] cannot paint glow outside its own capsule shape;
 * this sibling follows the pill in host coordinates and lets [CapsuleEdgeProgress] render its
 * outward stroke + halo around the capsule material.
 */
internal class CapsuleEdgeOverlayView(context: Context) : View(context) {
    var target: MiniPlayerView? = null
    private var followMatrixActive = false
    private val followMatrix = Matrix()
    private val followValues = FloatArray(9)
    private var lastDrawable = false
    private var lastGeometryKey = ""
    private val targetLocation = IntArray(2)
    private val selfLocation = IntArray(2)

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /**
     * Mirrors the pill's animation matrix so the glow moves/scales with it instead of being
     * dropped abruptly when the lock screen starts its AOD transition.
     */
    fun setFollowMotion(motion: Boolean, values: FloatArray? = null) {
        val nextActive = motion && values != null
        var changed = nextActive != followMatrixActive
        if (nextActive && values != null) {
            if (followValues.size != values.size || !followValues.contentEquals(values)) {
                for (i in 0 until 9) followValues[i] = if (i < values.size) values[i] else 0f
                followMatrix.setValues(followValues)
                changed = true
            }
        }
        followMatrixActive = nextActive
        if (changed) invalidate()
    }

    /** Called once per host pre-draw: redraws when the pill's rect, alpha or visibility changes. */
    fun syncTarget() {
        val pill = target ?: return
        val drawable = pill.isEdgeProgressDrawable()
        if (!drawable) {
            if (lastDrawable) {
                lastDrawable = false
                lastGeometryKey = ""
                invalidate()
            }
            return
        }
        pill.getLocationInWindow(targetLocation)
        getLocationInWindow(selfLocation)
        val alphaKey = (pill.transitionAlpha.coerceIn(0f, 1f) *
            pill.alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        val key = "${targetLocation[0] - selfLocation[0]},${targetLocation[1] - selfLocation[1]}" +
            ",${pill.width},${pill.height},${pill.capsuleCornerRadius()},$alphaKey"
        if (!lastDrawable || key != lastGeometryKey) {
            lastDrawable = true
            lastGeometryKey = key
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val pill = target ?: return
        if (!pill.isEdgeProgressDrawable()) return
        if (width <= 0 || height <= 0) return
        val alpha = (pill.transitionAlpha.coerceIn(0f, 1f) *
            pill.alpha.coerceIn(0f, 1f))
        if (alpha <= 0.001f) return
        pill.getLocationInWindow(targetLocation)
        getLocationInWindow(selfLocation)
        val dx = (targetLocation[0] - selfLocation[0]).toFloat()
        val dy = (targetLocation[1] - selfLocation[1]).toFloat()
        val save = canvas.save()
        canvas.translate(dx, dy)
        if (followMatrixActive) canvas.concat(followMatrix)
        try {
            CapsuleEdgeProgress.draw(
                canvas = canvas,
                width = pill.width,
                height = pill.height,
                capsuleRadius = pill.capsuleCornerRadius(),
                density = resources.displayMetrics.density,
                scheduleView = this,
                alphaMultiplier = alpha
            )
        } finally {
            canvas.restoreToCount(save)
        }
    }
}
