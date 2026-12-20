package com.eza.hyperglow.producer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineHarmonyTest {

    private fun state(
        line: String,
        words: List<LyricWord>? = null,
        lineStartMs: Long = 155_980L,
        lineEndMs: Long = 162_990L
    ) = LyricProducerState(
        producerId = "lyricon",
        generation = 1,
        sequence = 1L,
        status = "ready",
        trackUri = "test://song",
        title = "乐鸣东方",
        artist = "洛天依",
        album = "",
        imageId = "",
        line = line,
        romanizedLine = "",
        translatedLine = "",
        lineIndex = 0,
        positionMs = lineStartMs,
        durationMs = 300_000L,
        sampledAtElapsedMs = 0L,
        speed = 1f,
        playing = true,
        receivedAtElapsedMs = 0L,
        words = words,
        renderModes = ProducerRenderModes("", "", 100, "", "", "", "", "", "", ""),
        lineStartMs = lineStartMs,
        lineEndMs = lineEndMs
    )

    @Test
    fun trailingParentheticalHarmonyIsSplitOutOfTheMainLine() {
        // 真机《乐鸣东方》Lyricon 缓存行:和声直接嵌在主行尾部的全角括号里。
        val raw = "万物皆有声 随风作乐章（万籁添情长 痴醉一生何妨）"
        val state = state(raw).withInlineHarmony()
        assertEquals("万物皆有声 随风作乐章", state.line)
        val harmony = state.harmonyLines.single()
        assertEquals("万籁添情长 痴醉一生何妨", harmony.text)
        assertTrue(harmony.harmony)
        assertTrue(harmony.lineStartMs > 155_980L)
        assertEquals(162_990L, harmony.lineEndMs)
        // 幂等:再拆一次不改变结果也不新建实例。
        assertSame(state, state.withInlineHarmony())
    }

    @Test
    fun asciiParenthesesAndMultipleSegmentsAreSplit() {
        val raw = "main(echo one) tail (echo two)"
        val split = splitInlineHarmony(raw)
        assertEquals("main tail", split.mainText)
        assertEquals(listOf("echo one", "echo two"), split.segments.map { it.text })
    }

    @Test
    fun markersAndWholeLineBracketAreLeftAlone() {
        val male = state("（男）爱你")
        assertSame(male, male.withInlineHarmony())
        val chorus = state("（副歌） 爱你一万年")
        assertSame(chorus, chorus.withInlineHarmony())
        val tag = state("爱你（和声）")
        assertSame(tag, tag.withInlineHarmony())
        val whole = state("（万籁添情长 痴醉一生何妨）")
        assertSame(whole, whole.withInlineHarmony())
        val plain = state("没有括号的主歌词")
        assertSame(plain, plain.withInlineHarmony())
    }

    @Test
    fun wordTimingsAreSplitBetweenMainAndHarmony() {
        val raw = "主歌（回声）"
        val words = listOf(
            LyricWord("主", "", 0L, 500L, false),
            LyricWord("歌", "", 500L, 1_000L, false),
            LyricWord("（", "", 1_000L, 1_100L, false),
            LyricWord("回", "", 1_100L, 1_500L, false),
            LyricWord("声", "", 1_500L, 2_000L, false),
            LyricWord("）", "", 2_000L, 2_100L, false)
        )
        val state = state(raw, words = words, lineStartMs = 0L, lineEndMs = 2_100L)
            .withInlineHarmony()
        assertEquals("主歌", state.line)
        assertEquals("主歌", state.words.orEmpty().joinToString("") { it.text })
        assertEquals(0L, state.words.orEmpty().first().startMs)
        assertEquals(1_000L, state.words.orEmpty().last().endMs)
        val harmony = state.harmonyLines.single()
        assertEquals("回声", harmony.text)
        assertEquals("回声", harmony.words.joinToString("") { it.text })
        assertEquals(1_100L, harmony.lineStartMs)
        assertEquals(2_000L, harmony.lineEndMs)
    }

    @Test
    fun upcomingLinesLoseInlineHarmonyBracketsToo() {
        val state = state("main").copy(
            nextLine = "下一句（回声）",
            upcomingLines = listOf("下一句（回声）", "再下一句")
        ).withInlineHarmony()
        assertEquals("下一句", state.nextLine)
        assertEquals(listOf("下一句", "再下一句"), state.upcomingLines)
    }
}
