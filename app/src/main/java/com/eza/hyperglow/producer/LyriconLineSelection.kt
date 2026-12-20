package com.eza.hyperglow.producer

import com.eza.hyperglow.AppLog
import com.eza.hyperglow.customization.LyricTimeOffset
import com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX
import io.github.proify.lyricon.lyric.model.RichLyricLine

/**
 * Advance [currentPositionMs] by wall-clock extrapolation from [lastRealPositionMs], unless the
 * player is paused (freeze) or the extrapolation budget has been exhausted (mark position
 * unknown). Called whenever the shared-memory position is still instead of a real update
 * (residual / seek-residual / stalled).
 *
 * - Paused: the real position is frozen, so the lyric position must not advance. The position
 *   base is re-based onto the displayed (extrapolated) pause point (issue #10: the
 *   shared-memory writer may have been stale long before the pause; a pause is a real stop
 *   point, so the resume must continue from there instead of re-crawling from a stale base).
 * - Past the song end (duration known): clamp [currentPositionMs] to the duration and hold —
 *   the song-end branch in [recomputeAndEmit] clears the line and shows a stable placeholder
 *   exactly once (issue #9: previously each stalled callback re-entered extrapolation and
 *   re-cleared the line every frame at 60 Hz).
 * - Over [LyriconLyricProducer.MAX_EXTRAPOLATION_MS] while the extrapolation is still within the song duration:
 *   the writer is Doze-frozen but playback is still active (the canonical AOD scenario) —
 *   keep advancing (issue #3).
 * - Over [LyriconLyricProducer.MAX_EXTRAPOLATION_MS] with no duration known: the writer is dead (not merely
 *   screen-off frozen) — mark [positionUnknown] and stop advancing.
 */
