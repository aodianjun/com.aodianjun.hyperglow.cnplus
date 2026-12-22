package com.eza.hyperglow.producer

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import com.eza.hyperglow.AppLog
import com.eza.hyperglow.aod.AodRenderPreferences
import com.eza.hyperglow.customization.LyricTimeOffset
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs

/**
 * [LyricProducer] that reads lyrics injected by the LyricInfo Xposed module.
 *
 * LyricInfo hooks music apps to write a JSON payload into `MediaMetadata.extras.lyricInfo`.
 * Any app with notification access can read it. Payloads on this key follow one of three
 * dialects, all read leniently here: limczhh/LyricInfo (elrc/lrc plus optional
 * rawLyric/translation/roma lanes), the ColorOS Live Lyrics Bridge Provider v5 contract
 * (line `lyric` + word-level `rawLyric` + canonical `translationLyric` lane, see the
 * Providers repo PLAYER_INTEGRATION guide), or player-native Lite output
 * (QQ 音乐按行复用 songName 字段). This producer:
 * 1. Registers a [MediaSessionManager.OnActiveSessionsChangedListener] scoped to the app's
 *    [LyricInfoNotificationListener], which is how a third-party app reads other apps' sessions.
 * 2. Picks the active session whose `MediaMetadata` carries a `lyricInfo` extra; if none, falls
 *    back to any active media session so that playback metadata (title/artist/position) is still
 *    available when the lyric injection module is absent or when another producer (Lyricon) dies.
 * 3. Parses the payload lanes via [ElrcParser] and selects the active line by position:
 *    word-timed `rawLyric` wins over line `lyric`; translation resolves the lyricInfo alias
 *    family (translationLyric → translation → transLyric → Bridge 的 5 个扩展别名);
 *    translation/roma attach by nearest startMs within 120ms ([matchSupplementalLine]).
 * 4. Polls [MediaController.playbackState] for position and extrapolates while playing.
 *
 * Requires the user to grant notification access (ACTION_NOTIFICATION_LISTENER_SETTINGS).
 * Until a session is seen, [connection] stays [ProducerConnection.DISCONNECTED] and [state] stays
 * null, so the arbiter falls back automatically.
 *
 * Threading: session callbacks arrive on the main thread; the position poll runs on
 * [Dispatchers.Default]. [MutableStateFlow] is thread-safe.
 *
 * @param clock injectable monotonic clock (millis); defaults to [SystemClock.elapsedRealtime].
 *   Injected in unit tests so emissions run without Android's [SystemClock].
 */
