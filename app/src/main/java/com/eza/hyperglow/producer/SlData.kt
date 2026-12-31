package com.eza.hyperglow.producer

import com.hchen.superlyricapi.model.Line
import com.hchen.superlyricapi.model.Lyric

/**
 * SuperLyricApi 5.0 帧的内部归一视图。
 *
 * 5.0 的公开模型（[Lyric]/[Line]）只读且不自带下标/位置，`LyricView` 的构造器是 internal；
 * 这里把「文档 + 下标 + 位置 + 当前行」收成一个内部对象，供 producer 的选行/发射/快照复用，
 * 单测也能不经 `LyricView` 直接构造。4.0/3.x 服务端由 SDK 的传输层归一到同一模型。
 */
internal class SlData(
    val lyric: Lyric,
    val index: Int,
    val position: Long,
    val line: Line?
) {
    val allLyrics: List<Line> get() = lyric.lines
    val currentLyricIndex: Int get() = index
    val title: String get() = lyric.title
    val artist: String get() = lyric.artist
    val album: String get() = lyric.album
    val lyricId: String get() = lyric.id
    val duration: Long get() = lyric.duration

    fun hasAllLyrics(): Boolean = lyric.lines.isNotEmpty()
    fun hasCurrentLyricIndex(): Boolean = index >= 0
    fun hasDuration(): Boolean = lyric.duration > 0L
    fun hasPosition(): Boolean = position >= 0L
    fun hasLyricId(): Boolean = lyric.id.isNotBlank()
    fun getLyricAt(i: Int): Line? = lyric.lines.getOrNull(i)
    fun getLyric(): Line? = line
}

// 3.7 行模型 → 5.0 模型字段名的桥:让既有映射/指纹代码保持可读。只在 producer 内部使用。
internal val Line.startTime: Long get() = start
internal val Line.endTime: Long get() = end
internal val com.hchen.superlyricapi.model.Word.startTime: Long get() = start
internal val com.hchen.superlyricapi.model.Word.endTime: Long get() = end
