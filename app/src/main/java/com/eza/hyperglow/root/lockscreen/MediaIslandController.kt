package com.eza.hyperglow.root.lockscreen

import android.view.View
import com.eza.hyperglow.root.HookLogger

/**
 * Two-state media island: expanded (the stock media card is visible) and collapsed (the card is
 * hidden and the capsule in the shortcut row is visible).
 *
 * The stock card is found by [setCard] from the controller (the media header's container);
 * hiding it is what makes the lyric island stand in for the card. The capsule is placed between
 * the torch/camera shortcuts by the controller, not at the top of the screen.
 *
 * Pull up on the capsule expands; pull down on the card collapses. Gestures off means a static
 * island: card hidden, capsule visible, no listeners.
 */
internal class MediaIslandController(
    private val capsule: HmcMiniPlayerView,
) {
    var collapsed: Boolean = false
        private set

    private var available = false
    private var everAvailable = false
    private var gesturesEnabled = false
    private var boundCard: View? = null
    private var lyricsMode = false
    private var autoCollapsed = false
    private var lastStateKey = ""

    fun bindGestures() {
        capsule.setOnExpandRequest { expand() }
        capsule.setOnCollapseRequest { collapse() }
        capsule.setGestureNavigationEnabled(gesturesEnabled)
    }

    /**
     * The expanded card, when a downward drag on it should fold the island. Null while the pill
     * is the resting state (no card to drag) or gestures are off.
     */
    fun cardForGesture(): View? =
        if (available && !collapsed && gesturesEnabled) boundCard else null

    /** The stock media card's container, as the controller found it this frame. */
    fun setCard(view: View?) {
        // A null here is usually transient: the card is GONE (because we hid it) and the
        // header lookup returns nothing. Keep the last known card; reset() restores it.
        if (view == null || view === boundCard) return
        restoreCard()
        boundCard = view
        if (available) apply(animate = false)
    }

    fun setGesturesEnabled(enabled: Boolean) {
        if (gesturesEnabled == enabled) return
        gesturesEnabled = enabled
        if (!enabled) {
            collapsed = true
        }
        capsule.setGestureNavigationEnabled(enabled)
        apply(animate = false)
    }

    /**
     * [startCollapsed] is used only on the false->true edge: the lyric island appearing should
     * hide the stock media card, and the user can then pull up to bring the card back.
     */
    /**
     * [startCollapsed] applies on the first time the island becomes available for this attach.
     * A screen doze (AOD) or a transient refresh makes it unavailable for a moment; forcing the
     * collapse again on every return put the card away under the user's finger.
     */
    fun setAvailable(value: Boolean, startCollapsed: Boolean = false) {
        if (available == value) return
        available = value
        if (value) {
            if (!everAvailable) {
                everAvailable = true
                collapsed = startCollapsed
                autoCollapsed = startCollapsed
            }
        }
        apply(animate = false)
    }

    /**
     * The lyric stack is on screen: the stock media card has to go, and the pill takes its
     * place. Only the false->true edge forces the collapse; a user pull-up stays expanded.
     */
    fun setLyricsMode(enabled: Boolean) {
        if (lyricsMode == enabled) return
        lyricsMode = enabled
        if (enabled) {
            if (!collapsed) {
                collapsed = true
                autoCollapsed = true
                apply(animate = false)
            }
        } else {
            // Lyrics leaving (pause, tail release) must not unfold the stock card: the pill is
            // the resting state, as HMC's mini player is. Only a user pull-up opens the card.
            autoCollapsed = false
        }
    }

    /** Fired after the collapsed state changes, so the row layout can re-run immediately. */
    var onCollapsedChanged: (() -> Unit)? = null

    fun collapse(animate: Boolean = true) {
        if (!available) return
        collapsed = true
        autoCollapsed = false
        apply(animate)
        onCollapsedChanged?.invoke()
    }

    fun expand(animate: Boolean = true) {
        if (!available) return
        collapsed = false
        autoCollapsed = false
        apply(animate)
        onCollapsedChanged?.invoke()
    }

    fun toggle(animate: Boolean = true) {
        if (collapsed) expand(animate) else collapse(animate)
    }

    fun reset() {
        collapsed = false
        available = false
        everAvailable = false
        restoreCard()
        capsule.settle(View.GONE)
    }

    private fun restoreCard() {
        boundCard?.let { card ->
            card.animate().cancel()
            if (card.alpha != 1f) card.alpha = 1f
            card.scaleX = 1f
            card.scaleY = 1f
            card.translationY = 0f
            if (card.visibility != View.VISIBLE) card.visibility = View.VISIBLE
        }
        boundCard = null
    }

    private fun apply(animate: Boolean) {
        if (!available) {
            restoreCard()
            capsule.settle(View.GONE)
            logState()
            return
        }
        val card = boundCard
        val hideCard = collapsed || !gesturesEnabled
        if (card != null) {
            // The OEM stack owns this view's layout and its own appearance animation. A second
            // alpha/scale animation here fought it - the card twitched on its way out - so the
            // card is only shown or hidden; the stack's next layout animates it.
            card.animate().cancel()
            card.translationY = 0f
            card.scaleX = 1f
            card.scaleY = 1f
            // Visibility is HyperMusicCover's lever (the setVisibility hook rewrites VISIBLE
            // into INVISIBLE while the pill stands); the row layout presses the state on the
            // next pass. No alpha here - a hidden-alpha card was still "visible" to MIUI's
            // layout and reappeared beside the pill (2026-11-30).
            if (!hideCard) {
                card.alpha = 1f
            }
        }
        if (hideCard || card == null) {
            if (capsule.visibility != View.VISIBLE) {
                capsule.visibility = View.VISIBLE
                capsule.appear()
            } else if (capsule.alpha < 1f) {
                // The card went away while the capsule was still shrinking into its end.
                capsule.appear()
            }
        } else {
            if (capsule.visibility == View.VISIBLE) {
                // HMC's way out: back into the circle at its left end, right to left.
                capsule.disappear { capsule.visibility = View.GONE }
            }
        }
        logState()
    }

    private fun logState() {
        val key = "available=$available collapsed=$collapsed gestures=$gesturesEnabled " +
            "lyrics=$lyricsMode card=${boundCard?.javaClass?.simpleName} " +
            "cardVis=${boundCard?.visibility} capsuleVis=${capsule.visibility}"
        if (key != lastStateKey) {
            lastStateKey = key
            HookLogger.i(TAG, key)
        }
    }

    private companion object {
        const val TAG = "MediaIsland"
    }
}