class LyricInfoLyricProducer(
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : LyricProducer {

    override val id: LyricSource = LyricSource.LYRICINFO

    private val mutableConnection = MutableStateFlow(ProducerConnection.DISCONNECTED)
    override val connection: StateFlow<ProducerConnection> = mutableConnection.asStateFlow()

    private val mutableState = MutableStateFlow<LyricProducerState?>(null)
    override val state: StateFlow<LyricProducerState?> = mutableState.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var started = false
    private var contextRef: Context? = null
    private var manager: MediaSessionManager? = null

    // --- Ingress state, updated by session callbacks / position poll; read by emit(). ---
    @Volatile private var controller: MediaController? = null
    @Volatile private var timedLines: List<ElrcParser.TimedLine> = emptyList()
    @Volatile private var translationLines: List<ElrcParser.TimedLine> = emptyList()
    @Volatile private var romaLines: List<ElrcParser.TimedLine> = emptyList()
    @Volatile private var unsyncedLyrics: String? = null
    @Volatile private var title: String = ""
    @Volatile private var artist: String = ""
    @Volatile private var album: String = ""
    @Volatile private var durationMs: Long = 0L

    /**
     * 空 lyricInfo 首次出现的时刻(0 = 当前曲目还没见到 payload)。
     *
     * LyricInfo 63 起「识别到可信曲目身份就注入空 lyricInfo,歌词异步回来后刷新」,所以
     * payload 存在 ≠ 歌词为空。窗口内按「还没到」处理(见 [lyricPendingAt]),
     * 避免有歌词的曲目在慢网络下先闪纯音乐占位。换歌/会话丢失时清零。
     */
    @Volatile private var lyricInfoSeenAtMs: Long = 0L

    // --- Position extrapolation state ---
    @Volatile private var lastRealPositionMs: Long = 0L
    @Volatile private var lastRealPositionClockMs: Long = -1L
    @Volatile private var lastPlaybackSpeed: Float = 0f
    @Volatile private var isPlayingState: Boolean = false
    @Volatile private var currentPositionMs: Long = 0L
    /** True while currentPositionMs is being advanced by extrapolation (stale/frozen ps). */
    @Volatile private var extrapolating: Boolean = false

    /** 文档级「歌词时间偏移」(毫秒)缓存;正数延后、负数提前(见 LyricTimeOffsetPolicy)。 */
    @Volatile private var lyricTimeOffsetMs: Int = 0

    /** 跳转判定器(issue #68 #19):注入与外推同一时钟;换歌时 reset。 */
    private val seekDetector = LyricSeekDetector(clock)

    // Session/sequence for arbiter dedup (producerId:generation:sequence).
    // 会话回调(主线程)/位置轮询(Dispatchers.Default)/restart 可并发发射,编号必须原子递增
    // (见 ProducerEmitSequence);多字段快照一致性仍需单一发射上下文,本项只做编号原子性。
    private val emitSequence = ProducerEmitSequence()

    private val sessionListener = object : MediaSessionManager.OnActiveSessionsChangedListener {
        override fun onActiveSessionsChanged(sessions: List<MediaController>?) {
            refreshSessions(sessions.orEmpty())
        }
    }

    override fun start(context: Context) {
        if (started) {
            AppLog.i("LyricInfoLyricProducer", "start: already started (no-op)")
            return
        }
        started = true
        val ctx = context.applicationContext
        contextRef = ctx
        manager = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val component = ComponentName(ctx, LyricInfoNotificationListener::class.java)
        runCatching {
            manager?.addOnActiveSessionsChangedListener(sessionListener, component)
        }.onFailure {
            AppLog.w("LyricInfoLyricProducer", "addOnActiveSessionsChangedListener failed", it)
        }
        val sessions = runCatching { manager?.getActiveSessions(component) ?: emptyList() }
            .getOrDefault(emptyList())
        refreshSessions(sessions)
        scope.launch { positionLoop() }
        AppLog.i("LyricInfoLyricProducer", "start: done (sessions=${sessions.size})")
    }

    override fun stop() {
        if (!started) {
            AppLog.i("LyricInfoLyricProducer", "stop: not started (no-op)")
            return
        }
        started = false
        runCatching { manager?.removeOnActiveSessionsChangedListener(sessionListener) }
        controller?.unregisterCallback(controllerCallback)
        controller = null
        scope.cancel()
        mutableConnection.value = ProducerConnection.DISCONNECTED
        mutableState.value = null
        AppLog.i("LyricInfoLyricProducer", "stop: done")
    }

    /** 外部设置变更(文档保存/导入/重置)时刷新「歌词时间偏移」缓存。 */
    override fun onCustomizationChanged() {
        lyricTimeOffsetMs = loadLyricTimeOffsetMs(contextRef)
    }

    /**
     * 「视频/非音乐音频不显示歌词」开关(应用级偏好,见 [MediaSourcePolicy])。
     * 懒读:开关切换立即生效,不必等会话变化;偏好读取本身有缓存(见 AodRenderPreferences.read)。
     */
    private fun filterNonMusicSources(): Boolean =
        contextRef?.let { AodRenderPreferences.read(it).filterNonMusicSources } ?: true

    /**
     * 「重启歌词源」:重新注册 MediaSession 会话监听,并重新挑选活动会话、重建其回调,
     * 用于跨应用歌词注入链路(会话回调)卡死时恢复。
     */
    override fun restart() {
        if (!started) {
            AppLog.i("LyricInfoLyricProducer", "restart: not started (no-op)")
            return
        }
        scope.launch {
            val ctx = contextRef ?: return@launch
            // 契约要求 restart() 不向调用方抛异常:会话注册/注销与 MediaController 回调都跨
            // 系统服务,MediaController 可能随会话销毁而抛 IllegalStateException;整段兜底,
            // 避免异常逃出协程(Dispatchers.Default 上未捕获即应用进程崩溃)。
            runCatching {
                val component = ComponentName(ctx, LyricInfoNotificationListener::class.java)
                runCatching { manager?.removeOnActiveSessionsChangedListener(sessionListener) }
                runCatching { manager?.addOnActiveSessionsChangedListener(sessionListener, component) }
                runCatching { controller?.unregisterCallback(controllerCallback) }
                controller = null
                val sessions = runCatching { manager?.getActiveSessions(component) ?: emptyList() }
                    .getOrDefault(emptyList())
                AppLog.i("LyricInfoLyricProducer", "restart: re-registered (sessions=${sessions.size})")
                refreshSessions(sessions)
            }.onFailure { AppLog.w("LyricInfoLyricProducer", "restart: rebuild failed", it) }
        }
    }

    /**
     * Called by [LyricInfoNotificationListener] once the user grants notification access and the
     * listener connects. Re-queries active sessions (which are now visible cross-app) and, if a
     * session with `lyricInfo` is present, switches to it immediately.
     */
    fun onListenerConnected() {
        if (!started) return
        val ctx = contextRef ?: return
        val component = ComponentName(ctx, LyricInfoNotificationListener::class.java)
        val sessions = runCatching { manager?.getActiveSessions(component) ?: emptyList() }
            .getOrDefault(emptyList())
        AppLog.i("LyricInfoLyricProducer", "onListenerConnected: sessions=${sessions.size}")
        refreshSessions(sessions)
    }

    private fun refreshSessions(sessions: List<MediaController>) {
        val filterNonMusic = filterNonMusicSources()
        val picked = pickMediaSession(sessions, filterNonMusic)
        if (picked == null && sessions.isNotEmpty() && filterNonMusic) {
            val dropped = sessions.filterNot { isLyricEligibleSource(it, filterNonMusic) }
            if (dropped.isNotEmpty()) {
                // 真机实证:网易云停止后,「任意在播会话」兜底会把抖音/哔哩哔哩的视频会话
                // 当歌曲上屏。这里留痕,便于现场判定是「无会话」还是「会话被非音乐过滤」。
                AppLog.i(
                    "LyricInfoLyricProducer",
                    "sessions filtered as non-music: " +
                        dropped.joinToString { it.packageName.orEmpty() }
                )
            }
        }
        if (picked == null) {
            if (controller != null) {
                controller?.unregisterCallback(controllerCallback)
                controller = null
                timedLines = emptyList()
                translationLines = emptyList()
                romaLines = emptyList()
                lyricInfoSeenAtMs = 0L
                mutableState.value = null
            }
            if (mutableConnection.value != ProducerConnection.DISCONNECTED) {
                AppLog.i("LyricInfoLyricProducer", "no active media session -> DISCONNECTED")
                mutableConnection.value = ProducerConnection.DISCONNECTED
            }
            return
        }
        val hasLyrics = picked.metadata?.getString(LYRIC_INFO_KEY) != null
        if (controller !== picked) {
            controller?.unregisterCallback(controllerCallback)
            controller = picked
            picked.registerCallback(controllerCallback)
        }
        if (mutableConnection.value != ProducerConnection.CONNECTED) {
            AppLog.i(
                "LyricInfoLyricProducer",
                "active media session -> CONNECTED (lyrics=${hasLyrics})"
            )
            mutableConnection.value = ProducerConnection.CONNECTED
        }
        updateFromController(picked)
    }

    private fun updateFromController(c: MediaController) {
        val meta = c.metadata ?: return
        val lyricInfo = meta.getString(LYRIC_INFO_KEY)
        val payload = lyricInfo?.let(::parseLyricInfoPayload)
        // Derive title/artist from lyric payload when available, otherwise read from MediaMetadata
        // so a session without LyricInfo injection still surfaces track metadata.
        // 精简版(Lite)原生逐行 payload 例外:songName 携带当前歌词行、artist 是
        // "歌名 - 歌手"复合串(ColorOS 锁屏岛原生协议按行复用字段),不能当曲目元数据——
        // 否则歌曲信息带上歌词,且 songName 每行都变会误触发 song changed 重置外推状态。
        // 检测到该格式时改用系统 MediaMetadata 的干净 title/artist。
        val metaTitle = meta.getString(android.media.MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val metaArtist = meta.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val nativePerLine = isNativePerLinePayload(payload, metaTitle)
        val newTitle = if (nativePerLine && metaTitle.isNotBlank()) metaTitle
            else payload?.songName?.takeIf { it.isNotBlank() } ?: metaTitle
        val newArtist = if (nativePerLine && metaArtist.isNotBlank()) metaArtist
            else payload?.artist?.takeIf { it.isNotBlank() } ?: metaArtist
        val newAlbum = payload?.album?.takeIf { it.isNotBlank() }
            ?: meta.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        // 换歌判定走曲目身份模糊匹配(issue #68 #15):标题尾缀/译名/feat 写法变化
        // 不再误判切歌;一侧标题为空白时回退为"变化"。见 TrackIdentity.isSameTrackIdentity。
        if (!isSameTrackIdentity(title, artist, newTitle, newArtist)) {
            emitSequence.nextGeneration()
            // 旧歌的「空 payload 待补」窗口不得带进新歌。
            lyricInfoSeenAtMs = 0L
            // 旧歌的外推/容差状态不得带进新歌:换歌后第一条真实位置无条件接受。
            extrapolating = false
            // 旧歌的位置基线同样作废:新歌首次推送只建基线,不判跳转。
            seekDetector.reset()
            AppLog.i(
                "LyricInfoLyricProducer",
                "song changed: title=$newTitle artist=$newArtist"
            )
        }
        title = newTitle
        artist = newArtist
        album = newAlbum
        durationMs = meta.getLong(MEDIA_METADATA_KEY_DURATION).coerceAtLeast(0L)
        // 「空 payload 待补」计时起点:同一曲目只记第一次(后续刷新不重置,否则歌词一直
        // 迟到时窗口会被无限延长);换歌分支已清零。
        if (lyricInfo != null && lyricInfoSeenAtMs == 0L) lyricInfoSeenAtMs = clock()
        timedLines = resolveLyricInfoTimedLines(payload).let { parsed ->
            // 开头元数据清理(issue #68 #4):版权/制作明细/标题歌手头,仅前 32 行且 ≤30s。
            val filtered = LyricOpeningFilter.filterOpeningMetadata(parsed)
            // 行时间戳词级对齐(issue #68 #18):行 start/end 锚到首词/末词;单词全零回填。
            // 必须在重叠仲裁之前——重叠判定要基于最终时间轴。
            val normalized = LyricTimelineSanitizer.resetLineTimestampsFromWords(filtered)
            // 词锚定可能打乱时间序(词时序与行时序交叉的脏源):先稳定排序,
            // 重叠仲裁与 activeLineAt 的"升序+break"前提才成立。
            val ordered = LyricTimelineSanitizer.sortedByTimeline(normalized)
            // 非刻意行间重叠截断(issue #68 #17):≥500ms 或(>100ms 且 >下一行时长 10%)
            // 判有意保留;其余截断到下一行 start,防多行同亮/高亮跳动。
            val sanitized = LyricTimelineSanitizer.sanitizeUnintentionalOverlaps(ordered)
            val reAnchored = filtered.zip(normalized)
                .count { (a, b) -> a.startMs != b.startMs || a.endMs != b.endMs }
            val truncated = ordered.zip(sanitized)
                .count { (a, b) -> a.endMs != b.endMs }
            if (filtered.size != parsed.size || reAnchored > 0 || truncated > 0) {
                AppLog.i(
                    "LyricInfoLyricProducer",
                    "timeline normalized: opening=${parsed.size - filtered.size}" +
                        " reAnchored=$reAnchored truncated=$truncated for '$title'"
                )
            }
            sanitized
        }
        // 翻译 lane 优先级:Bridge 规范 translationLyric → 完整版 translation → 精简版 transLyric。
        translationLines = resolveLyricInfoTranslationLines(payload)
        romaLines = ElrcParser.parse(payload?.roma.orEmpty())
        // 标准 MediaSession 歌词键 fallback:payload 缺失或不含时间轴时,读标准
        // METADATA_KEY_LYRICS(纯文本)作为非同步歌词源,进入 UNSYNCED 展示/keepalive 路径。
        unsyncedLyrics = resolveUnsyncedLyricFallback(
            hasTimedLines = timedLines.isNotEmpty(),
            metadataLyrics = meta.getString(METADATA_KEY_LYRICS)
        )
        val ps = c.playbackState
        if (ps != null) {
            applyPlaybackState(ps)
        }
        emit()
    }

    private fun applyPlaybackState(ps: PlaybackState) {
        val now = clock()
        // MIUI 息屏冻结播放器进程后，playbackState 非 null 但 position 卡在冻结时刻
        //（lastPositionUpdateTime 不再推进）。继续采用 ps.position 会把外推位置每 250ms
        // 拉回旧值，歌词永远停在最后一句。检测到 stale 改为按播放速率外推。
        val updateTime = ps.lastPositionUpdateTime
        if (updateTime > 0L && now - updateTime > STALE_POSITION_MS &&
            lastPlaybackSpeed > 0f && lastRealPositionClockMs >= 0L
        ) {
            currentPositionMs =
                lastRealPositionMs + ((now - lastRealPositionClockMs) * lastPlaybackSpeed).toLong()
            extrapolating = true
            return
        }
        // Stale→恢复（抬起手机、切通道回退）时，MediaSession position 可能短暂落后于
        // 外推值（共享内存/回调延迟）。Lyricon 通道的 monotonicResume 在 1..300ms 容差内
        // 保持外推值以避免行回退闪烁；本通道此前无条件接受 ps.position，抬起解冻时行
        // 会回跳几秒。对齐同样的容差保护。
        //
        // 外推期恢复真实推送时重建跳转判定基线(issue #68 #19 修复):合成外推期间
        // 无真实位置推送,冻结时长会让下一次真实推送的 mediaDelta 携带整段停滞而
        // wallDelta 被 800ms 信任上限钳住,必然误报 seek。页面恢复属"本质连续"场景,
        // 按 AMLL 语义不由判定器代判——首推只建基线。
        if (extrapolating) {
            seekDetector.reset()
        }
        val monotonicResume = isMonotonicExtrapolationResume(
            wasExtrapolating = extrapolating,
            extrapolatedPositionMs = currentPositionMs,
            realPositionMs = ps.position
        )
        if (monotonicResume) {
            // 保持单调外推值，把外推时钟重新锚定到它。
            lastRealPositionMs = currentPositionMs
        } else {
            // 跳转判定(issue #68 #19):把"这次位置变化是否为真 seek"从隐式启发改为
            // 显式判定器并落日志,真机可区分"用户拖进度条"与"源位置抖动"。
            // 本通道行为不变——接受真实位置即 snap 选中行;判定结果为逐行源(#75)
            // 复用与后续"seek 免追赶动画"策略提供统一出口。
            val playing = ps.state == PlaybackState.STATE_PLAYING
            if (seekDetector.detect(ps.position, playing)) {
                AppLog.i(
                    "LyricInfoLyricProducer",
                    "seek detected: position=${ps.position} playing=$playing"
                )
                // 跨源 seek 转发:其他生产者的独立位置源可能整段冻结/漏发 onSeekTo
                // (2026-09-28 真机实测拖动进度条后歌词 14s 不跟手),先观测到的一方
                // 把权威位置递过去立即跟手(见 LyricProducers.notifyExternalSeek)。
                LyricProducers.notifyExternalSeek(LyricSource.LYRICINFO, ps.position)
            }
            lastRealPositionMs = ps.position
            currentPositionMs = ps.position
        }
        lastRealPositionClockMs = now
        lastPlaybackSpeed = ps.playbackSpeed
        isPlayingState = ps.state == PlaybackState.STATE_PLAYING
        extrapolating = false
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: android.media.MediaMetadata?) {
            controller?.let(::updateFromController)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (state != null) applyPlaybackState(state)
            emit()
        }
    }

    private suspend fun positionLoop() {
        while (scope.isActive) {
            val c = controller
            val now = clock()
            if (c != null) {
                val ps = c.playbackState
                if (ps != null) {
                    applyPlaybackState(ps)
                } else if (lastPlaybackSpeed > 0f && lastRealPositionClockMs >= 0L) {
                    // No fresh playback state: extrapolate from the last real position.
                    currentPositionMs =
                        lastRealPositionMs + ((now - lastRealPositionClockMs) * lastPlaybackSpeed).toLong()
                    extrapolating = true
                }
                emit()
            }
            delay(POSITION_POLL_MS)
        }
    }

    /**
     * Build and emit a [LyricProducerState] from the current ingress fields: select the active
     * line for [currentPositionMs], rebuild the per-word cache only when the line changes.
     */
    private fun emit() {
        val c = controller ?: run { mutableState.value = null; return }
        // timedLines/translationLines/romaLines 是 @Volatile 多线程写入的不可变列表引用。
        // 一次 emit 必须固定在同一个快照上：中途 metadata 更新换掉行表会让 windows 与
        // eligible(index) 的 timedLines[index] 指向不同长度（IndexOutOfBoundsException），
        // 也可能让 active 脱离当前行表。
        val lines = timedLines
        if (lines.isEmpty()) {
            // Connected session but no parseable lyrics yet: emit track-level state,
            // falling back to standard MediaSession lyrics (UNSYNCED) when present.
            emitTrack(null, unsyncedLyrics)
            return
        }
        val translations = translationLines
        val romas = romaLines
        // 最后一句歌词唱完后（position 越过其 end，歌曲进入尾奏/纯器乐段落），清空活动行
        // 让投影显示 🎶 占位。activeLineAt 返回「最后一条 start <= pos」的行，不检查 end，
        // 这里显式兜住结尾，避免最后一句在尾奏期间长期滞留。
        // 「歌词时间偏移」:选行与发射坐标走显示时间轴(播放位置 − 偏移);外推/seek 判定
        // 等机制层保持原始坐标(currentPositionMs),跨源 seek 转发的仍是原始位置。
        val displayPos = LyricTimeOffset.displayPositionMs(currentPositionMs, lyricTimeOffsetMs)
        val active = activeLinePastEndOrNull(lines, displayPos)
        val translationText = active
            ?.let { matchSupplementalLine(it, lines, translations)?.text }
            .orEmpty()
        val romanizedText = active
            ?.let { matchSupplementalLine(it, lines, romas)?.text }
            .orEmpty()
        val words = active?.words?.takeIf { it.isNotEmpty() }?.shiftedByOffset(lyricTimeOffsetMs)
        // 有 timedLines 就说明整首是行级/词级歌词;尾奏清行(active==null)只是此刻无活动行,
        // 不能报 NONE(投影层会把 NONE 当「真无歌词/纯音乐」,在尾奏里闪纯音乐占位)。
        val lyricKind = when {
            words != null -> LyricKind.SYLLABLE
            lines.isNotEmpty() -> LyricKind.LINE
            else -> LyricKind.NONE
        }
        val nextTimedLine = lines
            .firstOrNull { it.startMs > currentPositionMs }
        val nextLine = nextTimedLine?.text.orEmpty()
        // 下一行的辅助文字 lane(与主行同一 ±120ms 最近行匹配,见 matchSupplementalLine)。
        val nextLineRomanized = nextTimedLine
            ?.let { matchSupplementalLine(it, lines, romas)?.text }
            .orEmpty()
        val nextLineTranslated = nextTimedLine
            ?.let { matchSupplementalLine(it, lines, translations)?.text }
            .orEmpty()
        // 多行栈「未唱几行」:从下一行起连续取非空行(上限与 wire 一致)。
        val upcomingLines = run {
            val start = lines.indexOf(nextTimedLine)
            if (start < 0) emptyList() else buildList {
                var index = start
                while (index < lines.size && size < com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX) {
                    val text = lines[index].text
                    if (text.isNotBlank()) add(text)
                    index++
                }
            }
        }
        // nextLine 的选取比较保持原始坐标(与 Lyricon 路径同语义);仅发射值换算到显示时间轴。
        val nextLineStartMs = lines
            .asSequence()
            .map { it.startMs }
            .filter { it > currentPositionMs }
            .minOrNull()
            ?.let { LyricTimeOffset.displayMs(it, lyricTimeOffsetMs) }
        // 对唱并发行候选(见 [selectDuetLineIndex]):timedLines 全部行参与时间窗重叠判定;
        // 翻译/roma lane 与活动行同一匹配规则(±120ms 最近行,见 matchSupplementalLine)。
        val duetLine = run {
            val primaryIndex = active?.let { a -> lines.indexOf(a) } ?: -1
            val companionIndex = if (primaryIndex < 0) {
                -1
            } else {
                selectDuetLineIndex(
                    lines.map { DuetLineWindow(it.startMs, it.endMs, false) },
                    primaryIndex,
                    displayPos
                ) { index ->
                    !sameDuetLyricText(lines[index].text, active?.text.orEmpty())
                }
            }
            lines.getOrNull(companionIndex)?.let { second ->
                LyricDuetLine(
                    text = second.text,
                    romanized = matchSupplementalLine(second, lines, romas)?.text.orEmpty(),
                    translated = matchSupplementalLine(second, lines, translations)?.text.orEmpty(),
                    alignedRight = false,
                    lineStartMs = LyricTimeOffset.displayMs(second.startMs, lyricTimeOffsetMs),
                    lineEndMs = LyricTimeOffset.displayMs(second.endMs, lyricTimeOffsetMs),
                    words = second.words.orEmpty().shiftedByOffset(lyricTimeOffsetMs)
                )
            }
        }
        val now = clock()
        val sequence = emitSequence.nextSequence()
        mutableState.value = LyricProducerState(
            producerId = PRODUCER_ID,
            generation = emitSequence.generation,
            sequence = sequence,
            status = "ready",
            trackUri = "lyricinfo:$title",
            title = title,
            artist = artist,
            album = album,
            imageId = "",
            line = active?.text.orEmpty(),
            romanizedLine = romanizedText,
            translatedLine = translationText,
            lineIndex = active?.let { a -> lines.indexOf(a) } ?: -1,
            positionMs = displayPos,
            durationMs = durationMs,
            sampledAtElapsedMs = now,
            speed = if (isPlayingState) lastPlaybackSpeed else 0f,
            playing = isPlayingState,
            receivedAtElapsedMs = now,
            words = words,
            renderModes = defaultRenderModes(),
            lyricKind = lyricKind,
            alignedRight = false,
            lineStartMs = active?.startMs?.let { LyricTimeOffset.displayMs(it, lyricTimeOffsetMs) } ?: 0L,
            lineEndMs = active?.endMs?.let { LyricTimeOffset.displayMs(it, lyricTimeOffsetMs) } ?: 0L,
            ruby = emptyList(),
            layoutGroups = emptyList(),
            hasTimedLyrics = lines.any { it.endMs > it.startMs },
            nextLineStartMs = nextLineStartMs,
            nextLine = nextLine,
            nextLineRomanized = nextLineRomanized,
            nextLineTranslated = nextLineTranslated,
            upcomingLines = upcomingLines,
            duetLine = duetLine
        )
    }

    /**
     * 整首歌快照：timedLines（LRC/elrc 解析结果）+ translation/roma lane 按 startMs 对齐，
     * 与 emit() 的活动行翻译匹配同一规则。纯文本歌词（timedLines 空）返回 null，自然不进
     * 插件链。实现是纯读 + 一次映射，管线只在新会话首次进入插件链时调用。
     */
    override fun fullSongSnapshot(): LyricSongSnapshot? {
        val lines = timedLines
        if (lines.isEmpty()) return null
        return LyricSongSnapshot(
            producerId = PRODUCER_ID,
            generation = emitSequence.generation,
            trackUri = "lyricinfo:$title",
            durationMs = durationMs,
            rows = lines.map { line ->
                LyricSongRow(
                    startMs = line.startMs,
                    endMs = line.endMs,
                    text = line.text,
                    // 翻译/roma 对齐与 emit() 同规则(issue #75 评审修复):±120ms 最近行,
                    // 精确相等会丢掉发布误差几十毫秒的翻译 lane。
                    translation = matchSupplementalLine(line, lines, translationLines)?.text.orEmpty(),
                    roma = matchSupplementalLine(line, lines, romaLines)?.text.orEmpty(),
                    words = line.words?.takeIf { it.isNotEmpty() }
                )
            }
        )
    }

    private fun emitTrack(active: ElrcParser.TimedLine?, unsyncedLyrics: String? = null) {
        val now = clock()
        val sequence = emitSequence.nextSequence()
        mutableState.value = LyricProducerState(
            producerId = PRODUCER_ID,
            generation = emitSequence.generation,
            sequence = sequence,
            status = "ready",
            trackUri = "lyricinfo:$title",
            title = title,
            artist = artist,
            album = album,
            imageId = "",
            // UNSYNCED 行不参与逐行渲染(AodStateProjector 显示 🎶 占位),携带受 bounds
            // 限制的原文仅供诊断 evidence 与未来非同步展示使用。
            line = if (unsyncedLyrics != null) unsyncedLyrics else active?.text.orEmpty(),
            romanizedLine = "",
            translatedLine = "",
            lineIndex = -1,
            positionMs = currentPositionMs,
            durationMs = durationMs,
            sampledAtElapsedMs = now,
            speed = if (isPlayingState) lastPlaybackSpeed else 0f,
            playing = isPlayingState,
            receivedAtElapsedMs = now,
            words = null,
            renderModes = defaultRenderModes(),
            lyricKind = if (unsyncedLyrics != null) LyricKind.UNSYNCED else LyricKind.NONE,
            // 有 lyricInfo payload 但还没解析出任何行:窗口内按「歌词在途」处理,
            // 不让纯音乐空行兜底接管(LyricInfo 63 会先注入空 payload 再异步补歌词)。
            lyricPending = unsyncedLyrics == null && lyricPendingAt(lyricInfoSeenAtMs, clock()),
            alignedRight = false,
            lineStartMs = 0L,
            lineEndMs = 0L,
            ruby = emptyList(),
            layoutGroups = emptyList(),
            hasTimedLyrics = false,
            nextLineStartMs = null,
            nextLine = ""
        )
    }

    companion object {
        private const val PRODUCER_ID = "lyricinfo"
        internal const val LYRIC_INFO_KEY = "lyricInfo"
        private const val MEDIA_METADATA_KEY_DURATION = "android.media.metadata.DURATION"
        private const val METADATA_KEY_LYRICS = "android.media.metadata.LYRICS"
        private const val POSITION_POLL_MS = 250L
        /** PlaybackState position 多久未更新视为 stale（播放器进程被冻结）。 */
        private const val STALE_POSITION_MS = 2_000L

        /** Default render modes when customization is unavailable; matches the other producers. */
        private fun defaultRenderModes() = ProducerRenderModes(
            weight = "Medium",
            textSize = "normal",
            textSizeCustom = 100,
            secondary = "Main only",
            // 兜底值必须过得了 aod/AodRenderPreferences.normalizeAodAnimation（只放行
            // Minimal / BetterLyrics，其余回落 Gradient）：历史遗留的 "Karaoke fill" 会被
            // 静默改写成 Gradient，是个纯误导的默认值。
            animation = "Gradient",
            glow = "Off",
            lineSyncFill = "Top to bottom",
            overflow = "Wrap",
            transition = "Fade up",
            font = "spotify"
        )
    }
}

/**
 * Stale→恢复（抬起手机、通道回退）时是否保持单调外推值:真实位置仅小幅落后(容差内)
 * 视为共享内存/回调延迟,保持外推值避免行回退闪烁;大幅落后(seek/换歌/真回退)按真实
 * 位置处理。与 Lyricon 通道的 monotonicResume 同一容差语义。
 */
/**
 * Select the session this producer should follow. Prefer one that carries the `lyricInfo` extra
 * (injected lyrics); if none exists, fall back to any active media session so playback metadata
 * and MediaSession position are still available when the lyric injection module is absent or when
 * another producer (Lyricon) dies — the recovery path for issue #5.
 *
 * [filterNonMusicSources] 为 true 时先剔除可证实的非音乐会话(视频应用包名 / 显式 MOVIE 等
 * 内容类型,见 [MediaSourcePolicy])：视频播放不得触发歌词显示。兜底路径本身保持不变 ——
 * 音乐应用没有注入歌词时仍可被选中;全部会话都被判定为非音乐时等同于「无会话」,
 * 让仲裁器回退或进入空闲。
 */
internal fun pickMediaSession(
    sessions: List<MediaController>,
    filterNonMusicSources: Boolean = true
): MediaController? {
    val eligible = sessions.filter { isLyricEligibleSource(it, filterNonMusicSources) }
    return eligible.firstOrNull { it.metadata?.getString(LyricInfoLyricProducer.LYRIC_INFO_KEY) != null }
        ?: eligible.firstOrNull()
}

/**
 * 该会话的来源是否允许进入歌词链。内容类型经 `MediaController.playbackInfo` 读取会话声明的
 * `AudioAttributes`(公开 API);读取失败按未声明处理(fail-open,见 [MediaSourcePolicy])。
 */
internal fun isLyricEligibleSource(
    controller: MediaController,
    filterNonMusicSources: Boolean
): Boolean = MediaSourcePolicy.isLyricEligible(
    packageName = controller.packageName,
    contentType = runCatching { controller.playbackInfo?.audioAttributes?.contentType }.getOrNull(),
    filterEnabled = filterNonMusicSources
)

/**
 * Select the active line for [positionMs]; returns null once the position has passed the latest
 * line end (lyrics finished, song is in its instrumental outro) so projection shows the 🎶
 * placeholder instead of leaving the last line stuck on screen until the song ends.
 *
 * 尾奏终点取**所有行**合法 end(end > begin)的最大值,而不是按 begin 排序的最后一行:对唱
 * 重叠歌词里靠前的一行可能比最后一行结束得更晚,只看最后一行会在它还在唱时提前清行
 * (上游 HyperLyric 7.9 fdeb94f)。没有任何合法 end 时退回最后一行的 end,保持旧行为。
 */
internal fun activeLinePastEndOrNull(
    lines: List<ElrcParser.TimedLine>,
    positionMs: Long
): ElrcParser.TimedLine? {
    val active = ElrcParser.activeLineAt(lines, positionMs) ?: return null
    var latestEndMs = Long.MIN_VALUE
    for (line in lines) {
        if (line.endMs > line.startMs && line.endMs > latestEndMs) latestEndMs = line.endMs
    }
    if (latestEndMs == Long.MIN_VALUE) {
        // 异常数据(全部行 end 无效):沿用旧判据 —— 最后一行 end。
        latestEndMs = lines.lastOrNull()?.endMs ?: return active
    }
    if (positionMs >= latestEndMs) return null
    // 选中的行已唱完、但更早开始的一行仍覆盖当前时刻(对唱重叠):返回仍在唱的那一行,
    // 而不是已经结束的最后一行。普通间奏没有任何行覆盖,仍返回上一句(保持旧语义)。
    if (positionMs >= active.endMs) {
        for (i in lines.indices.reversed()) {
            val line = lines[i]
            if (line.startMs <= positionMs && positionMs < line.endMs && line.endMs > line.startMs) {
                return line
            }
        }
    }
    return active
}

internal fun isMonotonicExtrapolationResume(
    wasExtrapolating: Boolean,
    extrapolatedPositionMs: Long,
    realPositionMs: Long,
    toleranceMs: Long = 300L
): Boolean = wasExtrapolating &&
    (extrapolatedPositionMs - realPositionMs) in 1..toleranceMs

/**
 * JSON shape written into `MediaMetadata.extras.lyricInfo`.
 *
 * 三个来源方言的宽松提取,未知键忽略(rawLyric/roma 为 limczhh/LyricInfo 完整版与
 * Bridge Provider v5 共有语义:rawLyric 是原文逐字增强,翻译/罗马音是独立 lane):
 * - limczhh/LyricInfo 完整版:songName/artist/album/songId/lyric/format/translation,
 *   可选 rawLyric(逐字增强)/roma(罗马音),可选字段仅在有效非空时写入。
 * - 精简版(Lite)是播放器原生输出,字段集随播放器而变(QQ 音乐用 transLyric 携带翻译,
 *   还有 noLyric/lyricType/txtlyric 等),且 songId 等可能是数字类型。
 * - ColorOS Live Lyrics Bridge Provider v5(PLAYER_INTEGRATION 契约):相同 lyric/
 *   rawLyric 语义之上,规范翻译字段为 translationLyric,另带 trackKey/
 *   sessionGeneration 等诊断字段;扩展字段只在携带时间标签时发布。
 */
internal data class LyricInfoPayload(
    val songName: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val songId: String? = null,
    val lyric: String? = null,
    val format: String? = null,
    val translation: String? = null,
    val transLyric: String? = null,
    val rawLyric: String? = null,
    val translationLyric: String? = null,
    val translatedLyric: String? = null,
    val translateLyric: String? = null,
    val lyricTranslation: String? = null,
    val translationLrc: String? = null,
    val transLrc: String? = null,
    val roma: String? = null
)

/** lyricInfo JSON 解析器:宽松提取,未知键忽略。 */
private val lyricInfoJson = Json { ignoreUnknownKeys = true }

/**
 * 宽松解析 lyricInfo JSON:字段缺失/类型不匹配(数字、boolean)一律降级为 null,
 * 绝不因原生变体格式差异丢掉整个 payload(歌词是最关键字段)。
 */
internal fun parseLyricInfoPayload(raw: String): LyricInfoPayload? = runCatching {
    val obj = lyricInfoJson.parseToJsonElement(raw) as? JsonObject ?: return null
    // 字符串/数字/boolean 原始值都按文本接受(精简版 songId 可能是数字);
    // null 字面量(JsonNull)与对象/数组降级为 null。
    fun text(key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    LyricInfoPayload(
        songName = text("songName"),
        artist = text("artist"),
        album = text("album"),
        songId = text("songId"),
        lyric = text("lyric"),
        format = text("format"),
        translation = text("translation"),
        transLyric = text("transLyric"),
        rawLyric = text("rawLyric"),
        translationLyric = text("translationLyric"),
        translatedLyric = text("translatedLyric"),
        translateLyric = text("translateLyric"),
        lyricTranslation = text("lyricTranslation"),
        translationLrc = text("translationLrc"),
        transLrc = text("transLrc"),
        roma = text("roma")
    )
}.onFailure {
    AppLog.w("LyricInfoLyricProducer", "decode lyricInfo failed", it)
}.getOrNull()

/**
 * 判断是否为精简版(Lite)原生逐行 lyricInfo payload(纯函数,可单测)。
 *
 * 原生格式(ColorOS 锁屏岛协议)按行更新 MediaMetadata 并复用字段:songName 携带
 * 当前歌词行,artist 是"歌名 - 歌手"复合串(实测 logcat 证据)。两个信号任一命中
 * 即判定,命中后调用方应改用系统 MediaMetadata 的干净 title/artist:
 * 1. songName 与 lyric 解析出的唯一一行文本一致(songName 即当前歌词行);
 * 2. artist 包含系统 MediaMetadata 的干净歌名(复合串组成部分)。
 * 完整版 payload(artist 为纯歌手名、lyric 为整首多行)不会命中任一信号。
 */
internal fun isNativePerLinePayload(
    payload: LyricInfoPayload?,
    metadataTitle: String
): Boolean {
    if (payload == null) return false
    val lyricLines = ElrcParser.parse(payload.lyric.orEmpty())
    if (lyricLines.size == 1 && payload.songName == lyricLines[0].text) return true
    if (metadataTitle.isNotBlank() && payload.artist.orEmpty().contains(metadataTitle)) return true
    return false
}

/**
 * Resolve the lyric lane for a lyricInfo payload (pure function, unit-testable).
 *
 * 优先级与 ColorOS Live Lyrics Bridge 的 LyricInfoContract 语义对齐:
 * - rawLyric 含逐字标签时整体作为歌词源(逐字 lane 由同一歌词模型生成,行时间齐备);
 * - lyric 有时间轴时用 lyric(完整版与精简版都在这里);
 * - lyric 不可解析而 rawLyric 可解析(raw-only payload)时回退到 rawLyric,Bridge 同样接受
 *   该形态(LyricInfoContract.parse 的 display fallback)。
 */
internal fun resolveLyricInfoTimedLines(payload: LyricInfoPayload?): List<ElrcParser.TimedLine> {
    val rawParsed = ElrcParser.parse(payload?.rawLyric.orEmpty())
    if (rawParsed.any { !it.words.isNullOrEmpty() }) return rawParsed
    val lineParsed = ElrcParser.parse(payload?.lyric.orEmpty())
    return if (lineParsed.isEmpty() && rawParsed.isNotEmpty()) rawParsed else lineParsed
}

/**
 * 翻译 lane 优先级:Bridge 规范 translationLyric → limczhh 完整版 translation →
 * QQ 精简版 transLyric → Bridge LyricInfoContract 的其余 5 个别名键
 * (translatedLyric/translateLyric/lyricTranslation/translationLrc/transLrc,issue #68)。
 * 八条 lane 格式同为逐行 LRC,ElrcParser 统一解析;别名命中时 require 可解析出时间行
 * (不可解析自然产出空列表,与旧行为一致)。
 */
internal fun resolveLyricInfoTranslationLines(
    payload: LyricInfoPayload?
): List<ElrcParser.TimedLine> = ElrcParser.parse(
    payload?.translationLyric?.takeIf { it.isNotBlank() }
        ?: payload?.translation?.takeIf { it.isNotBlank() }
        ?: payload?.transLyric?.takeIf { it.isNotBlank() }
        ?: payload?.translatedLyric?.takeIf { it.isNotBlank() }
        ?: payload?.translateLyric?.takeIf { it.isNotBlank() }
        ?: payload?.lyricTranslation?.takeIf { it.isNotBlank() }
        ?: payload?.translationLrc?.takeIf { it.isNotBlank() }
        ?: payload?.transLrc.orEmpty()
)

/**
 * 翻译/罗马音 lane 与主行的对齐窗口(与 Bridge SupplementalTranslationPolicy 的
 * SUPPLEMENTAL_MATCH_WINDOW_MS 一致):源与翻译行的发布误差常有几十毫秒,
 * 旧实现的 startMs 精确相等会把这些行静默丢掉。
 */
internal const val SUPPLEMENTAL_MATCH_WINDOW_MS = 120L

/**
 * 在 [candidates] 中为 [primary] 选出应挂载的翻译/罗马音行(纯函数,可单测)。
 *
 * 匹配:窗口 ±[SUPPLEMENTAL_MATCH_WINDOW_MS] 内取 startMs 最近的候选。
 * 两道护栏防误挂(语义与 Bridge SupplementalTranslationPolicy 对齐):
 * 1. 最近主行:窗口内存在比 [primary] 严格更接近候选的其它主行 → 候选属于邻居,不挂;
 * 2. 重复文本:窗口内另一主行已渲染与候选相同的文本 → 候选是重复歌词而非翻译,不挂。
 */
internal fun matchSupplementalLine(
    primary: ElrcParser.TimedLine,
    primaryLines: List<ElrcParser.TimedLine>,
    candidates: List<ElrcParser.TimedLine>
): ElrcParser.TimedLine? {
    var best: ElrcParser.TimedLine? = null
    var bestDistance = Long.MAX_VALUE
    for (candidate in candidates) {
        val distance = abs(candidate.startMs - primary.startMs)
        if (distance <= SUPPLEMENTAL_MATCH_WINDOW_MS && distance < bestDistance) {
            best = candidate
            bestDistance = distance
        }
    }
    val matched = best ?: return null
    for (other in primaryLines) {
        if (other === primary) continue
        if (abs(other.startMs - matched.startMs) < bestDistance) return null
    }
    for (other in primaryLines) {
        if (other === primary) continue
        if (abs(other.startMs - primary.startMs) > SUPPLEMENTAL_MATCH_WINDOW_MS) continue
        if (other.text.trim() == matched.text.trim()) return null
    }
    return matched
}

/**
 * 标准 MediaSession 歌词键的截断上限:非同步歌词只用于诊断 evidence 与未来非同步展示,
 * 不参与逐行渲染,超长文本按字符截断(远小于 wire 快照 48 KiB 聚合上限)。
 */
internal const val UNSYNCED_LYRICS_MAX_CHARS = 4_096

/**
 * 标准 MediaSession 歌词键 fallback(纯函数,可单测)。
 *
 * 播放器把整段纯文本歌词写进标准 `android.media.metadata.LYRICS`(无逐行时间轴)时,
 * lyricInfo 通道不可用或不含时间轴,这里把该文本作为非同步歌词源返回:调用方据此以
 * `LyricKind.UNSYNCED` 发射状态,进入既有的 UNSYNCED 展示(🎶 占位 + 大元数据)与
 * keepAwakeUnsynced 保活语义。时间轴存在时返回 null(逐时歌词优先,不叠加)。
 */
internal fun resolveUnsyncedLyricFallback(
    hasTimedLines: Boolean,
    metadataLyrics: String?
): String? {
    if (hasTimedLines) return null
    val text = metadataLyrics?.takeIf { it.isNotBlank() } ?: return null
    return text.take(UNSYNCED_LYRICS_MAX_CHARS)
}

/**
 * 空 lyricInfo 的「待补」窗口(毫秒)。
 *
 * LyricInfo 63 起先注入空 payload、再异步刷新真实歌词。窗口必须覆盖「网络慢 + 首次解析」
 * 的常见上限,同时不能无限延长——纯音乐曲目的 payload 永远为空,超过窗口仍要交还给纯音乐
 * 识别,否则「纯音乐识别」开关对 LyricInfo 源失效。8s = 3s 纯音乐确认窗口 + 5s 网络余量。
 */
internal const val LYRIC_PENDING_WINDOW_MS = 8_000L

/**
 * 「歌词还没到」判定(纯函数,可单测)。
 *
 * @param seenAtMs 空 payload 首次出现的时刻;0 = 当前曲目从未见过 payload(旧版 LyricInfo
 *   或该源根本不可用),此时按历史语义立即允许纯音乐判定。
 * @param nowMs 当前时钟(elapsedRealtime 口径,与 seenAtMs 同源)。
 */
internal fun lyricPendingAt(seenAtMs: Long, nowMs: Long): Boolean =
    seenAtMs > 0L && nowMs - seenAtMs < LYRIC_PENDING_WINDOW_MS