package com.eza.hyperglow.ui

import com.eza.hyperglow.aod.AodRenderPreferences
import com.eza.hyperglow.customization.CustomizationDocument
import com.eza.hyperglow.customization.CustomizationRepository
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.SurfaceProfile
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
        assertTrue(profile.islandGestures == true)
        assertTrue(profile.mediaCardTitleTap == true)
    }
}
