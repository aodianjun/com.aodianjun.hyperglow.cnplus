package com.eza.hyperglow.producer

import android.content.Context
import android.os.SystemClock
import com.eza.hyperglow.AppLog
import com.eza.hyperglow.bridge.SpicyBridgeDocument
import com.eza.hyperglow.bridge.SpicyBridgeDocumentStore
import com.eza.hyperglow.bridge.SpicyBridgeRow
import com.eza.hyperglow.bridge.SpicyBridgeState
import com.eza.hyperglow.bridge.SpicyBridgeStore
import com.eza.hyperglow.bridge.SpicyBridgeWord
import com.eza.hyperglow.customization.LyricTimeOffset
import com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Wraps the existing [SpicyBridgeStore] (+ [SpicyBridgeDocumentStore]) as a [LyricProducer], so
 * the projection pipeline can consume lyrics through the producer-agnostic boundary.
 *
 * Design notes:
 * - [state] is derived from [SpicyBridgeStore.state] combined with [SpicyBridgeDocumentStore.state]:
 *   each [SpicyBridgeState] is mapped to a [LyricProducerState] with the active-row fields
 *   (`lyricKind`/`line`/`words`/`lineStartMs`/`lineEndMs`/`alignedRight`/`ruby`/`layoutGroups`/
 *   `hasTimedLyrics`/`nextLineStartMs`/`lineIndex`) computed from the matching
 *   [SpicyBridgeDocument] via [SpicyBridgeDocument.primaryRowAt] at the **sampled position**
 *   (`state.positionMs`), per spec clause 9. The `spotify:track:` constraint stays enforced inside
 *   `SpicyBridgeStateReducer` (it never reaches this wrapper).
 * - [connection] is derived from [SpicyBridgeStore.state]: CONNECTED while it holds a non-stale
 *   [SpicyBridgeState] (i.e. Spicy EX is installed and actively publishing), DISCONNECTED
 *   otherwise. This makes the UI reflect reality — a device without Spicy EX (or with Spicy EX
 *   idle/stale) reports DISCONNECTED instead of the old hard-coded CONNECTED.
 * - [start]/[stop] drive a connection sweep that reconciles [connection] against the real
 *   ingest state. [SpicyBridgeStore] itself is a process-global singleton already fed by the
 *   bridge service.
 *
 * Spec clause 9: the Spicy producer populates the active-row fields from
 * [SpicyBridgeDocumentStore] (computing the active row via `primaryRowAt` at the sampled
 * position) so `AodProjectionEngine` can consume `arbiter.active` as its sole ingress.
 */
class SpicyLyricProducer : LyricProducer {
    override val id: LyricSource = LyricSource.SPICY

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val mutableConnection = MutableStateFlow(ProducerConnection.DISCONNECTED)
    override val connection: StateFlow<ProducerConnection> = mutableConnection.asStateFlow()
    private var connectionJob: Job? = null

    internal var contextRef: Context? = null

    /** 文档级「歌词时间偏移」(毫秒)缓存;正数延后、负数提前(见 LyricTimeOffsetPolicy)。 */
    @Volatile internal var lyricTimeOffsetMs: Int = 0

    override val state: StateFlow<LyricProducerState?> =
        combine(SpicyBridgeStore.state, SpicyBridgeDocumentStore.state) { spicy, document ->
            spicy?.let { toProducerState(it, document) }
        }.onEach { producer ->
            if (producer == null) {
                AppLog.i("SpicyLyricProducer", "ingest: state cleared")
            } else {
                AppLog.i(
                    "SpicyLyricProducer",
                    "ingest: producer=${producer.producerId} gen=${producer.generation} " +
                        "seq=${producer.sequence} status=${producer.status} " +
                        "track=${producer.trackUri} playing=${producer.playing} " +
                        "kind=${producer.lyricKind} lineIdx=${producer.lineIndex} " +
                        "pos=${producer.positionMs}/${producer.durationMs}ms"
                )
            }
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = SpicyBridgeStore.state.value?.let {
                toProducerState(it, SpicyBridgeDocumentStore.state.value)
            }
        )

    override fun start(context: Context) {
        // SpicyBridgeStore is already active process-wide; we only reconcile [connection]
        // against whether it is actually feeding live data.
        if (connectionJob != null) return
        AppLog.i("SpicyLyricProducer", "start")
        contextRef = context.applicationContext
        lyricTimeOffsetMs = loadLyricTimeOffsetMs(contextRef)
        connectionJob = scope.launch {
            while (scope.isActive) {
                val connected = isSpicyConnected()
                val target = if (connected) {
                    ProducerConnection.CONNECTED
                } else {
                    ProducerConnection.DISCONNECTED
                }
                if (mutableConnection.value != target) {
                    AppLog.i("SpicyLyricProducer", "connection -> $target")
                    mutableConnection.value = target
                }
                delay(CONNECTION_SWEEP_MS)
            }
        }
    }

