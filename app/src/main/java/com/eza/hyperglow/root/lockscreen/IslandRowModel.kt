package com.eza.hyperglow.root.lockscreen

/**
 * The lock screen's island row, following the Dynamic Island's two arrangements:
 *
 * - [IslandRowState.split] false: **one island fills the row**; the others are hidden until a
 *   sideways swipe reveals them.
 * - split true: **one island is big, the other is a circle on one side**; sweeping away from
 *   the circle hands the big place over, sweeping toward it folds the circle away.
 *
 * HyperMusicCover's row (``MiniPlayerRuntime``: "sideways on a row of islands, the pull is the
 * islands'; alone, it is a skip") is the reference for the gestures; this is the two-island
 * core of it, kept as pure functions so the state machine is testable off the device.
 */
internal enum class IslandSlot { MEDIA, NOTES }

internal data class IslandRowState(
    /** Which island holds the big place. */
    val big: IslandSlot = IslandSlot.MEDIA,
    /** False: the big island fills the row and the other one is hidden. */
    val split: Boolean = true,
    /** Side of the small circle in split mode. */
    val smallOnRight: Boolean = true,
)

/** Where each island's frame sits in the row, in host pixels. Width 0 = not shown. */
internal data class IslandRowFrame(
    val mediaW: Int,
    val mediaX: Int,
    val noteW: Int,
    val noteX: Int,
) {
    fun lerpTo(target: IslandRowFrame, t: Float): IslandRowFrame {
        fun mix(a: Int, b: Int): Int = (a + (b - a) * t).toInt()
        return IslandRowFrame(
            mix(mediaW, target.mediaW), mix(mediaX, target.mediaX),
            mix(noteW, target.noteW), mix(noteX, target.noteX)
        )
    }
}

internal object IslandRowModel {

    /**
     * The state after a horizontal release of [dx] (negative = to the left).
     *
     * - split, toward the small circle: the big island takes the whole row (mode 1).
     * - split, away from it: the big and the small islands swap places.
     * - one island filling the row: the hidden island comes up on the side the finger came
     *   from - the opposite of the swipe - and the shown one stays big.
     */
    fun swipe(state: IslandRowState, dx: Float, hasNotes: Boolean): IslandRowState {
        if (!hasNotes) return state.copy(big = IslandSlot.MEDIA, split = false)
        if (!state.split) {
            return state.copy(split = true, smallOnRight = dx < 0f)
        }
        val towardSmall = if (state.smallOnRight) dx > 0f else dx < 0f
        return if (towardSmall) {
            state.copy(split = false)
        } else {
            state.copy(big = other(state.big))
        }
    }

    /** A tap on the small circle hands it the big place; a tap on the big one changes nothing. */
    fun tap(state: IslandRowState, tapped: IslandSlot, hasNotes: Boolean): IslandRowState {
        if (!hasNotes || !state.split) return state
        if (tapped == state.big) return state
        return state.copy(big = tapped)
    }

    fun other(slot: IslandSlot): IslandSlot =
        if (slot == IslandSlot.MEDIA) IslandSlot.NOTES else IslandSlot.MEDIA

    /**
     * The row's frames. [rowWidth] is the room between the shortcut discs, [rowStart] its left
     * edge in the host, [disc] the circle's diameter (= the pill's height) and [gap] the space
     * between the two islands.
     */
    fun frame(
        state: IslandRowState,
        hasNotes: Boolean,
        rowWidth: Int,
        rowStart: Int,
        disc: Int,
        gap: Int,
    ): IslandRowFrame {
        if (!hasNotes || rowWidth <= 0) {
            return IslandRowFrame(rowWidth.coerceAtLeast(0), rowStart, 0, 0)
        }
        if (!state.split) {
            return if (state.big == IslandSlot.MEDIA) {
                IslandRowFrame(rowWidth, rowStart, 0, 0)
            } else {
                IslandRowFrame(0, 0, rowWidth, rowStart)
            }
        }
        val bigW = (rowWidth - gap - disc).coerceAtLeast(disc)
        // The big island is always on the far side from the circle, whichever island is big.
        return when {
            state.big == IslandSlot.MEDIA && state.smallOnRight ->
                IslandRowFrame(bigW, rowStart, disc, rowStart + bigW + gap)
            state.big == IslandSlot.MEDIA ->
                IslandRowFrame(bigW, rowStart + disc + gap, disc, rowStart)
            state.smallOnRight ->
                // The circle is on the right: the notes pill takes the left of the row.
                IslandRowFrame(disc, rowStart + bigW + gap, bigW, rowStart)
            else ->
                // The circle is on the left: the notes pill takes the right.
                IslandRowFrame(disc, rowStart, bigW, rowStart + disc + gap)
        }
    }
}
