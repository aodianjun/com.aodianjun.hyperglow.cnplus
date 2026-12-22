/*
 * HLE compatibility layer for HyperGlow CN+.
 * Mirrors the constants of the HyperLyrics Enhanced core expected by official HLE Provider Packs.
 */
package com.juren233.hyperlyricsenhanced

internal object BuildConfig {
    const val VERSION_CODE = 250280
    const val VERSION_NAME = "8.5.0-cnplus"
    val DEBUG: Boolean = com.eza.hyperglow.BuildConfig.DEBUG
}
