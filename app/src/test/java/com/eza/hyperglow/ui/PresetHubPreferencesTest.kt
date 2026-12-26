package com.eza.hyperglow.ui

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 匿名上传归属（设备标识 + owned cloud ids）必须与普通云端设置共用同一份持久化偏好，
 * 且保存仓库/Token 设置不能把它们清掉；应用覆盖更新保留 SharedPreferences，保证升级后仍可删除。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PresetHubPreferencesTest {
    private val prefsName = "hyperglow_preset_hub"

    @Before
    fun clearPreferences() {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun savingHubSettingsKeepsDeviceIdAndOwnedCloudIds() {
        val context = RuntimeEnvironment.getApplication()
        val deviceId = PresetHubPreferences.deviceId(context)
        PresetHubPreferences.rememberOwnedCloudId(context, "cloud-owned-1")

        val saved = PresetHubPreferences.write(
            context,
            PresetHubConfig(
                repo = "aodianjun/com.aodianjun.hyperglow.cnplus",
                tag = "presets",
                token = "test-token",
                login = "aodianjun"
            )
        )

        assertTrue(saved)
        assertEquals(deviceId, PresetHubPreferences.deviceId(context))
        assertEquals(setOf("cloud-owned-1"), PresetHubPreferences.ownedCloudIds(context))
    }

    @Test
    fun forgettingOwnedCloudIdDoesNotRotateDeviceId() {
        val context = RuntimeEnvironment.getApplication()
        val deviceId = PresetHubPreferences.deviceId(context)
        PresetHubPreferences.rememberOwnedCloudId(context, "cloud-1")
        PresetHubPreferences.forgetOwnedCloudId(context, "cloud-1")

        assertEquals(deviceId, PresetHubPreferences.deviceId(context))
        assertTrue(PresetHubPreferences.ownedCloudIds(context).isEmpty())
    }
}