internal fun LyriconLyricProducer.advanceExtrapolation(now: Long, reason: String) {
    if (!isPlayingState) {
        if (extrapolating) {
            // 暂停即真实停点(issue #10 追加实测):暂停事件可能晚于首个 stalled 回调
            // 到达,此处与 onPlaybackStateChanged 的暂停分支做同样的 re-base —— 把展示
            // (外推)位置固化为新基准,并记录旧陈旧基准用于拒绝写入端的残留回传。
            pauseStaleRejectMs = lastRealPositionMs
            lastRealPositionMs = currentPositionMs
            lastRealPositionClockMs = now
            extrapolating = false
            AppLog.i(
                "LyriconLyricProducer",
                "pause: extrapolation frozen ($reason), re-based to ${currentPositionMs}ms " +
                    "(rejecting stale ${pauseStaleRejectMs}ms)"
            )
        } else {
            // 未在推进:展示位置即暂停点,保持不动(幂等)。
            currentPositionMs = lastRealPositionMs
        }
        return
    }
    if (lastRealPositionClockMs < 0L) return
    val sinceRealMs = now - lastRealPositionClockMs
    // 切歌后锚不住（写端持续回传旧时间线、合理性门控一直拒绝）：超过 3s 就用
    // MediaSession 的位置锚定，避免歌词整首停住（2026-11-07 真机：切下一首卡死，
    // 暂停后重播才恢复——重播逼写端写了一次新位置）。
    if (!positionAnchored && maybeAnchorUnanchoredPosition(now)) return
    // 熄屏后网易云停止写共享内存：先用播放器 MediaSession 的位置兜底（第二位置源），
    // 只接受前进且不越歌长的值；拿不到再走墙钟外推。
    if (sinceRealMs >= LyriconLyricProducer.STALE_POSITION_THRESHOLD_MS) {
        val recovered = probeMediaSessionPosition(now)
        if (recovered != null) {
            lastRealPositionMs = recovered
            lastRealPositionClockMs = now
            lastRealPositionUpdateMs = now
            currentPositionMs = recovered
            extrapolating = false
            positionUnknown = false
            heldAtSongEndStale = false
            songEndCleared = false
            AppLog.i(
                "LyriconLyricProducer",
                "position recovered via MediaSession: pos=${recovered}ms"
            )
            return
        }
        if (now - lastPositionHealthLogMs >= LyriconLyricProducer.POSITION_HEALTH_LOG_MS) {
            lastPositionHealthLogMs = now
            AppLog.w(
                "LyriconLyricProducer",
                "position health: pos=$currentPositionMs lastReal=$lastRealPositionMs " +
                    "stale=${sinceRealMs / 1000}s extrapolating=$extrapolating " +
                    "duration=${currentSong?.duration ?: 0L}ms"
            )
        }
    }
    // 切歌/起播窗口：还没有被本首歌的可信真实位置锚定时不做墙钟外推。此时写端可能
    // 仍在回传旧歌残值，或新歌尚未真正起播——“位置重复”不是写端冻结；外推会让歌词
    // 在开唱前自己往前走，等真实位置到达再整段回跳（2026-11-06 真机）。
    if (!positionAnchored) return
    val duration = currentSong?.duration ?: 0L
    val projected = lastRealPositionMs + sinceRealMs
    // 歌尾稳定钳制(issue #9):外推一旦越过歌曲时长,位置直接钳到 duration 并保持,
    // 不翻转 extrapolating、不清行 —— 清行/日志/占位由 recomputeAndEmit 的歌尾分支
    // 统一处理且只处理一次。否则每个 stalled 回调都会重走
    // "越界→清空→占位" 重建循环:60Hz 日志刷屏 + extrapolating 每帧反复翻转。
    if (duration > 0L && projected >= duration) {
        // 位置源已停写时，外推撞到歌尾不等于真的播完：保持最后真实位置（当前行不消失），
        // 等真实位置/第二位置源回来再对齐。只有真实位置在流动时越界才按播完处理。
        if (sinceRealMs > LyriconLyricProducer.STALE_POSITION_THRESHOLD_MS &&
            lastRealPositionMs > 0L &&
            !songEndCleared
        ) {
            currentPositionMs = lastRealPositionMs
            if (!heldAtSongEndStale) {
                heldAtSongEndStale = true
                AppLog.w(
                    "LyriconLyricProducer",
                    "position stale at song end; holding last real=${lastRealPositionMs}ms " +
                        "(writer dead, not a real song end)"
                )
            }
            return
        }
        currentPositionMs = duration
        songEndCleared = true
        heldAtSongEndStale = false
        return
    }
    if (sinceRealMs > LyriconLyricProducer.MAX_EXTRAPOLATION_MS) {
        // Doze 冻结共享内存写入端(音乐仍在播)是 AOD 最常见场景:写入端可能整首歌都不
        // 恢复。只要外推仍在歌曲时长内,继续推进而不是 45s 一到就清空歌词行——否则
        // 每次息屏约 45s 后歌词必然消失(issue #3)。到达此处且 duration>0 时必有
        // projected<duration(上方歌尾钳制已早退);越过歌尾不再标记 positionUnknown,
        // 而是钳在歌尾稳定占位,等真实位置恢复。
        if (duration > 0L) {
            currentPositionMs = projected
            if (!extrapolating) {
                extrapolating = true
                AppLog.w(
                    "LyriconLyricProducer",
                    "extrapolation past ${LyriconLyricProducer.MAX_EXTRAPOLATION_MS}ms budget ($reason) but within " +
                        "song (pos=${projected}ms duration=${duration}ms); continuing — " +
                        "Doze writer freeze with playback still active"
                )
            }
            return
        }
        // 无时长信息(如 LRC 行级源):写入端按死亡处理,位置冻结在预算值。
        if (!positionUnknown) {
            extrapolating = false
            positionUnknown = true
            currentPositionMs = lastRealPositionMs + LyriconLyricProducer.MAX_EXTRAPOLATION_MS
            AppLog.w(
                "LyriconLyricProducer",
                "extrapolation exceeded ${LyriconLyricProducer.MAX_EXTRAPOLATION_MS}ms ($reason); marking position unknown"
            )
        }
        return
    }
    currentPositionMs = lastRealPositionMs + sinceRealMs
    // Stale one-shot warning (writer may be dead) — observability only, does not gate behavior.
    if (lastRealPositionUpdateMs >= 0L &&
        now - lastRealPositionUpdateMs > LyriconLyricProducer.STALE_POSITION_THRESHOLD_MS &&
        lastRealPositionUpdateMs != Long.MAX_VALUE
    ) {
        lastRealPositionUpdateMs = Long.MAX_VALUE // one-shot log
        val staleSec = (now - lastRealPositionClockMs) / 1000
        val duration = currentSong?.duration ?: 0L
        AppLog.w(
            "LyriconLyricProducer",
            "position stale for ${staleSec}s (last real=${lastRealPositionMs}ms " +
                "extrapolated=${currentPositionMs}ms duration=${duration}ms)" +
                if (duration > 0L && currentPositionMs > duration) {
                    " — song may have looped"
                } else {
                    " — shared-memory writer may be dead"
                }
        )
    }
    if (!extrapolating) {
        extrapolating = true
        AppLog.i(
            "LyriconLyricProducer",
            "position stalled, extrapolating ($reason): base=${lastRealPositionMs}ms " +
                "elapsed=${sinceRealMs}ms -> ${currentPositionMs}ms"
        )
    }
}

