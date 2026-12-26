package com.eza.hyperglow.hmc.lyrics

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.eza.hyperglow.AppLog
import com.eza.hyperglow.aod.AodRenderPreferences
import com.eza.hyperglow.customization.LyricTimeOffset
import com.eza.hyperglow.producer.DuetLineWindow
import com.eza.hyperglow.producer.LyricDuetLine
import com.eza.hyperglow.producer.LyricKind
import com.eza.hyperglow.producer.LyricProducer
import com.eza.hyperglow.producer.LyricProducerState
import com.eza.hyperglow.producer.LyricProducers
import com.eza.hyperglow.producer.LyricSongRow
import com.eza.hyperglow.producer.LyricSongSnapshot
import com.eza.hyperglow.producer.LyricSource
import com.eza.hyperglow.producer.LyricWord
import com.eza.hyperglow.producer.LyricInfoNotificationListener
import com.eza.hyperglow.producer.ProducerConnection
import com.eza.hyperglow.producer.ProducerEmitSequence
import com.eza.hyperglow.producer.ProducerRenderModes
import com.eza.hyperglow.producer.isLyricEligibleSource
import com.eza.hyperglow.producer.sameDuetLyricText
import com.eza.hyperglow.producer.selectDuetLineIndex
import com.eza.hyperglow.producer.loadLyricTimeOffsetMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The built-in online lyric source: no provider module and no player hook.
 *
 * A song id or a name comes out of the active [MediaController], the lookup chain in
 * [HmcLyricsRepository] resolves it, and the rows are emitted as the same
 * [LyricProducerState] every other source emits. This is HyperMusicCover's lyric stack
 * (NetEase / QQ / Kuwo / KuGou / LrcLib / AMLL / TTML Hub / local file) with its SystemUI
 * state removed.
 *
 * The producer needs notification access, exactly like [com.eza.hyperglow.producer.LyricInfoLyricProducer]:
 * a third-party app reads other apps' sessions through a [android.service.notification.NotificationListenerService]
 * component.
 */
