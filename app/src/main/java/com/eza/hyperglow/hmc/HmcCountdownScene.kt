package com.eza.hyperglow.hmc

/** HMC's countdown scene: this module never opens one. */
internal object HmcCountdownScene {
    fun onRemoved(key: String?) {}

    fun onNotes(keys: Any?) {}

    fun open(key: String?): ImmersiveScene? = null
}
