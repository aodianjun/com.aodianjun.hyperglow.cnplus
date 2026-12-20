package com.eza.hyperglow.producer

/**
 * 行内和声拆分:部分歌词源(Lyricon/LyricInfo 的 LRC 等)把伴唱/和声直接写进主行文本的
 * 全角/半角括号里(实测《乐鸣东方》`万物皆有声 随风作乐章（万籁添情长 痴醉一生何妨）`),
 * 渲染层此前把整段连同括号当主歌词行绘制,和声看起来仍走主歌词行,而不是辅助文字车道。
 *
 * 本文件把主行文本里的括号内伴唱提取成独立 [LyricDuetLine.harmony] 行,接到
 * [LyricProducerState.harmonyLines];主行文本只留括号外内容。行首对唱/段落标记
 * (`（男）`/`（副歌）` 等)由 [tokenizeMarkerContent] 识别,保持原样不拆。
 */
internal data class InlineHarmonySegment(
    /** 括号内文本(已 trim,不含外层括号)——辅助文字车道直接显示。 */
    val text: String,
    /** 左括号在原始行文本中的下标。 */
    val rawStart: Int,
    /** 右括号之后的下标(exclusive)。 */
    val rawEnd: Int,
    /** 括号内文本在原始行文本中的区间(不含括号、含两端空白? 取 trim 后区间)。 */
    val contentStart: Int,
    val contentEnd: Int
)

internal data class InlineHarmonySplit(
    val mainText: String,
    val segments: List<InlineHarmonySegment>
)

/**
 * 拆分一行文本中的行内和声括号段。
 *
 * 只提取满足以下条件的括号段:
 * - 括号外还有非空主歌词(整行只有一个 `(和声)` 时没有主行可留,不拆);
 * - 括号内非空,且不是 [`tokenizeMarkerContent`] 能识别的对唱/段落标记
 *   (`男`/`女`/`合`/`副歌`/`间奏`/`和声` 等);
 * - 括号内外文本不构成同文回声(如 `主（主）`)? 这里保留提取,由投影/桥侧统一去重。
 *
 * 支持全角 `（）` 与半角 `()`，括号内同类型嵌套按深度配对。
 */
internal fun splitInlineHarmony(raw: String): InlineHarmonySplit {
    if (raw.isEmpty()) return InlineHarmonySplit(raw, emptyList())
    val segments = ArrayList<InlineHarmonySegment>(2)
    var i = 0
    while (i < raw.length) {
        val open = raw[i]
        val close = when (open) {
            '(' -> ')'
            '（' -> '）'
            else -> {
                i++
                continue
            }
        }
        val end = matchingBracketEnd(raw, i, open, close)
        if (end < 0) {
            i++
            continue
        }
        val inner = raw.substring(i + 1, end)
        val trimmed = inner.trim()
        val marker = trimmed.isEmpty() || tokenizeMarkerContent(trimmed) != null
        if (!marker) {
            // 括号内 trim 后的绝对区间(供按比例估算和声时间窗)。
            var contentStart = i + 1
            while (contentStart <= end && raw[contentStart].isWhitespace()) contentStart++
            var contentEnd = end
            while (contentEnd > contentStart && raw[contentEnd - 1].isWhitespace()) contentEnd--
            segments += InlineHarmonySegment(
                text = trimmed,
                rawStart = i,
                rawEnd = end + 1,
                contentStart = contentStart,
                contentEnd = contentEnd
            )
        }
        i = end + 1
    }
    if (segments.isEmpty()) return InlineHarmonySplit(raw, emptyList())
    // 括号外必须有非空主歌词;整行都是括号内容(无主行)时不拆,避免主行被清空。
    val builder = StringBuilder(raw.length)
    var cursor = 0
    for (segment in segments) {
        builder.append(raw, cursor, segment.rawStart)
        cursor = segment.rawEnd
    }
    builder.append(raw, cursor, raw.length)
    val main = builder.toString().trim()
    if (main.isEmpty()) return InlineHarmonySplit(raw, emptyList())
    return InlineHarmonySplit(main, segments)
}

private fun matchingBracketEnd(raw: String, openIndex: Int, open: Char, close: Char): Int {
    var depth = 0
    var i = openIndex
    while (i < raw.length) {
        val ch = raw[i]
        if (ch == open) {
            depth++
        } else if (ch == close) {
            depth--
            if (depth == 0) return i
        }
        i++
    }
    return -1
}

/** 去掉行内括号和声后的主行文本(无和声时返回原串)。 */
internal fun stripInlineHarmony(raw: String): String = splitInlineHarmony(raw).mainText

/**
 * 把当前状态主行里的行内括号和声拆到 [LyricProducerState.harmonyLines](辅助文字车道),
 * 同时把主行文本里的括号段去掉。无行内和声时原样返回同一实例(保持引擎引用相等校验)。
 *
 * 词级时间轴:词表文本能逐字拼回原始主行时按字符区间切分主行/和声各自的词表与真实时间;
 * 拼不回时主行词表退化为空(行级扫光),不拿错位词表去画逐字。
 * 行级源(无词表)按和声段在行长中的字符占比估算和声窗口,让辅助行扫光落在后半句。
 */
