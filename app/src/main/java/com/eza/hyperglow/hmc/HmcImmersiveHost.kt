package com.eza.hyperglow.hmc

/** HMC's immersive scene hooks: the lock screen island does not run those scenes here. */
internal object HmcImmersiveHost {
    fun navKeepOnChanged() {}

    fun holdScreen(held: Boolean) {}

    fun sceneFor(pkg: String?, focus: Boolean, key: String?): ImmersiveScene? = null

    fun close(scene: ImmersiveScene) {}

    fun open(scene: ImmersiveScene) {}
}

/** A stand-in for HMC's immersive page scene: this module never opens one. */
internal class ImmersiveScene {
    fun id(): String = ""
}
