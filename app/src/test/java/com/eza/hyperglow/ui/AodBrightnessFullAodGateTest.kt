package com.eza.hyperglow.ui

import android.provider.Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 全屏息屏对标准 AOD 亮度控件的门控（上游 0.4.6 同口径）：
 * 全屏息屏开启时系统不调用 `setDozeScreenBrightness`，亮度控件必须禁用并显示原因。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AodBrightnessFullAodGateTest {

    @Test
    fun blockedOnlyWhenAodSupportedAndFullScreenAodActive() {
        assertTrue(isAodBrightnessBlockedByFullAod(aodSupported = true, fullScreenAodActive = true))
        assertFalse(isAodBrightnessBlockedByFullAod(aodSupported = true, fullScreenAodActive = false))
        assertFalse(isAodBrightnessBlockedByFullAod(aodSupported = false, fullScreenAodActive = true))
        assertFalse(isAodBrightnessBlockedByFullAod(aodSupported = false, fullScreenAodActive = false))
    }

    @Test
    fun readsFullScreenAodSecureSetting() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        Settings.Secure.putInt(resolver, "full_screen_aod_on", 1)
        assertTrue(readFullScreenAodActive(resolver))

        Settings.Secure.putInt(resolver, "full_screen_aod_on", 0)
        assertFalse(readFullScreenAodActive(resolver))
    }
}