/**
 * Find the active line for [currentPositionMs] via [TimingNavigator], rebuild the per-word
 * cache only when the line changes, then emit a fresh [LyricProducerState].
 *
 * Called at ~60 Hz from [onPositionChanged]; the word-list allocation is amortized by
 * caching across position-only updates within the same line.
 */
internal fun LyriconLyricProducer.recomputeAndEmit(force: Boolean = false) {
    val previousLineIndex = currentLineIndex
    val nav = navigator ?: return emit(force = force) // no lyrics yet; emit metadata-only state
    val song = currentSong ?: return
    val pos = currentPositionMs
    // 「歌词时间偏移」:选行查询走显示时间轴(播放位置 − 偏移);机制层(外推/门控/残留
    // 拒绝)仍用原始媒体坐标 pos,偏移只影响选哪一行与发射出去的显示坐标。
    val displayPos = LyricTimeOffset.displayPositionMs(pos, lyricTimeOffsetMs)

    // 位置未知(外推超过预算且数据源尚未恢复):清空活动行,稳定显示占位,而不是把歌词
    // 一路推进到歌尾。等真实位置恢复或 onSongChanged / onSeekTo 到来清除 positionUnknown
    // 后再重新选行。
    if (positionUnknown) {
        if (currentLineIndex != -1) {
            currentLineIndex = -1
            currentLineHasWords = false
            cachedWords = null
            cachedTranslationWords = null
        }
        emit(force = force || currentLineIndex != previousLineIndex)
        return
    }

    // 歌曲边界处理:息屏后数据源(如网易云)停止写位置,外推会越过歌曲时长继续累加。
    //
    // 旧实现用模运算把位置回绕到时长内(pos % duration),但这会让位置在 [0, duration) 间
    // 反复循环累加:每次回绕到 ~0ms 时 findTargetIndex 选不到行、活动行被清空,而投影层
    // 因 sampledAtElapsedMs==now 又把回绕后的低位置判为「回到开头」的有效位置
    // (extrapolationReliable 判定可信),于是行被反复选中/清空 → AOD '🎶' 占位闪烁 +
    // SystemUI 对相同占位 state 无去重的重建风暴(错误清单 #2/#3/#4)。
    //
    // 正确语义:外推一旦越过歌曲时长,说明当前这首歌已播完,之后不再有更多行。此时应
    // 清空活动行并结束外推,让投影层稳定显示占位;同时保持位置不变以触发状态去重,
    // 避免 60Hz 重复投递。等数据源写回真实位置(重播/切歌)或 onSongChanged 到来时再校正。
    val duration = song.duration
    if (duration > 0L && pos >= duration) {
        // 真实或外推位置越过歌曲时长(外推路径已在 advanceExtrapolation 钳到 duration;
        // 真实位置也可能直接上报越界值 —— Doze 下共享内存残留/未回绕的循环基准,
        // issue #9 日志中 base 远超 duration 的场景)。统一钳制 + 清行 + 稳定占位,
        // 且只在状态实际变化时记日志,避免 60Hz 每帧 "越界→清空→占位" 重建循环刷屏。
        val changed = extrapolating || currentLineIndex != -1
        currentPositionMs = duration
        extrapolating = false
        if (currentLineIndex != -1) {
            currentLineIndex = -1
            currentLineHasWords = false
            cachedWords = null
            cachedTranslationWords = null
        }
        if (changed) {
            AppLog.i(
                "LyriconLyricProducer",
                "position reached song end: pos=${pos}ms capped=${duration}ms " +
                    "(duration=${duration}ms); holding stable placeholder"
            )
        }
        emit(force = force || currentLineIndex != previousLineIndex)
        return
    }

    val idx = nav.findTargetIndex(displayPos)
    if (idx < 0) {
        // Before the first line: no current line yet.
        if (currentLineIndex != -1) {
            currentLineIndex = -1
            currentLineHasWords = false
            cachedWords = null
            cachedTranslationWords = null
        }
        emit(force = force || currentLineIndex != previousLineIndex)
        return
    }
    // 最后一句歌词唱完后（position 越过全歌最晚结束点，歌曲进入尾奏/纯器乐段落），清空
    // 活动行让投影显示 🎶 占位，而不是把最后一句滞留到歌曲结束。TimingNavigator 选择的是
    // 「最后一条 begin <= pos」的行，不检查 end，所以这里显式兜住结尾。
    //
    // 判据不能只看最后一行：对唱/重叠行里靠前的一行可能比按 begin 排序的最后一行结束得
    // 更晚（上游 HyperLyric 7.9 fdeb94f），只看最后一行会在它还在唱时提前清行。
    // [maxLineEndMs] 在 onSongChanged 重建行表时预计算（60Hz 路径只读缓存，不扫全表）；
    // 没有合法 end（end > begin）时退回「最后一行 end」的旧判据。
    val tailEnded = if (maxLineEndMs >= 0L) {
        displayPos >= maxLineEndMs
    } else {
        idx == nav.source.size - 1 && displayPos >= nav.source[idx].end
    }
    if (tailEnded) {
        if (currentLineIndex != -1) {
            currentLineIndex = -1
            currentLineHasWords = false
            cachedWords = null
            cachedTranslationWords = null
        }
        emit(force = force || currentLineIndex != previousLineIndex)
        return
    }
    if (idx != currentLineIndex) {
        currentLineIndex = idx
        val line = nav.source[idx]
        currentLineHasWords = !line.words.isNullOrEmpty()
        cachedWords = line.toLyricWords()
        cachedTranslationWords = line.toTranslationWords()
        AppLog.i(
            "LyriconLyricProducer",
            "line changed: idx=$idx begin=${line.begin} end=${line.end} text=${line.text?.take(24)}"
        )
    }
    emit(force = force || currentLineIndex != previousLineIndex)
}