internal fun LyricProducerState.withInlineHarmony(): LyricProducerState {
    val split = splitInlineHarmony(line)
    val cleanNext = if (splitInlineHarmony(nextLine).segments.isNotEmpty()) {
        stripInlineHarmony(nextLine)
    } else {
        nextLine
    }
    val cleanUpcoming = if (upcomingLines.any { splitInlineHarmony(it).segments.isNotEmpty() }) {
        upcomingLines.map { upcoming ->
            val s = splitInlineHarmony(upcoming)
            if (s.segments.isEmpty()) upcoming else s.mainText
        }
    } else {
        upcomingLines
    }
    if (split.segments.isEmpty() && cleanNext == nextLine && cleanUpcoming === upcomingLines) {
        return this
    }
    if (split.segments.isEmpty()) {
        return copy(nextLine = cleanNext, upcomingLines = cleanUpcoming)
    }

    val rawLine = line
    val wordLayout = layoutWords(rawLine, words)
    val mainRanges = complementRanges(rawLine.length, split.segments.map { it.rawStart until it.rawEnd })
    val mainWords = wordLayout?.let { layout ->
        sliceWords(layout, mainRanges)
    }
    val newHarmony = split.segments.map { segment ->
        val harmonyWords = wordLayout?.let { layout ->
            sliceWords(layout, listOf(segment.contentStart until segment.contentEnd))
        }.orEmpty()
        val window = if (harmonyWords.isNotEmpty()) {
            harmonyWords.minOf { it.startMs } to harmonyWords.maxOf { it.endMs }
        } else {
            estimatedWindow(segment, rawLine.length)
        }
        LyricDuetLine(
            text = segment.text,
            harmony = true,
            lineStartMs = window.first,
            lineEndMs = window.second,
            words = harmonyWords
        )
    }
    val merged = (harmonyLines + newHarmony).distinctBy { it.text.trim() }
    return copy(
        line = split.mainText,
        words = when {
            words == null -> null
            wordLayout == null -> emptyList()
            else -> mainWords
        },
        harmonyLines = merged,
        nextLine = cleanNext,
        upcomingLines = cleanUpcoming
    )
}

private fun LyricProducerState.estimatedWindow(
    segment: InlineHarmonySegment,
    rawLength: Int
): Pair<Long, Long> {
    val span = (lineEndMs - lineStartMs).coerceAtLeast(0L)
    if (rawLength <= 0 || span <= 0L) return lineStartMs to maxOf(lineStartMs, lineEndMs)
    // 用外层括号区间估算窗口:行尾和声到闭括号正好落在整行末尾(lineEnd)。
    val startFraction = segment.rawStart.toDouble() / rawLength
    val endFraction = segment.rawEnd.toDouble() / rawLength
    val start = lineStartMs + (span * startFraction).toLong()
    val end = lineStartMs + (span * endFraction).toLong()
    return start to maxOf(start, end)
}

private data class WordLayout(
    val raw: String,
    val words: List<LyricWord>,
    /** 每个词在 raw 中的字符区间[start, end)。 */
    val ranges: List<IntRange>
)

/**
 * 词表对齐到原始行文本。先要求词文本逐字拼回 raw;否则尝试词的 source 范围(若齐全且
 * 落在 raw 范围内且首尾有序);都不成立返回 null(调用方回退行级)。
 */
private fun layoutWords(raw: String, words: List<LyricWord>?): WordLayout? {
    if (words.isNullOrEmpty()) return null
    val concat = buildString { words.forEach { append(it.text) } }
    if (concat == raw) {
        val ranges = ArrayList<IntRange>(words.size)
        var cursor = 0
        for (word in words) {
            val end = cursor + word.text.length
            ranges += cursor until end
            cursor = end
        }
        return WordLayout(raw, words, ranges)
    }
    if (words.all { it.sourceStart >= 0 && it.sourceEnd > it.sourceStart && it.sourceEnd <= raw.length }) {
        return WordLayout(raw, words, words.map { it.sourceStart until it.sourceEnd })
    }
    return null
}

private fun complementRanges(length: Int, removed: List<IntRange>): List<IntRange> {
    val sorted = removed.sortedBy { it.first }
    val out = ArrayList<IntRange>(sorted.size + 1)
    var cursor = 0
    for (range in sorted) {
        if (cursor < range.first) out += cursor until range.first
        cursor = maxOf(cursor, range.last + 1)
    }
    if (cursor < length) out += cursor until length
    return out
}

/**
 * 按目标字符区间切分词表:每个词与区间求交,部分重叠按字符比例插值时间。
 * 产出词文本保持 raw 切片,时间窗单调且不越原词窗。
 */
private fun sliceWords(layout: WordLayout, targets: List<IntRange>): List<LyricWord> {
    if (targets.isEmpty()) return emptyList()
    val out = ArrayList<LyricWord>()
    for (target in targets) {
        for (index in layout.words.indices) {
            val word = layout.words[index]
            val range = layout.ranges[index]
            val start = maxOf(range.first, target.first)
            val end = minOf(range.last + 1, target.last + 1)
            if (end <= start) continue
            val sliceStart = start - range.first
            val sliceEnd = end - range.first
            val text = if (layout.raw.substring(range.first, range.last + 1) == word.text) {
                word.text.substring(sliceStart, sliceEnd)
            } else {
                layout.raw.substring(start, end)
            }
            if (text.isEmpty()) continue
            val total = (range.last + 1 - range.first).coerceAtLeast(1)
            val wordSpan = (word.endMs - word.startMs).coerceAtLeast(0L)
            val startMs = word.startMs + (wordSpan * sliceStart / total)
            val endMs = word.startMs + (wordSpan * sliceEnd / total)
            out += word.copy(
                text = text,
                startMs = startMs,
                endMs = maxOf(startMs, endMs)
            )
        }
    }
    return out
}
