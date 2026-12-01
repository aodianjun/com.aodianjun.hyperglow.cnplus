package com.eza.hyperglow.hmc

/** HMC's clock-room slice: the island keeps the clock where it is here. */
internal object HmcClockRoomPolicy {
    fun contentTop(stackY: Float, top: Float): Float = top
}

internal object HmcClockRoom {
    fun hold(hold: Boolean) {}

    fun reassertClockRoom() {}
}

internal object HmcClockCollapse {
    enum class Phase { ENTER, EXIT, NONE }

    fun phase(): Phase = Phase.NONE

    fun setRoom(top: Float) {}

    fun restore() {}
}
