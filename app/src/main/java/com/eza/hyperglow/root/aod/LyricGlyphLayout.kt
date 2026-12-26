package com.eza.hyperglow.root.aod

import android.graphics.RectF

/** One glyph cell of an active lyric line in its owning view's local coordinates. */
internal data class LyricGlyphBox(
    val char: Char,
    val rect: RectF
)
