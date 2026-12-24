package com.eza.hyperglow.root.aod

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Structural fallback used when HyperOS 4 relocates the AOD root away from AODView. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AodHostResolverTest {

    private class AodHostWithContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mTableModeContainer: View? = null

        override fun onAttachedToWindow() = super.onAttachedToWindow()
        override fun onDetachedFromWindow() = super.onDetachedFromWindow()
    }

    private class FakeAODView(context: Context) : FrameLayout(context) {
        override fun onAttachedToWindow() = super.onAttachedToWindow()
        override fun onDetachedFromWindow() = super.onDetachedFromWindow()
    }

    private class PlainGroup(context: Context) : FrameLayout(context)

    private class NotAView

    @Test
    fun viewGroupWithContainerFieldAndAttachCallbacksIsHostCandidate() {
        assertTrue(
            AodHostResolver.isAodHostCandidate(
                AodHostWithContainer::class.java
            )
        )
    }

    @Test
    fun aodViewNamedViewGroupIsHostCandidate() {
        assertTrue(AodHostResolver.isAodHostCandidate(FakeAODView::class.java))
    }

    @Test
    fun unrelatedViewGroupOrNonViewIsNotHostCandidate() {
        assertFalse(AodHostResolver.isAodHostCandidate(PlainGroup::class.java))
        assertFalse(AodHostResolver.isAodHostCandidate(NotAView::class.java))
    }
}