    override fun stop() {
        // Intentionally not clearing SpicyBridgeStore: other surfaces (e.g. diagnostics) may
        // still read it. The arbiter handles clearing `active` on disconnect/stop.
        connectionJob?.cancel()
        connectionJob = null
        mutableConnection.value = ProducerConnection.DISCONNECTED
        AppLog.i("SpicyLyricProducer", "stop")
    }

    /** 外部设置变更(文档保存/导入/重置)时刷新「歌词时间偏移」缓存。 */
    override fun onCustomizationChanged() {
        lyricTimeOffsetMs = loadLyricTimeOffsetMs(contextRef)
    }

    /**
     * Spicy EX is considered connected while [SpicyBridgeStore] holds a recent (non-stale)
     * [SpicyBridgeState]. A device without Spicy EX never publishes state, so it reads as
     * DISCONNECTED; an installed-but-idle Spicy EX goes stale after [SpicyBridgeStore.STALE_AFTER_MS]
     * and also reads as DISCONNECTED.
     */
    private fun isSpicyConnected(): Boolean {
        val state = SpicyBridgeStore.state.value ?: return false
        val now = SystemClock.elapsedRealtime()
        return now - state.receivedAtElapsedMs <= SpicyBridgeStore.STALE_AFTER_MS
    }

