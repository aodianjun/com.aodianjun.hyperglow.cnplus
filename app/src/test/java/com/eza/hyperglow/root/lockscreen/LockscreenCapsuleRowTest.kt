package com.eza.hyperglow.root.lockscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shortcut row's two capsules: the music pill and the notification count. They share one
 * centred group; the media pill gives width first, then the count capsule is dropped.
 */
class LockscreenCapsuleRowTest {

    @Test
    fun bothCapsulesShareACentredRow() {
        val row = resolveCapsuleRow(
            mediaWidth = 400,
            noteWidth = 250,
            leftLimit = 100f,
            rightLimit = 980f,
            preferredCenter = 540f,
            gap = 34f,
            minimumMedia = 180
        )
        assertTrue(row.showNote)
        assertEquals(400, row.mediaWidth)
        assertEquals(398f, row.mediaCenterX, 0.5f)
        assertEquals(632, row.noteLeft)
    }

    @Test
    fun mediaPillShrinksBeforeTheCountIsDropped() {
        val row = resolveCapsuleRow(
            mediaWidth = 620,
            noteWidth = 300,
            leftLimit = 194f,
            rightLimit = 886f,
            preferredCenter = 540f,
            gap = 34f,
            minimumMedia = 180
        )
        assertTrue(row.showNote)
        assertEquals(358, row.mediaWidth)
        assertEquals(373f, row.mediaCenterX, 0.5f)
        assertEquals(586, row.noteLeft)
    }

    @Test
    fun focusNotificationsJoinTheCount() {
        assertEquals("2个通知", withFocusCountLabel("1个通知", 1))
        assertEquals("勿扰 | 3个通知", withFocusCountLabel("勿扰 | 1个通知", 2))
        assertEquals("2 个通知", withFocusCountLabel("通知", 2))
        assertEquals("1个通知", withFocusCountLabel("1个通知", 0))
    }

    @Test
    fun noRoomDropsTheCountAndKeepsThePill() {
        val row = resolveCapsuleRow(
            mediaWidth = 400,
            noteWidth = 300,
            leftLimit = 0f,
            rightLimit = 100f,
            preferredCenter = 50f,
            gap = 34f,
            minimumMedia = 180
        )
        assertFalse(row.showNote)
        assertEquals(400, row.mediaWidth)
        assertEquals(50f, row.mediaCenterX, 0.5f)
    }
}
