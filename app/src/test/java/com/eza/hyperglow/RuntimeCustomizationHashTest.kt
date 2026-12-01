package com.eza.hyperglow

import android.content.Context
import com.eza.hyperglow.aod.AodRenderPreferences
import com.eza.hyperglow.customization.CustomizationDocument
import com.eza.hyperglow.customization.CustomizationRepository
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.SurfaceProfile
import com.eza.hyperglow.root.customization.CompiledCustomizationBundleCodec
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Runtime preferences (hidden fingerprint, pause/keep-awake flags...) are merged into the
 * compiled customization after SceneCompiler computed its revision/hash. SystemUI re-encodes
 * the body and rejects it with `validate_rewrote_fields` when the two disagree - the settings
 * page looks right and the lock screen does nothing. The merge must re-finalize the body.
 */
@RunWith(RobolectricTestRunner::class)
class RuntimeCustomizationHashTest {

    @Test
    fun mergedFingerprintPreferenceKeepsTheWireHashValid() {
        val context = RuntimeEnvironment.getApplication()
        CustomizationRepository.saveDocument(
            context,
            CustomizationDocument(
                id = "hash_test",
                name = "hash_test",
                linkSurfaces = false,
                profiles = linkedMapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        enabled = true,
                        musicIsland = true
                    ),
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
                )
            )
        )
        context.getSharedPreferences(AodRenderPreferences.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(AodRenderPreferences.HIDE_FINGERPRINT, true)
            .commit()

        val compiled = RuntimeCustomization.loadCompiled(context)
        assertTrue("the preference is merged into the body", compiled.hideFingerprint)

        val payload = CompiledCustomizationBundleCodec.toWirePayload(compiled)
        var rejection: String? = null
        val accepted = CompiledCustomizationBundleCodec.fromWirePayload(payload) {
            rejection = it
        }
        assertNull("SystemUI must not rewrite the body: $rejection", rejection)
        assertNotNull(accepted)
        assertTrue(accepted!!.hideFingerprint)
    }
}
