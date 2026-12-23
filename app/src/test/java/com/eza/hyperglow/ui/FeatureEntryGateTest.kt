package com.eza.hyperglow.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureEntryGateTest {

    @Test
    fun `closing entry disables feature and stashes current value`() {
        val outcome = FeatureEntryGate.resolveOnEntryToggle(
            entryEnabled = false,
            currentFeatureValue = true,
            stashedValue = null,
        )
        assertEquals(false, outcome.featureValue)
        assertEquals(true, outcome.stashValue)
        assertFalse(outcome.clearStash)
    }

    @Test
    fun `closing entry again keeps the earliest stash`() {
        val outcome = FeatureEntryGate.resolveOnEntryToggle(
            entryEnabled = false,
            currentFeatureValue = false,
            stashedValue = true,
        )
        assertEquals(false, outcome.featureValue)
        assertEquals(true, outcome.stashValue)
        assertFalse(outcome.clearStash)
    }

    @Test
    fun `reopening entry restores stashed value and clears stash`() {
        val outcome = FeatureEntryGate.resolveOnEntryToggle(
            entryEnabled = true,
            currentFeatureValue = false,
            stashedValue = true,
        )
        assertEquals(true, outcome.featureValue)
        assertEquals(null, outcome.stashValue)
        assertTrue(outcome.clearStash)
    }

    @Test
    fun `reopening entry without stash leaves feature untouched`() {
        val outcome = FeatureEntryGate.resolveOnEntryToggle(
            entryEnabled = true,
            currentFeatureValue = false,
            stashedValue = null,
        )
        assertEquals(null, outcome.featureValue)
        assertEquals(null, outcome.stashValue)
        assertFalse(outcome.clearStash)
    }

    @Test
    fun `stash key is prefixed`() {
        assertEquals("feature_entry_stash_hmc", FeatureEntryGate.stashKey("hmc"))
    }
}
