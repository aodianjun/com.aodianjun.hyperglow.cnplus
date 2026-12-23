package com.eza.hyperglow.producer

import io.github.proify.lyricon.lyric.model.LyricWord as LyriconLyricWord
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.subscriber.ActivePlayerListener
import io.github.proify.lyricon.subscriber.ConnectionListener
import io.github.proify.lyricon.subscriber.LyriconSubscriber
import io.github.proify.lyricon.subscriber.ProviderInfo
import io.github.proify.lyricon.subscriber.SubscriberInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Tests for [LyriconLyricProducer]: SDK callback → boundary mapping, and the
 * [TimingNavigator]-driven active-line computation (Phase 3).
 *
 * The listener callbacks are driven directly via the producer's internal listener objects. A
 * fixed fake clock (`{ 0L }`) is injected so [LyriconLyricProducer.emit] can run without
 * Android's [android.os.SystemClock].
 *
 * (Listener callback params of type [LyriconSubscriber] are ignored by the producer's callback
 * bodies — only the connection/state transitions matter — so we pass an unchecked null
 * reference, which is safe because the parameter is never dereferenced.)
 */
class LyriconLyricProducerTest {

    private val producer = LyriconLyricProducer { 0L }

    /**
     * Empty [LyriconSubscriber] stub. ConnectionListener callbacks receive a non-null
     * [LyriconSubscriber] (the SDK declares the param non-nullable), and the producer's callback
     * bodies never dereference it — but Kotlin's non-null assertion on a `null as` cast throws
     * NPE at the call site. A real (no-op) instance satisfies the contract without depending on
     * Mockito/MockK (not on the test classpath).
     */
    private val unusedSubscriber: LyriconSubscriber = object : LyriconSubscriber {
        override val subscriberInfo: SubscriberInfo = SubscriberInfo("test", "test")
        override fun addConnectionListener(listener: ConnectionListener) {}
        override fun removeConnectionListener(listener: ConnectionListener) {}
        override fun subscribeActivePlayer(listener: ActivePlayerListener): Boolean = false
        override fun unsubscribeActivePlayer(listener: ActivePlayerListener): Boolean = false
        override fun register() {}
        override fun unregister() {}
        override fun destroy() {}
    }

    /**
     * 可配置的 [LyriconSubscriber] 桩:记录订阅/退订调用次数并返回指定的 subscribe 结果
     * (2.10 重建成败判据用 —— 旧实现丢弃 subscribe 返回值,失败重建无从判定)。
     */
    private class StubSubscriber(private val acceptSubscribe: Boolean) : LyriconSubscriber {
        override val subscriberInfo: SubscriberInfo = SubscriberInfo("test", "test")
        var subscribeCalls = 0
        var unsubscribeCalls = 0

        override fun addConnectionListener(listener: ConnectionListener) {}
        override fun removeConnectionListener(listener: ConnectionListener) {}
        override fun subscribeActivePlayer(listener: ActivePlayerListener): Boolean {
            subscribeCalls++
            return acceptSubscribe
        }

        override fun unsubscribeActivePlayer(listener: ActivePlayerListener): Boolean {
            unsubscribeCalls++
            return true
        }

        override fun register() {}
        override fun unregister() {}
        override fun destroy() {}
    }

    private fun line(begin: Long, end: Long, text: String, words: List<LyriconLyricWord>? = null) =
        RichLyricLine(
            begin = begin,
            end = end,
            text = text,
            words = words,
            translation = "t-$text",
            roma = "r-$text"
        )

    private fun word(begin: Long, end: Long, text: String) = LyriconLyricWord(
        begin = begin, end = end, text = text
    )

    /** A 3-line song with a gap between line 0 and line 1 to test "previous line" behavior. */
    private fun threeLineSong(): Song = Song(
        id = "song-1",
        name = "Test Song",
        artist = "Test Artist",
        duration = 8_000L,
        lyrics = listOf(
            line(1_000, 3_000, "first", listOf(word(1_000, 1_500, "first"))),
            line(3_500, 5_000, "second", listOf(word(3_500, 4_000, "sec"), word(4_000, 5_000, "ond"))),
            line(5_000, 7_000, "third", words = null)
        )
    )

    /**
     * 对唱重叠:按 begin 排序的最后一行 B(5000..8000)先结束,前一行 A(0..10000)更晚结束。
     * duration=20000 留出尾奏段,避免歌曲边界分支先清行。
     */
    private fun duetOverlapSong(): Song = Song(
        id = "song-duet-overlap",
        name = "Duet Overlap",
        artist = "Test Artist",
        duration = 20_000L,
        lyrics = listOf(
            line(0, 10_000, "lead", words = null),
            line(5_000, 8_000, "duet", words = null)
        )
    )

    /** A 60s song for issue #11 old-timeline residual tests (residual within the new duration). */
    private fun sixtySecondSong(): Song = Song(
        id = "song-long",
        name = "Long Song",
        artist = "Test Artist",
        duration = 60_000L,
        lyrics = listOf(
            line(1_000, 3_000, "first", words = null),
            line(30_000, 32_000, "mid", words = null),
            line(50_000, 52_000, "last", words = null)
        )
    )

    // --- Connection listener mapping ---

    @Test
    fun initialConnectionIsDisconnectedAndStateIsNull() {
        assertEquals(ProducerConnection.DISCONNECTED, producer.connection.value)
        assertNull(producer.state.value)
    }

    @Test
    fun connectionListener_onConnected_mapsToConnected() {
        producer.connectionListener.onConnected(unusedSubscriber)
        assertEquals(ProducerConnection.CONNECTED, producer.connection.value)
    }

    @Test
    fun connectionListener_onReconnected_mapsToReconnected() {
        producer.connectionListener.onReconnected(unusedSubscriber)
        assertEquals(ProducerConnection.RECONNECTED, producer.connection.value)
    }

    @Test
    fun connectionListener_onDisconnected_mapsToDisconnectedAndClearsState() {
        producer.playerListener.onSongChanged(threeLineSong())
        assertTrue("song change emits state", producer.state.value != null)

        producer.connectionListener.onDisconnected(unusedSubscriber)

        assertEquals(ProducerConnection.DISCONNECTED, producer.connection.value)
        assertNull(producer.state.value)
    }

    @Test
    fun connectionListener_onConnectTimeout_mapsToConnectTimeoutAndClearsState() {
        producer.connectionListener.onConnectTimeout(unusedSubscriber)
        assertEquals(ProducerConnection.CONNECT_TIMEOUT, producer.connection.value)
        assertNull(producer.state.value)
    }

    // --- Active-line computation (Phase 3: TimingNavigator-driven) ---

    @Test
    fun onSongChanged_emitsMetadataOnlyStateBeforeFirstPosition() {
        producer.playerListener.onSongChanged(threeLineSong())

        val state = producer.state.value
        assertNotNull(state)
        assertEquals("lyricon", state!!.producerId)
        assertEquals("Test Song", state.title)
        assertEquals("Test Artist", state.artist)
        assertEquals(8_000L, state.durationMs)
        assertEquals("lyricon:song-1", state.trackUri)
        // No position yet → lineIndex -1, empty line, no words.
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
        assertNull(state.words)
        assertEquals(1, state.generation) // incremented on song change
    }

    @Test
    fun positionBeforeFirstLine_yieldsNoActiveLine() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(500L) // before line 0 (begin=1000)

