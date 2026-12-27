package com.eza.hyperglow.ui

import android.content.Context
import com.eza.hyperglow.BuildConfig
import com.eza.hyperglow.aod.AodRenderPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpdateNoticePreferencesTest {
    private val prefsNames = listOf(
        "hyperglow_update_notice",
        "hyperglow_onboarding",
        AodRenderPreferences.PREFS,
        "app_ui_appearance",
        "app_navigation"
    )

    @Before
    fun clearPreferences() {
        prefsNames.forEach { name ->
            RuntimeEnvironment.getApplication()
                .getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
    }

    @Test
    fun freshInstallDoesNotShowUpdateNoticeAfterOnboarding() {
        val context = RuntimeEnvironment.getApplication()

        assertFalse(UpdateNoticePreferences.shouldShowOnLaunch(context))

        OnboardingPreferences.markCompleted(context)
        assertFalse(UpdateNoticePreferences.shouldShowOnLaunch(context))
    }

    @Test
    fun existingUserSeesUpdateNoticeOnceAndVersionIsRecorded() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(AodRenderPreferences.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("existing_setting", true)
            .commit()

        assertTrue(UpdateNoticePreferences.shouldShowOnLaunch(context))

        UpdateNoticePreferences.markSeen(context)
        assertFalse(UpdateNoticePreferences.shouldShowOnLaunch(context))

        val recorded = UpdateNoticePreferences.lastRecordedVersion(context)
        assertEquals(BuildConfig.VERSION_NAME, recorded?.name)
        assertEquals(BuildConfig.VERSION_CODE, recorded?.code)
    }

    @Test
    fun catalogCoversTheShippedUpdateAndHasQuickJumps() {
        assertTrue(UpdateNoticeCatalog.CURRENT_UPDATE_ID.isNotBlank())
        assertTrue(UpdateNoticeCatalog.points.isNotEmpty())
        val targets = UpdateNoticeCatalog.quickJumps.map { it.target }.toSet()
        assertTrue(UpdateQuickJumpTarget.LYRIC_APPEARANCE in targets)
        assertTrue(UpdateQuickJumpTarget.AOD_SPECTRUM in targets)
    }
}