/**
 * Build and emit a [LyricProducerState] from the current ingress fields.
 *
 * 位置回调 ~60Hz，但下游仲裁/投影按 100ms 采样，渲染侧又按 `sampledAtElapsedMs + speed`
 * 外推；同一行内的例行位置推进按 [LYRICON_EMIT_INTERVAL_MS] 合流。事件型变化（[force]，
 * 换行、播放态、speed、位置未知、切歌）仍立即发射。同毫秒回调不合并，保证注入固定时钟的
 * 单测与真实回调语义一致。
 *
 * [cachedWords]/[cachedTranslationWords] 只随行变化重建，[renderModesSnapshot] 只随歌变化；
 * 曲目级扫描读取 [songTimingCache]，不在每拍重扫整首行表。
 */
internal fun LyriconLyricProducer.emit(force: Boolean = true) {
    // 当前音频源不是音乐(视频应用等)时整体静默:位置回调仍在 ~60Hz 到达,这里统一兜底
    // (provider/song 回调的先后顺序不保证),不发射状态即让仲裁器回退或空闲。
    if (!activeSourceEligible()) {
        mutableState.value = null
        resetEmitCoalescing()
        return
    }
    val song = currentSong ?: run {
        mutableState.value = null
        resetEmitCoalescing()
        return
    }
    val now = clock()
    val timing = songTimingCache?.takeIf { it.song === song }
    val lines = timing?.lines ?: song.lyrics.orEmpty()
    val line = currentLineIndex.let { idx ->
        if (idx < 0) null else navigator?.source?.getOrNull(idx)
    }
    val lineHasWords = if (line != null) currentLineHasWords else false
    // 未锚定(切歌后还没收到本首歌的可信位置)时下发 speed=0:渲染侧按
    // positionMs + elapsed×speed 外推，speed 必须同步归零，否则即使生产者不推进，
    // AOD/预览仍会从 0 自己往前走。
    val speed = if (isPlayingState && positionAnchored) 1f else 0f
    val stateChanged = force ||
        currentLineIndex != lastEmittedLineIndex ||
        isPlayingState != lastEmittedPlaying ||
        speed != lastEmittedSpeed ||
        positionUnknown != lastEmittedPositionUnknown ||
        lineHasWords != lastEmittedLineHasWords ||
        generation.get() != lastEmittedGeneration
    if (!stateChanged && now > lastEmitAtMs &&
        now - lastEmitAtMs < LYRICON_EMIT_INTERVAL_MS
    ) return
    lastEmitAtMs = now
    lastEmittedLineIndex = currentLineIndex
    lastEmittedPlaying = isPlayingState
    lastEmittedSpeed = speed
    lastEmittedPositionUnknown = positionUnknown
    lastEmittedLineHasWords = lineHasWords
    lastEmittedGeneration = generation.get()
    // 「歌词时间偏移」:发射坐标整体换算到显示时间轴(位置、行窗、词级、nextLine),
    // 机制层保持原始坐标;换行、扫光与逐字高亮随偏移一致平移。offset=0 恒等原值。
    val offset = lyricTimeOffsetMs
    val displayPos = LyricTimeOffset.displayPositionMs(currentPositionMs, offset)
    // Active-row fields (spec clause 6: producer computes the active line before emitting).
    // lyricKind is per-active-line when a line is active; otherwise song-level, so the engine
    // can still tell "timed lyrics exist, between lines" (INTERLUDE) from "no lyrics" (NONE).
    val hasTimedLyrics = timing?.hasTimedLyrics ?: lines.any { it.end > it.begin }
    val lyricKind = when {
        lines.isEmpty() -> LyricKind.NONE
        line != null -> if (lineHasWords) LyricKind.SYLLABLE else LyricKind.LINE
        else -> if (timing?.hasAnyWordTimings ?: lines.any { !it.words.isNullOrEmpty() }) {
            LyricKind.SYLLABLE
        } else {
            LyricKind.LINE
        }
    }
    // nextLine 的选取比较保持原始坐标(begin > 原始位置 ≡ 显示时间轴上 begin−offset >
    // displayPos);仅发射值换算到显示时间轴。行表按 begin 升序(SDK normalize),用缓存
    // 的行起点二分,不再逐拍 min/firstOrNull 扫全表。
    val nextLineIndex = timing?.firstLineIndexAfter(currentPositionMs)
        ?: firstLyricLineIndexAfter(lines, currentPositionMs)
    val nextLyricLine = lines.getOrNull(nextLineIndex)
    val nextLineStartMs = nextLyricLine?.begin?.let { LyricTimeOffset.displayMs(it, offset) }
    val nextLineText = nextLyricLine?.text.orEmpty()
    val nextLineRomanizedText = nextLyricLine?.roma.orEmpty()
    // 翻译冗余对兜底:与主行同源走 effectiveTranslation(只带 translationWords 的源不丢译文)。
    val nextLineTranslatedText = nextLyricLine?.effectiveTranslation().orEmpty()
    // 多行栈的「未唱几行」:从下一行起连续取非空行,最多 MULTI_LINE_NEXT_LINES_MAX 条。
    // 第 1 条与 nextLine 同源(含同一时间偏移语义),供栈统一从本列表装配未唱行。
    val upcomingLineTexts = buildList {
        var upcomingIndex = nextLineIndex
        while (upcomingIndex in lines.indices && size < MULTI_LINE_NEXT_LINES_MAX) {
            val text = lines[upcomingIndex].text.orEmpty()
            if (text.isNotBlank()) add(text)
            upcomingIndex++
        }
    }
    // duetLineCandidate 内部拿 raw 窗口与传入位置比较,这里传原始位置(displayPos 经过
    // 歌词时间偏移换算,offset 非 0 时会让并发识别错行/漏识别)。
    val duetLine = duetLineCandidate(currentPositionMs)
    val harmonyLines = harmonyLinesCandidate()
    mutableState.value = LyricProducerState(
        producerId = LyriconLyricProducer.PRODUCER_ID,
        generation = generation.get(),
        // 2.12:编号递增用原子操作(并发入口交错时 volatile 上的 `++` 会丢号);
        // 同一次递增的值直接进入状态,避免二次读取。
        sequence = sequence.incrementAndGet(),
        status = "ready",
        trackUri = "lyricon:${song.id ?: song.name}",
        title = song.name.orEmpty(),
        artist = song.artist.orEmpty(),
        album = "",
        imageId = "",
        line = line?.text.orEmpty(),
        romanizedLine = line?.roma.orEmpty(),
        // 翻译冗余对兜底：只带 translationWords 的源不能丢译文(见 effectiveTranslation)。
        translatedLine = line?.effectiveTranslation().orEmpty(),
        lineIndex = currentLineIndex,
        positionMs = displayPos,
        durationMs = song.duration,
        sampledAtElapsedMs = now,
        speed = speed,
        playing = isPlayingState,
        receivedAtElapsedMs = now,
        words = cachedWords?.shiftedByOffset(offset),
        // 翻译词表:与 words 同源随行缓存、同一时间偏移换算(显示时间轴),供翻译辅助行按真实词窗点亮。
        translationWords = cachedTranslationWords?.shiftedByOffset(offset).orEmpty(),
        renderModes = renderModesSnapshot,
        lyricKind = lyricKind,
        // 对唱左右分侧:两套随状态下发(元数据身份版 / 标记识别版),由渲染侧按各面自己的
        // 「识别对唱标记」开关选用;是否真正按右对齐绘制由渲染侧的「对唱分侧」开关决定。
        alignedRight = identityAlignedRight(currentLineIndex),
        alignedRightMarkers = markerAlignedRight(currentLineIndex),
        lineStartMs = line?.begin?.let { LyricTimeOffset.displayMs(it, offset) } ?: 0L,
        lineEndMs = line?.end?.let { LyricTimeOffset.displayMs(it, offset) } ?: 0L,
        ruby = emptyList(),
        layoutGroups = emptyList(),
        hasTimedLyrics = hasTimedLyrics,
        nextLineStartMs = nextLineStartMs,
        nextLine = nextLineText,
        nextLineRomanized = nextLineRomanizedText,
        nextLineTranslated = nextLineTranslatedText,
        upcomingLines = upcomingLineTexts,
        duetLine = duetLine,
        harmonyLines = harmonyLines
    )
}

