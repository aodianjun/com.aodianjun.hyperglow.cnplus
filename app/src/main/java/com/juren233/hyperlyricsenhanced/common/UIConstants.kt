/*
 * HLE compatibility layer for HyperGlow CN+: minimal constants needed by the ported HLE host.
 */
package com.juren233.hyperlyricsenhanced.common

internal object UIConstants {
    // HLE packs call OfficialProviderHost.getBooleanPreference; CN+ reads its own app preferences
    // group, which is not mirrored to Remote Preferences in the target process, so defaults apply.
    const val PREF_NAME = "aod_render"
}