        val state = producer.state.value!!
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
        assertNull(state.words)
        assertEquals(500L, state.positionMs)
    }

    @Test
    fun positionWithinFirstLine_selectsLine0WithItsWords() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(2_000L) // within line 0 [1000,3000]

        val state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
        assertEquals("r-first", state.romanizedLine)
        assertEquals("t-first", state.translatedLine)
        val words = state.words
        assertNotNull(words)
        assertEquals(1, words!!.size)
        assertEquals("first", words[0].text)
        assertEquals(1_000L, words[0].startMs)
        assertEquals(1_500L, words[0].endMs)
    }


    @Test
    fun translatedLine_fallsBackToTranslationWordsWhenTextMissing() {
        // 冗余对兜底：源只带 translationWords（SDK Song 不做逐行 normalize）时译文不能丢。
        val song = Song(
            id = "song-words",
            name = "Words Song",
            artist = "Test Artist",
            duration = 8_000L,
            lyrics = listOf(
                RichLyricLine(
                    begin = 1_000,
                    end = 3_000,
                    text = "first",
                    translation = "",
                    translationWords = listOf(word(1_000, 2_000, "译"), word(2_000, 3_000, "文"))
                )
            )
        )
        producer.playerListener.onSongChanged(song)
        producer.playerListener.onPositionChanged(2_000L)

        val state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("译文", state.translatedLine)
    }

    @Test
    fun translatedLine_isRebuiltFromWordsByModelNormalize() {
        // 0.1.85 的 RichLyricLine.normalize() 以词表为准重建文本(rebuildTextOrKeep):
        // 词表非空时,传入的 translation 文本会被词表拼出的内容覆盖。冗余对在 CN+ 侧
        // 仍按「文本优先、词表兜底」消费(LyricSongRow.effectiveTranslation),但到达
        // producer 时文本已经与词表一致。
        val song = Song(
            id = "song-both",
            name = "Both Song",
            artist = "Test Artist",
            duration = 8_000L,
            lyrics = listOf(
                RichLyricLine(
                    begin = 1_000,
                    end = 3_000,
                    text = "first",
                    translation = "文本",
                    translationWords = listOf(word(1_000, 3_000, "词"))
                )
            )
        )
        producer.playerListener.onSongChanged(song)
        producer.playerListener.onPositionChanged(2_000L)

        assertEquals("词", producer.state.value!!.translatedLine)
    }

    @Test
    fun fullSongSnapshot_carriesTranslationWordsAndBackfillsTranslationText() {
        // 插件链输入侧同一规则：文本兜底取文 + 词表原样随行过桥。
        val song = Song(
            id = "song-words",
            name = "Words Song",
            artist = "Test Artist",
            duration = 8_000L,
            lyrics = listOf(
                RichLyricLine(
                    begin = 1_000,
                    end = 3_000,
                    text = "first",
                    translation = "",
                    translationWords = listOf(word(1_000, 2_000, "译"), word(2_000, 3_000, "文"))
                )
            )
        )
        producer.playerListener.onSongChanged(song)

        val row = producer.fullSongSnapshot()!!.rows.single()
        assertEquals("译文", row.translation)
        assertEquals(listOf("译", "文"), row.translationWords?.map { it.text })
    }

    @Test
    fun activeLine_carriesTranslationWordsWithTheirWindows() {
        // 源自带逐字翻译词表（SDK `RichLyricLine.translationWords`）随活动行进入生产者状态，
        // 供翻译辅助行按真实词窗点亮（与插件链 TRANSLATION_WORDS 同一条渲染链路）。
        val song = Song(
            id = "song-words",
            name = "Words Song",
            artist = "Test Artist",
            duration = 8_000L,
            lyrics = listOf(
                RichLyricLine(
                    begin = 1_000,
                    end = 3_000,
                    text = "first",
                    translation = "译文",
                    translationWords = listOf(word(1_000, 2_000, "译"), word(2_000, 3_000, "文"))
                )
            )
        )
        producer.playerListener.onSongChanged(song)
        producer.playerListener.onPositionChanged(2_000L)

        val state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("译文", state.translatedLine)
        assertEquals(listOf("译", "文"), state.translationWords.map { it.text })
        assertEquals(1_000L, state.translationWords[0].startMs)
        assertEquals(2_000L, state.translationWords[1].startMs)
        assertEquals(3_000L, state.translationWords[1].endMs)
    }

    @Test
    fun lineChange_clearsPreviousTranslationWords() {
        // 与 cachedWords 同一生命周期：换到没有翻译词表的行时，上一行的词表不得残留。
        val song = Song(
            id = "song-mixed",
            name = "Mixed Song",
            artist = "Test Artist",
            duration = 8_000L,
            lyrics = listOf(
                RichLyricLine(
                    begin = 1_000,
                    end = 3_000,
                    text = "first",
                    translation = "译文",
                    translationWords = listOf(word(1_000, 2_000, "译"), word(2_000, 3_000, "文"))
                ),
                RichLyricLine(begin = 3_500, end = 5_000, text = "second", translation = "第二")
            )
        )
        producer.playerListener.onSongChanged(song)
        producer.playerListener.onPositionChanged(2_000L)
        assertEquals(2, producer.state.value!!.translationWords.size)

        producer.playerListener.onPositionChanged(4_000L)
        val state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertTrue(state.translationWords.isEmpty())
    }

    @Test
    fun positionInGapBetweenLines_showsPreviousLine() {
        // Gap: line 0 ends at 3000, line 1 begins at 3500. Position 3200 is in the gap.
        // findTargetIndex returns the last line with begin <= pos → index 0.
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(3_200L)

        val state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
    }

    @Test
    fun positionWithinSecondLine_mergesContiguousAsciiFragments() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(4_200L) // within line 1 [3500,5000]

        val state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertEquals("second", state.line)
        val words = state.words
        assertNotNull(words)
        // 0.1.85 的模型规范化会把无空白的 ASCII 片段合并成一个英文词:
        // "sec" + "ond" → "second"(3500..5000),不再保留两个片段。
        assertEquals(1, words!!.size)
        assertEquals("second", words[0].text)
        assertEquals(3_500L, words[0].startMs)
        assertEquals(5_000L, words[0].endMs)
    }

    @Test
    fun positionWithinLineWithoutWords_emitsNullWords() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(6_000L) // within line 2 [5000,7000], words=null

        val state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals("third", state.line)
        assertNull(state.words)
    }

    @Test
    fun positionAfterLastLine_clearsActiveLineInOutro() {
        // 最后一句歌词唱完后（position 越过其 end，进入尾奏/纯器乐段落），活动行应被清空
        // 显示 🎶 占位，而不是把最后一句滞留到歌曲结束。
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(8_500L) // beyond end of last line (7000)

        val state = producer.state.value!!
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
    }

    @Test
    fun lineChange_updatesWordsAndLineIndex() {
        producer.playerListener.onSongChanged(threeLineSong())
        // Line 0
        producer.playerListener.onPositionChanged(2_000L)
        val s0 = producer.state.value!!
        assertEquals(0, s0.lineIndex)
        assertEquals(1, s0.words!!.size)

        // Advance to line 1
        producer.playerListener.onPositionChanged(4_200L)
        val s1 = producer.state.value!!
        assertEquals(1, s1.lineIndex)
        assertEquals("second", s1.line)
        // 0.1.85 起模型把 "sec"+"ond" 规范化为一个词(见上一个用例)。
        assertEquals(1, s1.words!!.size)
        // Sequence increments on each emit.
        assertTrue("sequence advances", s1.sequence > s0.sequence)
    }

    @Test
    fun positionOnlyUpdateWithinSameLine_reusesCachedWords() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(4_200L) // line 1
        val words1 = producer.state.value!!.words

        producer.playerListener.onPositionChanged(4_800L) // still line 1
        val words2 = producer.state.value!!.words

        // Same line → same cached word list instance (no reallocation).
        assertTrue("words cached across position-only update", words1 === words2)
        assertEquals(4_800L, producer.state.value!!.positionMs)
    }

    @Test
    fun seekTo_resetsNavigatorCacheAndRecomputesLine() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(4_200L) // line 1
        assertEquals(1, producer.state.value!!.lineIndex)

        // Seek back into line 0's range.
        producer.playerListener.onSeekTo(2_000L)

        val state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
        assertEquals(2_000L, state.positionMs)
    }

    @Test
    fun onPlaybackStateChanged_reEmitsWithUpdatedPlayingFlag() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(2_000L)
        val before = producer.state.value!!
        assertEquals(false, before.playing) // default

        producer.playerListener.onPlaybackStateChanged(true)

        val after = producer.state.value!!
        assertEquals(true, after.playing)
        assertEquals(1f, after.speed, 0.0001f)
        // Same line (position unchanged) → same words cached.
        assertEquals(before.words, after.words)
    }

    @Test
    fun onPlaybackStateChanged_pausingSetsSpeedToZero() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPlaybackStateChanged(false)

        val state = producer.state.value!!
        assertEquals(false, state.playing)
        assertEquals(0f, state.speed, 0.0001f)
    }

    @Test
    fun onSongChangedNull_clearsSongAndState() {
        producer.playerListener.onSongChanged(threeLineSong())
        assertTrue(producer.state.value != null)

        producer.playerListener.onSongChanged(null)

        assertNull(producer.state.value)
    }

    @Test
    fun onActiveProviderChangedNull_clearsState() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onActiveProviderChanged(null)
        assertNull(producer.state.value)
    }

    // --- 「当前音频源是不是音乐」门控(见 MediaSourcePolicy) ---

    private fun provider(
        providerPkg: String,
        playerPkg: String,
        processName: String? = null
    ) = ProviderInfo(
        providerPackageName = providerPkg,
        playerPackageName = playerPkg,
        processName = processName
    )

    @Test
    fun sameProviderPackageInAnotherProcessReopensSongSyncGrace() {
        // SDK 的 ProviderInfo 身份包含 processName:同一 provider 包换进程是一次新会话,
        // 歌曲同步宽限必须重开,否则「provider 半死」会被当成同一会话而永不重建订阅。
        producer.playerListener.onActiveProviderChanged(
            provider("io.github.proify.lyricon.cmprovider", "com.netease.cloudmusic")
        )
        assertEquals(0L, producer.providerSyncPendingSinceMs)

        // 同 provider、同播放器、同进程(均为 null):重复回调不重开宽限。
        producer.providerSyncPendingSinceMs = 12_345L
        producer.playerListener.onActiveProviderChanged(
            provider("io.github.proify.lyricon.cmprovider", "com.netease.cloudmusic")
        )
        assertEquals(12_345L, producer.providerSyncPendingSinceMs)

        // 进程变化 → 新会话,宽限重开(测试时钟固定 0L)。
        producer.playerListener.onActiveProviderChanged(
            provider(
                "io.github.proify.lyricon.cmprovider",
                "com.netease.cloudmusic",
                "com.netease.cloudmusic:player"
            )
        )
        assertEquals(0L, producer.providerSyncPendingSinceMs)
        assertEquals("com.netease.cloudmusic:player", producer.activeProviderProcess)
    }

    @Test
    fun musicPlayerPackage_emitsSong() {
        // 播放器是音乐应用(网易云):照常发射。
        producer.playerListener.onActiveProviderChanged(
            provider("io.github.proify.lyricon.cmprovider", "com.netease.cloudmusic")
        )
        producer.playerListener.onSongChanged(threeLineSong())

        assertEquals("Test Song", producer.state.value?.title)
    }

    @Test
    fun videoPlayerPackage_songIsIgnored() {
        // 播放器是视频应用(哔哩哔哩):视频标题不得进入歌词链。
        producer.playerListener.onActiveProviderChanged(
            provider("io.github.proify.lyricon.cmprovider", "tv.danmaku.bili")
        )
        producer.playerListener.onSongChanged(threeLineSong())

        assertNull(producer.state.value)
    }

    @Test
    fun songArrivingBeforeVideoProviderChange_isSuppressedOnProviderChange() {
        // 回调顺序不保证:provider 回调晚于歌曲回调时,状态仍须被释放(emit 兜底同源)。
        producer.playerListener.onSongChanged(threeLineSong())
        assertNotNull(producer.state.value)

        producer.playerListener.onActiveProviderChanged(
            provider("io.github.proify.lyricon.cmprovider", "tv.danmaku.bili")
        )

        assertNull(producer.state.value)
    }

    @Test
    fun positionUpdatesWhileVideoPlayerIsActive_emitNothing() {
        // 位置回调仍在 ~60Hz 到达:非音乐源期间不得借位置回调重新发射状态。
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onActiveProviderChanged(
            provider("io.github.proify.lyricon.cmprovider", "tv.danmaku.bili")
        )
        producer.playerListener.onPositionChanged(2_000L)

        assertNull(producer.state.value)
    }

    @Test
    fun songChange_incrementsGeneration() {
        producer.playerListener.onSongChanged(threeLineSong())
        val gen1 = producer.state.value!!.generation

        producer.playerListener.onSongChanged(threeLineSong())
        val gen2 = producer.state.value!!.generation

        assertTrue("generation increments on song change", gen2 > gen1)
    }

    @Test
    fun songWithNoLyrics_emitsMetadataOnlyStateOnPosition() {
        val noLyrics = Song(id = "nolyrics", name = "No Lyrics", artist = "A", duration = 1_000L)
        producer.playerListener.onSongChanged(noLyrics)
        producer.playerListener.onPositionChanged(500L)

        val state = producer.state.value!!
        assertEquals("No Lyrics", state.title)
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
        assertNull(state.words)
    }

    @Test
    fun producerId_isLyricon() {
        assertEquals(LyricSource.LYRICON, producer.id)
    }

    @Test
    fun trackUriIsSyntheticLyriconPrefix() {
        producer.playerListener.onSongChanged(threeLineSong())
        assertEquals("lyricon:song-1", producer.state.value!!.trackUri)
    }

    @Test
    fun trackUriFallsBackToNameWhenIdAbsent() {
        val noId = Song(id = null, name = "Fallback Name", artist = "A", duration = 1_000L)
        producer.playerListener.onSongChanged(noId)
        assertEquals("lyricon:Fallback Name", producer.state.value!!.trackUri)
    }

    // --- Phase 3: active-row fields (lyricKind / lineStartMs / lineEndMs / hasTimedLyrics /
    //     nextLineStartMs / ruby / layoutGroups / alignedRight) populated by emit() ---

    @Test
    fun rowFields_populatedFromActiveSyllableLine() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(2_000L) // line 0 [1000,3000], has words

        val state = producer.state.value!!
        assertEquals(LyricKind.SYLLABLE, state.lyricKind)
        assertEquals(true, state.hasTimedLyrics)
        assertEquals(1_000L, state.lineStartMs)
        assertEquals(3_000L, state.lineEndMs)
        // Next line begins at 3500 → nextLineStartMs.
        assertEquals(3_500L, state.nextLineStartMs)
        // Lyricon carries no alignment / ruby / layout-group concepts.
        assertEquals(false, state.alignedRight)
        assertTrue(state.ruby.isEmpty())
        assertTrue(state.layoutGroups.isEmpty())
    }

    @Test
    fun nextLineAuxText_followsNextLine() {
        // 「显示第二行辅助文字」消费的下一行音标/翻译:随下一行一同给出(源行自带
        // roma/translation,见 line() 构造);末行无下一行时为空。
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(2_000L) // 活动行 0,下一行 = second

        val state = producer.state.value!!
        assertEquals("second", state.nextLine)
        assertEquals("r-second", state.nextLineRomanized)
        assertEquals("t-second", state.nextLineTranslated)
    }

    @Test
    fun rowFields_populatedFromLineLevelLineWithoutWords() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(6_000L) // line 2 [5000,7000], words=null

        val state = producer.state.value!!
        assertEquals(LyricKind.LINE, state.lyricKind)
        assertEquals(5_000L, state.lineStartMs)
        assertEquals(7_000L, state.lineEndMs)
        // Line 2 is the last → no next line.
        assertNull(state.nextLineStartMs)
        // words null for a line-level line.
        assertNull(state.words)
        // hasTimedLyrics is song-level (other lines have timing).
        assertEquals(true, state.hasTimedLyrics)
    }

    @Test
    fun noLyricsSong_emitsNoneKindAndNoTimedLyrics() {
        val noLyrics = Song(id = "nolyrics", name = "No Lyrics", artist = "A", duration = 1_000L)
        producer.playerListener.onSongChanged(noLyrics)
        producer.playerListener.onPositionChanged(500L)

        val state = producer.state.value!!
        assertEquals(LyricKind.NONE, state.lyricKind)
        assertEquals(false, state.hasTimedLyrics)
        assertNull(state.nextLineStartMs)
        assertEquals(0L, state.lineStartMs)
        assertEquals(0L, state.lineEndMs)
    }

    @Test
    fun beforeFirstLine_lyricKindIsSongLevelAndNextLineStartIsFirstBegin() {
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(500L) // before line 0 (begin=1000)

        val state = producer.state.value!!
        assertEquals(-1, state.lineIndex)
        // No active line, but the song has timed lyrics with words → song-level SYLLABLE so the
        // engine can tell "timed lyrics exist, between lines" (INTERLUDE) from "no lyrics".
        assertEquals(LyricKind.SYLLABLE, state.lyricKind)
        assertEquals(true, state.hasTimedLyrics)
        assertEquals(1_000L, state.nextLineStartMs) // first line begins at 1000
        assertEquals(0L, state.lineStartMs) // no active row
        assertEquals(0L, state.lineEndMs)
    }

    @Test
    fun nextLineStartMs_advancesAsPositionMovesThroughSong() {
        producer.playerListener.onSongChanged(threeLineSong())

        producer.playerListener.onPositionChanged(2_000L) // before line 1 (3500)
        assertEquals(3_500L, producer.state.value!!.nextLineStartMs)

        producer.playerListener.onPositionChanged(4_200L) // before line 2 (5000)
        assertEquals(5_000L, producer.state.value!!.nextLineStartMs)

        producer.playerListener.onPositionChanged(6_000L) // past the last line's begin
        assertNull(producer.state.value!!.nextLineStartMs)
    }

    @Test
    fun songWithOnlyLineLevelLyrics_songLevelKindIsLineBeforeFirstPosition() {
        // All lines have words=null → song-level kind is LINE (not SYLLABLE) before first line.
        val lineLevel = Song(
            id = "ll", name = "LL", artist = "A", duration = 5_000L,
            lyrics = listOf(
                line(1_000, 2_000, "a", words = null),
                line(2_500, 3_500, "b", words = null)
            )
        )
        producer.playerListener.onSongChanged(lineLevel)
        producer.playerListener.onPositionChanged(500L)

        val state = producer.state.value!!
        assertEquals(LyricKind.LINE, state.lyricKind)
        assertEquals(true, state.hasTimedLyrics) // lines have end > begin
        assertEquals(1_000L, state.nextLineStartMs)

        // Within a line-level line, kind stays LINE.
        producer.playerListener.onPositionChanged(1_500L)
        assertEquals(LyricKind.LINE, producer.state.value!!.lyricKind)
    }

    // --- Position extrapolation (screen-off stall recovery) ---

    @Test
    fun positionStall_extrapolatesUsingWallClockWhilePlaying() {
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        // Real position update at clock=10000, within line 0 [1000,3000].
        producer.playerListener.onPositionChanged(2_000L)
        assertEquals(0, producer.state.value!!.lineIndex)
        assertEquals(2_000L, producer.state.value!!.positionMs)

        // Position stalls (shared-memory writer frozen by screen-off), but wall-clock advances.
        // After 1500ms, extrapolated position = 2000 + 1500 = 3500 → line 1 [3500,5000].
        clockValue = 11_500L
        producer.playerListener.onPositionChanged(2_000L) // same stalled value

        val state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertEquals("second", state.line)
        assertEquals(3_500L, state.positionMs)
    }

    @Test
    fun positionDuplicate_withinStallFloor_holdsPositionWithoutStateEmission() {
        // The SDK re-delivers the last written value between writer updates (~40 ms cadence
        // on device). Below STALL_EXTRAPOLATION_MIN_MS a duplicate is not a stall:
        // extrapolation must not engage and no fresh state may be emitted (a fresh state
        // would only bump the sequence so the arbiter re-logs the same producer as
        // "active changed" every frame).
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0, real
        val before = producer.state.value!!

        clockValue = 10_040L
        producer.playerListener.onPositionChanged(2_000L) // duplicate, 40 ms later

        assertSame(before, producer.state.value)
        assertFalse(producer.extrapolating)
        assertEquals(2_000L, before.positionMs)

        // The next real update still emits a fresh state and wins over the held position.
        clockValue = 10_080L
        producer.playerListener.onPositionChanged(2_080L)
        assertNotSame(before, producer.state.value)
        assertEquals(2_080L, producer.state.value!!.positionMs)
    }

    @Test
    fun positionStall_doesNotExtrapolateWhenPaused() {
        // Pause freezes extrapolation: the real position is frozen, so the lyric position must
        // stop advancing too. A long pause must not drag the line forward (previously it kept
        // extrapolating and eventually reached the song end).
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0 [1000,3000]

        // Pause, then a stalled callback arrives much later — the line must stay frozen.
        producer.playerListener.onPlaybackStateChanged(false)
        clockValue = 11_500L
        producer.playerListener.onPositionChanged(2_000L) // stalled while paused

        assertEquals(0, producer.state.value!!.lineIndex)
        assertEquals("first", producer.state.value!!.line)
        assertEquals(2_000L, producer.state.value!!.positionMs) // frozen, not extrapolated
    }

    @Test
    fun positionResume_slightlyBehindExtrapolation_keepsMonotonicLine() {
        // NetEase's ~60 Hz feed stalls then resumes with a value slightly *below* the position we
        // extrapolated to. Snapping backward would rewind the active line and flicker it across a
        // boundary; within tolerance we must keep the smooth extrapolated value.
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0, real

        // Stall → extrapolate to 3500 (line 1).
        clockValue = 11_500L
        producer.playerListener.onPositionChanged(2_000L)
        assertEquals(1, producer.state.value!!.lineIndex)
        assertEquals(3_500L, producer.state.value!!.positionMs)

        // Resume reports 3400 — only 100 ms behind our extrapolated 3500 (within tolerance).
        // The line must stay on "second" (monotonic), not rewind to "first".
        clockValue = 11_600L
        producer.playerListener.onPositionChanged(3_400L)

        val state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertEquals("second", state.line)
        assertEquals(3_500L, state.positionMs)
    }

    @Test
    fun positionResume_materiallyBehindExtrapolation_isHonoredAsRewind() {
        // A real position that drops well below the extrapolated value (seek / wrap-around /
        // genuine pause) is beyond the resume tolerance and must be honored as a rewind.
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0, real

        // Stall → extrapolate to 3500 (line 1).
        clockValue = 11_500L
        producer.playerListener.onPositionChanged(2_000L)
        assertEquals(1, producer.state.value!!.lineIndex)

        // Resume at 2500 — a real value that differs from lastRealPositionMs (2000) yet is
        // 1000 ms behind the extrapolated 3500 (beyond the 300 ms tolerance), i.e. a genuine seek
        // back into line 0. It must be honored as a rewind.
        clockValue = 11_600L
        producer.playerListener.onPositionChanged(2_500L)

        val state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
        assertEquals(2_500L, state.positionMs)
    }

    @Test
    fun positionResumed_stopsExtrapolationAndUsesRealValue() {
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0, real

        // Stall → extrapolate to 3500 (line 1).
        clockValue = 11_500L
        producer.playerListener.onPositionChanged(2_000L)
        assertEquals(1, producer.state.value!!.lineIndex)

        // Real position resumes (player process unfrozen). The real value may differ from the
        // extrapolated one — it must replace the extrapolation.
        clockValue = 11_600L
        producer.playerListener.onPositionChanged(3_800L) // still line 1, but real value

        val state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertEquals(3_800L, state.positionMs)
    }

    @Test
    fun positionExtrapolation_pastSongEnd_holdsLastRealLineWhenWriterStale() {
        // 熄屏冻结写入端、外推越过歌尾：不能当作真播完清行（旧行为会让歌词变占位/消失）。
        // 保持最后真实位置与当前行，等真实位置/第二位置源回来再对齐。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong()) // duration=8000
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L) // near end → line 2 (still inside [5000,7000])
        assertEquals(2, producer.state.value!!.lineIndex)

        // Stall for 90s (well past the stale threshold) → hold the last real line, not a placeholder.
        clockValue = 100_000L
        producer.playerListener.onPositionChanged(6_000L)

        val state = producer.state.value!!
        assertEquals(2, state.lineIndex)      // active line held, not cleared
        assertEquals(6_000L, state.positionMs) // held at the last real position
    }

    @Test
    fun positionExtrapolation_pastBudgetWithinSong_keepsAdvancing() {
        // issue #3(息屏歌词消失太快):Doze 冻结共享内存写入端,但音乐仍在播 —— 写入端可能
        // 整首歌都不恢复。外推超过 45s 预算但仍在歌曲时长内时必须继续推进,而不是清空
        // 歌词行,否则每次息屏约 45s 后歌词必然消失。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong().copy(duration = 180_000L))
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L) // line 2 [5000,7000]
        assertEquals(2, producer.state.value!!.lineIndex)

        // Stall for 60s (past the 45s budget, projected 66s << 180s duration) → keep advancing.
        clockValue = 10_000L + 60_000L
        producer.playerListener.onPositionChanged(6_000L)

        var state = producer.state.value!!
        assertEquals(6_000L + 60_000L, state.positionMs)
        // 66s is past the last line's end (7000) but before duration → instrumental outro placeholder.
        assertEquals(-1, state.lineIndex)

        // Stall even longer, still within the song → position keeps advancing, no freeze at budget.
        clockValue = 10_000L + 100_000L
        producer.playerListener.onPositionChanged(6_000L)
        state = producer.state.value!!
        assertEquals(6_000L + 100_000L, state.positionMs)

        // Real position eventually resumes (screen-on) → extrapolation stops, real value wins.
        // 陈旧冲刷判定：沉默 ≥3s 后的首个落后值先观察一拍（不采纳该值），但观察拍本身
        // 仍按挂钟推进展示位置——不得把位置钉在上一拍（2026-11-05 真机：写端冻结 30s
        // 期间 AOD 停在 118747ms，sampledAt 每秒刷新却永不前进）。
        clockValue = 10_000L + 100_500L
        producer.playerListener.onPositionChanged(3_000L) // line 1 [3500,5000]? no → 3000 is line 0 end/line1 gap
        state = producer.state.value!!
        assertEquals(106_500L, state.positionMs) // 观察拍：继续按挂钟推进，但不采纳 3_000

        clockValue = 10_000L + 100_517L
        producer.playerListener.onPositionChanged(3_017L) // 正常 60Hz 节奏 → 真 seek，采纳
        state = producer.state.value!!
        assertEquals(3_017L, state.positionMs)
    }

    @Test
    fun staleFlushRepeatedWhileWriterFrozen_keepsExtrapolatingInsteadOfFreezing() {
        // 2026-11-05 真机（18:27:21–18:27:50）：写端熄屏冻结后按 60Hz 反复回传同一个
        // 落后 40s+ 的陈旧值。冲刷判定先 ARM 再持续 REJECT；若这两条分支只重发状态、
        // 不推进外推，展示位置会被永久钉死（AOD 卡在同一句的一个字上），而每次状态
        // 的 sampledAt 都被刷新成当前时刻，渲染侧的 projectedPosition() 也救不回来。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong().copy(duration = 180_000L))
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(60_000L) // real base

        clockValue = 20_000L
        producer.playerListener.onPositionChanged(60_000L) // stall → display 70_000
        assertEquals(70_000L, producer.state.value!!.positionMs)

        clockValue = 20_500L
        producer.playerListener.onPositionChanged(20_000L) // stale first sample → ARM
        assertEquals(70_500L, producer.state.value!!.positionMs)

        clockValue = 21_000L
        producer.playerListener.onPositionChanged(20_000L) // repeat → REJECT
        assertEquals(71_000L, producer.state.value!!.positionMs)

        clockValue = 23_000L
        producer.playerListener.onPositionChanged(20_000L) // still stale → must keep moving
        assertEquals(73_000L, producer.state.value!!.positionMs)
    }

    @Test
    fun songChange_holdsPositionUntilFirstPlausibleRealPosition() {
        // 2026-11-06 真机：切新歌时时间线归零，但写端可能还在回传旧歌残值、或新歌尚未
        // 真正起播；此时位置回调持续重复同一个值。旧逻辑把「位置重复」当写端冻结去外推，
        // 歌词在开唱前就从 0 自己往前走，真实位置回来后整段回跳。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        // 旧歌已播到 20s。
        producer.playerListener.onSongChanged(threeLineSong().copy(duration = 180_000L))
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(20_000L)
        assertEquals(20_000L, producer.state.value!!.positionMs)

        // 切到新歌：位置归零，未锚定 → speed 也是 0。
        clockValue = 21_000L
        producer.playerListener.onSongChanged(
            threeLineSong().copy(id = "song-2", name = "Next Song", duration = 180_000L)
        )
        assertEquals(0L, producer.state.value!!.positionMs)
        assertEquals(0f, producer.state.value!!.speed)

        // 5 秒内只有旧歌残值重复到达：不得外推（旧实现会走到 5_000）。
        clockValue = 26_000L
        producer.playerListener.onPositionChanged(20_000L)
        val held = producer.state.value!!
        assertEquals(0L, held.positionMs)
        assertEquals(0f, held.speed)

        // 新歌真正起播：首个可信位置被采纳并锚定。
        clockValue = 26_050L
        producer.playerListener.onPositionChanged(50L)
        val anchored = producer.state.value!!
        assertEquals(50L, anchored.positionMs)
        assertEquals(1f, anchored.speed)

        // 锚定后写端冻结仍按挂钟外推（原有行为不受影响）。
        clockValue = 27_050L
        producer.playerListener.onPositionChanged(50L)
        assertEquals(1_050L, producer.state.value!!.positionMs)
    }

    @Test
    fun songChange_unanchoredFallsBackToMediaSessionAfterThreeSeconds() {
        // 2026-11-07 真机：切到下一首歌词卡死，暂停后重新播放才恢复（重播逼写端写了
        // 一次新位置）。写端整段回传旧歌时间线，合理性门控一直拒绝；回调本身没停，
        // 「静默 15s 才兜底」永远不触发。超过 3s 仍锚不住时改用 MediaSession 锚定。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong().copy(duration = 180_000L))
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(20_000L) // 旧歌已锚定

        clockValue = 11_000L
        producer.playerListener.onSongChanged(
            threeLineSong().copy(id = "song-2", name = "Next Song", duration = 180_000L)
        )
        assertEquals(0f, producer.state.value!!.speed)

        // MediaSession 已经是新歌位置。
        producer.mediaSessionPositionReader = {
            MediaSessionPosition(
                positionMs = 3_000L,
                lastUpdateElapsedMs = clockValue,
                speed = 1f
            )
        }

        // 3s 后写端仍在回传旧歌的 20000（门控拒绝）→ 用 MediaSession 的 3000 锚定。
        clockValue = 14_100L
        producer.playerListener.onPositionChanged(20_000L)
        val state = producer.state.value!!
        assertTrue(
            "expected MediaSession anchor, got ${state.positionMs}",
            state.positionMs >= 3_000L
        )
        assertEquals(1f, state.speed)

        // 锚定后写端恢复真实位置：正常采纳。
        clockValue = 15_100L
        producer.playerListener.onPositionChanged(3_050L)
        assertEquals(3_050L, producer.state.value!!.positionMs)
    }

    // --- AOD stale-pause guard: MediaSession not-playing alone is not enough ---

    @Test
    fun stalePauseDecision_requiresMediaSessionIdleAudioInactiveAndStaleExtrapolation() {
        val lastReal = 10_000L
        val now = 30_000L
        // 真暂停：MediaSession 未播放 + 音频流不活跃 + 真实位置已陈旧 20s → 可以判暂停。
        assertTrue(
            shouldMarkPausedWhenStale(
                playing = true,
                extrapolating = true,
                heldAtSongEndStale = false,
                sessionPlaying = false,
                audioActive = false,
                lastRealClockMs = lastReal,
                now = now
            )
        )
        // AOD/Doze 实测：MediaSession 报未播放但系统音乐流仍活跃 → 不得判暂停，外推继续。
        assertFalse(
            shouldMarkPausedWhenStale(
                playing = true,
                extrapolating = true,
                heldAtSongEndStale = false,
                sessionPlaying = false,
                audioActive = true,
                lastRealClockMs = lastReal,
                now = now
            )
        )
        // 任一其它条件不满足也不得判暂停。
        assertFalse(
            shouldMarkPausedWhenStale(true, true, false, null, false, lastReal, now)
        )
        assertFalse(
            shouldMarkPausedWhenStale(true, true, false, true, false, lastReal, now)
        )
        assertFalse(
            shouldMarkPausedWhenStale(false, true, false, false, false, lastReal, now)
        )
        assertFalse(
            shouldMarkPausedWhenStale(true, false, false, false, false, lastReal, now)
        )
        assertFalse(
            shouldMarkPausedWhenStale(true, true, false, false, false, lastReal, 24_999L)
        )
        // 歌尾保持态同样受阈值与音频反证约束。
        assertTrue(
            shouldMarkPausedWhenStale(true, false, true, false, false, lastReal, now)
        )
        assertFalse(
            shouldMarkPausedWhenStale(true, false, true, false, true, lastReal, now)
        )
    }

    @Test
    fun staleExtrapolation_keepsPlayingWhileAudioStreamStillActive() {
        // 对应日志 17:19:33 起：息屏进入 AOD → 位置回调停止 → 外推；15.5s 后
        // MediaSession 报未播放但音频实际仍在播（恢复位置 93071ms 与真实进度一致）。
        // 音频流活跃时不得把 isPlayingState 置 false，否则仲裁进 frozen-paused、
        // AOD 快照不可渲染并隐藏歌词。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }
        producer.playerListener.onSongChanged(threeLineSong().copy(duration = 180_000L))
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L)

        clockValue = 11_500L
        producer.playerListener.onPositionChanged(2_000L) // stall → extrapolating
        assertTrue(producer.extrapolating)

        clockValue = 30_000L
        producer.sessionPlayingObserved = false
        producer.musicActiveReader = { true }
        producer.maybeMarkPausedWhenStaleExtrapolating()

        assertTrue(producer.isPlayingState)
        assertTrue(producer.state.value!!.playing)
        assertTrue(producer.extrapolating)

        // 音频流恢复非活跃（真暂停）后同一判定才接管。
        producer.musicActiveReader = { false }
        producer.maybeMarkPausedWhenStaleExtrapolating()
        assertFalse(producer.isPlayingState)
        assertFalse(producer.state.value!!.playing)
    }

    @Test
    fun stalledPositionWatchdog_onlyFiresWhilePlayingAndAnchored() {        // 在播 + 已锚定 + 超过 2s 没有真实位置 → 看门狗兜底推进（防「播放一半卡住」）。
        assertTrue(
            shouldAdvanceStalledPosition(
                playing = true, anchored = true, lastRealClockMs = 1_000L, now = 3_000L
            )
        )
        // 未到阈值不推进。
        assertFalse(
            shouldAdvanceStalledPosition(
                playing = true, anchored = true, lastRealClockMs = 1_000L, now = 2_500L
            )
        )
        // 暂停时位置本就该冻结。
        assertFalse(
            shouldAdvanceStalledPosition(
                playing = false, anchored = true, lastRealClockMs = 1_000L, now = 9_000L
            )
        )
        // 切歌后尚未锚定：必须等真实位置，不能从 0 自己外推。
        assertFalse(
            shouldAdvanceStalledPosition(
                playing = true, anchored = false, lastRealClockMs = 1_000L, now = 9_000L
            )
        )
        // 从未有过真实位置。
        assertFalse(
            shouldAdvanceStalledPosition(
                playing = true, anchored = true, lastRealClockMs = -1L, now = 9_000L
            )
        )
    }

    @Test
    fun fastPollWatchdog_staysActiveWhileAodWriterFrozenEvenAfterMediaSessionRecovery() {
        // AOD 写入端冻结：回调静默，即使看门狗刚用 MediaSession 恢复位置刷新了
        // lastRealClockMs（真实位置看起来新鲜），只要回调仍静默就必须继续每拍重发，
        // 否则下一发会落到 5s 之后，被仲裁层判 stale(3s) 切到备用源。
        assertTrue(
            shouldFastPollWatchdog(
                playing = true,
                anchored = true,
                extrapolating = false,
                lastCallbackMs = 10_000L,
                lastRealClockMs = 24_000L, // 刚被 MediaSession 恢复刷新
                now = 25_000L
            )
        )
        // 真实位置停更 1.5s 即触发（1s 快拍留抖动余量）。
        assertFalse(
            shouldFastPollWatchdog(
                playing = true,
                anchored = true,
                extrapolating = false,
                lastCallbackMs = 24_000L,
                lastRealClockMs = 23_600L,
                now = 25_000L
            )
        )
        assertTrue(
            shouldFastPollWatchdog(
                playing = true,
                anchored = true,
                extrapolating = false,
                lastCallbackMs = 24_000L,
                lastRealClockMs = 23_500L,
                now = 25_000L
            )
        )
        // 正在外推直接算冻结。
        assertTrue(
            shouldFastPollWatchdog(
                playing = true,
                anchored = true,
                extrapolating = true,
                lastCallbackMs = 24_900L,
                lastRealClockMs = 24_900L,
                now = 25_000L
            )
        )
        // 正常 60Hz 回调播放不触发。
        assertFalse(
            shouldFastPollWatchdog(
                playing = true,
                anchored = true,
                extrapolating = false,
                lastCallbackMs = 24_983L,
                lastRealClockMs = 24_983L,
                now = 25_000L
            )
        )
        // 暂停/未锚定不触发。
        assertFalse(
            shouldFastPollWatchdog(
                playing = false,
                anchored = true,
                extrapolating = false,
                lastCallbackMs = 1_000L,
                lastRealClockMs = 1_000L,
                now = 25_000L
            )
        )
        assertFalse(
            shouldFastPollWatchdog(
                playing = true,
                anchored = false,
                extrapolating = false,
                lastCallbackMs = 1_000L,
                lastRealClockMs = 1_000L,
                now = 25_000L
            )
        )
    }

    @Test
    fun positionExtrapolation_pastSongEnd_holdsLastRealLineWhileWriterStale() {
        // 外推越过歌尾且写入端停写：保持最后真实位置与当前行，后续 stalled 回调不得推进。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong()) // duration=8000
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L) // near end → line 2
        assertEquals(2, producer.state.value!!.lineIndex)

        // Stall past the song end → hold the last real line.
        clockValue = 100_000L
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        // A much later stalled callback must not advance the position further.
        clockValue = 200_000L
        producer.playerListener.onPositionChanged(6_000L)

        val state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals(6_000L, state.positionMs) // stable at the last real position
    }

    @Test
    fun positionExtrapolation_crossingSongEnd_capsAtDurationOnceAndStaysStable() {
        // issue #9 核心死循环:写入端在歌曲中段冻结,外推越过歌尾。第一次越界清空行并
        // 钳到 duration;之后每个 stalled 回调必须保持稳定,不得重置 extrapolating 后
        // 每帧重走 "越界→清空→占位"。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong()) // duration=8000
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L) // line 2
        assertEquals(2, producer.state.value!!.lineIndex)

        // Freeze for 3s: projected 9_000 ≥ duration 8_000 → clamped to duration, line cleared.
        clockValue = 13_000L
        producer.playerListener.onPositionChanged(6_000L)
        var state = producer.state.value!!
        assertEquals(8_000L, state.positionMs)
        assertEquals(-1, state.lineIndex)

        // Later stalled callbacks: position no longer grows, line stays cleared, no per-frame churn.
        clockValue = 14_000L
        producer.playerListener.onPositionChanged(6_000L)
        state = producer.state.value!!
        assertEquals(8_000L, state.positionMs)
        assertEquals(-1, state.lineIndex)

        // Far past the 45s budget, still within the hold → same stable cap.
        clockValue = 50_000L
        producer.playerListener.onPositionChanged(6_000L)
        state = producer.state.value!!
        assertEquals(8_000L, state.positionMs)
        assertEquals(-1, state.lineIndex)
    }

    @Test
    fun realPositionBeyondDuration_isTreatedAsStalled_extrapolatesFromLastReal() {
        // issue #9/#11 日志铁证:Doze 下共享内存写入端的 base 停在过期时间线,交付的位置
        // 持续越界且交替(base=424922ms, duration=172913ms)。越界值不可信:视为 stalled,
        // 从最后可信基准外推(歌词继续推进到投影歌尾,而不是立即钳到歌尾清行占位),
        // 不得随每帧越界值抖动回跳;真实位置恢复到时长内(亮屏/回绕)后立即校正。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong()) // duration=8000
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(5_000L) // line 2 [5000,7000]
        assertEquals(2, producer.state.value!!.lineIndex)

        // An out-of-range value arrives → treated as stalled: extrapolate from 5000, line stays.
        clockValue = 10_050L
        producer.playerListener.onPositionChanged(20_000L)
        var state = producer.state.value!!
        assertEquals(5_050L, state.positionMs)
        assertEquals(2, state.lineIndex)

        // A second out-of-range value alternates in (the two interleaved bases in the log)
        // → keeps advancing smoothly from the last good base, no jitter back.
        clockValue = 10_100L
        producer.playerListener.onPositionChanged(19_000L)
        state = producer.state.value!!
        assertEquals(5_100L, state.positionMs)
        assertEquals(2, state.lineIndex)

        // The out-of-range value repeats (stalled on the stale base) → still advancing.
        clockValue = 10_150L
        producer.playerListener.onPositionChanged(19_000L)
        state = producer.state.value!!
        assertEquals(5_150L, state.positionMs)
        assertEquals(2, state.lineIndex)

        // Real position resumes within the song (screen-on / wrap-around) → lyrics return.
        clockValue = 10_200L
        producer.playerListener.onPositionChanged(3_600L) // line 1 [3500,5000]
        state = producer.state.value!!
        assertEquals(3_600L, state.positionMs)
        assertEquals(1, state.lineIndex)
    }

    @Test
    fun lastLineClearsAfterItsEnd_entersInstrumentalOutro() {
        // 最后一句歌词唱完后（position 越过其 end 但歌曲仍在尾奏/纯器乐段落），活动行应被
        // 清空显示 🎶 占位，而不是把最后一句滞留到歌曲结束。
        producer.playerListener.onSongChanged(threeLineSong()) // duration=8000, last line end=7000
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(7_500L) // > 7000 (last line end), < 8000 (duration)

        val state = producer.state.value!!
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
    }

    @Test
    fun overlappingDuet_lastLineEndsEarlier_doesNotClearUntilLatestEnd() {
        // 对唱重叠:按 begin 排序的最后一行 B(5000..8000)先结束,A(0..10000)还在唱。
        // 旧实现以最后一行 end(8000)为尾奏终点,position=9000 时提前清行。
        producer.playerListener.onSongChanged(duetOverlapSong())
        producer.playerListener.onPositionChanged(9_000L)

        val state = producer.state.value!!
        // 选行逻辑不变(B 仍是「最后一条 begin <= pos」的行),但活动行不得被清空。
        assertEquals(1, state.lineIndex)
        assertEquals("duet", state.line)
    }

    @Test
    fun overlappingDuet_emitsSecondRowCandidate() {
        producer.playerListener.onSongChanged(duetOverlapSong())
        producer.playerListener.onPositionChanged(6_000L)

        val state = producer.state.value!!
        assertEquals("duet", state.line)
        val duet = state.duetLine
        assertNotNull(duet)
        assertEquals("lead", duet!!.text)
        assertEquals(false, duet.harmony)
        assertEquals(0L, duet.lineStartMs)
        assertEquals(10_000L, duet.lineEndMs)
    }

    @Test
    fun lineSecondaryBackgroundVocal_emitsHarmonyDuetLine() {
        val song = Song(
            id = "song-secondary",
            name = "Secondary Song",
            artist = "Test Artist",
            duration = 20_000L,
            lyrics = listOf(
                line(0, 10_000, "lead", words = null).copy(
                    secondary = "(echo)",
                    secondaryWords = listOf(
                        word(2_000, 2_800, "(ec"),
                        word(2_800, 3_600, "ho)")
                    )
                )
            )
        )
        producer.playerListener.onSongChanged(song)
        producer.playerListener.onPositionChanged(2_500L)

        val state = producer.state.value!!
        // 和声走独立辅助文字车道,不占用对唱并发行槽位。
        assertNull(state.duetLine)
        val harmony = state.harmonyLines.single()
        assertTrue(harmony.harmony)
        assertEquals("(echo)", harmony.text)
        assertEquals(2_000L, harmony.lineStartMs)
        assertEquals(10_000L, harmony.lineEndMs)
        assertEquals(2, harmony.words.size)
        assertEquals("(ec", harmony.words[0].text)
        assertEquals(2_000L, harmony.words[0].startMs)
        assertEquals(3_600L, harmony.words[1].endMs)
    }

    @Test
    fun sameTextSecondaryBackgroundIsNotDuplicated() {
        val song = Song(
            id = "song-secondary-same",
            name = "Secondary Same",
            artist = "Test Artist",
            duration = 20_000L,
            lyrics = listOf(
                line(0, 10_000, "lead", words = null).copy(
                    secondary = "(lead)",
                    secondaryWords = listOf(word(2_000, 3_000, "(lead)"))
                )
            )
        )
        producer.playerListener.onSongChanged(song)
        producer.playerListener.onPositionChanged(2_500L)
        assertNull(producer.state.value!!.duetLine)
        assertTrue(producer.state.value!!.harmonyLines.isEmpty())
    }

    @Test
    fun overlappingRowAndLineSecondaryBackgroundCoexist() {
        val song = Song(
            id = "song-secondary-vs-overlap",
            name = "Secondary Overlap",
            artist = "Test Artist",
            duration = 20_000L,
            lyrics = listOf(
                line(0, 9_000, "first", words = null),
                line(4_000, 10_000, "second", words = null).copy(
                    secondary = "(echo)",
                    secondaryWords = listOf(word(5_000, 8_000, "(echo)"))
                )
            )
        )
        producer.playerListener.onSongChanged(song)
        producer.playerListener.onPositionChanged(5_000L)
        val state = producer.state.value!!
        val duet = state.duetLine
        assertNotNull(duet)
        assertEquals("first", duet!!.text)
        assertEquals(false, duet.harmony)
        val harmony = state.harmonyLines.single()
        assertEquals("(echo)", harmony.text)
        assertTrue(harmony.harmony)
    }

    @Test
    fun overlappingDuet_clearsPastLatestLineEnd() {
        // 真正越过全歌最晚 end(A 的 10000)才清行,而不是 B 的 8000。
        producer.playerListener.onSongChanged(duetOverlapSong())
        producer.playerListener.onPositionChanged(9_000L)
        assertEquals(1, producer.state.value!!.lineIndex)

        producer.playerListener.onPositionChanged(10_001L) // > A.end(10000), < duration(20000)

        val state = producer.state.value!!
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
    }

    // --- Position-silence watchdog (12:26 capture: callback path died, age=519s) ---

    @Test
    fun watchdog_firesOnTotalSilenceWhilePlaying() {
        // 12:26 故障链:onPositionChanged 完全停发(冻结的写入器仍会以 ~60Hz 回调旧值,
        // 所以"完全静默"= 回调路径本身死了),connection 却停在 CONNECTED。播放中静默
        // 超过阈值必须触发强制重建订阅,而不是等用户重启 app。
        assertTrue(
            shouldForceResubscribePositionFeed(
                silenceMs = 25_000L,
                playing = true,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun watchdog_ignoresSilenceWhilePaused() {
        // 真暂停时位置流安静是预期行为,不是故障:不得重建订阅。
        assertFalse(
            shouldForceResubscribePositionFeed(
                silenceMs = 25_000L,
                playing = false,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun watchdog_toleratesBriefSilenceWhilePlaying() {
        // 短于阈值的静默(正常的数据突发间隙)不得触发。
        assertFalse(
            shouldForceResubscribePositionFeed(
                silenceMs = LyriconLyricProducer.POSITION_SILENCE_RESUBSCRIBE_MS,
                playing = true,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun watchdog_respectsCooldownBetweenAttempts() {
        // 上次尝试后仍在冷却窗口内:即使静默持续也不得反复轰炸 IPC,每个冷却窗口至多重试一次。
        assertFalse(
            shouldForceResubscribePositionFeed(
                silenceMs = 519_000L,
                playing = true,
                sinceLastAttemptMs = LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MS
            )
        )
    }

    // --- Song-feed watchdog (issue #64: 位置在推、歌曲通道已丢的「半死」状态) ---

    @Test
    fun songWatchdog_firesWhenSongMissingWhilePositionAdvancing() {
        // issue #64 故障链:onPositionChanged 持续回调且值在推进(播放器真在播、SDK
        // 位置通道活着),但 onSongChanged 始终不到、currentSong 长期为空 —— 必须强制
        // 重建订阅让 SDK 补发歌曲,而不是等用户重启 app。
        assertTrue(
            shouldForceResubscribeSongFeed(
                playing = true,
                songAbsentMs = LyriconLyricProducer.SONG_ABSENCE_RESUBSCRIBE_MS + 1_000L,
                providerSyncPendingMs = -1L,
                positionAdvancing = true,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun songWatchdog_firesOnStaleProviderSync() {
        // provider 已切换但 SDK 超过宽限期仍未补发新歌(歌曲可能非空 —— 旧歌残留),
        // 位置仍在推进:同样判定歌曲通道半死。
        assertTrue(
            shouldForceResubscribeSongFeed(
                playing = true,
                songAbsentMs = -1L,
                providerSyncPendingMs = LyriconLyricProducer.PROVIDER_SYNC_GRACE_MS + 1_000L,
                positionAdvancing = true,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun songWatchdog_ignoresWhenSongLoadedAndSynced() {
        // 健康状态:歌曲已加载(缺席=-1)且无挂起的 provider 同步 —— 不得触发。
        assertFalse(
            shouldForceResubscribeSongFeed(
                playing = true,
                songAbsentMs = -1L,
                providerSyncPendingMs = -1L,
                positionAdvancing = true,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun songWatchdog_ignoresWhenPositionFrozen() {
        // issue #27 停止检测 teardown 后的场景:歌曲已被清空,但播放器真的停了 ——
        // 位置值冻结不变。此时没有新歌可期待,不得触发(否则每 30s 一次无效 IPC)。
        assertFalse(
            shouldForceResubscribeSongFeed(
                playing = true,
                songAbsentMs = 600_000L,
                providerSyncPendingMs = -1L,
                positionAdvancing = false,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun songWatchdog_ignoresWhilePaused() {
        // 暂停时没有新的歌曲数据是预期行为,不是故障:不得重建订阅。
        assertFalse(
            shouldForceResubscribeSongFeed(
                playing = false,
                songAbsentMs = 600_000L,
                providerSyncPendingMs = 600_000L,
                positionAdvancing = true,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun songWatchdog_toleratesBriefSongAbsence() {
        // 正常切歌间隙:onSongChanged 在数秒内到达,短于阈值的缺席不得触发。
        assertFalse(
            shouldForceResubscribeSongFeed(
                playing = true,
                songAbsentMs = LyriconLyricProducer.SONG_ABSENCE_RESUBSCRIBE_MS,
                providerSyncPendingMs = LyriconLyricProducer.PROVIDER_SYNC_GRACE_MS,
                positionAdvancing = true,
                sinceLastAttemptMs = 60_000L
            )
        )
    }

    @Test
    fun songWatchdog_respectsCooldownBetweenAttempts() {
        // 与位置看门狗共用冷却窗口:上次强制重建(任意看门狗)后仍在冷却内,即使
        // 半死状态持续也不得反复轰炸 IPC。
        assertFalse(
            shouldForceResubscribeSongFeed(
                playing = true,
                songAbsentMs = 600_000L,
                providerSyncPendingMs = 600_000L,
                positionAdvancing = true,
                sinceLastAttemptMs = LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MS
            )
        )
    }

    @Test
    fun positionExtrapolation_afterSongEnd_realPositionRestoresLine() {
        // 外推越过歌尾且写入端停写时保持最后真实行；真实位置恢复后按真实位置重新选行。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong()) // duration=8000
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L) // line 2 (within [5000,7000])
        assertEquals(2, producer.state.value!!.lineIndex)

        // 超过 stale 阈值且越过歌尾 → 保持最后真实行（不清空）。
        clockValue = 100_000L
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        // 真实位置恢复(新歌/重播),重新选中行。
        clockValue = 100_200L
        producer.playerListener.onPositionChanged(4_000L)

        val state = producer.state.value!!
        assertEquals(1, state.lineIndex) // [3500,5000] contains 4000
        assertEquals(4_000L, state.positionMs)
    }

    // --- Song change position reset ---

    @Test
    fun onSongChanged_resetsPositionToZero() {
        var clockValue = 5_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(6_000L) // line 2
        assertEquals(2, producer.state.value!!.lineIndex)

        // Switch to a new song → position must reset, not carry over from previous song.
        clockValue = 5_100L
        producer.playerListener.onSongChanged(threeLineSong())

        val state = producer.state.value!!
        assertEquals(0L, state.positionMs)
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
    }

    // --- Residual position rejection (song change) ---

    @Test
    fun residualPreviousSongPosition_isRejectedAfterSongChange() {
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        // Song A: advance to position 64861 (would be line 2 in our 3-line song, idx=2).
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        // Switch to a new song. Shared memory still holds 6000 from the previous song.
        clockValue = 10_100L
        producer.playerListener.onSongChanged(threeLineSong())

        // The residual 6000 arrives — must be rejected, not accepted as the new song's position.
        // With playback active, we extrapolate from 0 instead.
        clockValue = 10_200L
        producer.playerListener.onPositionChanged(6_000L) // residual

        val state = producer.state.value!!
        // Extrapolated: 0 + (10200 - 10100) = 100ms → before first line → idx=-1.
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
        assertTrue(
            "extrapolated position must be small, not 6000",
            state.positionMs < 1_000L
        )

        // A real position update (different from 6000) is accepted and disables filtering.
        clockValue = 10_300L
        producer.playerListener.onPositionChanged(1_500L) // real, line 0 [1000,3000]

        val state2 = producer.state.value!!
        assertEquals(0, state2.lineIndex)
        assertEquals("first", state2.line)
        assertEquals(1_500L, state2.positionMs)
    }

    @Test
    fun residualRejection_persistsPastWindow_untilRealPositionArrives() {
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L)

        // 切歌在 clock=10000。
        producer.playerListener.onSongChanged(threeLineSong())

        // 即使远超旧的时间窗口(60s)，残留的 6000 仍必须被拒绝：否则会用旧歌位置在新歌词表
        // 定位出错误行。拒绝期间未锚定，位置保持 0（不起播前外推）。
        clockValue = 10_000L + 60_001L
        producer.playerListener.onPositionChanged(6_000L)

        var state = producer.state.value!!
        // 未锚定 → 保持 0；残留旧位置 6000 未被接受，也不外推/不钳到歌尾。
        assertEquals(-1, state.lineIndex)
        assertEquals("", state.line)
        assertEquals(0L, state.positionMs)

        // 真实新歌位置(不同于残留 6000)到达后，恢复接受。
        clockValue = 10_000L + 61_000L
        producer.playerListener.onPositionChanged(1_500L) // line 0 [1000,3000]
        state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
        assertEquals(1_500L, state.positionMs)
    }

    @Test
    fun seekTo_clearsResidualRejection() {
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L)

        clockValue = 10_100L
        producer.playerListener.onSongChanged(threeLineSong())

        // Seek deliberately to 6000 — should be honored even right after song change.
        producer.playerListener.onSeekTo(6_000L)

        val state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals(6_000L, state.positionMs)
    }

    @Test
    fun seekTo_rejectsPreSeekResidualPosition() {
        // 拖动进度条后,共享内存可能短暂回传 seek 前的旧位置。该旧值 != seek 目标,若被当作
        // 真实位置接受会把歌词打回旧位置。必须在 seek 后的窗口内拒绝它。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(4_200L) // line 1
        assertEquals(1, producer.state.value!!.lineIndex)

        // Seek forward to 6000 (line 2). Immediately after, shared memory still returns 4200.
        clockValue = 10_100L
        producer.playerListener.onSeekTo(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)
        assertEquals(6_000L, producer.state.value!!.positionMs)

        // Stale pre-seek value 4200 arrives → must be rejected, not snapped back to line 1.
        clockValue = 10_200L
        producer.playerListener.onPositionChanged(4_200L)
        val state = producer.state.value!!
        assertEquals(2, state.lineIndex) // stays on seek target
        assertEquals(6_000L + (10_200L - 10_100L), state.positionMs) // extrapolated from 6000
    }

    @Test
    fun seekTo_residualRejection_stopsWhenRealPositionArrives() {
        // 一旦 seek 后的真实位置(不同于 pre-seek)到达,拒绝停止,恢复接受共享内存位置。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(4_200L) // line 1

        clockValue = 10_100L
        producer.playerListener.onSeekTo(6_000L) // line 2

        // 拒绝 stale pre-seek value。
        clockValue = 10_200L
        producer.playerListener.onPositionChanged(4_200L)
        assertEquals(2, producer.state.value!!.lineIndex)

        // 真实 post-seek 位置到达(可能略有偏移,如 6100)→ 接受。
        clockValue = 10_300L
        producer.playerListener.onPositionChanged(6_100L)
        val state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals(6_100L, state.positionMs)
    }

    // --- Playback state change extrapolation reset ---

    @Test
    fun resumeAfterPause_doesNotJumpForwardByPauseDuration() {
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0, real

        // Pause for a long time.
        producer.playerListener.onPlaybackStateChanged(false)
        clockValue = 100_000L // 90s later

        // Resume. Without resetting the extrapolation clock, the next stalled callback would
        // extrapolate to 2000 + 90000 = 92000 (way past song end). After the fix, the clock
        // resets on resume, so extrapolation starts from 0 elapsed.
        producer.playerListener.onPlaybackStateChanged(true)
        clockValue = 100_100L // 100ms after resume
        producer.playerListener.onPositionChanged(2_000L) // stalled

        val state = producer.state.value!!
        // Extrapolated: 2000 + 100 = 2100ms → still in line 0 [1000,3000].
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
        assertTrue(
            "position must be ~2100, not jumped by pause duration",
            state.positionMs < 3_000L
        )
    }

    // --- Pause-stale residual rejection (issue #10: 暂停→继续后歌词行跳回更早的行再爬行) ---

    @Test
    fun pauseWhileStalled_rebasesToDisplayedPausePointAndRejectsStaleResidual() {
        // issue #10 追加实测:息屏 Doze 下位置源早已冻结(停在 4200),外推已把展示位置推进
        // 到 6200(≈媒体真实暂停点)。暂停 → 继续后,写入端仍以 ~60Hz 回传冻结的 4200:
        // 若基准未 re-base,外推会从陈旧的 4200 起跑,歌词行跳回更早的行再逐行爬回。
        // 修复后:暂停瞬间基准 re-base 到展示位置 6200,陈旧 4200 被拒绝,继续后歌词从
        // 暂停点行起跑,不回跳。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        // Real position 4200 (line 1 [3500,5000]), then the writer freezes at 4200.
        producer.playerListener.onPositionChanged(4_200L)
        assertEquals(1, producer.state.value!!.lineIndex)

        // Stalled for 2s while playing → extrapolated 4200+2000=6200 → line 2 [5000,7000].
        clockValue = 12_000L
        producer.playerListener.onPositionChanged(4_200L) // stalled
        assertEquals(2, producer.state.value!!.lineIndex)
        assertEquals(6_200L, producer.state.value!!.positionMs)

        // Pause → re-base the position base onto the displayed pause point (6200), record the
        // stale 4200 for rejection.
        producer.playerListener.onPlaybackStateChanged(false)

        // Resume 10s later; the frozen writer keeps delivering the pre-pause stale 4200.
        clockValue = 22_000L
        producer.playerListener.onPlaybackStateChanged(true)
        clockValue = 22_100L
        producer.playerListener.onPositionChanged(4_200L) // pause-stale residual

        val state = producer.state.value!!
        // Re-based: extrapolates from 6200 (pause point), NOT from the stale 4200.
        assertEquals(2, state.lineIndex)
        assertEquals("third", state.line)
        assertEquals(6_300L, state.positionMs) // 6200 + 100ms elapsed
    }

    @Test
    fun pauseStaleResidual_rejectionStopsWhenRealPositionArrives() {
        // 暂停→继续后,一旦出现不同的(真实)位置,拒绝停止,恢复接受共享内存位置。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(4_200L) // line 1, real

        clockValue = 12_000L
        producer.playerListener.onPositionChanged(4_200L) // stalled → extrapolate to 6200
        assertEquals(2, producer.state.value!!.lineIndex)

        producer.playerListener.onPlaybackStateChanged(false) // re-base to 6200, reject 4200

        // Resume; the frozen writer keeps delivering 4200 → rejected (extrapolate from 6200).
        clockValue = 22_000L
        producer.playerListener.onPlaybackStateChanged(true)
        clockValue = 22_100L
        producer.playerListener.onPositionChanged(4_200L)
        assertEquals(2, producer.state.value!!.lineIndex)

        // The writer wakes and writes a real (different) position → accepted, rejection stops.
        clockValue = 22_200L
        producer.playerListener.onPositionChanged(6_500L) // real, still line 2 [5000,7000]
        var state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals(6_500L, state.positionMs)

        // A later genuine seek back into line 1 must be honored (rejection no longer active).
        producer.playerListener.onSeekTo(4_000L)
        state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertEquals("second", state.line)
    }

    @Test
    fun pauseWhileStalled_staleResidualWhilePaused_keepsPositionFrozenAtPausePoint() {
        // 暂停期间写入端持续回传陈旧值:展示位置必须冻结在 re-base 后的暂停点,不回跳
        // 也不前进。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(4_200L) // line 1, real

        clockValue = 12_000L
        producer.playerListener.onPositionChanged(4_200L) // stalled → extrapolate to 6200
        producer.playerListener.onPlaybackStateChanged(false) // re-base to 6200

        // Stale residual keeps arriving while paused → frozen at the pause point.
        clockValue = 15_000L
        producer.playerListener.onPositionChanged(4_200L)
        var state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals(6_200L, state.positionMs)

        clockValue = 20_000L
        producer.playerListener.onPositionChanged(4_200L)
        state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals(6_200L, state.positionMs)
    }

    @Test
    fun pauseWithFreshWriter_noRebaseNeeded_stalledValueFrozenByEquality() {
        // 写入端活跃时暂停:基准就是新鲜真实值,无需 re-base;暂停期间同一值回传走
        // stalled 分支(相等),展示位置冻结 —— 既有行为不回归。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(4_200L) // line 1, fresh real
        assertEquals(1, producer.state.value!!.lineIndex)

        producer.playerListener.onPlaybackStateChanged(false)
        clockValue = 15_000L
        producer.playerListener.onPositionChanged(4_200L) // same value → stalled, frozen

        val state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertEquals(4_200L, state.positionMs)
    }

    // --- issue #10 追加实测2: monotonicResume 抬升基准导致越位累积 (596840ms > 276000ms 歌长) ---

    @Test
    fun monotonicResumeThenFrozenWriter_keepsAdvancingFromRealBase() {
        // 位置源恢复时回传比外推低 100ms 的真实值(容差内,显示保持单调);随后写入端再度冻结,
        // 持续回传该真实值。修复后基准 re-base 到真实值,冻结值 == 基准走 stalled 分支,
        // 外推从真实基准继续推进。旧代码把基准覆盖为外推超前值,冻结值 != 基准被反复当成
        // "真实更新"再走 monotonicResume,基准每轮抬升 ≤300ms 无限累积,且显示永远冻结。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0, real

        // Stall → extrapolate to 3500 (line 1).
        clockValue = 11_500L
        producer.playerListener.onPositionChanged(2_000L)
        assertEquals(1, producer.state.value!!.lineIndex)
        assertEquals(3_500L, producer.state.value!!.positionMs)

        // Resume reports 3400 — 100ms behind the extrapolated 3500 (within tolerance):
        // display stays monotonic at 3500, but the base re-bases onto the REAL 3400.
        clockValue = 11_600L
        producer.playerListener.onPositionChanged(3_400L)
        assertEquals(3_500L, producer.state.value!!.positionMs)

        // The writer freezes at the real 3400 and keeps delivering it. Since the base is the
        // real 3400, these are stalled (equality) and extrapolation advances from 3400:
        // 3400 + (12000-11500) = 3900.
        clockValue = 12_000L
        producer.playerListener.onPositionChanged(3_400L)
        assertEquals(3_900L, producer.state.value!!.positionMs)

        clockValue = 13_000L
        producer.playerListener.onPositionChanged(3_400L)
        assertEquals(4_900L, producer.state.value!!.positionMs) // 3400 + 1500

        // Crossing into line 2 [5000,7000]: 3400 + 1700 = 5100.
        clockValue = 13_200L
        producer.playerListener.onPositionChanged(3_400L)
        val state = producer.state.value!!
        assertEquals(2, state.lineIndex)
        assertEquals("third", state.line)
        assertEquals(5_100L, state.positionMs)
    }

    @Test
    fun realPositionBeyondDuration_baseCappedToDuration() {
        // 写入端回传超过歌长的位置(根因2):越界值被视为 stalled(不进基准),位置基准与
        // 切歌残留都不得携带越位值;小幅越界(≤2s,元数据时长略小于实际音频)才钳到歌尾。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(threeLineSong()) // duration 8000
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(2_000L) // line 0, real

        // Writer delivers 20000 — far beyond the 8000ms duration → not trusted, extrapolate
        // from the last good base 2000 (the base must NOT carry the out-of-range value).
        clockValue = 10_100L
        producer.playerListener.onPositionChanged(20_000L)
        var state = producer.state.value!!
        assertEquals(2_100L, state.positionMs)
        assertEquals(0, state.lineIndex)

        // A slightly-beyond value (within the 2s metadata overshoot tolerance) → capped to the
        // song end, line cleared (song genuinely ending).
        clockValue = 10_200L
        producer.playerListener.onPositionChanged(8_500L)
        state = producer.state.value!!
        assertEquals(8_000L, state.positionMs)
        assertEquals(-1, state.lineIndex)

        // Song change: the residual must be the capped 8000, not any out-of-range value.
        producer.playerListener.onSongChanged(threeLineSong())
        clockValue = 10_300L

        // The writer (still stuck) delivers 20000 again for the new song: the post-song-change
        // gate rejects it (implausible for a song that just started). 新歌时间线尚未锚定,
        // 保持 0 不外推（不在起播前自己往前走），也不按越界值钳到歌尾。
        producer.playerListener.onPositionChanged(20_000L)
        state = producer.state.value!!
        assertEquals(0L, state.positionMs)
        assertEquals(-1, state.lineIndex)
    }

    // --- issue #11: 切歌后旧时间线残留(门控) ---

    @Test
    fun postSongChange_inRangeResidual_rejectedUntilPlausiblePositionArrives() {
        // 同一 bug 的另一种表现(旧歌比新歌短):切歌瞬间残留 ≈ 旧歌时长,落在新歌时长内,
        // 被当真实值接受会让歌词整段错位(显示在"偏移=旧歌时长"处)。门控拒绝 → 从 0
        // 外推(新歌正确推进);冻结型残留(重复同值)即使上界随墙钟增长追上也继续被拒;
        // 可信值到达后开门恢复实时追踪。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(sixtySecondSong()) // duration 60000
        producer.playerListener.onPlaybackStateChanged(true)
        // First real position: 10000 at elapsed 2000 ≤ bound 2000 + 10000 → accepted, gate opens.
        clockValue = 12_000L
        producer.playerListener.onPositionChanged(10_000L) // gap after line 0 → line 0
        assertEquals(0, producer.state.value!!.lineIndex)

        // Song change at 12_100; the writer is stuck on the old timeline.
        clockValue = 12_100L
        producer.playerListener.onSongChanged(sixtySecondSong())

        // Old-timeline residual 16000 arrives 100ms after the change: the plausible bound is
        // 100 × 1.0 + 10000 = 10100 → 16000 is implausible (offset ≈ the old song's timeline).
        // 未锚定 → 保持 0,不在起播前外推。
        clockValue = 12_200L
        producer.playerListener.onPositionChanged(16_000L)
        var state = producer.state.value!!
        assertEquals(0L, state.positionMs)
        assertEquals(-1, state.lineIndex)    // before the first line

        // The residual keeps accumulating at the playback rate → still rejected, still held.
        clockValue = 12_600L
        producer.playerListener.onPositionChanged(16_400L)
        state = producer.state.value!!
        assertEquals(0L, state.positionMs)

        // Frozen residual (repeats 16000) — by now the bound (14900 + 10000 = 24900) has grown
        // past 16000, but the frozen value must stay rejected: still held at 0 until a real
        // position arrives.
        clockValue = 27_000L
        producer.playerListener.onPositionChanged(16_000L)
        state = producer.state.value!!
        assertEquals(0L, state.positionMs)
        assertEquals(-1, state.lineIndex) // before the first line

        // A plausible real position (≤ elapsed × rate + tolerance) is accepted → gate opens.
        clockValue = 27_100L
        producer.playerListener.onPositionChanged(1_500L)
        state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
        assertEquals(1_500L, state.positionMs)

        // After the gate opens, live tracking resumes (a mid-song value is accepted).
        clockValue = 27_200L
        producer.playerListener.onPositionChanged(30_500L) // line 1 [30000,32000]
        state = producer.state.value!!
        assertEquals(1, state.lineIndex)
        assertEquals("mid", state.line)
    }

    @Test
    fun postSongChange_gateRateTracksResidualAdvance_soDoubleSpeedRealPositionsPass() {
        // 倍速播放(2x):残留与真实位置都以 2x 推进。门控上界用残留增量估计速率,
        // 否则 1x 上界会在容差(10s)耗尽后把 2x 用户的真实位置误拒,歌词停在 1x
        // 外推、越来越滞后。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(sixtySecondSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(1_500L) // real → gate opens
        assertEquals(0, producer.state.value!!.lineIndex)

        clockValue = 10_100L
        producer.playerListener.onSongChanged(sixtySecondSong()) // gate closes @10_100

        // Old-timeline residual flowing at 2x: 40000 → 41000 over 500ms (rate estimate → 2.0).
        // 门控拒绝期间未锚定,位置保持 0。
        clockValue = 10_200L
        producer.playerListener.onPositionChanged(40_000L)
        var state = producer.state.value!!
        assertEquals(0L, state.positionMs)

        clockValue = 10_700L
        producer.playerListener.onPositionChanged(41_000L)
        state = producer.state.value!!
        assertEquals(0L, state.positionMs)

        // 15s after the song change a real 2x position arrives: 2 × 15s = 30000. With the
        // estimated 2.0x rate the bound is 15000 × 2 + 10000 = 40000 ≥ 30000 → accepted.
        // (A 1x bound of 25000 would wrongly reject it.)
        clockValue = 25_100L
        producer.playerListener.onPositionChanged(30_000L)
        state = producer.state.value!!
        assertEquals(1, state.lineIndex) // [30000,32000]
        assertEquals("mid", state.line)
        assertEquals(30_000L, state.positionMs)
    }

    @Test
    fun postSongChange_beyondDurationResidual_rejectedAndHeldAtZero() {
        // issue #11 实报场景(旧歌比新歌长):残留远超新歌时长(487520ms vs 188718ms)且持续
        // 累加。旧代码把它钳到歌尾清行 → 整首无歌词 + 60Hz capping 刷屏。门控拒绝后
        // 新歌时间线未锚定,保持 0 不外推(不在起播前自己往前走),真实位置到达后恢复。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }

        producer.playerListener.onSongChanged(sixtySecondSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(1_500L) // real → gate opens
        assertEquals(0, producer.state.value!!.lineIndex)

        clockValue = 10_100L
        producer.playerListener.onSongChanged(threeLineSong()) // new song duration 8000

        // Old-timeline residual far beyond the new duration, still accumulating.
        clockValue = 10_200L
        producer.playerListener.onPositionChanged(487_520L)
        var state = producer.state.value!!
        assertEquals(0L, state.positionMs) // held at 0, NOT capped to 8000, NOT extrapolated
        assertEquals(-1, state.lineIndex)

        clockValue = 12_100L
        producer.playerListener.onPositionChanged(488_000L)
        state = producer.state.value!!
        assertEquals(0L, state.positionMs) // still unanchored → held

        // Real new-song position arrives (screen-on) → accepted, correct line. (1200, not 1500:
        // the previous song's last position was 1500 and would be caught by the exact-match
        // residual rejection — a different value is a real new-song position.)
        clockValue = 12_200L
        producer.playerListener.onPositionChanged(1_200L) // line 0 [1000,3000]
        state = producer.state.value!!
        assertEquals(0, state.lineIndex)
        assertEquals("first", state.line)
        assertEquals(1_200L, state.positionMs)
    }

    // --- issue #27: MediaSession stop-detection classification ---

    @Test
    fun classifyPlayback_activelyTransporting_isPlaying() {
        assertEquals(ActivePlayerPlayback.PLAYING, classifyActivePlayerPlayback(MediaPlayback.PLAYING))
        assertEquals(ActivePlayerPlayback.PLAYING, classifyActivePlayerPlayback(MediaPlayback.BUFFERING))
        assertEquals(ActivePlayerPlayback.PLAYING, classifyActivePlayerPlayback(MediaPlayback.CONNECTING))
        assertEquals(ActivePlayerPlayback.PLAYING, classifyActivePlayerPlayback(MediaPlayback.SKIPPING_TO_NEXT))
        assertEquals(ActivePlayerPlayback.PLAYING, classifyActivePlayerPlayback(MediaPlayback.FAST_FORWARDING))
    }

    @Test
    fun classifyPlayback_paused_isPaused() {
        assertEquals(ActivePlayerPlayback.PAUSED, classifyActivePlayerPlayback(MediaPlayback.PAUSED))
    }

    @Test
    fun classifyPlayback_stoppedNoneOrNull_isStopped() {
        // NetEase reports state=null (not STATE_STOPPED) when stopped → must classify as stopped.
        assertEquals(ActivePlayerPlayback.STOPPED, classifyActivePlayerPlayback(MediaPlayback.STOPPED))
        assertEquals(ActivePlayerPlayback.STOPPED, classifyActivePlayerPlayback(MediaPlayback.NONE))
        assertEquals(ActivePlayerPlayback.STOPPED, classifyActivePlayerPlayback(null))
    }

    @Test
    fun classifyPlayback_errorOrUnexpected_isUnknownAndNeverClears() {
        assertEquals(ActivePlayerPlayback.UNKNOWN, classifyActivePlayerPlayback(MediaPlayback.ERROR))
        assertEquals(ActivePlayerPlayback.UNKNOWN, classifyActivePlayerPlayback(99))
    }
    // --- issue #56: (重)连后补发的当前歌不得归零时间轴 ---

    @Test
    fun firstSongAfterSubscribeKeepsMidSongPosition() {
        // issue #56 核心:冷启动后 SDK 补发的 onSongChanged 不是切歌 —— 不应归零、门控保持开放,
        // 歌中途的真实位置直接定位出正确行(6000ms → 3 行歌的第 3 句),而不是从第 1 句重来。
        val producer = LyriconLyricProducer { 0L }
        producer.connectionListener.onConnected(unusedSubscriber)
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(6_000L)

        val state = producer.state.value!!
        assertEquals(6_000L, state.positionMs)
        assertEquals(2, state.lineIndex) // [5000,7000] "third"
        assertEquals("third", state.line)
    }

    @Test
    fun reconnectResyncsInsteadOfResettingPosition() {
        // 重连路径:onReconnected 后补发的 onSongChanged 同样按重同步处理 —— 不归零,门控仍开。
        val producer = LyriconLyricProducer { 0L }
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        producer.connectionListener.onDisconnected(unusedSubscriber)
        producer.connectionListener.onReconnected(unusedSubscriber)
        producer.playerListener.onSongChanged(threeLineSong())

        // 重同步后首个真实位置(已播到 6200)直接采信,行不落回第 1 句。
        producer.playerListener.onPositionChanged(6_200L)
        val state = producer.state.value!!
        assertEquals(6_200L, state.positionMs)
        assertEquals(2, state.lineIndex)
        assertEquals("third", state.line)
    }

    @Test
    fun inSessionSongChangeStillResetsAndRejectsResidual() {
        // 同一会话内的第二次 onSongChanged 仍是切歌:归零 + 关闸(回归:#11 保护不被削弱)。
        val producer = LyriconLyricProducer { 0L }
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        producer.playerListener.onSongChanged(threeLineSong())
        assertEquals(0L, producer.state.value!!.positionMs)
        assertEquals(-1, producer.state.value!!.lineIndex)

        // 切歌后旧时间线残留(恰好等于旧歌末位置 6000)仍必须被拒绝,而不是跳回旧行。
        producer.playerListener.onPositionChanged(6_000L)
        assertTrue(
            "in-session change residual must not jump back to the old line",
            producer.state.value!!.positionMs < 6_000L
        )
    }

    @Test
    fun backfillBeforeConnectedCallback_nextRealChangeStillResets() {
        // 真机回归(2026-09-29《淑女的品格》整首无歌词):SDK 先投递补发的 onSongChanged、
        // 12ms 后才回调 connected。判定窗口若在连接回调复位,已被补发消费的窗口会被重开,
        // 下一首真切歌被误判为重同步(保留旧位置 + 门控敞开),旧歌冻结残留被当真实位置接受。
        val producer = LyriconLyricProducer { 0L }
        producer.playerListener.onSongChanged(threeLineSong()) // 补发(先于 connected 到达)
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        producer.connectionListener.onConnected(unusedSubscriber) // 迟到的连接回调不得重开窗口

        producer.playerListener.onSongChanged(sixtySecondSong()) // 真切歌:id 变、会话内已见歌
        assertEquals(0L, producer.state.value!!.positionMs)
        assertEquals(-1, producer.state.value!!.lineIndex)

        // 旧歌冻结残留(等于旧歌末位置 6000)仍须被拒,而不是跳到新歌里对应旧行。
        producer.playerListener.onPositionChanged(6_000L)
        assertTrue(
            "residual must stay rejected after a real change racing the connect callback",
            producer.state.value!!.positionMs < 6_000L
        )
    }

    @Test
    fun reSyncWithChangedSongId_resetsTimelineButKeepsGateOpen() {
        // 切歌恰好落在重连窗口内:补发携带的已是新歌。旧歌时间线作废(归零 + 旧末位置
        // 精确拒收),但门控保持敞开 —— 新歌可能已播到歌中途,首个真实位置仍须直接采信。
        val producer = LyriconLyricProducer { 0L }
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        producer.connectionListener.onDisconnected(unusedSubscriber)
        producer.connectionListener.onReconnected(unusedSubscriber)
        producer.playerListener.onSongChanged(sixtySecondSong()) // 重连补发携带新歌

        assertEquals(0L, producer.state.value!!.positionMs)
        assertEquals(-1, producer.state.value!!.lineIndex)

        // 写入端冻结:旧歌末位置 6000 续吐必须被拒。
        producer.playerListener.onPositionChanged(6_000L)
        assertTrue(
            "old-song frozen residual must stay rejected after a cross-reconnect song change",
            producer.state.value!!.positionMs < 6_000L
        )
        // 新歌歌中途真实位置(30s)直接采信,门控不误拒。
        producer.playerListener.onPositionChanged(30_000L)
        assertEquals(30_000L, producer.state.value!!.positionMs)
    }

    @Test
    fun reSyncWithNullSongIds_resetsWhenNameChangesAndKeepsWhenSameSong() {
        // 网易云等源 Lyricon Song.id 为 null:重连窗口内切到另一首 id=null 的新歌时,
        // 不能再按「同歌重同步」保留上一首的末位置(会超过新歌时长 → 新歌卡在歌尾/占位)。
        val producer = LyriconLyricProducer { 0L }
        val first = threeLineSong().copy(id = null, name = "第一首")
        val second = sixtySecondSong().copy(id = null, name = "第二首")
        producer.playerListener.onSongChanged(first)
        producer.playerListener.onPositionChanged(6_000L)
        assertEquals(2, producer.state.value!!.lineIndex)

        producer.connectionListener.onDisconnected(unusedSubscriber)
        producer.connectionListener.onReconnected(unusedSubscriber)
        producer.playerListener.onSongChanged(second) // 重连补发携带新歌

        assertEquals(0L, producer.state.value!!.positionMs)
        assertEquals(-1, producer.state.value!!.lineIndex)
        // 旧歌末位置残留仍被拒,新歌中途位置直接采信。
        producer.playerListener.onPositionChanged(6_000L)
        assertTrue(producer.state.value!!.positionMs < 6_000L)
        producer.playerListener.onPositionChanged(30_000L)
        assertEquals(30_000L, producer.state.value!!.positionMs)

        // 同一首(id=null、name/artist/duration 相同)在重连窗口内补发仍是重同步:
        // 保留已播到的新歌位置,不归零。
        producer.connectionListener.onDisconnected(unusedSubscriber)
        producer.connectionListener.onReconnected(unusedSubscriber)
        producer.playerListener.onSongChanged(second.copy())
        producer.playerListener.onPositionChanged(31_500L)
        assertEquals(31_500L, producer.state.value!!.positionMs)
    }

    @Test
    fun reSyncKeepsFrozenResidualFilterArmed() {
        // 防御纵深:重同步分支不再清空精确匹配残留过滤器 —— 切歌/暂停/seek 后写入端冻结
        // 时旧值会以 ~60Hz 续吐,即便随后发生 (重)连重同步,该值仍须继续被拒。
        val producer = LyriconLyricProducer { 0L }
        producer.playerListener.onSongChanged(threeLineSong())
        producer.playerListener.onPlaybackStateChanged(true)
        producer.playerListener.onPositionChanged(6_000L)

        producer.playerListener.onSongChanged(threeLineSong()) // 切歌(同 id 会话内仍算切歌)
        // 写入端冻结在旧歌末位置 6000:切歌残留被拒的同时过滤器保持武装。
        producer.playerListener.onPositionChanged(6_000L)

        producer.connectionListener.onDisconnected(unusedSubscriber)
        producer.connectionListener.onReconnected(unusedSubscriber)
        producer.playerListener.onSongChanged(threeLineSong()) // 同 id 补发 → 重同步

        // 重同步后冻结残留 6000 仍须被拒(过滤器不因重同步清空)。
        producer.playerListener.onPositionChanged(6_000L)
        assertTrue(
            "frozen residual must stay rejected across a re-sync",
            producer.state.value!!.positionMs < 6_000L
        )
        // 真实位置换新值后恢复正常采信。
        producer.playerListener.onPositionChanged(1_500L)
        assertEquals(1_500L, producer.state.value!!.positionMs)
    }

    // --- Watchdog playing signal & subscribe-time silence baseline (0.3.120 regression:
    //     the whole callback path died right after subscribe — isPlayingState froze at false
    //     and no position callback ever arrived, so both rebuild watchdogs stayed blind) ---

    @Test
    fun watchdogPlaying_frozenStateButSessionPlaying_countsAsPlaying() {
        assertTrue(watchdogPlaying(statePlaying = false, sessionPlaying = true))
    }

    @Test
    fun watchdogPlaying_frozenStateAndUnknownSession_countsAsNotPlaying() {
        assertFalse(watchdogPlaying(statePlaying = false, sessionPlaying = null))
    }

    @Test
    fun watchdogPlaying_eitherSignalCountsAsPlaying() {
        assertTrue(watchdogPlaying(statePlaying = true, sessionPlaying = null))
        assertTrue(watchdogPlaying(statePlaying = true, sessionPlaying = false))
        assertFalse(watchdogPlaying(statePlaying = false, sessionPlaying = false))
    }

    @Test
    fun watchdog_rebuildsWhenCallbackPathDeadFromSubscribeWhileSessionPlaying() {
        // 0.3.120 真机链:订阅成功后 onPositionChanged/onPlaybackStateChanged 全聋——
        // 静默基线停在订阅时刻、isPlayingState 冻结 false,MediaSession 兜底观测到在播。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }
        producer.subscriber = unusedSubscriber
        producer.activeProviderPackage = "com.netease.cloudmusic"
        producer.sessionPlayingObserved = true
        producer.isPlayingState = false
        producer.lastPositionCallbackElapsedMs = 10_000L // start() 在订阅时刻建立的基线

        clockValue = 10_000L + LyriconLyricProducer.POSITION_SILENCE_RESUBSCRIBE_MS + 1_000L
        producer.maybeResubscribeOnPositionSilence()

        assertEquals(clockValue, producer.lastForcedResubscribeElapsedMs)
    }

    @Test
    fun watchdog_noRebuildWhileSessionPaused() {
        // 真暂停:MediaSession 也报告非播放——不得重建(位置流安静是预期行为)。
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }
        producer.subscriber = unusedSubscriber
        producer.activeProviderPackage = "com.netease.cloudmusic"
        producer.sessionPlayingObserved = false
        producer.isPlayingState = false
        producer.lastPositionCallbackElapsedMs = 10_000L

        clockValue = 10_000L + LyriconLyricProducer.POSITION_SILENCE_RESUBSCRIBE_MS + 1_000L
        producer.maybeResubscribeOnPositionSilence()

        assertEquals(0L, producer.lastForcedResubscribeElapsedMs)
    }

    // --- 对唱标记识别开关(P2)与跨源 seek 转发(P3)---

    @Test
    fun duetMarkerGateSelectsBetweenMarkerAndMetadataAlignment() {
        // 标记版:（女）先出现居左、（男）居右;关闭标记识别后无身份输入 → 全部按源值(居左)。
        producer.playerListener.onSongChanged(markerDuetSong())
        assertTrue(producer.duetMarkersEnabled)
        assertFalse(producer.activeAlignedRight(0))
        assertTrue(producer.activeAlignedRight(1))
        producer.duetMarkersEnabled = false
        assertFalse(producer.activeAlignedRight(0))
        assertFalse(producer.activeAlignedRight(1))
    }

    @Test
    fun duetMarkerGateEmitsBothAlignmentVariantsForPerSurfaceRendering() {
        // 生产者预计算两套分侧随状态下发:alignedRight(元数据身份版)恒 false(该曲无身份元数据),
        // alignedRightMarkers(标记识别版)按（女）→（男）出现顺序为 false/true。各渲染面按本面
        // 「识别对唱标记」开关在两版之间选用,从而实现息屏/锁屏按面独立。
        producer.playerListener.onSongChanged(markerDuetSong())

        producer.playerListener.onPositionChanged(2_000L) // line 0（女）
        val first = producer.state.value!!
        assertFalse(first.alignedRight)
        assertFalse(first.alignedRightMarkers)

        producer.playerListener.onPositionChanged(4_000L) // line 1（男）
        val second = producer.state.value!!
        assertFalse(second.alignedRight)
        assertTrue(second.alignedRightMarkers)
    }

    @Test
    fun externalSeekLocatesTheActiveLineImmediately() {
        // 跨源 seek 转发与 onSeekTo 同一处理:位置直接落定、活动行立即重选。
        producer.playerListener.onSongChanged(threeLineSong())
        producer.onExternalSeek(3_600L)
        val state = producer.state.value!!
        assertEquals(3_600L, state.positionMs)
        assertEquals("second", state.line)
        assertEquals(1, state.lineIndex)
    }

    // --- 2.10 强制重建订阅的成败判据(旧实现丢弃 subscribe 返回值,失败的重建被重锚的
    //     静默基线掩盖成「看起来新鲜」,下一次尝试再等 20s 静默 + 30s 冷却) ---

    @Test
    fun resubscribeOutcome_recoveredWhenPositionArrivesAfterRebuild() {
        // 重建成功:subscribe 被 SDK 接受 + 验证窗内收到 onPositionChanged → 不升级。
        assertEquals(
            ResubscribeOutcome.RECOVERED,
            classifyResubscribeOutcome(
                subscribeAccepted = true,
                positionArrivedSinceResubscribe = true,
                sinceRebuildMs = LyriconLyricProducer.RESUBSCRIBE_VERIFY_WINDOW_MS,
                playing = true
            )
        )
    }

    @Test
    fun resubscribeOutcome_failedImmediatelyWhenSdkRejectsSubscribe() {
        // subscribeActivePlayer=false:本次重建不可能恢复回调链,无需等验证窗直接判失败。
        assertEquals(
            ResubscribeOutcome.FAILED,
            classifyResubscribeOutcome(
                subscribeAccepted = false,
                positionArrivedSinceResubscribe = false,
                sinceRebuildMs = 0L,
                playing = true
            )
        )
    }

    @Test
    fun resubscribeOutcome_pendingWithinVerifyWindow() {
        // 验证窗未结束且尚无位置回调:判据未定,不计数。
        assertEquals(
            ResubscribeOutcome.PENDING,
            classifyResubscribeOutcome(
                subscribeAccepted = true,
                positionArrivedSinceResubscribe = false,
                sinceRebuildMs = LyriconLyricProducer.RESUBSCRIBE_VERIFY_WINDOW_MS - 1L,
                playing = true
            )
        )
    }

    @Test
    fun resubscribeOutcome_failedWhenNoPositionWithinWindowWhilePlaying() {
        // 「重建后 X 秒内无 onPositionChanged」= 重建无效(播放中位置流本应毫秒级恢复)。
        assertEquals(
            ResubscribeOutcome.FAILED,
            classifyResubscribeOutcome(
                subscribeAccepted = true,
                positionArrivedSinceResubscribe = false,
                sinceRebuildMs = LyriconLyricProducer.RESUBSCRIBE_VERIFY_WINDOW_MS,
                playing = true
            )
        )
    }

    @Test
    fun resubscribeOutcome_inconclusiveWhilePausedPastWindow() {
        // 暂停中位置流安静是预期行为:不得把「无位置回调」计为重建失败。
        assertEquals(
            ResubscribeOutcome.INCONCLUSIVE,
            classifyResubscribeOutcome(
                subscribeAccepted = true,
                positionArrivedSinceResubscribe = false,
                sinceRebuildMs = LyriconLyricProducer.RESUBSCRIBE_VERIFY_WINDOW_MS * 10,
                playing = false
            )
        )
    }

    @Test
    fun resubscribeCooldown_keepsBaseUntilEscalationThreshold() {
        val base = LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MS
        assertEquals(base, resubscribeCooldownMs(0))
        assertEquals(base, resubscribeCooldownMs(1))
        assertEquals(base, resubscribeCooldownMs(LyriconLyricProducer.RESUBSCRIBE_FAILURE_ESCALATION_N - 1))
    }

    @Test
    fun resubscribeCooldownBacksOffButCapsAtSixtySeconds() {
        val base = LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MS
        // 升级后按 2 的幂退避，但封顶 60s：持续失联时每 60s 重试一次（旧上限 240s 太慢）。
        assertEquals(base * 2, resubscribeCooldownMs(3))
        assertEquals(60_000L, resubscribeCooldownMs(4))
        assertEquals(60_000L, resubscribeCooldownMs(5))
        assertEquals(
            LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MAX_MS,
            resubscribeCooldownMs(9)
        )
        assertEquals(60_000L, LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MAX_MS)
    }

    @Test
    fun positionSilenceBlindSpotForcesResubscribeWhenPlaybackStateUnknown() {
        // 0.3.120 老病根：播放态不可确认 + 有歌 + 回调全静默 ≥60s + 冷却外 → 兜底重建。
        assertTrue(
            shouldForceResubscribePositionBlindSpot(
                playing = false, playingStateUnknown = true, hasSong = true,
                silenceMs = 61_000L, sinceLastAttemptMs = 61_000L
            )
        )
        // 播放态已知为暂停 → 静默是预期，不重建。
        assertFalse(
            shouldForceResubscribePositionBlindSpot(
                playing = false, playingStateUnknown = false, hasSong = true,
                silenceMs = 300_000L, sinceLastAttemptMs = 300_000L
            )
        )
        // 无歌 → 不重建；静默不够长 → 不重建；冷却内 → 不重建。
        assertFalse(
            shouldForceResubscribePositionBlindSpot(
                playing = false, playingStateUnknown = true, hasSong = false,
                silenceMs = 300_000L, sinceLastAttemptMs = 300_000L
            )
        )
        assertFalse(
            shouldForceResubscribePositionBlindSpot(
                playing = false, playingStateUnknown = true, hasSong = true,
                silenceMs = 59_000L, sinceLastAttemptMs = 300_000L
            )
        )
        assertFalse(
            shouldForceResubscribePositionBlindSpot(
                playing = false, playingStateUnknown = true, hasSong = true,
                silenceMs = 300_000L, sinceLastAttemptMs = 1_000L
            )
        )
        // 在播时走原判定，不靠盲区兜底。
        assertFalse(
            shouldForceResubscribePositionBlindSpot(
                playing = true, playingStateUnknown = true, hasSong = true,
                silenceMs = 300_000L, sinceLastAttemptMs = 300_000L
            )
        )
    }

    @Test
    fun forceResubscribe_recordsSubscribeReturnValueAndRearmsVerdict() {
        // 旧实现丢弃 subscribeActivePlayer 返回值:SDK 拒绝订阅时同样重锚静默基线,
        // 现场看不到「这次重建根本没生效」。现在必须记录返回值并武装成败判据。
        val sub = StubSubscriber(acceptSubscribe = false)
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }
        producer.subscriber = sub
        producer.isPlayingState = true
        producer.lastPositionCallbackElapsedMs = 10_000L

        clockValue = 10_000L + LyriconLyricProducer.POSITION_SILENCE_RESUBSCRIBE_MS + 1_000L
        producer.maybeResubscribeOnPositionSilence()

        assertEquals(1, sub.subscribeCalls)
        assertFalse("SDK 拒绝订阅必须被记录", producer.lastResubscribeAccepted)
        assertFalse("重建后尚无位置回调", producer.positionArrivedSinceResubscribe)
        assertFalse("判据已武装,等待结算", producer.resubscribeOutcomeSettled)
        assertEquals(clockValue, producer.lastForcedResubscribeElapsedMs)
    }

    @Test
    fun verifyPendingResubscribe_resetsFailureStreakAfterPositionArrives() {
        // 重建成功(subscribe 接受 + 收到 onPositionChanged)→ 失败连击清零、不升级。
        val sub = StubSubscriber(acceptSubscribe = true)
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }
        producer.subscriber = sub
        producer.isPlayingState = true
        producer.lastPositionCallbackElapsedMs = 10_000L
        producer.consecutiveResubscribeFailures = 2 // 已有失败连击

        clockValue = 10_000L + LyriconLyricProducer.POSITION_SILENCE_RESUBSCRIBE_MS + 1_000L
        producer.maybeResubscribeOnPositionSilence()
        assertTrue(producer.lastResubscribeAccepted)

        clockValue += 500L
        producer.playerListener.onPositionChanged(1_500L) // 位置通道恢复

        producer.verifyPendingResubscribe()

        assertEquals(0, producer.consecutiveResubscribeFailures)
        assertTrue(producer.resubscribeOutcomeSettled)
    }

    @Test
    fun verifyPendingResubscribe_escalatesAndBacksOffAfterConsecutiveIneffectiveRebuilds() {
        // 连续 N 次「重建后验证窗内无 onPositionChanged」→ 结算为失败并升级:
        // 更强告警 + 冷却退避(实例级重建不采纳,见 escalateResubscribeFailures 的评估)。
        val sub = StubSubscriber(acceptSubscribe = true)
        var clockValue = 10_000L
        val producer = LyriconLyricProducer { clockValue }
        producer.subscriber = sub
        producer.isPlayingState = true
        producer.lastPositionCallbackElapsedMs = 10_000L

        var attemptAt = clockValue
        repeat(LyriconLyricProducer.RESUBSCRIBE_FAILURE_ESCALATION_N) { index ->
            // 基础冷却(未达阈值前不退化)后再次触发重建。
            clockValue = attemptAt + LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MS + 1L
            producer.maybeResubscribeOnPositionSilence()
            assertEquals("attempt ${index + 1} must rebuild", index + 1, sub.subscribeCalls)
            attemptAt = clockValue
            // 验证窗结束仍无位置回调 → 本次重建无效。
            clockValue = attemptAt + LyriconLyricProducer.RESUBSCRIBE_VERIFY_WINDOW_MS
            producer.verifyPendingResubscribe()
        }

        assertEquals(
            LyriconLyricProducer.RESUBSCRIBE_FAILURE_ESCALATION_N,
            producer.consecutiveResubscribeFailures
        )
        assertTrue(producer.resubscribeOutcomeSettled)

        // 退避生效:45s 时(旧的基础 30s 冷却本已允许)不得再重建。
        clockValue = attemptAt + 45_000L
        producer.maybeResubscribeOnPositionSilence()
        assertEquals(3, sub.subscribeCalls)
        assertEquals(
            LyriconLyricProducer.RESUBSCRIBE_COOLDOWN_MS * 2,
            resubscribeCooldownMs(producer.consecutiveResubscribeFailures)
        )

        // 退避冷却过期后仍会重试 —— 升级只放慢节奏,不放弃恢复。
        clockValue = attemptAt + resubscribeCooldownMs(producer.consecutiveResubscribeFailures) + 1L
        producer.maybeResubscribeOnPositionSilence()
        assertEquals(4, sub.subscribeCalls)
    }

    // --- 2.11 停播检测/播放态观测必须按「播放器包名」查 MediaSession(提供端插件包名不是
    //     MediaSession 的归属者:提供端 ≠ 播放器时查询恒 null,issue #27 停止清曲目不触发) ---

    @Test
    fun sessionQueryPackage_prefersPlayerPackageOverProvider() {
        assertEquals(
            "com.netease.cloudmusic",
            sessionQueryPackage(
                activePlayerPackage = "com.netease.cloudmusic",
                activeProviderPackage = "io.github.proify.lyricon.cmprovider"
            )
        )
    }

    @Test
    fun sessionQueryPackage_fallsBackToProviderWhenPlayerMissing() {
        // 回落语义:播放器包名缺失/空白时退回提供端包名(覆盖 SDK 未上报 playerPackageName
        // 的老版本/异常上报,保持历史行为)。
        assertEquals(
            "io.github.proify.lyricon.cmprovider",
            sessionQueryPackage(
                activePlayerPackage = null,
                activeProviderPackage = "io.github.proify.lyricon.cmprovider"
            )
        )
        assertEquals(
            "io.github.proify.lyricon.cmprovider",
            sessionQueryPackage(
                activePlayerPackage = " ",
                activeProviderPackage = "io.github.proify.lyricon.cmprovider"
            )
        )
    }

    @Test
    fun sessionQueryPackage_nullWhenNeitherPackageKnown() {
        assertNull(sessionQueryPackage(activePlayerPackage = null, activeProviderPackage = null))
        assertNull(sessionQueryPackage(activePlayerPackage = null, activeProviderPackage = " "))
    }

    @Test
    fun stopDetection_queriesPlayerPackageAndClearsStoppedTrack() {
        // issue #27 真机链:provider=歌词提供端插件(cmprovider)、player=网易云。旧实现用
        // 提供端包名查 getActiveSessions 恒 null →「停止清曲目」永不触发;修正后按播放器
        // 包名查询,连续 STOP_CONFIRMATIONS 次 STOPPED 即释放陈旧曲目。
        var clockValue = 0L
        val producer = LyriconLyricProducer { clockValue }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong())
        val queried = mutableListOf<String>()
        producer.activePlayerPlaybackStateReader = { pkg ->
            queried += pkg
            MediaPlayback.STOPPED
        }

        repeat(LyriconLyricProducer.STOP_CONFIRMATIONS) { producer.maybeClearOnStoppedPlayer() }

        assertEquals(
            List(LyriconLyricProducer.STOP_CONFIRMATIONS) { "com.netease.cloudmusic" },
            queried
        )
        assertNull("stopped session must release the stale track", producer.state.value)
        assertNull(producer.currentSong)
    }

    @Test
    fun stopDetection_fallsBackToProviderPackageWhenPlayerUnknown() {
        // 播放器包名未知时按提供端包名查询(回落路径仍能清曲目,保持历史行为)。
        var clockValue = 0L
        val producer = LyriconLyricProducer { clockValue }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = null
        producer.playerListener.onSongChanged(threeLineSong())
        val queried = mutableListOf<String>()
        producer.activePlayerPlaybackStateReader = { pkg ->
            queried += pkg
            MediaPlayback.STOPPED
        }

        repeat(LyriconLyricProducer.STOP_CONFIRMATIONS) { producer.maybeClearOnStoppedPlayer() }

        assertEquals(
            List(LyriconLyricProducer.STOP_CONFIRMATIONS) { "io.github.proify.lyricon.cmprovider" },
            queried
        )
        assertNull(producer.state.value)
    }

    @Test
    fun sessionPlayingObservation_usesPlayerPackage() {
        // sessionPlayingObserved 恒 false(看门狗兜底失效)的根因是查询用错了包名:
        // 播放器会话在播 → 观测必须为 true;提供端会话(查不到)不得影响结论。
        var clockValue = 0L
        val producer = LyriconLyricProducer { clockValue }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong())
        val queried = mutableListOf<String>()
        producer.activePlayerPlaybackStateReader = { pkg ->
            queried += pkg
            if (pkg == "com.netease.cloudmusic") MediaPlayback.PLAYING else null
        }

        producer.refreshSessionPlaying()

        assertEquals(listOf("com.netease.cloudmusic"), queried)
        assertEquals(true, producer.sessionPlayingObserved)
    }

    @Test
    fun resolveSessionPlaying_truthTable() {
        // 3.2 真值表逐行覆盖：state 非空时只看分类；state 空但会话在 → false；
        // 会话查不到时有歌只认同名在播，无歌保持未知。
        assertEquals(true, resolveSessionPlayingObserved(MediaPlayback.PLAYING, false, false, false))
        assertEquals(false, resolveSessionPlayingObserved(MediaPlayback.STOPPED, true, true, true))
        assertEquals(false, resolveSessionPlayingObserved(MediaPlayback.PAUSED, false, true, true))
        assertEquals(false, resolveSessionPlayingObserved(null, true, true, true))
        assertEquals(true, resolveSessionPlayingObserved(null, false, true, true))
        assertEquals(false, resolveSessionPlayingObserved(null, false, true, false))
        assertNull(resolveSessionPlayingObserved(null, false, false, false))
        assertNull(resolveSessionPlayingObserved(null, false, false, true))
    }

    @Test
    fun stopDetection_clearsWhenSessionExistsButStateNull() {
        // 网易云停止态：会话仍 active、metadata 保留、playbackState 变 null。旧实现
        // `?: return` 让 stoppedStreak 永远不累加；会话存在时应按 STOPPED 处理并在
        // STOP_CONFIRMATIONS 次后清曲目。
        val producer = LyriconLyricProducer { 0L }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong())
        producer.activePlayerPlaybackStateReader = { null }
        producer.sessionExistsReader = { true }

        repeat(LyriconLyricProducer.STOP_CONFIRMATIONS) {
            producer.maybeClearOnStoppedPlayer()
        }

        assertNull("session exists but state=null must clear the stale track", producer.state.value)
        assertNull(producer.currentSong)
    }

    @Test
    fun stopDetection_noClearWhenSessionMissingAndStateNull() {
        // 读不到 ≠ 已停止：会话查不到时保持旧行为，不能误清曲目（小米 hide 不可逆）。
        val producer = LyriconLyricProducer { 0L }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong())
        producer.activePlayerPlaybackStateReader = { null }
        producer.sessionExistsReader = { false }

        repeat(LyriconLyricProducer.STOP_CONFIRMATIONS + 1) {
            producer.maybeClearOnStoppedPlayer()
        }

        assertNotNull(producer.state.value)
        assertNotNull(producer.currentSong)
    }

    @Test
    fun sessionPlayingObservation_falseWhenSessionExistsButStateNull() {
        val producer = LyriconLyricProducer { 0L }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong())
        producer.activePlayerPlaybackStateReader = { null }
        producer.sessionExistsReader = { true }

        producer.refreshSessionPlaying()

        assertEquals(false, producer.sessionPlayingObserved)
    }

    @Test
    fun sessionPlayingObservation_ignoresUnrelatedPlayingSession() {
        // 查询包名的会话不存在、存在无关残留会话（B 站 state=PLAYING）时，旧实现
        // anySessionPlaying() 会把它当在播；收紧后只认同名在播 → false。
        // JVM 没有真实 MediaSessionManager，anySessionActiveFor 返回 false，
        // 正好覆盖「无关会话不参与」的判定。
        val producer = LyriconLyricProducer { 0L }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong())
        producer.activePlayerPlaybackStateReader = { null }
        producer.sessionExistsReader = { false }

        producer.refreshSessionPlaying()

        assertEquals(false, producer.sessionPlayingObserved)
    }

    @Test
    fun sessionPlayingObservation_skipsSessionExistenceWhenStateKnown() {
        // 会话存在性查询只在 state 未知时发生，避免每轮多一次 binder 往返。
        val producer = LyriconLyricProducer { 0L }
        producer.activeProviderPackage = "io.github.proify.lyricon.cmprovider"
        producer.activePlayerPackage = "com.netease.cloudmusic"
        producer.playerListener.onSongChanged(threeLineSong())
        var sessionQueries = 0
        producer.activePlayerPlaybackStateReader = { MediaPlayback.PLAYING }
        producer.sessionExistsReader = {
            sessionQueries++
            false
        }

        producer.refreshSessionPlaying()

        assertEquals(0, sessionQueries)
        assertEquals(true, producer.sessionPlayingObserved)
    }

    // --- 2.12 sequence/generation 原子性(并发入口上的编号) ---

    @Test
    fun sequence_incrementsAtomicallyUnderConcurrentPositionCallbacks() {
        // 位置回调在 Dispatchers.Default、跨源 seek 转发与看门狗都在并发入口上:volatile 上的
        // `++` 是读-改-写,交错会丢号。原子递增后每次发射恰好消耗一个编号(无歌词歌曲:
        // 发射路径不触碰 TimingNavigator 等共享缓存,隔离出编号本身的并发行为)。
        val producer = LyriconLyricProducer { 1_000L }
        producer.playerListener.onSongChanged(
            Song(id = "nolyrics-long", name = "No Lyrics", artist = "A", duration = 1_000_000L)
        )
        // onSongChanged 自身已发射一次(metadata-only),基线之后的每次位置回调恰好消耗一个编号。
        val baseSequence = producer.sequence.get()

        val threads = 4
        val perThread = 500
        val nextPosition = AtomicLong(1_000L)
        val done = CountDownLatch(threads)
        repeat(threads) {
            Thread {
                repeat(perThread) {
                    producer.playerListener.onPositionChanged(nextPosition.incrementAndGet())
                }
                done.countDown()
            }.start()
        }

        assertTrue("concurrent callbacks must finish", done.await(30, TimeUnit.SECONDS))
        assertEquals(baseSequence + (threads * perThread).toLong(), producer.sequence.get())
    }

    @Test
    fun sessionNumberingFieldsAreAtomic() {
        // 2.12:sequence/generation 必须用原子类型(volatile 上的 `++` 在多线程入口会丢号)。
        assertEquals(AtomicLong::class.java, producer.sequence.javaClass)
        assertEquals(AtomicInteger::class.java, producer.generation.javaClass)
    }

    @Test
    fun mediaSessionFallbackOnlyAcceptsForwardPositions() {
        // 共享内存停写后的第二位置源：只接受前进且不越歌长的 MediaSession 值。
        val fallbackProducer = LyriconLyricProducer { 1_000L }
        fallbackProducer.activePlayerPackage = "com.netease.cloudmusic"
        fallbackProducer.lastRealPositionMs = 5_000L
        fallbackProducer.mediaSessionPositionReader = {
            MediaSessionPosition(positionMs = 10_000L, lastUpdateElapsedMs = 1_000L, speed = 1f)
        }

        assertEquals(10_000L, fallbackProducer.probeMediaSessionPosition(1_000L))

        // 冻结/回退值不接受（否则会把歌词拉回去）：
        // 位置 4000 停在 3000ms 时刻、now=3000（无外推余量），仍 <= lastReal(5000)。
        fallbackProducer.lastMediaSessionProbeMs = 0L
        fallbackProducer.mediaSessionPositionReader = {
            MediaSessionPosition(positionMs = 4_000L, lastUpdateElapsedMs = 3_000L, speed = 1f)
        }
        assertNull(fallbackProducer.probeMediaSessionPosition(3_000L))

        // 播放器延迟更新 playbackState 时按倍速推算到当前时刻：
        // 原始 8000ms 停在 1000ms 时刻，now=6000 → 8000+5000=13000ms。
        // 不推算的话 8000 <= lastReal(10000) 会被拒，歌词按更新延迟回卷
        //（息屏时间戳滞后的根因）。
        fallbackProducer.lastMediaSessionProbeMs = 0L
        fallbackProducer.lastRealPositionMs = 10_000L
        fallbackProducer.mediaSessionPositionReader = {
            MediaSessionPosition(positionMs = 8_000L, lastUpdateElapsedMs = 1_000L, speed = 1f)
        }
        assertEquals(13_000L, fallbackProducer.probeMediaSessionPosition(6_000L))
    }

    @Test
    fun staleFlushSampleIsHeldThenIgnoredWhileRacingButHonoredOnSeekCadence() {
        // 2026-10-24 实测：写端沉默 ~20s 后送来落后 ~20s 的首值（91000 基准收到 72000），
        // 随后 20ms 内按写入间隔大步冲完 → 旧行为把它当真实回跳，歌词倒回 20s 再快进重放。
        // 值不落后于基准 / 落后幅度 <5s 且（未外推或短沉默）→ 采纳。
        assertEquals(
            StaleFlushAction.HONOR,
            classifyStaleFlushSample(
                extrapolating = true, realPosition = 92_000L, lastRealBaseMs = 91_000L,
                sinceRealMs = 20_000L, pendingValueMs = Long.MIN_VALUE
            )
        )
        assertEquals(
            StaleFlushAction.HONOR,
            classifyStaleFlushSample(
                extrapolating = true, realPosition = 90_900L, lastRealBaseMs = 91_000L,
                sinceRealMs = 1_000L, pendingValueMs = Long.MIN_VALUE
            )
        )
        assertEquals(
            StaleFlushAction.HONOR,
            classifyStaleFlushSample(
                extrapolating = false, realPosition = 88_000L, lastRealBaseMs = 91_000L,
                sinceRealMs = 100L, pendingValueMs = Long.MIN_VALUE
            )
        )
        // 外推 + 沉默 ≥3s + 首个落后值 → 进入观察（忽略本拍）。
        assertEquals(
            StaleFlushAction.ARM,
            classifyStaleFlushSample(
                extrapolating = true, realPosition = 72_000L, lastRealBaseMs = 91_000L,
                sinceRealMs = 20_000L, pendingValueMs = Long.MIN_VALUE
            )
        )
        // 场景 B（Lyricon 实测）：MediaSession 兜底刚把基准恢复到真实位置（如 181s），
        // 写端醒来送来冻结残留（30s，落后 150s）——即使未外推、沉默仅几十 ms，
        // 落后 ≥5s 也必须进入判定。
        assertEquals(
            StaleFlushAction.ARM,
            classifyStaleFlushSample(
                extrapolating = false, realPosition = 30_805L, lastRealBaseMs = 181_103L,
                sinceRealMs = 50L, pendingValueMs = Long.MIN_VALUE
            )
        )
        // 与观察位完全相同的重复值：写端仍冻结，继续按住显示（不得当 seek 采纳）。
        assertEquals(
            StaleFlushAction.REJECT,
            classifyStaleFlushSample(
                extrapolating = false, realPosition = 30_805L, lastRealBaseMs = 181_103L,
                sinceRealMs = 60L, pendingValueMs = 30_805L
            )
        )
        // 观察后一拍跨进 ≥1.5s → 冲刷追赶，继续忽略；直到追上「基准 −5s」才采纳。
        assertEquals(
            StaleFlushAction.REJECT,
            classifyStaleFlushSample(
                extrapolating = true, realPosition = 74_610L, lastRealBaseMs = 91_000L,
                sinceRealMs = 20_000L, pendingValueMs = 72_000L
            )
        )
        assertEquals(
            StaleFlushAction.HONOR,
            classifyStaleFlushSample(
                extrapolating = true, realPosition = 91_200L, lastRealBaseMs = 91_000L,
                sinceRealMs = 20_000L, pendingValueMs = 88_980L
            )
        )
        // 观察后只按正常节奏小幅前进（~17ms）→ 真 seek 的新基准，采纳（仅延迟一拍）。
        assertEquals(
            StaleFlushAction.HONOR,
            classifyStaleFlushSample(
                extrapolating = true, realPosition = 72_017L, lastRealBaseMs = 91_000L,
                sinceRealMs = 20_000L, pendingValueMs = 72_000L
            )
        )
    }

    // --- Song-level timing cache / routine emission coalescing ---

    @Test
    fun songTimingCachePrecomputesTimedAndWordFlagsWithSortedStarts() {
        val cache = buildLyriconSongTimingCache(threeLineSong())

        assertTrue(cache.hasTimedLyrics)
        assertTrue(cache.hasAnyWordTimings)
        assertEquals(0, cache.firstLineIndexAfter(500L))
        // Strictly after: position == line 0 begin still returns the next line.
        assertEquals(1, cache.firstLineIndexAfter(1_000L))
        assertEquals(1, cache.firstLineIndexAfter(3_000L))
        assertEquals(2, cache.firstLineIndexAfter(3_500L))
        assertEquals(-1, cache.firstLineIndexAfter(7_000L))
    }

    @Test
    fun routinePositionEmissionsAreCoalescedWithin50ms() {
        var now = 1_000L
        val producer = LyriconLyricProducer { now }
        producer.playerListener.onSongChanged(threeLineSong())

        now = 1_050L
        producer.playerListener.onPositionChanged(2_000L)
        val first = producer.state.value!!
        assertEquals(0, first.lineIndex)
        assertEquals(2_000L, first.positionMs)
        val firstSequence = first.sequence

        // Same line, 40 ms later: routine position-only update is held; the renderer
        // extrapolates from sampledAtElapsedMs + speed until the next emitted sample.
        now = 1_090L
        producer.playerListener.onPositionChanged(2_090L)
        val held = producer.state.value!!
        assertEquals(firstSequence, held.sequence)
        assertEquals(2_000L, held.positionMs)

        // 100 ms after the last emission: due; publishes the newer position.
        now = 1_150L
        producer.playerListener.onPositionChanged(2_150L)
        val resumed = producer.state.value!!
        assertTrue(resumed.sequence > firstSequence)
        assertEquals(2_150L, resumed.positionMs)
    }

    @Test
    fun lineBoundaryBypassesCoalescingWindow() {
        var now = 1_000L
        val producer = LyriconLyricProducer { now }
        producer.playerListener.onSongChanged(threeLineSong())

        now = 1_050L
        producer.playerListener.onPositionChanged(2_000L)
        val first = producer.state.value!!
        assertEquals(0, first.lineIndex)
        val firstSequence = first.sequence

        // Crossing into line 1 only 50 ms later must still emit immediately: the visual
        // content changed even though the routine interval has not elapsed.
        now = 1_100L
        producer.playerListener.onPositionChanged(3_500L)
        val next = producer.state.value!!
        assertTrue(next.sequence > firstSequence)
        assertEquals(1, next.lineIndex)
        assertEquals(3_500L, next.positionMs)
    }

    private fun markerDuetSong(): Song = Song(
        id = "song-duet",
        name = "Duet Song",
        artist = "A/B",
        duration = 20_000L,
        lyrics = listOf(
            line(1_000, 3_000, "（女） 第一句"),
            line(3_000, 5_000, "（男） 第二句")
        )
    )
}
