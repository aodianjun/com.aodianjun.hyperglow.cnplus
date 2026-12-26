package com.eza.hyperglow.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PresetDeviceSignatureTest {
    @Test
    fun normalizationDropsUnknownAndEmptyLines() {
        val normalized = PresetDeviceSignature.normalizeDeviceCode(
            """
            ABC123
            unknown

            null
            Pixel 9
            permission denied
            """.trimIndent()
        )

        assertEquals("ABC123\nPixel 9", normalized)
    }

    @Test
    fun hashIsStableForSameDeviceCodeAndDifferentForAnother() {
        val first = PresetDeviceSignature.sha256Hex("serial-1\nmodel-a")
        val second = PresetDeviceSignature.sha256Hex("serial-1\nmodel-a")
        val other = PresetDeviceSignature.sha256Hex("serial-2\nmodel-a")

        assertEquals(first, second)
        assertNotEquals(first, other)
        assertEquals(64, first.length)
    }
}
