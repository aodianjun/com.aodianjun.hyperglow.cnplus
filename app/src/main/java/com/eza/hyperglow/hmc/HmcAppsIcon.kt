package com.eza.hyperglow.hmc

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** HMC's folder-style app icon; the island path never draws it here. */
internal class AppsIcon(val icons: List<Drawable?>) : Drawable() {
    override fun draw(canvas: Canvas) {}

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal typealias HmcAppsIcon = AppsIcon