/**
 * 例行位置状态的合流窗口（≈20Hz）。SDK 回调约 60Hz；下游仲裁/投影按 100ms 采样，
 * 渲染侧再用 sampledAt+speed 外推。取 50ms 保留现有「40ms 重复值不发射、下一个真实值
 * 立即发射」的语义，同时把例行状态构造压到约三分之一。
 */
internal const val LYRICON_EMIT_INTERVAL_MS = 50L

internal fun LyriconLyricProducer.resetEmitCoalescing() {
    lastEmitAtMs = 0L
    lastEmittedLineIndex = Int.MIN_VALUE
    lastEmittedPlaying = false
    lastEmittedSpeed = -1f
    lastEmittedPositionUnknown = false
    lastEmittedLineHasWords = false
    lastEmittedGeneration = Int.MIN_VALUE
}

/**
 * 缓存缺失/切歌竞态时的回退：行表按 begin 升序，线性找到第一条 `begin > position`。
 * 只在缓存尚未发布或身份不匹配时走，正常热路径仍用二分。
 */
internal fun firstLyricLineIndexAfter(lines: List<RichLyricLine>, positionMs: Long): Int {
    for (index in lines.indices) {
        if (lines[index].begin > positionMs) return index
    }
    return -1
}

/**
 * 对唱并发行候选(见 [selectDuetLineIndex],上游 99ba119d4 同语义):从整首行表选与主行
 * 播放窗口重叠 ≥1s 的另一唱词行。Lyricon 行表无间奏角色,全部行参与;时间窗按行表引用
 * 缓存、词级按行下标缓存,60Hz emit 不重扫不重排。无歌/未选中行返回 null。
 *
 * 优先级:活动行自带的 `secondary`/`secondaryWords` 伴唱(和声车道)先行——它是同一句
 * 主行上叠唱的并发声部,无需找另一行;没有时才在整首行表里找重叠的另一唱词行(对唱)。
 */
