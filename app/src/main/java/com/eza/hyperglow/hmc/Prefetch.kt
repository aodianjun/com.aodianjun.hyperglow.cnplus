package com.eza.hyperglow.hmc

import android.graphics.Bitmap

/** HMC's artwork prefetch cache: this module reads the session's bitmap directly. */
internal object Prefetch {
    @JvmStatic
    fun cached(uri: String?): Bitmap? = null
}
