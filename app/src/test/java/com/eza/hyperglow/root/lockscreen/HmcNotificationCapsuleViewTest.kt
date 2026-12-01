package com.eza.hyperglow.root.lockscreen

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The notification disc's size contract.
 *
 * HyperMusicCover's small island is a circle as tall as the media pill. The controller lays
 * this view out to the pill's height; the first version measured itself at its preferred width
 * regardless of the parent's spec, so it ignored that (p53 device screenshot).
 */
@RunWith(RobolectricTestRunner::class)
class HmcNotificationCapsuleViewTest {

    private fun capsule(): HmcNotificationCapsuleView {
        val view = HmcNotificationCapsuleView(RuntimeEnvironment.getApplication())
        view.visibility = View.VISIBLE
        return view
    }

    @Test
    fun exactSizeSpecIsHonored() {
        val view = capsule()
        view.setContent(null, 4)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(148, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(148, View.MeasureSpec.EXACTLY)
        )
        assertEquals("the controller's disc size must survive onMeasure", 148, view.measuredWidth)
        assertEquals(148, view.measuredHeight)
    }

    @Test
    fun unspecifiedSizeIsASquareDisc() {
        val view = capsule()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        assertEquals(view.desiredWidthPx(), view.measuredWidth)
        assertEquals(view.desiredWidthPx(), view.desiredHeightPx())
        assertTrue(view.measuredWidth > 0)
    }
}
