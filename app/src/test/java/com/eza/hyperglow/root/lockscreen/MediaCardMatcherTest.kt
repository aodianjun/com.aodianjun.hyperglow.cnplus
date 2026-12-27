package com.eza.hyperglow.root.lockscreen

import org.junit.Assert.assertEquals
import org.junit.Test

/** 多媒体卡(视频 + 音乐)时按歌词快照的歌名/歌手挑宿主卡。 */
class MediaCardMatcherTest {
    private val video = MediaCardLabel("某个视频标题", "UP主")
    private val music = MediaCardLabel("晴天", "周杰伦")

    @Test
    fun picksTheCardWhoseSongMatchesTheLyricSnapshot() {
        val cards = listOf("video" to video, "music" to music)
        val picked = MediaCardMatcher.pick(cards, { listOf(it.second) }, title = "晴天", artist = "周杰伦")
        assertEquals("music", picked?.first)
        // 大小写与首尾空白不影响匹配。
        assertEquals(
            "music",
            MediaCardMatcher.pick(cards, { listOf(it.second) }, title = "  晴天 ", artist = "周杰伦")?.first
        )
    }

    @Test
    fun unrelatedReadableCardDoesNotGetLyrics() {
        // 卡片显示视频/别的歌且歌名可读:不是这首歌的卡,不能把歌词盖上去。
        val cards = listOf("video" to video, "music" to music)
        assertEquals(null, MediaCardMatcher.pick(cards, { listOf(it.second) }, title = "七里香", artist = "林俊杰"))
        // 歌名对不上但歌手对得上:认为是同一张音乐卡,排在视频卡前。
        assertEquals("music", MediaCardMatcher.pick(cards, { listOf(it.second) }, title = "七里香", artist = "周杰伦")?.first)
        // 全部读不到歌名(刚挂载/过渡盲卡)时才取第一张。
        val blind = listOf("video" to MediaCardLabel(null, null), "music" to MediaCardLabel("", ""))
        assertEquals("video", MediaCardMatcher.pick(blind, { listOf(it.second) }, title = "晴天", artist = "周杰伦")?.first)
    }

    @Test
    fun tolerantMatchAcceptsContainedTitleAndArtistTokens() {
        // 卡片标题被截断/带副标题、歌手只显示多位中的一位,仍能认出是同一首歌。
        val truncated = MediaCardLabel("晴天 (Live", "周杰伦/费玉清")
        assertEquals(3, MediaCardMatcher.score(listOf(truncated), "晴天 (Live版)", "周杰伦"))
        val longCard = MediaCardLabel("晴天 - 周杰伦", "费玉清")
        assertEquals(2, MediaCardMatcher.score(listOf(longCard), "晴天", "周杰伦"))
        val artistOnly = MediaCardLabel("别的歌名", "费玉清、周杰伦")
        assertEquals(1, MediaCardMatcher.score(listOf(artistOnly), "晴天", "周杰伦"))
    }

    @Test
    fun titleMatchOutranksArtistOnlyMatch() {
        val cards = listOf(
            "a" to MediaCardLabel("别的歌", "周杰伦"),
            "b" to MediaCardLabel("晴天", "别人")
        )
        assertEquals("b", MediaCardMatcher.pick(cards, { listOf(it.second) }, title = "晴天", artist = "周杰伦")?.first)
        assertEquals(1, MediaCardMatcher.score(listOf(cards[0].second), "晴天", "周杰伦"))
        assertEquals(2, MediaCardMatcher.score(listOf(cards[1].second), "晴天", "周杰伦"))
        assertEquals(3, MediaCardMatcher.score(listOf(music), "晴天", "周杰伦"))
        assertEquals(1, MediaCardMatcher.score(listOf(music), "七里香", "周杰伦"))
        assertEquals(0, MediaCardMatcher.score(listOf(music), "七里香", "林俊杰"))
    }

    @Test
    fun aCardWithSeveralLabelsMatchesWhenAnyOfThemDoes() {
        val card = "header" to listOf(video, music)
        assertEquals(
            "header",
            MediaCardMatcher.pick(listOf(card), { it.second }, title = "晴天", artist = "周杰伦")?.first
        )
        // 全是视频(可读且对不上):不选,歌词不盖到视频卡上。
        val videoOnly = "header" to listOf(video, video)
        assertEquals(
            null,
            MediaCardMatcher.pick(listOf(videoOnly), { it.second }, title = "晴天", artist = "周杰伦")
        )
        // 其中一份读不到歌名不影响另一份。
        val partial = "header" to listOf(MediaCardLabel(null, null), music)
        assertEquals(
            "header",
            MediaCardMatcher.pick(listOf(partial), { it.second }, title = "晴天", artist = "周杰伦")?.first
        )
    }

    @Test
    fun normalizesWhitespaceAndCase() {
        assertEquals(
            "hello world",
            MediaCardLabel.normalize("  Hello" + '\n' + "  WORLD ")
        )
        assertEquals("", MediaCardLabel.normalize(null))
    }
}
