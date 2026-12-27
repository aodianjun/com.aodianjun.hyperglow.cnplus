package com.eza.hyperglow.root.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformVersionTest {

    @Test
    fun parsesIncrementalVersionWithRevision() {
        assertEquals(
            PlatformVersion.HyperOsVersion(4, 0, 6),
            PlatformVersion.parseVersion("OS4.0.6.0.XPKCNXM")
        )
        assertEquals(
            PlatformVersion.HyperOsVersion(4, 0, 4),
            PlatformVersion.parseVersion("OS4.0.4.0.XOMCNXM")
        )
    }

    @Test
    fun parsesTwoSegmentNameAndHyperOsPrefixedForms() {
        assertEquals(PlatformVersion.HyperOsVersion(4, 0, 0), PlatformVersion.parseVersion("OS4.0"))
        assertEquals(
            PlatformVersion.HyperOsVersion(4, 0, 2),
            PlatformVersion.parseVersion("HyperOS 4.0.2.0.VNBCNXM")
        )
        assertEquals(
            PlatformVersion.HyperOsVersion(4, 0, 6),
            PlatformVersion.parseVersion("4.0.6.0.XPKCNXM")
        )
    }

    @Test
    fun rejectsMissingOrUnrelatedVersionStrings() {
        assertNull(PlatformVersion.parseVersion(null))
        assertNull(PlatformVersion.parseVersion(""))
        assertNull(PlatformVersion.parseVersion("   "))
        assertNull(PlatformVersion.parseVersion("eng.build.20240101"))
        assertNull(PlatformVersion.parseVersion("V816"))
    }

    @Test
    fun atLeastComparesMajorMinorPatchInOrder() {
        val v406 = PlatformVersion.HyperOsVersion(4, 0, 6)
        assertTrue(v406.atLeast(4, 0, 6))
        assertTrue(v406.atLeast(4, 0, 4))
        assertFalse(v406.atLeast(4, 0, 7))
        assertTrue(PlatformVersion.HyperOsVersion(4, 1, 0).atLeast(4, 0, 6))
        assertTrue(PlatformVersion.HyperOsVersion(5, 0, 0).atLeast(4, 0, 6))
        assertFalse(PlatformVersion.HyperOsVersion(3, 9, 9).atLeast(4, 0, 0))
    }
}
