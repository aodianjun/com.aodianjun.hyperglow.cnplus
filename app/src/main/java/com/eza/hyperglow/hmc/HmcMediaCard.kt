package com.eza.hyperglow.hmc

import android.content.Context
import android.media.session.MediaController

/** HMC's MediaCard slice: the controller bound to the card. The island keeps its own card. */
internal object HmcMediaCard {
    // The card's own touch/fold state is not read by this module's island path yet.
    @JvmStatic
    fun controllerFromCard(ctx: Context): MediaController? = null
}