class HmcLyricProducer(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : LyricProducer {

    override val id: LyricSource = LyricSource.HMC

    private val mutableState = MutableStateFlow<LyricProducerState?>(null)
    override val state: StateFlow<LyricProducerState?> = mutableState.asStateFlow()

    private val mutableConnection = MutableStateFlow(ProducerConnection.DISCONNECTED)
    override val connection: StateFlow<ProducerConnection> = mutableConnection.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val emitSequence = ProducerEmitSequence()

    private var started = false
    private var contextRef: Context? = null
    private var manager: MediaSessionManager? = null

    @Volatile private var controller: MediaController? = null
    @Volatile private var track: HmcTrack? = null
    @Volatile private var lines: List<LyricLine> = emptyList()
    @Volatile private var fetchGeneration = 0

    @Volatile private var currentPositionMs = 0L
    @Volatile private var lastRealPositionMs = 0L
    @Volatile private var lastRealPositionClockMs = -1L
    @Volatile private var lastSpeed = 0f
    @Volatile private var playing = false

    @Volatile private var offsetMs = 0
    @Volatile private var filterNonMusic = true

    private val sessionListener = object : MediaSessionManager.OnActiveSessionsChangedListener {
        override fun onActiveSessionsChanged(sessions: List<MediaController>?) {
            selectSession(sessions.orEmpty())
        }
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            controller?.let { onController(it, force = false) }
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (state != null) applyPlaybackState(state)
            emit()
        }
    }

    override fun start(context: Context) {
        if (started) return
        started = true
        val ctx = context.applicationContext
        contextRef = ctx
        offsetMs = loadLyricTimeOffsetMs(ctx)
        filterNonMusic = runCatching {
            AodRenderPreferences.read(ctx).filterNonMusicSources
        }.getOrDefault(true)
        manager = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        val component = ComponentName(ctx, LyricInfoNotificationListener::class.java)
        runCatching {
            manager?.addOnActiveSessionsChangedListener(sessionListener, component)
        }.onFailure { AppLog.w(TAG, "addOnActiveSessionsChangedListener failed", it) }
        val sessions = runCatching {
            manager?.getActiveSessions(component) ?: emptyList()
        }.getOrDefault(emptyList())
        selectSession(sessions)
        scope.launch { positionLoop() }
        AppLog.i(TAG, "started (sessions=${sessions.size})")
    }

    override fun stop() {
        if (!started) return
        started = false
        clearController()
        runCatching { manager?.removeOnActiveSessionsChangedListener(sessionListener) }
        manager = null
        scope.cancel()
        mutableState.value = null
        mutableConnection.value = ProducerConnection.DISCONNECTED
        AppLog.i(TAG, "stopped")
    }

    override fun restart() {
        val ctx = contextRef ?: return
        scope.launch {
            clearController()
            val component = ComponentName(ctx, LyricInfoNotificationListener::class.java)
            runCatching {
                manager?.removeOnActiveSessionsChangedListener(sessionListener)
                manager?.addOnActiveSessionsChangedListener(sessionListener, component)
            }
            val sessions = runCatching {
                manager?.getActiveSessions(component) ?: emptyList()
            }.getOrDefault(emptyList())
            selectSession(sessions)
        }
    }

    override fun onExternalSeek(positionMs: Long) {
        lastRealPositionMs = positionMs
        lastRealPositionClockMs = clock()
        currentPositionMs = positionMs
        emit()
    }

    override fun onCustomizationChanged() {
        offsetMs = loadLyricTimeOffsetMs(contextRef)
        filterNonMusic = contextRef?.let {
            runCatching { AodRenderPreferences.read(it).filterNonMusicSources }.getOrNull()
        } ?: filterNonMusic
    }

    private fun selectSession(sessions: List<MediaController>) {
        val eligible = sessions.filter { controller ->
            controller.metadata != null && isLyricEligibleSource(controller, filterNonMusic)
        }
        val chosen = eligible.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: eligible.firstOrNull()
        if (chosen == null) {
            clearController()
            track = null
            lines = emptyList()
            fetchGeneration++
            mutableState.value = null
            mutableConnection.value = ProducerConnection.DISCONNECTED
            return
        }
        val current = controller
        if (current != null && current.sessionToken == chosen.sessionToken) {
            onController(chosen, force = false)
            return
        }
        clearController()
        controller = chosen
        chosen.registerCallback(controllerCallback, mainHandler)
        onController(chosen, force = true)
    }

    private fun clearController() {
        controller?.let { c ->
            runCatching { c.unregisterCallback(controllerCallback) }
        }
        controller = null
    }

    private fun onController(c: MediaController, force: Boolean) {
        val next = runCatching { HmcLyricsRepository.trackOf(c) }.getOrNull() ?: return
        val previous = track
        if (!force && previous != null && previous.playbackKey == next.playbackKey) {
            applyPlaybackState(c.playbackState)
            emit()
            return
        }
        track = next
        lines = emptyList()
        emitSequence.nextGeneration()
        applyPlaybackState(c.playbackState)
        mutableState.value = null
        mutableConnection.value = ProducerConnection.DISCONNECTED
        val generation = ++fetchGeneration
        val app = contextRef
        if (app == null) {
            AppLog.w(TAG, "no context; cannot fetch '${next.title}'")
            return
        }
        AppLog.i(TAG, "track: '${next.title}' / '${next.artist}' pkg=${next.pkg}")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { HmcLyricsRepository.fetch(app, c, next) }
                    .onFailure { AppLog.w(TAG, "lookup failed for '${next.title}'", it) }
                    .getOrNull()
            }
            if (generation != fetchGeneration) return@launch
            if (result == null) {
                mutableState.value = null
                mutableConnection.value = ProducerConnection.DISCONNECTED
                return@launch
            }
            lines = result.lines
            mutableConnection.value = ProducerConnection.CONNECTED
            emit()
        }
    }

    private fun applyPlaybackState(ps: PlaybackState?) {
        if (ps == null) return
        val now = clock()
        val updateTime = ps.lastPositionUpdateTime
        if (ps.state == PlaybackState.STATE_PLAYING && updateTime > 0L &&
            now - updateTime > STALE_POSITION_MS && lastSpeed > 0f &&
            lastRealPositionClockMs >= 0L
        ) {
            currentPositionMs =
                lastRealPositionMs + ((now - lastRealPositionClockMs) * lastSpeed).toLong()
        } else {
            lastRealPositionMs = ps.position
            lastRealPositionClockMs = now
            currentPositionMs = ps.position
        }
        lastSpeed = ps.playbackSpeed
        playing = ps.state == PlaybackState.STATE_PLAYING
    }

    private suspend fun positionLoop() {
        while (scope.isActive) {
            controller?.let { c ->
                applyPlaybackState(c.playbackState)
                emit()
            }
            delay(POSITION_POLL_MS)
        }
    }

    private fun emit() {
        val t = track ?: run { mutableState.value = null; return }
        val now = clock()
        val displayPos = LyricTimeOffset.displayPositionMs(currentPositionMs, offsetMs)
        val active = activeLine(displayPos)
        val activeIndex = active?.let { lines.indexOf(it) } ?: -1
        val next = lines.firstOrNull { it.start() > displayPos }
        // 多行栈未唱行:从下一行起连续取非空行(上限与 wire 一致)。
        val upcomingLines = run {
            val start = lines.indexOf(next)
            if (start < 0) emptyList() else buildList {
                var index = start
                while (index < lines.size &&
                    size < com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX
                ) {
                    val text = lines[index].text().orEmpty()
                    if (text.isNotBlank()) add(text)
                    index++
                }
            }
        }
        val words = active?.let { wordList(it, offsetMs) }
        // lyricKind 描述的是曲目歌词形态(行级/词级/无歌词),不是「当前有没有活动行」:
        // 前奏/尾奏/长间奏里 activeLine 为 null 时仍是有 timed 歌词的曲目,报 NONE 会让
        // 投影层按「真无歌词/纯音乐」处理(显示纯音乐占位/清掉空档预览)。
        val kind = when {
            active != null && words != null -> LyricKind.SYLLABLE
            lines.isNotEmpty() -> LyricKind.LINE
            else -> LyricKind.NONE
        }
        mutableState.value = LyricProducerState(
            producerId = PRODUCER_ID,
            generation = emitSequence.generation,
            sequence = emitSequence.nextSequence(),
            status = "ready",
            trackUri = t.trackUri,
            title = t.title,
            artist = t.artist,
            album = t.album,
            imageId = "",
            line = active?.text().orEmpty(),
            romanizedLine = active?.roma().orEmpty(),
            translatedLine = active?.translation().orEmpty(),
            lineIndex = activeIndex,
            positionMs = displayPos,
            durationMs = t.durationMs,
            sampledAtElapsedMs = now,
            speed = if (playing) lastSpeed else 0f,
            playing = playing,
            receivedAtElapsedMs = now,
            words = words,
            renderModes = defaultRenderModes(),
            lyricKind = kind,
            alignedRight = active?.opposite() ?: false,
            lineStartMs = active?.start()?.let {
                LyricTimeOffset.displayMs(it.toLong(), offsetMs)
            } ?: 0L,
            lineEndMs = active?.end()?.let {
                LyricTimeOffset.displayMs(it.toLong(), offsetMs)
            } ?: 0L,
            ruby = emptyList(),
            layoutGroups = emptyList(),
            hasTimedLyrics = lines.any { it.end() > it.start() },
            nextLineStartMs = next?.start()?.let {
                LyricTimeOffset.displayMs(it.toLong(), offsetMs)
            },
            nextLine = next?.text().orEmpty(),
            nextLineRomanized = next?.roma().orEmpty(),
            nextLineTranslated = next?.translation().orEmpty(),
            upcomingLines = upcomingLines,
            duetLine = hmcDuetLineFor(lines, activeIndex, displayPos, offsetMs),
            harmonyLines = hmcHarmonyLinesFor(active, offsetMs),
        )
    }

    private fun activeLine(positionMs: Long): LyricLine? {
        val index = hmcActiveLineIndex(lines, positionMs)
        if (index < 0) return null
        return lines[index]
    }

    /**
     * The line's syllables as [LyricWord]s. The renderer's per-word path expects the text slice
     * each syllable covers; [LyricLine] stores character ends, so the starts are the previous
     * end.
     */
    private fun wordList(line: LyricLine, offset: Int): List<LyricWord>? =
        hmcWordList(line, offset)

    override fun fullSongSnapshot(): LyricSongSnapshot? {
        val t = track ?: return null
        val rows = lines
        if (rows.isEmpty()) return null
        return LyricSongSnapshot(
            producerId = PRODUCER_ID,
            generation = emitSequence.generation,
            trackUri = t.trackUri,
            durationMs = t.durationMs,
            rows = rows.map { line ->
                LyricSongRow(
                    startMs = line.start().toLong(),
                    endMs = line.end().toLong(),
                    text = line.text().orEmpty(),
                    translation = line.translation().orEmpty(),
                    roma = line.roma().orEmpty(),
                    words = wordList(line, 0),
                    role = "LEAD",
                    alignedRight = line.opposite(),
                )
            },
        )
    }

    companion object {
        private const val TAG = "HmcLyricProducer"
        private const val PRODUCER_ID = "hmc"
        private const val POSITION_POLL_MS = 250L
        private const val STALE_POSITION_MS = 2_000L

        private fun defaultRenderModes() = ProducerRenderModes(
            weight = "Medium",
            textSize = "normal",
            textSizeCustom = 100,
            secondary = "Main only",
            animation = "Gradient",
            glow = "Off",
            lineSyncFill = "Top to bottom",
            overflow = "Wrap",
            transition = "Fade up",
            font = "spotify",
        )
    }
}


