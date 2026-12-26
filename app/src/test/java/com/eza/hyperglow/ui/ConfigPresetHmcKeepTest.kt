package com.eza.hyperglow.ui

import com.eza.hyperglow.aod.AodRenderPreferences
import com.eza.hyperglow.customization.CustomizationDocument
import com.eza.hyperglow.customization.CustomizationRepository
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.SpectrumSpec
import com.eza.hyperglow.customization.SurfaceProfile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * A preset carries appearance only. Applying one used to decode `null` for the five HMC
 * behaviour switches and silently turn the island off; the current choices must survive.
 */
@RunWith(RobolectricTestRunner::class)
class ConfigPresetHmcKeepTest {

    private fun document(profile: SurfaceProfile): CustomizationDocument =
        CustomizationDocument(
            id = "preset_test",
            name = "preset_test",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to profile,
                SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
            )
        )

    @Test
    fun presetApplyKeepsCurrentHmcSwitches() {
        val context = RuntimeEnvironment.getApplication()
        CustomizationRepository.saveDocument(
            context,
            document(
                SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = true,
                    clockCollapse = true,
                    musicIsland = true,
                    surfaceTransitionAnimation = false,
                    stackedCapsule = true,
                    islandGestures = true,
                    mediaCardTitleTap = true
                )
            )
        )

        val incoming = document(SurfaceProfile(enabled = true))
        val decoded = ConfigBackupDecodeResult.Success(
            preferences = AodRenderPreferences.read(context),
            customizationDocument = incoming,
            sideSettings = ConfigBackupSideSettings()
        )

        val kept = ConfigPresetStore.keepLockScreenFeatures(context, decoded)
        assertTrue(kept is ConfigBackupDecodeResult.Success)
        val profile = (kept as ConfigBackupDecodeResult.Success)
            .customizationDocument!!
            .profiles
            .getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertTrue("multi-line renderer survives a preset", profile.multiLineLyrics)
        assertTrue(profile.clockCollapse == true)
        assertTrue(profile.musicIsland == true)
        assertTrue(!profile.surfaceTransitionAnimation)
        assertTrue(profile.stackedCapsule)
        assertTrue(profile.islandGestures == true)
        assertTrue(profile.mediaCardTitleTap == true)
    }

    @Test
    fun newerAppearanceFieldsFollowExplicitPresetKeysAndKeepLiveValuesWhenOmitted() {
        val context = RuntimeEnvironment.getApplication()
        CustomizationRepository.saveDocument(
            context,
            CustomizationDocument(
                id = "keep_new_fields",
                name = "keep_new_fields",
                linkSurfaces = false,
                profiles = linkedMapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        enabled = true,
                        multiLineLyrics = true,
                        multiLineActiveYPercent = 40,
                        lyricAutoSize = true,
                        lyricTextShadow = true,
                        lyricGlassFont = true,
                        cardMaterial = "gaussian",
                        cardMaterialAlpha = 77,
                        spectrum = SpectrumSpec(enabled = true)
                    ),
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        enabled = true,
                        aodAlignLockscreenLayout = true,
                        lyricGlassFont = true
                    )
                )
            )
        )

        val incoming = CustomizationDocument(
            id = "preset_complete",
            name = "preset_complete",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = false,
                    multiLineActiveYPercent = 55,
                    lyricAutoSize = false,
                    lyricTextShadow = false,
                    lyricGlassFont = false,
                    cardMaterial = "solid",
                    cardMaterialAlpha = 100,
                    spectrum = SpectrumSpec(enabled = false)
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    enabled = true,
                    aodAlignLockscreenLayout = false,
                    lyricGlassFont = false
                )
            )
        )
        val decoded = ConfigBackupDecodeResult.Success(
            preferences = AodRenderPreferences.read(context),
            customizationDocument = incoming,
            sideSettings = ConfigBackupSideSettings()
        )

        // 旧云端预设没有这些键:保持用户当前的新外观设置,不能静默回落默认。
        val keptOld = ConfigPresetStore.keepLockScreenFeatures(
            context,
            decoded,
            JsonObject(emptyMap())
        ) as ConfigBackupDecodeResult.Success
        val oldDoc = keptOld.customizationDocument!!
        val oldLock = oldDoc.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertTrue(oldLock.lyricGlassFont)
        assertTrue(oldLock.lyricTextShadow == true)
        assertTrue(oldLock.lyricAutoSize)
        assertEquals(40, oldLock.multiLineActiveYPercent)
        assertEquals("gaussian", oldLock.cardMaterial)
        assertEquals(77, oldLock.cardMaterialAlpha)
        assertTrue(oldLock.spectrum.enabled)
        val oldAod = oldDoc.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(oldAod.aodAlignLockscreenLayout)
        assertTrue(oldAod.lyricGlassFont)
        // 行为开关仍归用户,旧预设也不能关掉。
        assertTrue(oldLock.multiLineLyrics)

        // 补全后的预设显式携带这些键:按预设应用,但行为开关仍保持用户当前值。
        val completePayload = buildJsonObject {
            put(ConfigBackupCodec.CUSTOMIZATION_KEY, buildJsonObject {
                put("profiles", buildJsonObject {
                    put("lockscreen", buildJsonObject {
                        put("multiLineLyrics", false)
                        put("multiLineActiveYPercent", 55)
                        put("lyricAutoSize", false)
                        put("lyricTextShadow", false)
                        put("lyricGlassFont", false)
                        put("cardMaterial", "solid")
                        put("cardMaterialAlpha", 100)
                        put("spectrum", buildJsonObject { put("enabled", false) })
                    })
                    put("aod", buildJsonObject {
                        put("aodAlignLockscreenLayout", false)
                        put("lyricGlassFont", false)
                    })
                })
            })
        }
        val keptComplete = ConfigPresetStore.keepLockScreenFeatures(
            context,
            decoded,
            completePayload
        ) as ConfigBackupDecodeResult.Success
        val newDoc = keptComplete.customizationDocument!!
        val newLock = newDoc.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertFalse(newLock.lyricGlassFont)
        assertFalse(newLock.lyricTextShadow!!)
        assertFalse(newLock.lyricAutoSize)
        assertEquals(55, newLock.multiLineActiveYPercent)
        assertEquals("solid", newLock.cardMaterial)
        assertEquals(100, newLock.cardMaterialAlpha)
        assertFalse(newLock.spectrum.enabled)
        assertTrue("behaviour switches stay user-owned", newLock.multiLineLyrics)
        val newAod = newDoc.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertFalse(newAod.aodAlignLockscreenLayout)
        assertFalse(newAod.lyricGlassFont)
    }
}
