package com.eza.hyperglow.hmc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The switches HyperGlow holds the mini player's stored config to (no settings screen here). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MiniPlayerConfigModuleDefaultsTest {

    @Test
    fun aConfigStoredBeforeTheIslandModeGainsTheSwitchAndKeepsEverythingElse() {
        // what a device that ran an earlier build of this module has in its prefs
        val stored = JSONObject()
            .put(MiniPlayerConfig.ENABLED, true)
            .put(MiniPlayerConfig.MEDIA_COLLAPSED_DEFAULT, true)
            .put(MiniPlayerConfig.HEIGHT_RADIUS, 30.0)
            .put(MiniPlayerConfig.ART_RADIUS, 9f)

        val next = checkNotNull(MiniPlayerConfig.withModuleDefaults(stored))

        assertFalse(next.getBoolean(MiniPlayerConfig.NORMALS_IN_STACK))
        assertTrue(next.getBoolean(MiniPlayerConfig.ENABLED))
        assertTrue(next.getBoolean(MiniPlayerConfig.MEDIA_COLLAPSED_DEFAULT))
        assertEquals(30.0, next.getDouble(MiniPlayerConfig.HEIGHT_RADIUS), 0.0)
        assertEquals(9.0, next.getDouble(MiniPlayerConfig.ART_RADIUS), 0.0)
        assertFalse("the caller's object is not written under it", stored.has(MiniPlayerConfig.NORMALS_IN_STACK))
    }

    @Test
    fun aConfigThatAlreadyHoldsTheDefaultsIsLeftAlone() {
        val once = checkNotNull(MiniPlayerConfig.withModuleDefaults(JSONObject("{}")))

        assertNull(MiniPlayerConfig.withModuleDefaults(once))
    }

    @Test
    fun hmcOwnDefaultKeepsOrdinaryNotificationsInTheStack() {
        assertTrue(JSONObject(MiniPlayerConfig.defaultJson()).getBoolean(MiniPlayerConfig.NORMALS_IN_STACK))
    }

    @Test
    fun theIslandModeSurvivesWhatIsStoredAndReadBack() {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("mini-player-config-test", 0)
        val next = checkNotNull(
            MiniPlayerConfig.withModuleDefaults(JSONObject(MiniPlayerConfig.defaultJson()))
        )

        MiniPlayerConfig.apply(prefs, next.toString())

        val readBack = JSONObject(MiniPlayerConfig.fromPreferences(prefs))
        assertFalse(readBack.getBoolean(MiniPlayerConfig.NORMALS_IN_STACK))
        assertTrue(readBack.getBoolean(MiniPlayerConfig.ENABLED))
        assertTrue(readBack.getBoolean(MiniPlayerConfig.MEDIA_COLLAPSED_DEFAULT))
    }
}