/**
 * HMC 歌词行的词级映射:每个音节覆盖文本 [from,to),时间换算到显示时间轴。
 */
internal fun hmcWordList(line: LyricLine, offsetMs: Int): List<LyricWord>? {
    val starts = line.sylStart() ?: return null
    val ends = line.sylEnd() ?: return null
    val chars = line.charEnd() ?: return null
    if (starts.isEmpty() || starts.size != ends.size || starts.size != chars.size) return null
    val text = line.text().orEmpty()
    if (text.isEmpty()) return null
    val out = ArrayList<LyricWord>(starts.size)
    var from = 0
    for (k in starts.indices) {
        val to = chars[k].coerceIn(from, text.length)
        if (to <= from) {
            from = to
            continue
        }
        out.add(
            LyricWord(
                text = text.substring(from, to),
                romanized = "",
                startMs = LyricTimeOffset.displayMs(starts[k].toLong(), offsetMs),
                endMs = LyricTimeOffset.displayMs(ends[k].toLong(), offsetMs),
                boundaryAfter = k < starts.lastIndex,
                sourceStart = from,
                sourceEnd = to,
            )
        )
        from = to
    }
    return out.takeIf { it.isNotEmpty() }
}

/**
 * 当前主行下标。通常取最晚开始且已开始的一行；多声部 TTML 常把两人的同一句放在完全相同的
 * begin（如 v2「万物皆有声 随风作乐章」在前、v1「万籁添情长 痴醉一生何妨」在后），此时保留
 * 源行序的第一行作主行，后一行交给并发行车道，屏上顺序才和原版歌词一致（不会把主副颠倒）。
 * 全部行结束后返回 -1（尾奏/空档由快照保留策略处理）。
 */