    /**
     * Maps a [SpicyBridgeState] (+ the current [SpicyBridgeDocument], if any) into a
     * [LyricProducerState], computing the active-row fields per spec clause 9.
     *
     * The active row is selected via [SpicyBridgeDocument.primaryRowAt] at the **sampled
     * position** [SpicyBridgeState.positionMs] (NOT a forward-projected position): the producer
     * boundary only sees the sample the ingress delivered, and projection MUST NOT re-select the
     * line (spec clause 8). Forward position projection for display remains the engine's job via
     * [projectToDisplay] / [com.eza.hyperglow.aod.AodProjectionEngine.projectedPosition].
     *
     * @param spicy the ingress state.
     * @param document the current document (may be null or belong to a different session).
     */
    internal fun toProducerState(
        spicy: SpicyBridgeState,
        document: SpicyBridgeDocument?
    ): LyricProducerState {
        // 「歌词时间偏移」:主行选行与发射坐标走显示时间轴(采样位置 − 偏移);序列去重/
        // keepalive 等机制层保持原始坐标。nextLine 的选取比较保持原始坐标(见 rawPosition),
        // 仅发射值换算到显示时间轴。
        val rawPosition = spicy.positionMs
        val position = LyricTimeOffset.displayPositionMs(spicy.positionMs, lyricTimeOffsetMs)
        val matchedDocument = document?.takeIf { it.matches(spicy) }
        val timedDocument = matchedDocument?.takeIf { isTimedDocumentType(it.type) }
        val noLyrics = spicy.status == "no_lyrics"
        val hasTimedLyrics = !noLyrics && timedDocument?.let(::hasActualLyricTiming) == true
        // Active row at the sampled position (null during interludes or when there is no timed
        // document). Suppressed entirely under no_lyrics so projection falls back to "🎶".
        val row = timedDocument?.primaryRowAt(position)?.takeUnless { noLyrics }
        // 尾奏署名（上游 v0.4 responseCredit）：最后一句领唱结束后 10s 内整段展示，
        // 优先于尾奏保留的最后一行。只在播放中接管；暂停或 seek 出窗立即让位。
        val responseCreditLine =
            if (spicy.playing) responseCreditLineAt(timedDocument, position) else null
        val lineIndex = if (responseCreditLine != null) {
            -1
        } else if (timedDocument != null && row != null) {
            timedDocument.rows.indexOfFirst { it === row }
        } else {
            -1
        }

        // lyricKind: NONE covers both "no lyrics" and "no document" (the latter lets projection
        // use the producer's `line` field as an untimed fallback one-liner). UNSYNCED is a
        // non-timed document. LINE/SYLLABLE come from the timed document's type.
        val lyricKind = when {
            responseCreditLine != null -> LyricKind.LINE
            noLyrics || matchedDocument == null -> LyricKind.NONE
            timedDocument == null -> LyricKind.UNSYNCED
            isLineLevelDocumentType(timedDocument.type) -> LyricKind.LINE
            else -> LyricKind.SYLLABLE
        }

        // When a document is present but there is no active row (interlude), clear the line text
        // so projection classifies it as INTERLUDE rather than reusing the ingress `line`. When
        // there is no document at all, keep the ingress `line` so projection's fallback-line
        // branch can use it.
        val hasDocument = matchedDocument != null
        val line = responseCreditLine ?: (row?.text ?: if (hasDocument) "" else spicy.line)
        val romanizedLine = if (responseCreditLine != null) "" else
            row?.romanized ?: if (hasDocument) "" else spicy.romanizedLine
        val translatedLine = if (responseCreditLine != null) "" else
            row?.translated ?: if (hasDocument) "" else spicy.translatedLine

        // words: null for LINE / no-row / no-document (line-level), non-null only for a SYLLABLE
        // document with an active row (per-word karaoke timing).
        val words = if (responseCreditLine != null) {
            null
        } else if (timedDocument != null && row != null &&
            !isLineLevelDocumentType(timedDocument.type)
        ) {
            row.words.map(::toProducerWord).shiftedByOffset(lyricTimeOffsetMs)
        } else {
            null
        }

        val nextLineStartMs = if (responseCreditLine != null) null else timedDocument?.rows?.asSequence()
            ?.map { it.startMs }
            ?.filter { it > rawPosition }
            ?.minOrNull()
            ?.let { LyricTimeOffset.displayMs(it, lyricTimeOffsetMs) }
        val nextRow = if (responseCreditLine != null) null else timedDocument?.rows?.asSequence()
            ?.firstOrNull { it.startMs > rawPosition }
        val nextLineText = nextRow?.text.orEmpty()
        val nextLineRomanized = nextRow?.romanized.orEmpty()
        val nextLineTranslated = nextRow?.translated.orEmpty()
        // 多行栈「未唱几行」:从下一行起连续取非空行,最多 MULTI_LINE_NEXT_LINES_MAX 条,
        // 第 1 条与 nextLine 同源;无文档/无下一行时诚实留空,由多行栈回落到 nextLine。
        val upcomingLineTexts = run {
            val rows = timedDocument?.rows.orEmpty()
            val start = if (nextRow == null) -1 else rows.indexOfFirst { it === nextRow }
            if (start < 0) {
                emptyList()
            } else {
                buildList {
                    var index = start
                    while (index < rows.size && size < MULTI_LINE_NEXT_LINES_MAX) {
                        val text = rows[index].text.orEmpty()
                        if (text.isNotBlank()) add(text)
                        index++
                    }
                }
            }
        }

        // 对唱并发行候选(上游 99ba119d4 同语义,角色放宽见上游 fefe5c54):与主行播放窗口
        // 重叠 ≥1s 的另一唱词行;显式伴唱行(role=BACKGROUND)正重叠即加入——短应答不被
        // 一秒门吞掉。纯时间轴判定(见 [selectDuetLineIndex]);间奏行(INTERLUDE)不参与。
        // 显示与否由息屏「显示并发歌词(对唱)」开关在投影层决定(契约:投影不选行,生产者只出候选)。
        val duetLine = if (responseCreditLine != null) null else timedDocument?.let { document ->
            val primaryIndex = if (row == null) -1 else document.rows.indexOfFirst { it === row }
            val companionIndex = if (primaryIndex < 0) {
                -1
            } else {
                selectDuetLineIndex(
                    document.rows.map {
                        DuetLineWindow(
                            it.startMs,
                            it.endMs,
                            it.role == "INTERLUDE",
                            false
                        )
                    },
                    primaryIndex,
                    position
                ) { index ->
                    val candidate = document.rows[index]
                    candidate.role != "BACKGROUND" &&
                        !sameDuetLyricText(candidate.text, row?.text.orEmpty())
                }
            }
            document.rows.getOrNull(companionIndex)?.let { second ->
                spicyDuetLine(document, second, harmony = false)
            }
        }
        // 和声/伴唱(role=BACKGROUND)独立走辅助文字车道,不再抢并发行槽位。
        val harmonyLines = if (responseCreditLine != null) emptyList() else timedDocument?.let { document ->
            val primary = row ?: return@let emptyList()
            document.rows
                .filter { candidate ->
                    candidate.role == "BACKGROUND" &&
                        candidate.text.isNotBlank() &&
                        candidate !== primary &&
                        minOf(primary.endMs, candidate.endMs) -
                            maxOf(primary.startMs, candidate.startMs) > 0L &&
                        !sameDuetLyricText(candidate.text, primary.text)
                }
                .sortedBy { it.startMs }
                .take(com.eza.hyperglow.aod.AodStateWireLimits.MAX_HARMONY_LINES)
                .map { second -> spicyDuetLine(document, second, harmony = true) }
        } ?: emptyList()

        return LyricProducerState(
            producerId = spicy.producerId,
            generation = spicy.generation,
            sequence = spicy.sequence,
            status = spicy.status,
            trackUri = spicy.trackUri,
            title = spicy.title,
            artist = spicy.artist,
            album = spicy.album,
            imageId = spicy.imageId,
            line = line,
            romanizedLine = romanizedLine,
            translatedLine = translatedLine,
            lineIndex = lineIndex,
            positionMs = position,
            durationMs = spicy.durationMs,
            sampledAtElapsedMs = spicy.sampledAtElapsedMs,
            speed = spicy.speed,
            playing = spicy.playing,
            receivedAtElapsedMs = spicy.receivedAtElapsedMs,
            words = words,
            renderModes = ProducerRenderModes(
                weight = spicy.liveCardWeight,
                textSize = spicy.liveCardTextSize,
                textSizeCustom = spicy.liveCardTextSizeCustom,
                secondary = spicy.liveCardSecondaryMode,
                animation = spicy.liveCardAnimation,
                glow = spicy.liveCardGlow,
                lineSyncFill = spicy.liveCardLineSyncFill,
                overflow = spicy.liveCardOverflow,
                transition = spicy.liveCardTransition,
                font = spicy.lyricsFont
            ),
            lyricKind = lyricKind,
            // 源显式分侧:Spicy 不用行首标记作身份输入,两套取值一致。
            alignedRight = responseCreditLine == null && row?.alignedRight == true,
            alignedRightMarkers = responseCreditLine == null && row?.alignedRight == true,
            lineStartMs = if (responseCreditLine != null) 0L else
                row?.startMs?.let { LyricTimeOffset.displayMs(it, lyricTimeOffsetMs) } ?: 0L,
            // 渲染钳制(上游 8422d78):fillEndMs 可能越过本行 endMs(数据源把跨行的填充
            // 计算进去),行级扫光的行窗口不得越过行尾。
            lineEndMs = if (responseCreditLine != null) 0L else
                row?.let { minOf(it.fillEndMs, it.endMs) }
                    ?.let { LyricTimeOffset.displayMs(it, lyricTimeOffsetMs) } ?: 0L,
            ruby = if (responseCreditLine != null) emptyList()
                else row?.ruby?.map { LyricRuby(it.start, it.end, it.reading) } ?: emptyList(),
            layoutGroups = if (responseCreditLine != null) emptyList() else row?.layoutGroups?.map {
                LyricLayoutGroup(it.start, it.end, it.kind, it.keepTogether, it.confidence)
            } ?: emptyList(),
            hasTimedLyrics = hasTimedLyrics,
            nextLineStartMs = nextLineStartMs,
            nextLine = nextLineText,
            nextLineRomanized = nextLineRomanized,
            nextLineTranslated = nextLineTranslated,
            upcomingLines = upcomingLineTexts,
            duetLine = duetLine,
            harmonyLines = harmonyLines,
            language = matchedDocument?.language.orEmpty()
        )
    }

