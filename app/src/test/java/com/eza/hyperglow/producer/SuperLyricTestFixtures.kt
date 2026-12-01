package com.eza.hyperglow.producer

import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.SuperLyricData
import com.hchen.superlyricapi.SuperLyricLine
import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.PlaybackState
import com.hchen.superlyricapi.model.Stop
import com.hchen.superlyricapi.model.StopReason
import com.hchen.superlyricapi.model.Word

/**
 * SuperLyricApi 4.0 帧模型测试夹具：测试直接构造 [LyricView] 驱动 producer 的
 * [SuperLyricLyricProducer.listener]，不再经过 3.7 的 SuperLyricData / SuperLyricCache。
 */
internal fun slWord(text: String, start: Long, end: Long): Word = Word(text, start, end)

internal fun slLine(
    text: String,
    start: Long,
    end: Long,
    translation: String? = null,
    phonetic: String? = null,
    words: List<Word>? = null
): Line = Line(text, start, end, words, translation, phonetic)

internal fun slLyric(
    id: String,
    title: String,
    artist: String,
    lines: List<Line>,
    duration: Long = 0L,
    album: String = ""
): Lyric = Lyric(id, title, artist, album, duration, lines)

internal fun slView(
    lyric: Lyric,
    index: Int,
    position: Long = 0L,
    speed: Float = 1f,
    state: PlaybackState? = PlaybackState.PLAYING,
    publisher: String? = "com.netease.cloudmusic"
): LyricView = LyricView(lyric, index, position, speed, state, publisher)

/**
 * 3.7 时代的测试夹具兼容层：既有用例仍以 [SuperLyricData] 描述"服务端推了什么"，
 * 这里把它提升为 4.0 的 [LyricView] 再交给 producer 的 [SuperLyricLyricProducer.listener]。
 * 只用于测试；生产路径不再经过 3.x 数据模型。
 */
internal val SuperLyricLyricProducer.receiver: LegacyReceiverShim
    get() = LegacyReceiverShim(this)

internal class LegacyReceiverShim(private val producer: SuperLyricLyricProducer) {

    fun onLyric(publisher: String?, data: SuperLyricData?) {
        val view = toView(publisher, data) ?: return
        producer.listener.onLyric(view)
    }

    fun onStop(publisher: String?, data: SuperLyricData?) {
        producer.listener.onStop(
            Stop(data?.takeIf { it.hasLyricId() }?.lyricId, StopReason.STOPPED, publisher)
        )
    }

    private fun toView(publisher: String?, data: SuperLyricData?): LyricView? {
        if (data == null) return null
        val all = data.allLyrics
        val single = data.lyric
        val rawLines: List<SuperLyricLine> = when {
            all != null && all.isNotEmpty() -> all.filterNotNull()
            single != null -> listOf(single)
            else -> emptyList()
        }
        if (rawLines.isEmpty()) return null
        val index = when {
            data.hasCurrentLyricIndex() -> data.currentLyricIndex
            all == null -> 0
            else -> 0
        }
        val lines = rawLines.map(::toLine)
        val id = data.takeIf { it.hasLyricId() }?.lyricId
            ?: data.title?.takeIf { it.isNotBlank() }
            ?: "test"
        val title = data.title?.takeIf { it.isNotBlank() } ?: id
        val lyric = Lyric(
            id,
            title,
            data.artist.orEmpty(),
            data.album.orEmpty(),
            data.takeIf { it.hasDuration() }?.duration ?: 0L,
            lines
        )
        return LyricView(
            lyric = lyric,
            index = index,
            position = data.takeIf { it.hasPosition() }?.position ?: 0L,
            speed = 1f,
            // null → producer 按「有活动行即播放」的旧语义处理。
            state = null,
            publisher = publisher
        )
    }

    private fun toLine(line: SuperLyricLine): Line = Line(
        line.text,
        line.startTime,
        line.endTime,
        line.words?.map { Word(it.word, it.startTime, it.endTime) },
        line.getTranslation(),
        line.getSecondary()
    )
}