internal fun hmcActiveLineIndex(lines: List<LyricLine>, positionMs: Long): Int {
    if (lines.isEmpty()) return -1
    val lastStarted = lines.indexOfLast { it.start() <= positionMs }
    if (lastStarted < 0) return -1
    val latestEnd = lines.maxOf { it.end() }
    if (positionMs > latestEnd) return -1
    val start = lines[lastStarted].start()
    var main = lastStarted
    while (main > 0 && lines[main - 1].start() == start) main--
    return main
}

/**
 * HMC 歌词源的对唱并发行候选:
 * 1. 活动行自带伴唱/x-bg(parser 挂在 `LyricLine.backgrounds`,含自己的词窗)——优先作为
 *    和声行下发(小字号辅助行车道,两行同时唱);
 * 2. 否则按时间窗重叠选另一唱词行(对唱,`selectDuetLineIndex`,与 Lyricon/LyricInfo 同源),
 *    不再恒为 null。
 *
 * [rawPositionMs] 与行表同为原始媒体坐标(未减 offset),[offsetMs] 仅换算下发时间窗。
 */
internal fun hmcDuetLineFor(
    lines: List<LyricLine>,
    activeIndex: Int,
    rawPositionMs: Long,
    offsetMs: Int
): LyricDuetLine? {
    val active = lines.getOrNull(activeIndex) ?: return null
    val activeText = active.text().orEmpty()
    // 只找另一句真正并发的唱词行(不同文本);行内 x-bg 和声由 [hmcHarmonyLinesFor] 独立走
    // 辅助文字车道,不再占用唯一的并发行槽位。
    if (lines.size >= 2) {
        val windows = lines.map {
            DuetLineWindow(
                startMs = it.start().toLong(),
                endMs = it.end().toLong(),
                isInterlude = false,
                isBackground = false
            )
        }
        val companionIndex = selectDuetLineIndex(windows, activeIndex, rawPositionMs) { index ->
            !sameDuetLyricText(lines[index].text().orEmpty(), activeText)
        }
        val second = lines.getOrNull(companionIndex)
        val text = second?.text().orEmpty()
        if (second != null && text.isNotBlank() &&
            !sameDuetLyricText(text, activeText)
        ) {
            return LyricDuetLine(
                text = text,
                romanized = second.roma().orEmpty(),
                translated = second.translation().orEmpty(),
                alignedRight = second.opposite(),
                alignedRightMarkers = second.opposite(),
                lineStartMs = LyricTimeOffset.displayMs(second.start().toLong(), offsetMs),
                lineEndMs = LyricTimeOffset.displayMs(second.end().toLong(), offsetMs),
                words = hmcWordList(second, offsetMs).orEmpty()
            )
        }
    }
    return null
}

