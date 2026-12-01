package com.eza.hyperglow.hmc.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HmcLyricsTest {

    @Test
    fun parsesPlainLrcIntoTimedLines() {
        val lines = LyricParse.parse("[00:01.00]hello\n[00:02.50]world", null, null)
        assertEquals(2, lines.size)
        assertEquals("hello", lines[0].text())
        assertEquals(1000, lines[0].start())
        assertEquals("world", lines[1].text())
        assertEquals(2500, lines[1].start())
    }

    @Test
    fun parsesWordTimedYrc() {
        val lines = LyricParse.parse(
            "[1000,1500](0,500,0)hello (500,500,0)world",
            null,
            null
        )
        assertEquals(1, lines.size)
        assertTrue(lines[0].hasWords())
    }

    @Test
    fun placeholderOnlyLyricIsRejected() {
        val lines = LyricParse.parse("[00:01.00]纯音乐，请欣赏", null, null)
        assertTrue(HmcText.placeholderLines(lines))
    }

    @Test
    fun realLyricIsNotAPlaceholder() {
        val lines = LyricParse.parse("[00:01.00]hello\n[00:02.00]world", null, null)
        assertTrue(!HmcText.placeholderLines(lines))
    }
}
