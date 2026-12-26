package com.eza.hyperglow.hmc.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun concurrentOverlappingRowsProduceDuetCandidate() {
        val lines = listOf(
            LyricLine("first", null, 0, 10_000, true, null, null, null),
            LyricLine("second", null, 4_000, 9_000, true, null, null, null)
        )
        // 主行 second(4..9s)唱到 5s:前一句 first(0..10s)仍覆盖当前位置,共享 5s → 并发行。
        val duet = hmcDuetLineFor(lines, activeIndex = 1, rawPositionMs = 5_000L, offsetMs = 0)
        assertNotNull(duet)
        assertEquals("first", duet!!.text)
        assertEquals(false, duet.harmony)
        assertEquals(true, duet.alignedRight)
        assertEquals(0L, duet.lineStartMs)
        assertEquals(10_000L, duet.lineEndMs)
        // 顺序行表首尾相接不误报并发行。
        val sequential = listOf(
            LyricLine("first", null, 0, 5_000, false, null, null, null),
            LyricLine("second", null, 5_000, 10_000, false, null, null, null)
        )
        assertNull(hmcDuetLineFor(sequential, activeIndex = 1, rawPositionMs = 5_500L, offsetMs = 0))
    }

    @Test
    fun simultaneousDuetRowsKeepSourceOrder() {
        // TTML 把两位歌手的同拍句放成两个 begin 完全相同的行(主句在前、和声句在后):
        // 主行必须取源序第一行,第二行交并发行,否则屏上主副颠倒。
        val lines = listOf(
            LyricLine("万物皆有声 随风作乐章", null, 155_802, 162_530, false, null, null, null),
            LyricLine("万籁添情长 痴醉一生何妨", null, 155_802, 162_511, true, null, null, null)
        )
        assertEquals(0, hmcActiveLineIndex(lines, 156_500L))
        val duet = hmcDuetLineFor(lines, activeIndex = 0, rawPositionMs = 156_500L, offsetMs = 0)
        assertEquals("万籁添情长 痴醉一生何妨", duet?.text)
        assertEquals(true, duet?.alignedRightMarkers)
        // 两行都结束后主行清空。
        assertEquals(-1, hmcActiveLineIndex(lines, 163_000L))
    }

    @Test
    fun lineBackgroundVocalProduceHarmonyAuxiliaryLine() {
        val lead = LyricLine("main", null, 0, 10_000, false, null, null, null)
        val bg = LyricLine("(echo)", null, 2_000, 4_000, false, null, null, null)
        lead.addBackground(bg)
        val harmony = hmcHarmonyLinesFor(lead, offsetMs = 0)
        assertEquals(1, harmony.size)
        assertTrue(harmony[0].harmony)
        assertEquals("(echo)", harmony[0].text)
        assertEquals(2_000L, harmony[0].lineStartMs)
        assertEquals(4_000L, harmony[0].lineEndMs)
        // 和声是辅助文字车道,不再占用对唱并发行槽位。
        assertNull(
            hmcDuetLineFor(listOf(lead), activeIndex = 0, rawPositionMs = 2_500L, offsetMs = 0)
        )
    }

    @Test
    fun sameTextBackgroundEchoIsNotDuplicated() {
        val lead = LyricLine("main", null, 0, 10_000, false, null, null, null)
        val bg = LyricLine("main", null, 2_000, 4_000, false, null, null, null)
        lead.addBackground(bg)
        assertNull(hmcDuetLineFor(listOf(lead), activeIndex = 0, rawPositionMs = 2_500L, offsetMs = 0))
        assertTrue(hmcHarmonyLinesFor(lead, offsetMs = 0).isEmpty())
    }

    @Test
    fun realConcurrentRowAndActiveLineBackgroundCoexist() {
        val first = LyricLine("first", null, 0, 9_000, false, null, null, null)
        val second = LyricLine("second", null, 4_000, 10_000, false, null, null, null)
        second.addBackground(LyricLine("(echo)", null, 5_000, 8_000, false, null, null, null))
        val duet = hmcDuetLineFor(
            listOf(first, second), activeIndex = 1, rawPositionMs = 5_000L, offsetMs = 0
        )
        assertNotNull(duet)
        assertEquals("first", duet!!.text)
        assertEquals(false, duet.harmony)
        val harmony = hmcHarmonyLinesFor(second, offsetMs = 0)
        assertEquals(1, harmony.size)
        assertEquals("(echo)", harmony[0].text)
        assertTrue(harmony[0].harmony)
    }

    @Test
    fun realLyricIsNotAPlaceholder() {
        val lines = LyricParse.parse("[00:01.00]hello\n[00:02.00]world", null, null)
        assertTrue(!HmcText.placeholderLines(lines))
    }
}
