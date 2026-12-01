package com.eza.hyperglow.root.lockscreen

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The capsule's gesture grammar, copied from HyperMusicCover's mini player:
 * tap the button -> play/pause, tap the body -> open the card, pull up -> open it,
 * flick sideways -> skip, short drag -> spring back and do nothing.
 *
 * These exist because the first cut consumed the DOWN at the shade dispatch but never set its
 * routing flag, so the UP never arrived and every tap on the pill was a no-op.
 */
@RunWith(RobolectricTestRunner::class)
class HmcMiniPlayerViewTouchTest {

    private fun pill(): Pair<HmcMiniPlayerView, Float> {
        val view = HmcMiniPlayerView(RuntimeEnvironment.getApplication())
        view.layout(0, 0, 2000, 151)
        view.visibility = View.VISIBLE
        return view to view.resources.displayMetrics.density
    }

    private fun tap(view: HmcMiniPlayerView, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        view.handleTouch(MotionEvent.ACTION_DOWN, x, y, now)
        view.handleTouch(MotionEvent.ACTION_UP, x, y, now + 40L)
    }

    @Test
    fun playButtonTogglesOnTap() {
        val (view, d) = pill()
        var toggles = 0
        var expands = 0
        view.setOnTogglePlayback { toggles++ }
        view.setOnExpandRequest { expands++ }

        tap(view, view.width - 10f * d, 70f)

        assertEquals("the right-hand button is play/pause", 1, toggles)
        assertEquals("the button is not also a card open", 0, expands)
    }

    @Test
    fun bodyTapOpensTheCard() {
        val (view, _) = pill()
        var toggles = 0
        var expands = 0
        view.setOnTogglePlayback { toggles++ }
        view.setOnExpandRequest { expands++ }

        tap(view, 100f, 70f)

        assertEquals(0, toggles)
        assertEquals(1, expands)
    }

    @Test
    fun horizontalFlingSkips() {
        val (view, _) = pill()
        var skips = 0
        var expands = 0
        view.setOnSkipRequest { next -> if (next) skips++ }
        view.setOnExpandRequest { expands++ }
        val now = SystemClock.uptimeMillis()

        view.handleTouch(MotionEvent.ACTION_DOWN, 1800f, 70f, now)
        view.handleTouch(MotionEvent.ACTION_MOVE, 1400f, 72f, now + 50L)
        view.handleTouch(MotionEvent.ACTION_UP, 1400f, 72f, now + 90L)

        assertEquals("a left flick is the next track", 1, skips)
        assertEquals(0, expands)
    }

    @Test
    fun pullUpOpensTheCardAndFollowsFirst() {
        val (view, d) = pill()
        var expands = 0
        view.setOnExpandRequest { expands++ }
        val now = SystemClock.uptimeMillis()

        view.handleTouch(MotionEvent.ACTION_DOWN, 900f, 140f, now)
        view.handleTouch(MotionEvent.ACTION_MOVE, 900f, 140f - 40f * d, now + 40L)
        assertTrue("short of the threshold the pill follows the finger", view.translationY < 0f)

        view.handleTouch(
            MotionEvent.ACTION_MOVE, 900f, 140f - 100f * d, now + 80L
        )
        view.handleTouch(
            MotionEvent.ACTION_UP, 900f, 140f - 100f * d, now + 120L
        )

        assertEquals("past 72dp the card opens once", 1, expands)
    }

    @Test
    fun shortDragSpringsBackWithoutActing() {
        val (view, d) = pill()
        var expands = 0
        var skips = 0
        view.setOnExpandRequest { expands++ }
        view.setOnSkipRequest { skips++ }
        val now = SystemClock.uptimeMillis()

        view.handleTouch(MotionEvent.ACTION_DOWN, 900f, 140f, now)
        view.handleTouch(MotionEvent.ACTION_MOVE, 900f + 20f * d, 140f, now + 40L)
        view.handleTouch(MotionEvent.ACTION_UP, 900f + 20f * d, 140f, now + 80L)

        assertEquals(0, expands)
        assertEquals("20dp is a nudge, not a skip", 0, skips)
    }
}
