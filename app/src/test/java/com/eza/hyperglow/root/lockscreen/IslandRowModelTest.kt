package com.eza.hyperglow.root.lockscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Dynamic Island's two arrangements as gestures:
 *
 * 1. one island filling the row (the other hidden until swiped),
 * 2. one big island plus a small circle on one side.
 *
 * Mode 2 + swipe toward the circle -> mode 1; mode 1 + swipe -> the other island appears on the
 * side the finger came from; mode 2 + swipe away from the circle -> the islands swap places.
 */
class IslandRowModelTest {

    private val split = IslandRowState(
        big = IslandSlot.MEDIA, split = true, smallOnRight = true
    )

    @Test
    fun towardTheCircleFillsTheRow() {
        val next = IslandRowModel.swipe(split, dx = 40f, hasNotes = true)
        assertFalse("sweeping at the circle folds it away", next.split)
        assertEquals(IslandSlot.MEDIA, next.big)
    }

    @Test
    fun towardALeftCircleAlsoFillsTheRow() {
        val left = split.copy(smallOnRight = false)
        val next = IslandRowModel.swipe(left, dx = -40f, hasNotes = true)
        assertFalse(next.split)
    }

    @Test
    fun awayFromTheCircleSwapsTheBigIsland() {
        val next = IslandRowModel.swipe(split, dx = -40f, hasNotes = true)
        assertTrue(next.split)
        assertEquals(IslandSlot.NOTES, next.big)
    }

    @Test
    fun fullRowSwipeRevealsTheOtherIslandOnTheOppositeSide() {
        val full = split.copy(split = false)
        val leftSwipe = IslandRowModel.swipe(full, dx = -40f, hasNotes = true)
        assertTrue(leftSwipe.split)
        assertEquals("a left swipe leaves the circle on the right", true, leftSwipe.smallOnRight)
        assertEquals("the island that was showing stays big", IslandSlot.MEDIA, leftSwipe.big)

        val rightSwipe = IslandRowModel.swipe(full, dx = 40f, hasNotes = true)
        assertFalse(rightSwipe.smallOnRight)
    }

    @Test
    fun withoutOtherIslandsTheRowStaysAThinMediaBar() {
        val next = IslandRowModel.swipe(split, dx = 40f, hasNotes = false)
        assertFalse(next.split)
        assertEquals(IslandSlot.MEDIA, next.big)
    }

    @Test
    fun tapOnTheCircleTakesTheBigPlace() {
        val next = IslandRowModel.tap(split, IslandSlot.NOTES, hasNotes = true)
        assertEquals(IslandSlot.NOTES, next.big)
        assertTrue(next.split)
        assertEquals("a tap never changes the split", split.smallOnRight, next.smallOnRight)
    }

    @Test
    fun tapOnTheBigIslandDoesNothing() {
        assertEquals(split, IslandRowModel.tap(split, IslandSlot.MEDIA, hasNotes = true))
    }

    @Test
    fun framesSplitWithTheCircleOnTheRight() {
        val f = IslandRowModel.frame(split, true, rowWidth = 398, rowStart = 341, disc = 148, gap = 33)
        assertEquals(217, f.mediaW)
        assertEquals(341, f.mediaX)
        assertEquals(148, f.noteW)
        assertEquals(341 + 217 + 33, f.noteX)
    }

    @Test
    fun framesSplitWithTheCircleOnTheLeft() {
        val state = split.copy(smallOnRight = false)
        val f = IslandRowModel.frame(state, true, 398, 341, 148, 33)
        assertEquals("the big island is still the media one", 217, f.mediaW)
        assertEquals(341 + 148 + 33, f.mediaX)
        assertEquals(148, f.noteW)
        assertEquals(341, f.noteX)
    }

    @Test
    fun framesBigNotesKeepTheCircleOnItsSide() {
        // The circle is on the right, so the notes pill must take the left of the row.
        val right = IslandRowModel.frame(
            split.copy(big = IslandSlot.NOTES, smallOnRight = true), true, 398, 341, 148, 33
        )
        assertEquals(341, right.noteX)
        assertEquals(217, right.noteW)
        assertEquals(341 + 217 + 33, right.mediaX)
        assertEquals(148, right.mediaW)

        // The circle is on the left, so the notes pill takes the right.
        val left = IslandRowModel.frame(
            split.copy(big = IslandSlot.NOTES, smallOnRight = false), true, 398, 341, 148, 33
        )
        assertEquals(341, left.mediaX)
        assertEquals(148, left.mediaW)
        assertEquals(341 + 148 + 33, left.noteX)
        assertEquals(217, left.noteW)
    }

    @Test
    fun framesFullMediaAndFullNotes() {
        val fullMedia = IslandRowModel.frame(split.copy(split = false), true, 398, 341, 148, 33)
        assertEquals(398, fullMedia.mediaW)
        assertEquals(0, fullMedia.noteW)

        val fullNotes = IslandRowModel.frame(
            split.copy(split = false, big = IslandSlot.NOTES), true, 398, 341, 148, 33
        )
        assertEquals(0, fullNotes.mediaW)
        assertEquals(398, fullNotes.noteW)
        assertEquals(341, fullNotes.noteX)
    }

    @Test
    fun framesWithoutNotesLeaveTheMediaRowFull() {
        val f = IslandRowModel.frame(split, hasNotes = false, 398, 341, 148, 33)
        assertEquals(398, f.mediaW)
        assertEquals(341, f.mediaX)
        assertEquals(0, f.noteW)
    }

    @Test
    fun framesInterpolateForTheAnimation() {
        val a = IslandRowFrame(398, 341, 0, 0)
        val b = IslandRowFrame(217, 341, 148, 591)
        val half = a.lerpTo(b, 0.5f)
        assertEquals(307, half.mediaW)
        assertEquals(74, half.noteW)
        assertEquals(295, half.noteX)
    }
}
