package com.eza.hyperglow.root.lockscreen

import android.content.Context
import android.widget.FrameLayout
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Regression for issue #276: on HyperOS 3.0 the HyperOS-4-only symbol chain is absent, and
 * caching that miss in a ConcurrentHashMap as a null value used to throw NPE from
 * ConcurrentHashMap.putVal via getOrPut -> putIfAbsent on every lockscreen layout frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OemStackStateTest {

    private class FakeStack(context: Context) : FrameLayout(context) {
        @JvmField
        val mController = FakeController()
    }

    private class FakeController {
        @JvmField
        val mNsslControllerInjector = FakeInjector()
    }

    /** OS3-like: no numStateTouchHelper / notifContainerViewModel fields. */
    private class FakeInjector

    @Test
    fun missingOs4SymbolChainReturnsNullInsteadOfThrowing() {
        val stack = FakeStack(RuntimeEnvironment.getApplication())

        assertNull(OemStackState.current(stack))
        // Repeated lookups must also stay null-safe (negative cache entry).
        assertNull(OemStackState.current(stack))
    }

    @Test
    fun nullStackReturnsNull() {
        assertNull(OemStackState.current(null))
    }
}
