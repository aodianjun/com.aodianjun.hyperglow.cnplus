package com.eza.hyperglow.hmc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Regression for the nullable ConcurrentHashMap getOrPut crash (same pattern as issue #276). */
class HmcXpFieldCacheTest {

    private class Target {
        @JvmField
        val present: String = "ok"
    }

    @Test
    fun missingFieldReturnsNullInsteadOfThrowing() {
        val target = Target()

        assertNull(HmcXp.getObjectField(target, "missingField"))
        // Repeat hits the cached negative entry and must remain null-safe.
        assertNull(HmcXp.getObjectField(target, "missingField"))
        assertNull(HmcXp.getObjectField(null, "missingField"))
    }

    @Test
    fun presentFieldStillReadsAndWrites() {
        val target = Target()

        assertEquals("ok", HmcXp.getObjectField(target, "present"))
        HmcXp.setObjectField(target, "present", "updated")
        assertEquals("updated", HmcXp.getObjectField(target, "present"))
    }
}
