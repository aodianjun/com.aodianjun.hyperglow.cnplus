package com.eza.hyperglow.producer

import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric
import com.hchen.superlyricapi.model.PlaybackState
import com.hchen.superlyricapi.model.Stop
import com.hchen.superlyricapi.model.StopReason
import com.hchen.superlyricapi.model.Word

/**
 * SuperLyricApi 5.0 模型测试夹具。
 *
 * 5.0 的 [com.hchen.superlyricapi.LyricView] 构造器是 internal，宿主测试无法直接构造；
 * [SlTestView] 用同字段小对象承载一帧，经 [deliver] 送进 producer 的模型入口
 * （生产路径由 `LyricListener.onLyric(view)` 转发同一组字段）。
 */
internal fun slWord(text: String, start: Long, end: Long): Word = Word(text, start, end)

internal fun slLine(
    text: String,
    start: Long,
    end: Long,
    translation: String? = null,
    phonetic: String? = null,
    words: List<Word>? = null,
    isDuet: Boolean = false
): Line = Line(text, start, end, words, translation, phonetic, isDuet)

internal fun slLyric(
    id: String,
    title: String,
    artist: String,
    lines: List<Line>,
    duration: Long = 0L,
    album: String = ""
): Lyric = Lyric(id, title, artist, album, duration, lines)

internal data class SlTestView(
    val lyric: Lyric,
    val index: Int,
    val position: Long = 0L,
    val speed: Float = 1f,
    val state: PlaybackState? = PlaybackState.PLAYING,
    val publisher: String? = "com.netease.cloudmusic"
)

internal fun slView(
    lyric: Lyric,
    index: Int,
    position: Long = 0L,
    speed: Float = 1f,
    state: PlaybackState? = PlaybackState.PLAYING,
    publisher: String? = "com.netease.cloudmusic"
): SlTestView = SlTestView(lyric, index, position, speed, state, publisher)

/** 把一帧测试数据送进 producer 的模型入口。 */
internal fun SuperLyricLyricProducer.deliver(view: SlTestView) {
    deliver(view.lyric, view.index, view.position, view.speed, view.state, view.publisher)
}

/**
 * 旧写法的测试门面：`producer.receiver.onLyric(publisher, frame)` / `onStop(publisher, _)`。
 * 帧由 [SlTestView] 承载，publisher 以调用参数为准。
 */
internal val SuperLyricLyricProducer.receiver: SlTestReceiver
    get() = SlTestReceiver(this)

internal class SlTestReceiver(private val producer: SuperLyricLyricProducer) {

    fun onLyric(publisher: String?, view: SlTestView) {
        // publisher 以调用参数为准（含显式 null：旧服务端/未知 publisher 的兼容路径）。
        producer.deliver(view.copy(publisher = publisher))
    }

    fun onStop(publisher: String?, ignored: Any? = null) {
        producer.listener.onStop(Stop(null, StopReason.STOPPED, publisher))
    }
}