/**
 * 当前行的和声/伴唱辅助文字行(独立于并发对唱 `duetLine`):取该行所有 x-bg 行内伴唱,
 * 过滤与主行同文的重复回声(去括号/标点/空白后相同)及彼此重复项。渲染侧按本面
 * 「辅助文字」多选的「和声」项走小字号辅助车道,与翻译/转写并列,不再占用对唱槽位。
 */
internal fun hmcHarmonyLinesFor(active: LyricLine?, offsetMs: Int): List<LyricDuetLine> {
    if (active == null) return emptyList()
    val activeText = active.text().orEmpty()
    val out = ArrayList<LyricDuetLine>(2)
    for (bg in active.backgrounds()) {
        val text = bg.text().orEmpty()
        if (text.isBlank()) continue
        if (sameDuetLyricText(text, activeText)) continue
        if (out.any { sameDuetLyricText(text, it.text) }) continue
        out += LyricDuetLine(
            text = text,
            romanized = bg.roma().orEmpty(),
            translated = bg.translation().orEmpty(),
            alignedRight = bg.opposite(),
            alignedRightMarkers = bg.opposite(),
            harmony = true,
            lineStartMs = LyricTimeOffset.displayMs(bg.start().toLong(), offsetMs),
            lineEndMs = LyricTimeOffset.displayMs(bg.end().toLong(), offsetMs),
            words = hmcWordList(bg, offsetMs).orEmpty()
        )
    }
    return out
}
