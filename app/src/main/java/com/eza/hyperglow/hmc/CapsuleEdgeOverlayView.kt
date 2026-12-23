package com.eza.hyperglow.hmc

import android.content.Context
import android.graphics.Canvas
import android.view.View

/**
 * Full-window layer that draws the media capsule's edge progress glow. A View's own draw canvas
 * is clipped to its bounds, so [MiniPlayerView] cannot paint glow outside its own capsule shape;
 * this sibling follows the pill in host coordinates and lets [CapsuleEdgeProgress] render its
 * outward stroke + halo around the capsule material.
 */
internal class CapsuleEdgeOverlayView(context: Context) : View(context) {
    var target: MiniPlayerView? = null
    private var followMotion = false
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

    fun setFollowMotion(motion: Boolean) {
        if (followMotion == motion) return
        followMotion = motion
        invalidate()
    }

    /** Called once per host pre-draw: redraws only when the pill's host rect or visibility changed. */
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
        val key = "${targetLocation[0] - selfLocation[0]},${targetLocation[1] - selfLocation[1]}" +
            ",${pill.width},${pill.height},${pill.capsuleCornerRadius()}"
        if (!lastDrawable || key != lastGeometryKey) {
            lastDrawable = true
            lastGeometryKey = key
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (followMotion) return
        val pill = target ?: return
        if (!pill.isEdgeProgressDrawable()) return
        if (width <= 0 || height <= 0) return
        pill.getLocationInWindow(targetLocation)
        getLocationInWindow(selfLocation)
        val dx = (targetLocation[0] - selfLocation[0]).toFloat()
        val dy = (targetLocation[1] - selfLocation[1]).toFloat()
        val save = canvas.save()
        canvas.translate(dx, dy)
        try {
            CapsuleEdgeProgress.draw(
                canvas = canvas,
                width = pill.width,
                height = pill.height,
                capsuleRadius = pill.capsuleCornerRadius(),
                density = resources.displayMetrics.density,
                scheduleView = this
            )
        } finally {
            canvas.restoreToCount(save)
        }
    }
}
