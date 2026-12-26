package com.eza.hyperglow.root.material

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SFG API v1 的 42 槽参数算法(文档 §4):离线可测的纯函数。 */
class HyperLightGlassTest {

    private val base = FloatArray(HYPERLIGHT_GLASS_PARAMS) { it.toFloat() / 10f }

    private fun snapshot(
        unify: Boolean = false,
        materialActive: Boolean = true,
        offsets: FloatArray = FloatArray(HYPERLIGHT_GLASS_PARAMS),
        mask: Long = HYPERLIGHT_DEFAULT_SLOT_MASK,
    ) = HyperLightSnapshot(
        available = true,
        softGlassEnabled = true,
        unifyEnabled = unify,
        materialActive = materialActive,
        slotMask = mask,
        slotOffsets = offsets,
        unifiedBaseParams = base.copyOf(),
        bgBrightnessLockscreen = 0.2f,
        bgBrightnessAod = -0.4f,
        offsetLockscreen = 0.48f,
        bgBrightnessDefault = 0.3f,
        sceneAutoEnabled = true,
        sceneAutoDarken = 0.25f,
        notificationTint = HyperLightTintSpec(enabled = true, color = 0xFF336699.toInt(), strength = 0.5f),
    )

    @Test
    fun unknownApiVersionIsNotTakenOver() {
        assertTrue(hyperLightSnapshotSupported(snapshot()))
        assertFalse(hyperLightSnapshotSupported(snapshot().copy(apiVersion = 2)))
        assertFalse(hyperLightSnapshotSupported(snapshot().copy(available = false)))
        assertFalse(hyperLightSnapshotSupported(snapshot().copy(softGlassEnabled = false)))
    }

    @Test
    fun syncSwitchDefaultsOffAndGatesTakeover() {
        // The user-facing switch must be opt-in: default config keeps local materials.
        assertFalse(com.eza.hyperglow.aod.AodRenderConfig().hyperLightSync)
        val ready = snapshot()
        assertTrue(hyperLightSnapshotSupported(ready))
        assertFalse(hyperLightGateReady(false, ready))
        assertTrue(hyperLightGateReady(true, ready))
        assertFalse(hyperLightGateReady(true, snapshot().copy(softGlassEnabled = false)))
        assertFalse(hyperLightGateReady(true, snapshot().copy(available = false)))
    }

    @Test
    fun applyParamZeroFallsBackToSliderOtherwiseScalesByTen() {
        assertEquals(0.9f, hyperLightApplyParam(0f, 0.9f), 0f)
        assertEquals(0.6f, hyperLightApplyParam(0.4f, 5f), 1e-6f)
        assertEquals(0.4f, hyperLightApplyParam(0.4f, 0f), 0f)
    }

    @Test
    fun unavailableSnapshotOnlyCopiesTheBase() {
        val out = hyperLightTuneParams(
            HyperLightSnapshot(), original = FloatArray(HYPERLIGHT_GLASS_PARAMS) { 7f },
            scene = HyperLightScene.LOCKSCREEN, tint = HyperLightTint.NOTIFICATION,
            dozeAmount = 0.5f, isLightBackground = true,
        )
        assertTrue(out.all { it == 7f })
    }

    @Test
    fun offsetsApplyOnlyToMaskedSlotsAndScaleNonZeroBase() {
        val offsets = FloatArray(HYPERLIGHT_GLASS_PARAMS)
        offsets[5] = 10f // 0.5 * (1 + 10/10) = 1.0
        offsets[7] = 2f // 0.7 * (1 + 2/10) = 0.84
        val mask = (1L shl 5) or (1L shl 7)
        val out = hyperLightTuneParams(
            snapshot(offsets = offsets, mask = mask), original = base.copyOf(),
            scene = HyperLightScene.RAW_GLOBAL, tint = HyperLightTint.NONE,
            dozeAmount = 0f, isLightBackground = false, followUnifyBase = false,
        )
        assertEquals(1.0f, out[5], 1e-6f)
        assertEquals(0.84f, out[7], 1e-6f)
        assertEquals(base[6], out[6], 0f) // not in the mask
        assertEquals(base[34], out[34], 0f) // RAW_GLOBAL leaves slot 34 alone
    }

