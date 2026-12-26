package com.eza.hyperglow.root.transition

/**
 * The lock screen's current active singing line position in screen coordinates, shared with
 * AOD so 「对齐锁屏歌词位置」 can align the AOD line's vertical centre to the row that is
 * actually being sung (not to a profile anchor that lands near the top of the screen).
 */
internal object SurfaceAlignmentAnchor {
    @Volatile
    var lockscreenActiveLineCenterY: Float? = null
        private set

    /**
     * During lockscreen -> AOD, lockscreen refreshes can publish a transient row centre while
     * it fades; pinning keeps the destination AOD line exactly on the source row sampled at
     * transition start instead of drifting a few pixels after wrapping/scroll changes.
     */
    @Volatile
    private var pinnedCenterY: Float? = null

    fun updateLockscreenActiveLine(rect: TransitionRect?) {
        if (pinnedCenterY != null) return
        if (rect == null || rect.height <= 0.5f || !rect.centerY.isFinite()) return
        lockscreenActiveLineCenterY = rect.centerY
    }

    fun pinLockscreenActiveLine(centerY: Float) {
        if (!centerY.isFinite()) return
        pinnedCenterY = centerY
        lockscreenActiveLineCenterY = centerY
    }

    fun unpinLockscreenActiveLine() {
        pinnedCenterY = null
    }

    fun clearLockscreenActiveLine() {
        pinnedCenterY = null
        lockscreenActiveLineCenterY = null
    }
}
