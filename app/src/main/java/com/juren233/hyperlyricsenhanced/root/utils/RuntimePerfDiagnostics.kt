/*
 * No-op compatibility shim for HyperLyrics Enhanced's optional debug performance sampler.
 */
package com.juren233.hyperlyricsenhanced.root.utils

import android.app.Application
import android.view.View

internal object RuntimePerfDiagnostics {
    fun start(
        app: Application,
        scope: String,
        stateProvider: () -> String = { "" },
        frameViewProvider: () -> List<View> = { emptyList() },
        attachActivityFrameMetrics: Boolean = false,
    ) {
        // Intentionally empty: HLE provider packs only require the lifecycle hook to exist.
    }
}