    private fun spicyDuetLine(
        document: SpicyBridgeDocument,
        row: SpicyBridgeRow,
        harmony: Boolean
    ): LyricDuetLine = LyricDuetLine(
        text = row.text,
        romanized = row.romanized,
        translated = row.translated,
        alignedRight = row.alignedRight,
        alignedRightMarkers = row.alignedRight,
        harmony = harmony,
        lineStartMs = LyricTimeOffset.displayMs(row.startMs, lyricTimeOffsetMs),
        // 与主行同一渲染钳制:fillEndMs 可越行尾,行级扫光窗口不得越过行尾。
        lineEndMs = LyricTimeOffset.displayMs(minOf(row.fillEndMs, row.endMs), lyricTimeOffsetMs),
        words = if (isLineLevelDocumentType(document.type)) {
            emptyList()
        } else {
            row.words.map(::toProducerWord).shiftedByOffset(lyricTimeOffsetMs)
        }
    )

    private fun toProducerWord(word: SpicyBridgeWord) = LyricWord(
        text = word.text,
        romanized = word.romanized,
        startMs = word.startMs,
        endMs = word.endMs,
        boundaryAfter = word.boundaryAfter,
        sourceStart = word.sourceStart,
        sourceEnd = word.sourceEnd
    )

    private fun isTimedDocumentType(type: String): Boolean =
        type.equals("Line", ignoreCase = true) || type.equals("Word", ignoreCase = true) ||
            type.equals("Syllable", ignoreCase = true)

    private fun isLineLevelDocumentType(type: String): Boolean =
        type.equals("Line", ignoreCase = true)

    private fun hasActualLyricTiming(document: SpicyBridgeDocument): Boolean =
        // 间奏行带时间窗但不是唱词:只有间奏的文档不计「有计时」(上游 99ba119)。
        isTimedDocumentType(document.type) && document.rows.any {
            it.role != "INTERLUDE" && it.endMs > it.startMs
        }

    companion object {
        /** How often the connection sweep re-checks SpicyBridgeStore freshness. */
        private const val CONNECTION_SWEEP_MS = 1_000L
    }
}