    @Test
    fun unifyUsesUnifiedBaseEvenWhenOriginalIsGiven() {
        val unified = FloatArray(HYPERLIGHT_GLASS_PARAMS) { 0.33f }
        val snap = snapshot(unify = true, materialActive = false).copy(unifiedBaseParams = unified)
        val original = FloatArray(HYPERLIGHT_GLASS_PARAMS) { 0.99f }
        val out = hyperLightTuneParams(
            snap, original, HyperLightScene.RAW_GLOBAL, HyperLightTint.NONE, 0f, false,
            followUnifyBase = true,
        )
        assertEquals(0.33f, out[0], 0f)
        // Without followUnifyBase the caller's own base wins.
        val out2 = hyperLightTuneParams(
            snap, original, HyperLightScene.RAW_GLOBAL, HyperLightTint.NONE, 0f, false,
            followUnifyBase = false,
        )
        assertEquals(0.99f, out2[0], 0f)
    }

    @Test
    fun lockscreenSceneBrightnessInterpolatesToAodWithDoze() {
        val snap = snapshot(unify = false, materialActive = false)
        fun at(doze: Float) = hyperLightTuneParams(
            snap, null, HyperLightScene.LOCKSCREEN, HyperLightTint.NONE, doze, false,
        )[34]
        assertEquals(0.2f, at(0f), 1e-6f)
        assertEquals(-0.1f, at(0.5f), 1e-6f)
        assertEquals(-0.4f, at(1f), 1e-6f)
        // Unified mode adds the lockscreen scene compensation.
        val unified = hyperLightTuneParams(
            snapshot(unify = true, materialActive = false), null,
            HyperLightScene.LOCKSCREEN, HyperLightTint.NONE, 0f, false,
        )[34]
        assertEquals(0.68f, unified, 1e-6f)
    }

    @Test
    fun defaultSceneHonoursAutoDarkenOnLightBackgrounds() {
        // slot 34 of the default base is zero, so the slider value is taken as-is.
        val snap = snapshot(materialActive = false).copy(unifiedBaseParams = hyperLightDefaultBase())
        val dark = hyperLightTuneParams(snap, null, HyperLightScene.NOTIFICATION, HyperLightTint.NONE, 0f, false)
        val light = hyperLightTuneParams(snap, null, HyperLightScene.NOTIFICATION, HyperLightTint.NONE, 0f, true)
        assertEquals(0.3f, dark[34], 1e-6f)
        assertEquals(0.05f, light[34], 1e-6f)
    }

    @Test
    fun tintMixesColourIntoGlassChannels() {
        val snap = snapshot(materialActive = false)
        val out = hyperLightTuneParams(
            snap, null, HyperLightScene.RAW_GLOBAL, HyperLightTint.NOTIFICATION, 0f, false,
        )
        val k = 0.5f
        assertEquals(hyperLightMix(base[11], 0x33 / 255f, k), out[11], 1e-6f)
        assertEquals(hyperLightMix(base[12], 0x66 / 255f, k), out[12], 1e-6f)
        assertEquals(hyperLightMix(base[13], 0x99 / 255f, k), out[13], 1e-6f)
        assertEquals(hyperLightMix(base[16], 1f, k), out[16], 1e-6f)
        assertEquals(hyperLightMix(base[15], 0f, k), out[15], 1e-6f)
        // Tint.NONE leaves the channels as they were.
        val plain = hyperLightTuneParams(
            snap, null, HyperLightScene.RAW_GLOBAL, HyperLightTint.NONE, 0f, false,
        )
        assertEquals(base[11], plain[11], 0f)
        assertFalse(plain[16] == out[16])
    }

    @Test
    fun blurPercentsScaleBothGlassAndBackgroundRadii() {
        assertEquals(36, hyperLightScaleGlassBlur(36, 100))
        assertEquals(72, hyperLightScaleGlassBlur(36, 200))
        assertEquals(18, hyperLightScaleGlassBlur(36, 50))
        assertEquals(0, hyperLightScaleGlassBlur(36, 0))
        assertEquals(1, hyperLightScaleGlassBlur(1, 50)) // never below one pixel unless off
        assertEquals(50, hyperLightScaleBackgroundBlur(100, 50))
        assertEquals(200, hyperLightScaleBackgroundBlur(100, 200))
        assertEquals(0, hyperLightScaleBackgroundBlur(100, 0))
    }
}