internal fun LyriconLyricProducer.duetLineCandidate(rawPositionMs: Long): LyricDuetLine? {
    val offset = lyricTimeOffsetMs
    val source = navigator?.source ?: return null
    if (currentLineIndex !in source.indices) return null
    val activeLine = source[currentLineIndex]
    val activeText = activeLine.text.orEmpty()
    // ① 另一唱词行真正并发且文本不同:优先于行内 secondary 伴唱(否则真并发行被吞)。
    var windows = duetWindowsCache
    if (windows == null || duetWindowsCacheSource !== source) {
        windows = source.map { DuetLineWindow(it.begin, it.end, false) }
        duetWindowsCache = windows
        duetWindowsCacheSource = source
    }
    val companionIndex = selectDuetLineIndex(windows, currentLineIndex, rawPositionMs) { index ->
        !sameDuetLyricText(source[index].text.orEmpty(), activeText)
    }
    if (companionIndex in source.indices && companionIndex != currentLineIndex) {
        val second = source[companionIndex]
        val text = second.text.orEmpty()
        if (text.isNotBlank() && !sameDuetLyricText(text, activeText)) {
            val words = if (companionIndex == duetWordsCacheIndex) {
                duetWordsCache
            } else {
                second.toLyricWords().also {
                    duetWordsCache = it
                    duetWordsCacheIndex = companionIndex
                }
            }
            return LyricDuetLine(
                text = text,
                romanized = second.roma.orEmpty(),
                translated = second.translation.orEmpty(),
                // 分侧快照按行下标取值(与主行同一套:元数据身份版 + 标记识别版)。
                alignedRight = identityAlignedRight(companionIndex),
                alignedRightMarkers = markerAlignedRight(companionIndex),
                lineStartMs = LyricTimeOffset.displayMs(second.begin, offset),
                lineEndMs = LyricTimeOffset.displayMs(second.end, offset),
                words = words.orEmpty().shiftedByOffset(offset)
            )
        }
    }
    return null
}

/**
 * 当前行的和声/伴唱辅助文字行(Lyricon secondary/secondaryWords):独立于 [duetLineCandidate],
 * 走辅助文字车道;与主行同文的回声(去括号/空白后相同)不再重复显示。
 */
internal fun LyriconLyricProducer.harmonyLinesCandidate(): List<LyricDuetLine> {
    val offset = lyricTimeOffsetMs
    val source = navigator?.source ?: return emptyList()
    if (currentLineIndex !in source.indices) return emptyList()
    val activeLine = source[currentLineIndex]
    val activeText = activeLine.text.orEmpty()
    val line = activeLine.toBackgroundDuetLine(
        offsetMs = offset,
        alignedRight = identityAlignedRight(currentLineIndex),
        alignedRightMarkers = markerAlignedRight(currentLineIndex)
    ) ?: return emptyList()
    if (sameDuetLyricText(line.text, activeText)) return emptyList()
    return listOf(line)
}
