package com.eza.hyperglow.producer

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.os.Build
import android.os.SystemClock
import com.eza.hyperglow.AppLog
import com.eza.hyperglow.aod.AodRenderPreferences
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.lyric.model.extensions.TimingNavigator
import io.github.proify.lyricon.subscriber.LyriconFactory
import io.github.proify.lyricon.subscriber.LyriconSubscriber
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * [LyricProducer] backed by the lyricon subscriber SDK.
 *
 * Position delivery: the SDK polls its `SharedMemory` position buffer internally at ~60 Hz and
 * delivers each distinct value via [ActivePlayerListener.onPositionChanged] on `Dispatchers.Default`.
 * There is no public `SharedMemory`/`ByteBuffer` accessor, so this producer does NOT poll memory
 * itself — it consumes `onPositionChanged` directly (per spec clause 6, the position IS sourced
 * from SharedMemory, just delivered via the SDK's callback).
 *
 * Active-line selection: uses the SDK's [TimingNavigator] (binary search + sequential cache)
 * over the normalized song lyrics. [RichLyricLine] implements `ILyricTiming`, so
 * `TimingNavigator<RichLyricLine>` finds the current line for a position in O(log n).
 *
 * Render modes: the lyricon `Song` carries no render-mode fields, so per spec clause 5 they are
 * sourced from [CustomizationRepository.loadCompiled] (the AOD [CompiledSurfaceProfile]).
 * Snapshot is cached and refreshed on song change — never read at 60 Hz.
 *
 * Contract (see `docs/LYRIC_PRODUCER_CONTRACT.md`):
 * - Requires API >= 27 (O_MR1). Below that, `LyriconFactory.createSubscriber` returns
 *   `EmptyLyriconSubscriber`, so this producer is a no-op (spec: API<27 → no-op).
 * - Requires lyricon's Xposed module active in SystemUI; its absence MUST NOT crash HyperGlow.
 *   Until connected, [connection] stays DISCONNECTED and [state] stays null, so the arbiter
 *   falls back to the Spicy producer automatically.
 * - The `spotify:track:` constraint is NOT imposed here (it stays in SpicyBridgeStateReducer);
 *   the track identity is a synthetic `lyricon:<songId|songName>`.
 *
 * Threading: all [ActivePlayerListener] callbacks arrive on Binder threads or `Dispatchers.Default`
 * (never main). [MutableStateFlow] is thread-safe, so emitting from any callback is safe.
 *
 * @param clock injectable monotonic clock (millis); defaults to [SystemClock.elapsedRealtime].
 *   Injected in unit tests so [emit] can run without Android's [SystemClock].
 */
internal data class MediaSessionPosition(
    val positionMs: Long,
    val lastUpdateElapsedMs: Long,
    val speed: Float
)

/** 陈旧冲刷样本的处置：采纳 / 进入观察 / 继续忽略（冲刷追赶中）。 */
internal enum class StaleFlushAction { HONOR, ARM, REJECT }

/**
 * 歌曲级时间轴缓存（随 `onSongChanged` 重建，position 热路径只读）。
 *
 * `emit()` 位于 SDK 的高频位置回调路径上：旧实现每次发射都会对整首行表做
 * `hasTimedLyrics`/下一行起点/下一行文本的全表扫描。这里把与位置无关的结论预计算一次，
 * 下一行由已排序的 [lineStarts] 二分得到。行表引用固定后不可变；`song` 身份用于防御
 * 切歌与位置回调之间的竞态（缓存与当前歌不匹配时调用方回退扫描）。
 */
internal class LyriconSongTimingCache(
    val song: Song,
    val lines: List<RichLyricLine>,
    val lineStarts: LongArray,
    val hasTimedLyrics: Boolean,
    val hasAnyWordTimings: Boolean
) {
    /** 第一条 `begin > positionMs` 的行下标；没有则 -1。行表按 begin 升序（SDK normalize）。 */
    fun firstLineIndexAfter(positionMs: Long): Int {
        var low = 0
        var high = lineStarts.size
        while (low < high) {
            val mid = (low + high).ushr(1)
            if (lineStarts[mid] <= positionMs) low = mid + 1 else high = mid
        }
        return if (low < lineStarts.size) low else -1
    }
}

internal fun buildLyriconSongTimingCache(song: Song): LyriconSongTimingCache {
    val lines = song.lyrics.orEmpty()
    val starts = LongArray(lines.size) { lines[it].begin }
    var hasTimedLyrics = false
    var hasAnyWordTimings = false
    for (line in lines) {
        if (line.end > line.begin) hasTimedLyrics = true
        if (!line.words.isNullOrEmpty()) hasAnyWordTimings = true
    }
    return LyriconSongTimingCache(song, lines, starts, hasTimedLyrics, hasAnyWordTimings)
}

/**
 * 陈旧冲刷判定（纯函数）。
 *
 * 场景 A（2026-10-24 实测）：外推中（写端沉默 ≥3s）送来落后 ~20s 的首值，随后 20ms 内
 * 把缓冲位置冲完回到当前——旧行为把它当真实回跳，歌词倒回 20s 再快进重放。
 *
 * 场景 B（2026-10-24 Lyricon 实测）：MediaSession 兜底刚把基准恢复到真实位置（如 181s），
 * 写端醒来送来冻结残留值（如 30s，落后 150s）——此刻 extrapolating=false 且沉默仅几十 ms，
 * 场景 A 的前置条件不成立，残留值把正确基准立刻冲掉，歌词掉回开头反复。因此：
 * 值落后最后真实基准 ≥[STALE_FLUSH_BEHIND_BASE_MS] 时无条件进入本判定。
 *
 * 判定链：
 * 1. 值不落后于最后真实基准 → 采纳（前进交给既有 monotonicResume/采信路径）。
 * 2. 落后幅度 < [STALE_FLUSH_BEHIND_BASE_MS] 且（未外推 或 沉默 <3s）→ 采纳
 *    （短暂停更的小幅落后由既有 300ms 容差处理；大幅落后才需要观察）。
 * 3. 首个进入判定的落后值 → 观察（忽略本拍，记下观察位）。
 * 4. 后续值较观察位一拍跨进 ≥[STALE_FLUSH_RACE_STEP_MS] → 缓冲冲刷在追赶，继续忽略，
 *    直到值追上「基准 − 容差」为止（期间基准可能被 MediaSession 兜底推进）。
 * 5. 后续值较观察位只小幅前进（正常 60Hz 节奏）→ 真 seek 的新基准，采纳（仅延迟一拍）。
 */
internal fun classifyStaleFlushSample(
    extrapolating: Boolean,
    realPosition: Long,
    lastRealBaseMs: Long,
    sinceRealMs: Long,
    pendingValueMs: Long
): StaleFlushAction {
    val farBehindBase = lastRealBaseMs - realPosition >=
        LyriconLyricProducer.STALE_FLUSH_BEHIND_BASE_MS
    val guardEngaged = extrapolating &&
        sinceRealMs >= LyriconLyricProducer.STALE_FLUSH_MIN_SILENCE_MS
    if (realPosition >= lastRealBaseMs) return StaleFlushAction.HONOR
    if (!farBehindBase && !guardEngaged) return StaleFlushAction.HONOR
    // 进入观察/冲刷判定后，追上「基准 − 容差」即视为写端恢复正常时间线。
    if (pendingValueMs != Long.MIN_VALUE &&
        realPosition >= lastRealBaseMs - LyriconLyricProducer.STALE_FLUSH_BEHIND_BASE_MS
    ) return StaleFlushAction.HONOR
    if (pendingValueMs == Long.MIN_VALUE) return StaleFlushAction.ARM
    return when {
        // 与观察位完全相同：写端仍冻结在该残留值上，继续按住显示。
        realPosition == pendingValueMs -> StaleFlushAction.REJECT
        // 一拍跨进 ≥1.5s：缓冲冲刷在追赶，继续忽略。
        realPosition - pendingValueMs >=
            LyriconLyricProducer.STALE_FLUSH_RACE_STEP_MS -> StaleFlushAction.REJECT
        // 正常 60Hz 节奏的小幅前进：真 seek 的新基准，采纳。
        else -> StaleFlushAction.HONOR
    }
}

class LyriconLyricProducer(
    internal val clock: () -> Long = SystemClock::elapsedRealtime
) : LyricProducer {

    override val id: LyricSource = LyricSource.LYRICON

    internal val mutableConnection = MutableStateFlow(ProducerConnection.DISCONNECTED)
    override val connection: StateFlow<ProducerConnection> = mutableConnection.asStateFlow()

    internal val mutableState = MutableStateFlow<LyricProducerState?>(null)
    override val state: StateFlow<LyricProducerState?> = mutableState.asStateFlow()

    internal var subscriber: LyriconSubscriber? = null
    internal var contextRef: Context? = null
    private var started = false

    // --- Position-feed watchdog ---
    // The 12:26 capture: onPositionChanged stopped firing entirely (the arbiter later logged
    // stale age=519s) while [connection] stayed CONNECTED — the SDK's callback path can die
    // silently (binder drop / internal poller stall) without any disconnect event. Before this
    // watchdog the only recovery was an app restart. The watchdog force-rebuilds the active
    // player subscription, mirroring SuperLyricLyricProducer's FORCE_RE_REGISTER pattern.
    @Volatile internal var lastPositionCallbackElapsedMs: Long = -1L
    @Volatile internal var lastForcedResubscribeElapsedMs: Long = 0L

    // --- 强制重建订阅的成败判据(2.10) ---
    // 旧实现只跑 `unsubscribe + subscribe` 并丢弃 subscribe 返回值:重建失败同样重锚静默
    // 基线 → 下一次尝试再等 20s 静默 + 30s 冷却,把「其实没恢复」掩盖成「看起来新鲜」
    // (重建触发 SDK 补发 onSongChanged 进一步误导现场判断)。以下字段记录成败并驱动升级:
    /** 重建动作后是否收到过 onPositionChanged —— 重建的成功判据(见 [verifyPendingResubscribe])。 */
    @Volatile internal var positionArrivedSinceResubscribe = false

    /** 最近一次重建动作 SDK 是否接受了订阅(`subscribeActivePlayer` 返回值)。 */
    @Volatile internal var lastResubscribeAccepted = false

    /** 本次重建的成败是否已结算(结算后不重复计数)。 */
    @Volatile internal var resubscribeOutcomeSettled = true

    /**
     * 连续无效重建次数:结算为 [ResubscribeOutcome.FAILED] 时 +1、[ResubscribeOutcome.RECOVERED]
     * 时清零;达到 [RESUBSCRIBE_FAILURE_ESCALATION_N] 触发升级告警,并按
     * [resubscribeCooldownMs] 对后续重建冷却退避。计数与结算都在看门狗循环(单协程)里推进。
     */
    @Volatile internal var consecutiveResubscribeFailures = 0

    /** 整体重建 subscriber 实例的最小间隔（避免失败抖动时反复创建/销毁）。 */
    @Volatile internal var lastFullRebuildMs: Long = 0L

    /**
     * MediaSession 观测到的播放态(null=未知)。回调链死亡时 onPlaybackStateChanged 不再来,
     * isPlayingState 会冻结在 false —— 看门狗以本观测兜底(见 [watchdogPlaying])。
     */
    @Volatile internal var sessionPlayingObserved: Boolean? = null
    private val watchdogScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    /** 看门狗心跳节流(诊断用,默认 1 分钟一条)。 */
    private var lastWatchdogHeartbeatAtMs = 0L
    /** 冻结快拍推进日志节流：快拍 1s,日志维持 5s 一条。 */
    private var lastStalledAdvanceLogMs = 0L
    /** 音频流活跃反证日志节流（不改变暂停判定，只留现场）。 */
    @Volatile private var lastAudioActiveVetoLogMs = 0L

    // --- Song-feed watchdog (issue #64) ---
    // 位置通道活跃(回调持续、值在推进)但歌曲通道已丢(onSongChanged 不再到达,
    // currentSong 长期为空)的「半死」状态:位置静默看门狗覆盖不到(它只看回调是否
    // 完全停发),故障时只能靠重启恢复。这里跟踪歌曲缺席起点、provider 切换后等歌
    // 宽限起点、位置值推进时刻,供 maybeResubscribeOnSongFeed 判定强制重建订阅;
    // 重建后 SDK 会对当前在播歌曲补发 onSongChanged(与重启等效的恢复路径,见 #56)。
    @Volatile internal var songAbsentSinceMs: Long = -1L
    @Volatile internal var providerSyncPendingSinceMs: Long = -1L
    @Volatile internal var lastPositionFeedValueMs: Long = -1L
    @Volatile internal var lastAdvancingPositionClockMs: Long = -1L
    // 去重日志:每个「无歌」纪元只输出一次 position-dropped 告警,加载歌曲后复位。
    @Volatile internal var noSongDropLogged: Boolean = false

    // --- MediaSession stop detection (issue #27) ---
    // Lyricon 的 `onPlaybackStateChanged(false)` 对「会话仍 active 但已停止」的播放器(如
    // 网易云:active=true 且保留 metadata,仅 state 变 null)不会触发,导致 producer 一直
    // 当作在播,AOD / 概览长期显示旧曲目。这里周期性检查活动播放器对应 MediaSession 的真实
    // 播放状态:STATE_NONE / STATE_STOPPED / null 判定为「已停止」,按 onSongChanged(null)
    // 清空曲目;STATE_PAUSED 判定为「暂停」保留(现有暂停驻留链路负责后续超时清除)。
    @Volatile internal var activeProviderPackage: String? = null
    /**
     * 活动**播放器**应用包名(`ProviderInfo.playerPackageName`)。与 [activeProviderPackage]
     * (歌词提供端插件包名)不同,这是「谁在播」的答案,「当前音频源是不是音乐」的判定输入
     * (见 [activeSourceEligible])。
     */
    @Volatile internal var activePlayerPackage: String? = null
    /**
     * 活动 provider 的进程名(`ProviderInfo.processName`)。SDK 的 ProviderInfo 相等性
     * 只比较 provider/player/process 三项:同一 provider 包的另一个进程是不同会话,
     * 歌曲通道宽限需要按它重开(见 createPlayerListener.onActiveProviderChanged)。
     */
    @Volatile internal var activeProviderProcess: String? = null
    @Volatile private var stopConverged = false
    @Volatile private var stoppedStreak = 0
    private var mediaSessionManager: MediaSessionManager? = null
    private var audioManager: AudioManager? = null
    private var notificationListenerComponent: ComponentName? = null

    /**
     * 系统音乐流是否活跃（[AudioManager.isMusicActive]）。null = 不可读（单测/异常）。
     *
     * AOD/Doze 下 MediaSession 播放态本身可能停更并报「未播放」（实测网易云仍在播时
     * `sessionPlayingObserved=false`），只看 MediaSession 会把正在播的歌词误标暂停；
     * 这里作为独立反证：音频流仍活跃就不判暂停。单测可替换本缝直接验证两条分支。
     */
    internal var musicActiveReader: () -> Boolean? = {
        runCatching { audioManager?.isMusicActive }.getOrNull()
    }

    /**
     * MediaSession 播放态读取缝(2.11 单测):默认实现即 [readActivePlayerPlaybackState];
     * JVM 单测没有可用的 [MediaSessionManager],替换本缝以直测「按哪个包名查」与
     * 「查询结果如何驱动停播清曲目」两条链路。
     */
    internal var activePlayerPlaybackStateReader: (String) -> Int? = { readActivePlayerPlaybackState(it) }

    /**
     * 查询 [packageName] 的 MediaSession 当前是否仍注册/存活。用于区分「会话在、播放态为空」
     * （网易云停止态，按 STOPPED 处理）与「会话已消失」（读不到，不得误判为停止）。
     * 看门狗协程内调用：无通知使用权时 getActiveSessions 会抛 SecurityException，必须吞掉。
     */
    private fun hasSessionFor(packageName: String): Boolean {
        val manager = mediaSessionManager ?: return false
        val component = notificationListenerComponent ?: return false
        return runCatching {
            manager.getActiveSessions(component).any { it.packageName == packageName }
        }.getOrDefault(false)
    }

    /** JVM 单测用的缝，默认走真实 MediaSessionManager。 */
    internal var sessionExistsReader: (String) -> Boolean = { hasSessionFor(it) }

    /**
     * 第二位置源读取缝：播放器 MediaSession 的 position（共享内存停写时兜底）。
     * 单测可替换本缝，避免依赖真实 MediaSessionManager。
     */
    internal var mediaSessionPositionReader: (String) -> MediaSessionPosition? =
        { readActivePlayerPosition(it) }

    // --- Ingress state, updated by playerListener; read by emit(). @Volatile for cross-thread. ---
    @Volatile internal var currentSong: Song? = null
    @Volatile internal var navigator: TimingNavigator<RichLyricLine>? = null

    /**
     * 全歌合法行结束点(end > begin)的最大值;尾奏清行判据(见 `recomputeAndEmit`)。
     * 对唱重叠时靠前的一行可能比按 begin 排序的最后一行结束得更晚,只看最后一行会提前清行
     * (上游 HyperLyric 7.9 fdeb94f)。在 onSongChanged 重建行表时预计算一次,60Hz 选行路径
     * 只读缓存、不扫全表;seek 不改变行表,无需更新。-1 表示没有合法 end,清行退回
     * 「最后一行 end」旧语义。
     */
    @Volatile internal var maxLineEndMs: Long = -1L
    /** 当前歌曲的行开始时间/纯音乐/词级结论缓存；见 [buildLyriconSongTimingCache]。 */
    @Volatile internal var songTimingCache: LyriconSongTimingCache? = null
    @Volatile internal var currentPositionMs: Long = 0L
    @Volatile internal var isPlayingState: Boolean = false
    @Volatile internal var currentLineIndex: Int = -1
    @Volatile internal var currentLineHasWords: Boolean = false
    @Volatile internal var cachedWords: List<LyricWord>? = null

    // --- 例行状态发射合流 ---
    // SDK 位置回调约 60Hz，但下游仲裁/投影按 100ms 采样，渲染侧又用 sampledAt+speed 外推。
    // 位置在同一行内的小步推进无需每次构造完整 LyricProducerState；事件型变化（换行/
    // 播放态/speed/位置未知/切歌/seek）仍立即发射。同毫秒的两次回调不合并，保证注入时钟
    // 的单测与真实回调语义一致。
    @Volatile internal var lastEmitAtMs: Long = 0L
    @Volatile internal var lastEmittedLineIndex: Int = Int.MIN_VALUE
    @Volatile internal var lastEmittedPlaying: Boolean = false
    @Volatile internal var lastEmittedSpeed: Float = -1f
    @Volatile internal var lastEmittedPositionUnknown: Boolean = false
    @Volatile internal var lastEmittedLineHasWords: Boolean = false
    @Volatile internal var lastEmittedGeneration: Int = Int.MIN_VALUE

    /**
     * 当前活动行的翻译词表（SDK `RichLyricLine.translationWords` 映射，随行缓存、随行清空）：
     * 翻译辅助行按它的真实词窗点亮（与 `PluginLyricField.TRANSLATION_WORDS` 同一条渲染链路，
     * 见 `AodLyricCanvasView.translatedTimedLines`）。与 [cachedWords] 同一生命周期——
     * 换行/清行/切歌/seek 一起重建或清空。
     */
    @Volatile internal var cachedTranslationWords: List<LyricWord>? = null
    @Volatile internal var renderModesSnapshot: ProducerRenderModes = defaultRenderModes()

    // --- 对唱左右分侧快照(切歌时重算,见 refreshDuetAlignment) ---
    /**
     * 按演唱者身份解析后的逐行右对齐(源显式值优先,见 [resolveDuetAlignment])。
     * 是否生效由渲染侧的「对唱分侧」开关决定(见 root/aod/duetAlignedRight)。
     */
    @Volatile internal var duetResolvedAlignedRight: BooleanArray? = null

    /**
     * 标记识别版分侧快照(元数据身份缺失时以行首「（男）/（女）/（合）」演唱者文本标记兜底,
     * 「（副歌）」等段落标记不产出身份),与 [duetResolvedAlignedRight] 同时机重算;
     * [activeAlignedRight] 按 [duetMarkersEnabled] 在两套之间选用。
     */
    @Volatile internal var duetMarkerResolvedAlignedRight: BooleanArray? = null

    // --- 对唱并发行候选缓存(见 duetLineCandidate):时间窗按行表引用缓存、词级按行下标
    // 缓存,60Hz emit 不重扫不重排;行表引用变化(切歌)即自然失效,resetToIdle 兜底清理。
    @Volatile internal var duetWindowsCache: List<DuetLineWindow>? = null
    @Volatile internal var duetWindowsCacheSource: Array<RichLyricLine>? = null
    @Volatile internal var duetWordsCache: List<LyricWord>? = null
    @Volatile internal var duetWordsCacheIndex: Int = -1

    /** 文档级「识别对唱标记」开关缓存(见 refreshDuetMarkerPolicy);默认开启。 */
    @Volatile internal var duetMarkersEnabled: Boolean = true

    /** 文档级「歌词时间偏移」(毫秒)缓存(见 LyricTimeOffsetPolicy);正数延后、负数提前。 */
    @Volatile internal var lyricTimeOffsetMs: Int = 0

    // --- Position extrapolation state ---
    // When the player process is frozen by MIUI screen-off, the shared-memory position stops
    // updating but onPositionChanged keeps firing at ~60 Hz with the same stalled value. To keep
    // lyrics advancing, we extrapolate: currentPositionMs = lastRealPosition + elapsed wall-clock.
    @Volatile internal var lastRealPositionMs: Long = 0L
    @Volatile internal var lastRealPositionClockMs: Long = -1L
    @Volatile internal var extrapolating: Boolean = false

    /**
     * 位置是否已被「本首歌的可信真实位置」锚定。切歌后归零为 false，直到第一个通过
     * 合理性门控的真实位置到达才置 true；未锚定期间禁止墙钟外推（见
     * [advanceExtrapolation]），下发状态的 speed 也保持 0。
     *
     * 为什么需要：切歌瞬间写端可能还在回传旧歌残值、或新歌尚未真正起播，此时位置
     * 回调持续重复同一个值（常见为 0）。旧逻辑把「位置重复」一律当写端冻结去外推，
     * 于是歌词在开唱前就从 0 自己往前跑（2026-11-06 真机：切新歌后前奏阶段歌词
     * 已开始，真实位置回来后整段回跳）。未锚定时下发 speed=0，渲染侧也不会自行外推。
     */
    @Volatile internal var positionAnchored: Boolean = false

    /** 切歌后「锚不住 → 试 MediaSession」的重试节流（避免 60Hz 回调里做 Binder 查询）。 */
    @Volatile internal var lastUnanchoredAnchorAttemptMs: Long = 0L

    // --- Extrapolation budget / unknown position ---
    // When the position source goes silent while playing, extrapolation advances the lyric for at
    // most MAX_EXTRAPOLATION_MS. Past that the writer is treated as dead (not merely screen-off
    // frozen): position is marked unknown and the active line is cleared so we never extrapolate
    // all the way to the song end over a long stall (the 19:33 capture extrapolated ~3m39s past
    // the real paused position and landed on the last line).
    @Volatile internal var positionUnknown: Boolean = false

    /**
     * 外推撞到歌尾但位置源已停写（熄屏冻结写入端）：不能当作真实播完去清行，
     * 否则歌词会瞬间变成占位/消失。保持最后真实位置，等真实位置或第二位置源回来再对齐。
     */
    @Volatile internal var heldAtSongEndStale: Boolean = false

    /** 已按「真实播完」清过行：后续停更不得把最后一行重新顶回来（避免占位↔歌词闪烁）。 */
    @Volatile internal var songEndCleared: Boolean = false

    /**
     * 陈旧冲刷判定的观察位：外推中收到落后于最后真实基准的首值时记下它，
     * 用下一拍的跨进步长区分「缓冲冲刷追赶」（继续忽略）与「真 seek 新基准」（采纳）。
     */
    @Volatile internal var staleFlushPendingValueMs: Long = Long.MIN_VALUE

    /** 第二位置源（播放器 MediaSession）探测节流与健康度日志节流。 */
    @Volatile internal var lastMediaSessionProbeMs: Long = 0L
    @Volatile internal var lastPositionHealthLogMs: Long = 0L

    // --- Stale detection ---
    // If no real position update arrives for STALE_THRESHOLD_MS, the shared-memory writer
    // may be completely dead (not just stalled). Log a warning so the arbiter can consider
    // falling back to another producer.
    @Volatile internal var lastRealPositionUpdateMs: Long = -1L

    // --- Residual position rejection (song change) ---
    // After onSongChanged, the shared memory may still hold the previous song's position for a
    // long time until the player writes the new song's progress. Without filtering, the first
    // onPositionChanged with the stale value overwrites our reset (stale != 0 → "resumed" branch).
    // We reject any position that exactly matches the previous song's last position until a
    // different (real) position arrives — there is no fixed window, because NetEase's outro +
    // intro can leave the position source silent past any window, and the first value on resume
    // is still the old song's position.
    @Volatile internal var previousSongLastPositionMs: Long = -1L

    // --- Seek residual position rejection ---
    // After onSeekTo, the shared memory may still return the pre-seek position for a short
    // window until the player writes the new progress. Without filtering, that stale value
    // (old != seek target) is accepted by the "resumed" branch and undoes the seek target,
    // so the active line snaps back to the old position. We reject any position that exactly
    // matches the pre-seek position within a window after the seek. Once a different (real)
    // position arrives, filtering stops.
    @Volatile internal var seekRejectPositionMs: Long = -1L
    @Volatile internal var seekClockMs: Long = 0L

    // --- Pause-stale residual rejection (issue #10) ---
    // 播放在位置源已 stalled(AOD Doze 冻结)时暂停:共享内存仍持有暂停前的陈旧值(实测
    // 陈旧 16665ms,而媒体真实暂停点已达 23435ms)。暂停时我们把基准 re-base 到展示
    // (外推)位置 —— 即媒体真实暂停点;写入端若仍冻结,会以 ~60Hz 持续回传该陈旧值,
    // 它 != re-base 后的新基准,会被误当成暂停后的真实更新,把歌词行拉回更早的行。
    // 因此记录该陈旧值并拒绝,直到出现不同的(真实)位置。
    @Volatile internal var pauseStaleRejectMs: Long = -1L

    // --- Post-song-change position plausibility gate (issue #11) ---
    // 切歌后共享内存写入端的 base 元组可能仍是旧歌时间线(Doze 冻结了 base 更新,位置按
    // "base + 墙钟 × 速度" 公式续算):残留值 ≈ 切歌时旧歌时间线位置(≈旧歌时长),此后与
    // 真实位置同速推进、恒定偏移。旧歌比新歌长 → 残留越界(实测 487520ms > 188718ms,
    // 钳到歌尾清行导致整首无歌词);旧歌比新歌短 → 残留落在新歌时长内,被当真实值接受
    // 会让歌词整段错位。门控:切歌后首个真实位置必须 ≤ 切歌后墙钟 × 观测速率 + 容差
    // —— 新歌从切歌时刻起播,位置不可能更多;残留因恒定偏移(≈旧歌时长,远大于容差)
    // 被持续拒绝,期间从基准 0 外推(新歌正确推进,歌尾仍按 issue #9 钳制收尾)。首个
    // 可信值或 onSeekTo 后开门,恢复正常信任(wrap-around/seek/loop 均走既有逻辑)。
    @Volatile internal var songStartGateOpen = true
    @Volatile internal var songStartClockMs = 0L
    // 残留的推进速率(累计 Δpos/Δwall):残留与真实位置同速推进,其增量给出真实倍速,
    // 用于上界防止 1.25x~3x 倍速用户的真实位置在容差耗尽后被 1x 上界误拒。冻结残留
    // (Δpos=0,暂停型)不更新速率。
    @Volatile internal var gateRateX = 1.0
    @Volatile internal var gateRateAnchorPosMs = -1L
    @Volatile internal var gateRateAnchorClockMs = 0L
    // 首个被门控拒绝的残留值:冻结型残留会以 ~60Hz 重复回传同一值,即使上界随墙钟
    // 增长追上该值后也必须继续拒绝(暂停状态跳歌的场景)。
    @Volatile internal var gateFrozenRejectMs = -1L

    // issue #56:(重)连接后 SDK 会对「当前正在播放的歌」补发一次 onSongChanged。只有本次
    // 连接会话内已经见过歌时,后续 onSongChanged 才按「切歌」处理(归零 + 关闸);首次补发
    // 按「重同步」处理 —— 否则歌中途的真实位置会被合理性门控当残留拒绝,歌词从第 1 句
    // 重新开始,整条时间轴平移「已播时长」。
    // 判定窗口的武装点是「订阅动作」:start()/强制重建订阅/断连/连接超时 —— 不在连接回调里
    // 复位。真机实测 SDK 会先投递补发的 onSongChanged、12ms 后才回调 connected(2026-09-29
    // 《淑女的品格》整首无歌词):连接回调复位会把已被补发消费的窗口重新打开,下一首真·切歌
    // 被误判为重同步,旧歌冻结残留被当真实位置接受、跳歌尾钳制清行。
    @Volatile internal var songSeenSinceSubscribe = false

    // issue #56 建议四:门控拒绝路径留一条去重日志(position/bound/sinceStart/duration/歌名),
    // 便于现场直接判定「旧时间线残留」还是「中途订阅被误拒」。
    @Volatile internal var gateRejectLogged = false

    // Session/sequence for arbiter dedup (producerId:generation:sequence).
    // 2.12:两个编号的写入点分布在并发入口上(位置回调 Dispatchers.Default / 跨源 seek 转发 /
    // 看门狗 / onSongChanged),`@Volatile` 上的 `++` 是读-改-写,交错会丢号;改原子类型只
    // 解决编号本身 —— 多字段快照一致性(emit 内多字段并读)按文档口径不在本次扩大,
    // 那需要把发射收敛到单一上下文。
    internal val generation = AtomicInteger(0)
    internal val sequence = AtomicLong(0L)

    internal val connectionListener = createConnectionListener()

    // 回调异常隔离：SDK 派发线程上的异常不得逃逸，否则可能整条回调链被静默掐断。
    internal val playerListener = GuardedActivePlayerListener(createPlayerListener())

    override fun start(context: Context) {
        if (started) {
            AppLog.i("LyriconLyricProducer", "start: already started (no-op)")
            return
        }
        started = true
        resetEmitCoalescing()
        contextRef = context.applicationContext
        // issue #64:复位歌曲侧看门狗状态 —— 上一次运行遗留的缺席纪元/等歌宽限不应
        // 影响本次会话(新订阅建立后 SDK 会重新补发 onSongChanged,见 #56)。
        songAbsentSinceMs = -1L
        providerSyncPendingSinceMs = -1L
        lastPositionFeedValueMs = -1L
        lastAdvancingPositionClockMs = -1L
        noSongDropLogged = false
        // issue #56:新订阅会触发补发 —— 在订阅动作处武装重同步判定窗口(见字段注释)。
        songSeenSinceSubscribe = false
        // 2.10:新会话复位重建成败判据(旧会话的失败连击/未结算判据不得影响本次)。
        positionArrivedSinceResubscribe = false
        lastResubscribeAccepted = false
        resubscribeOutcomeSettled = true
        consecutiveResubscribeFailures = 0
        AppLog.i("LyriconLyricProducer", "start: api=${Build.VERSION.SDK_INT}")

        // API < 27: LyriconFactory returns EmptyLyriconSubscriber (no-op). Per spec, this
        // producer MUST be a no-op below API 27, so we skip registration entirely.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            AppLog.i("LyriconLyricProducer", "start: API < 27, producer is no-op")
            return
        }

        // Issue #27: cross-app MediaSession query needs notification access (granted → the
        // LyricInfoNotificationListener is bound). Best-effort: without it detection is skipped.
        mediaSessionManager = contextRef?.getSystemService(MediaSessionManager::class.java)
        audioManager = contextRef?.getSystemService(AudioManager::class.java)
        notificationListenerComponent = contextRef?.let { ComponentName(it, LyricInfoNotificationListener::class.java) }

        AppLog.i("LyriconLyricProducer", "start: creating subscriber")
        val sub = LyriconFactory.createSubscriber(context.applicationContext)
        subscriber = sub
        sub.addConnectionListener(connectionListener)
        val subscribed = sub.subscribeActivePlayer(playerListener)
        AppLog.i("LyriconLyricProducer", "start: subscribeActivePlayer=$subscribed")
        // 位置静默看门狗的基线:即使从未收到过 onPositionChanged,静默时长也从订阅时刻
        // 起算(0.3.120 真机:订阅后回调链全聋,基线停在 -1 使看门狗短路,永不重建)。
        lastPositionCallbackElapsedMs = clock()
        refreshRenderModes()
        sub.register()
        AppLog.i("LyriconLyricProducer", "start: registered with central service")
        // Position-silence watchdog: recover the callback path if it dies mid-playback.
        watchdogScope.launch { positionWatchdogLoop() }
        // MediaSession stop detector: clear tracks whose session reports stopped (issue #27).
        watchdogScope.launch { stopDetectionLoop() }
    }

    override fun stop() {
        if (!started) {
            AppLog.i("LyriconLyricProducer", "stop: not started (no-op)")
            return
        }
        started = false
        AppLog.i("LyriconLyricProducer", "stop: unregistering")
        watchdogScope.cancel()
        subscriber?.let { sub ->
            runCatching {
                sub.unsubscribeActivePlayer(playerListener)
                sub.removeConnectionListener(connectionListener)
                sub.unregister()
                sub.destroy()
            }.onFailure { AppLog.w("LyriconLyricProducer", "stop: cleanup error", it) }
        }
        subscriber = null
        mutableConnection.value = ProducerConnection.DISCONNECTED
        mutableState.value = null
        resetEmitCoalescing()
        AppLog.i("LyriconLyricProducer", "stop: done")
    }

    /** 跨源 seek 转发入口(见 LyricProducer.onExternalSeek):与 onSeekTo 同一处理。 */
    override fun onExternalSeek(positionMs: Long) {
        applySeek(positionMs)
    }

    /**
     * 「重启歌词源」:重建活动播放器订阅,SDK 会对当前在播歌曲补发 onSongChanged,
     * 恢复卡死的回调路径(与重启应用等效,见 [forceResubscribeActivePlayer])。
     */
    override fun restart() {
        if (subscriber == null) {
            AppLog.i("LyriconLyricProducer", "restart: no subscriber (no-op)")
            return
        }
        AppLog.i("LyriconLyricProducer", "restart: rebuilding active player subscription")
        watchdogScope.launch { forceResubscribeActivePlayer("user restart") }
    }

    /**
     * 外部设置变更(文档保存/导入/重置)时的重算入口:「歌词时间偏移」、标记开关与渲染模式
     * 即刻刷新,分侧快照按当前歌重算(无歌时仅刷新缓存)。
     */
    @Synchronized
    override fun onCustomizationChanged() {
        lyricTimeOffsetMs = loadLyricTimeOffsetMs(contextRef)
        val lyrics = currentSong?.lyrics
        if (lyrics.isNullOrEmpty()) {
            refreshDuetMarkerPolicy()
        } else {
            refreshDuetAlignment(lyrics)
        }
        refreshRenderModes()
    }

    /** Issue #27: a brand-new provider/song re-arms the stop detector. */
    internal fun resetStopDetection() {
        stopConverged = false
        stoppedStreak = 0
    }

    /**
     * 当前活动音频源是否为音乐(见 [MediaSourcePolicy]):输入是 Lyricon 上报的**播放器**
     * 包名([ProviderInfo.playerPackageName]),不是歌词提供端插件包名 —— 真机日志里
     * `provider=io.github.proify.lyricon.cmprovider` 是提供端(网易云插件),对识别
     * 「谁在播」无用。播放器包名缺失/未知时 fail-open 放行。
     *
     * 视频应用播放期间本生产者整体静默(不发射状态、看门狗不重建订阅),让仲裁器回退到
     * 其他源或进入空闲;关闭「视频/非音乐音频不显示歌词」开关即恢复历史行为。
     */
    internal fun activeSourceEligible(): Boolean = MediaSourcePolicy.isLyricEligible(
        packageName = activePlayerPackage,
        contentType = null,
        filterEnabled = contextRef?.let { AodRenderPreferences.read(it).filterNonMusicSources } ?: true
    )

    /**
     * Clear all song/lyrics/position ingress and emit a null state — the same idempotent teardown
     * used by `onSongChanged(null)` / `onActiveProviderChanged(null)`. Backs the MediaSession stop
     * detector (issue #27) so a stale-active-but-stopped player is fully released.
     */
    internal fun resetToIdle(reason: String) {
        lastRealPositionClockMs = clock()
        resetStopDetection()
        currentSong = null
        navigator = null
        maxLineEndMs = -1L
        currentLineIndex = -1
        currentLineHasWords = false
        songTimingCache = null
        resetEmitCoalescing()
        cachedWords = null
        cachedTranslationWords = null
        duetResolvedAlignedRight = null
        duetMarkerResolvedAlignedRight = null
        duetWindowsCache = null
        duetWindowsCacheSource = null
        duetWordsCache = null
        duetWordsCacheIndex = -1
        currentPositionMs = 0L
        lastRealPositionMs = 0L
        lastRealPositionUpdateMs = -1L
        extrapolating = false
        positionUnknown = false
        positionAnchored = false
        heldAtSongEndStale = false
        songEndCleared = false
        staleFlushPendingValueMs = Long.MIN_VALUE
        previousSongLastPositionMs = -1L
        seekRejectPositionMs = -1L
        seekClockMs = 0L
        pauseStaleRejectMs = -1L
        songStartGateOpen = true
        gateRateAnchorPosMs = -1L
        gateRateX = 1.0
        gateFrozenRejectMs = -1L
        // issue #64:进入无歌纪元 —— 起点只在首次缺席时记录,重复的清空(幂等路径)
        // 不推迟看门狗;provider 等歌宽限视为已被本次 SDK 回调应答,一并清除。
        if (songAbsentSinceMs < 0L) songAbsentSinceMs = lastRealPositionClockMs
        providerSyncPendingSinceMs = -1L
        mutableState.value = null
        AppLog.i("LyriconLyricProducer", "resetToIdle: $reason")
    }

    /**
     * Issue #27 watchdog loop: periodically check the active player's real MediaSession playback
     * state. Lyricon's `onPlaybackStateChanged(false)` never fires for a session that stays
     * "active" while stopped (NetEase quirk: active=true, metadata retained, state=null), so the
     * producer would otherwise keep reporting a stale playing track forever. Once the matched
     * session reports a definitively-stopped state for [STOP_CONFIRMATIONS] consecutive samples,
     * release the track like `onSongChanged(null)`.
     */
    private suspend fun stopDetectionLoop() {
        while (watchdogScope.isActive) {
            delay(STOP_DETECT_INTERVAL_MS)
            // 同样的隔离:单次查询异常不得让停止检测永久退出。
            runCatching { maybeClearOnStoppedPlayer() }.onFailure {
                AppLog.w("LyriconLyricProducer", "stop detection iteration failed", it)
            }
        }
    }

    internal fun maybeClearOnStoppedPlayer() {
        if (stopConverged) return
        // 2.11:查询对象是**播放器**包名(谁在播),不是歌词提供端插件包名(见
        // [sessionQueryPackage])—— 提供端 ≠ 播放器时用提供端包名查 getActiveSessions
        // 恒 null,issue #27 的「停止清曲目」永不触发。
        val pkg = sessionQueryPackage(activePlayerPackage, activeProviderPackage) ?: return
        val song = currentSong ?: return
        // Safety: never clear a track that some session is genuinely still playing (e.g. the SDK
        // delivered a new app's song while the queried session package still points at the stopped
        // old app). If any actively-playing session carries this song's title, it's live.
        if (anySessionActiveFor(song.name)) {
            stoppedStreak = 0
            return
        }
        // 会话存在但播放态为空（网易云停止后清空 state）按 STOPPED 处理；
        // 完全查不到会话时保持旧行为，避免把「查不到」误判成「已停止」。
        val state = activePlayerPlaybackStateReader(pkg)
        if (state == null && !sessionExistsReader(pkg)) return
        if (classifyActivePlayerPlayback(state) == ActivePlayerPlayback.STOPPED) {
            if (++stoppedStreak >= STOP_CONFIRMATIONS) {
                stopConverged = true
                AppLog.i(
                    "LyriconLyricProducer",
                    "active player $pkg session stopped (state=$state); clearing stale track"
                )
                isPlayingState = false
                resetToIdle("media-session-stopped (pkg=$pkg, state=$state)")
            }
        } else {
            stoppedStreak = 0
        }
    }

    /** True when some active MediaSession is playing and its metadata title matches [title]. */
    private fun anySessionActiveFor(title: String?): Boolean {
        val manager = mediaSessionManager ?: return false
        val component = notificationListenerComponent ?: return false
        if (title.isNullOrBlank()) return false
        return runCatching {
            manager.getActiveSessions(component).any { controller ->
                classifyActivePlayerPlayback(controller.playbackState?.state) ==
                    ActivePlayerPlayback.PLAYING &&
                    controller.metadata?.description?.title == title
            }
        }.getOrDefault(false)
    }

    /**
     * True when some playing MediaSession's title matches [title] with the shared tolerant
     * title comparison (punctuation/case/suffix insensitive). Used to reject MediaSession
     * position recovery for a stale track when the provider is stuck on the previous song
     * while the player has already moved on (otherwise the old song's lyrics keep advancing
     * on the new song's timeline and loop).
     */
    private fun anySessionActiveForTolerantTitle(title: String?): Boolean {
        val manager = mediaSessionManager ?: return false
        val component = notificationListenerComponent ?: return false
        if (title.isNullOrBlank()) return false
        return runCatching {
            manager.getActiveSessions(component).any { controller ->
                classifyActivePlayerPlayback(controller.playbackState?.state) ==
                    ActivePlayerPlayback.PLAYING &&
                    trackTitlesMatch(
                        controller.metadata?.description?.title?.toString().orEmpty(),
                        title
                    )
            }
        }.getOrDefault(false)
    }

    /**
     * Read the active player's MediaSession [android.media.session.PlaybackState.getState].
     * Requires notification access so [MediaSessionManager.getActiveSessions] can see cross-app
     * sessions; returns null when unavailable (no match / no permission / query error) so the
     * detector safely no-ops rather than guessing.
     */
    private fun readActivePlayerPlaybackState(packageName: String): Int? {
        val manager = mediaSessionManager ?: return null
        val component = notificationListenerComponent ?: return null
        return runCatching {
            manager.getActiveSessions(component)
                .firstOrNull { it.packageName == packageName }
                ?.playbackState
                ?.state
        }.getOrNull()
    }

    /**
     * 读播放器 MediaSession 的播放位置（第二位置源）。只在共享内存停写时使用；
     * 需要通知使用权（与播放态查询同一前提），拿不到时返回 null。
     */
    private fun readActivePlayerPosition(packageName: String): MediaSessionPosition? {
        val manager = mediaSessionManager ?: return null
        val component = notificationListenerComponent ?: return null
        return runCatching {
            manager.getActiveSessions(component)
                .firstOrNull { it.packageName == packageName }
                ?.playbackState
                ?.takeIf { it.state == android.media.session.PlaybackState.STATE_PLAYING }
                ?.let { ps ->
                    MediaSessionPosition(
                        positionMs = ps.position,
                        lastUpdateElapsedMs = ps.lastPositionUpdateTime,
                        speed = ps.playbackSpeed
                    )
                }
        }.getOrNull()
    }

    /**
     * 共享内存位置停写后的第二位置源探测（1s 节流）：把 MediaSession 位置按倍速推算到
     * 当前时刻后，只接受「比最后真实位置更靠前且不越歌长」的值——直接用原始
     * `playbackState.position` 会按播放器的更新延迟把歌词回卷（息屏时间戳滞后的根因）。
     */
    internal fun probeMediaSessionPosition(now: Long): Long? {
        if (now - lastMediaSessionProbeMs < MEDIA_SESSION_POSITION_PROBE_MS) return null
        lastMediaSessionProbeMs = now
        val pkg = sessionQueryPackage(activePlayerPackage, activeProviderPackage) ?: return null
        val sample = mediaSessionPositionReader(pkg) ?: return null
        // 曲目标识校验:播放器 MediaSession 当前歌名与本生产者手里的歌不一致时,不能用它的
        // 位置给旧歌「续命」(否则 provider 卡在上一首时,旧歌词会跟着新歌进度循环播放);
        // 该位置的权威恢复交给跟踪 MediaSession 的 LyricInfo 回退源。
        val songName = currentSong?.name
        if (mediaSessionManager != null && notificationListenerComponent != null &&
            !songName.isNullOrBlank() && !anySessionActiveForTolerantTitle(songName)
        ) return null
        val duration = currentSong?.duration ?: 0L
        // playbackState.position 是 lastPositionUpdateTime 那一刻的值，播放器常隔几秒才
        // 更新一次；按倍速推算到当前时刻再比较/重锚。
        val projected = if (sample.lastUpdateElapsedMs in 0..now) {
            sample.positionMs +
                ((now - sample.lastUpdateElapsedMs) * sample.speed.coerceAtLeast(0f)).toLong()
        } else {
            sample.positionMs
        }
        if (projected < 0L) return null
        if (duration > 0L && projected > duration + 2_000L) return null
        if (projected <= lastRealPositionMs) return null
        return projected
    }

    /**
     * 刷新 MediaSession 播放态观测(看门狗兜底依据,见 [watchdogPlaying])。优先读**播放器**
     * 会话(2.11:谁在播由播放器包名回答,提供端 ≠ 播放器时用提供端包名查询恒 null,
     * `sessionPlayingObserved` 会恒 false);包名未知/会话查不到时,仅在已有曲目时退化为
     * 「任意活跃会话在播」,避免无歌时因其他应用在播而误触发重建。
     */
    internal fun refreshSessionPlaying() {
        val pkg = sessionQueryPackage(activePlayerPackage, activeProviderPackage)
        val state = if (pkg != null) activePlayerPlaybackStateReader(pkg) else null
        // 会话存在性只在播放态未知时才查询，避免每次轮询多一次 binder 往返。
        val queriedSessionExists = state == null && pkg != null && sessionExistsReader(pkg)
        // 回落语义收紧：只有「与当前曲目同名」的在播会话才算在播，
        // 不再让无关残留会话（如 B 站 state=PLAYING）影响结论。
        val sameTitlePlaying = state == null && !queriedSessionExists && currentSong != null &&
            anySessionActiveFor(currentSong?.name)
        sessionPlayingObserved = resolveSessionPlayingObserved(
            state = state,
            queriedSessionExists = queriedSessionExists,
            hasSong = currentSong != null,
            sameTitlePlaying = sameTitlePlaying
        )
    }

    /**
     * Watchdog loop: rebuild the active-player subscription when the ~60 Hz position feed goes
     * silent while playing. See [shouldForceResubscribePositionFeed] for the decision rule and
     * [maybeResubscribeOnPositionSilence] for the recovery action.
     */
    private suspend fun positionWatchdogLoop() {
        while (watchdogScope.isActive) {
            // 播放中固定 1s 一拍：息屏/AOD 时写入端冻结/回调链停发，若按 5s 一拍,Lyricon
            // 状态的 age 会在 3s 后越过仲裁层 STALE_AFTER_MS=3s,被临时切到备用歌词源;
            // 备用源与 Lyricon 的 trackGeneration 不同,同一句就会被反复当成"换行"重播
            // 过渡(像是计时器)。不能在冻结后才降间隔——进入冻结的那一拍可能正睡在 5s
            // 里,第一次重发就晚了。暂停/空闲时维持 5s 常规节拍（见 [watchdogNeedsFastPoll]
            // 控制冻结期的外推/重发频率）。
            delay(if (isPlayingState) POSITION_WATCHDOG_FAST_POLL_MS else POSITION_WATCHDOG_POLL_MS)
            // 非音乐源(视频等)期间看门狗静默:此时「位置在推、歌曲缺失」是预期状态,
            // 重建订阅只会拿到同一首被忽略的「歌」,白耗 IPC。
            if (!activeSourceEligible()) continue
            // 单次迭代异常不得让整个看门狗循环静默退出（否则断联后永远无人重建）。
            runCatching {
                refreshSessionPlaying()
                // 2.10:先结算上一次重建的成败(失败计数/升级告警),再决定是否发起新的重建。
                verifyPendingResubscribe()
                // 回调链彻底停发时（onPositionChanged 不再来），advanceExtrapolation 永远不会
                // 被调用——第二位置源必须由看门狗主动驱动，否则只剩外推/卡死。
                maybeRecoverPositionFromMediaSession()
                maybeMarkPausedWhenStaleExtrapolating()
                // 兜底推进:回调链静默/位置被过滤吞掉时,不让歌词行停在半句上。
                maybeAdvanceStalledPosition()
                maybeResubscribeOnPositionSilence()
                maybeResubscribeOnSongFeed()
                logWatchdogHeartbeatIfDue()
            }.onFailure {
                AppLog.w("LyriconLyricProducer", "position watchdog iteration failed", it)
            }
        }
    }

    /** 看门狗心跳（1 分钟一次）：下一份日志可直接判断看门狗是否还活着、链路状态如何。 */
    private fun logWatchdogHeartbeatIfDue() {
        val now = clock()
        if (now - lastWatchdogHeartbeatAtMs < WATCHDOG_HEARTBEAT_MS) return
        lastWatchdogHeartbeatAtMs = now
        val callbackAgo = if (lastPositionCallbackElapsedMs < 0L) {
            -1L
        } else {
            (now - lastPositionCallbackElapsedMs) / 1000
        }
        val realAgo = if (lastRealPositionClockMs < 0L) {
            -1L
        } else {
            (now - lastRealPositionClockMs) / 1000
        }
        AppLog.i(
            "LyriconLyricProducer",
            "watchdog alive: playing=$isPlayingState anchored=$positionAnchored " +
                "pos=$currentPositionMs extrapolating=$extrapolating " +
                "callbackAgo=${callbackAgo}s realAgo=${realAgo}s"
        )
    }

    /**
     * 切歌后长时间锚不住时的第二位置源（2026-11-07 真机：切到下一首歌词卡死，
     * 暂停后重新播放才恢复）。
     *
     * 写端在新歌开始后仍可能整段回传旧歌时间线的值，合理性门控会持续拒绝；
     * 回调本身一直没停，所以「回调静默 15s 才兜底」的
     * [maybeRecoverPositionFromMediaSession] 永远不触发——时间线锚不住（未锚定不外推），
     * 歌词就停住。这里在切歌后超过 [UNANCHORED_RECOVERY_MS] 仍锚不住时，直接拿
     * 播放器 MediaSession 的位置锚定。要求当前曲目名下确有在播会话，避免把旧歌/
     * 别的会话的位置锚到新歌上。
     */
    internal fun maybeAnchorUnanchoredPosition(now: Long): Boolean {
        if (positionAnchored) return false
        if (lastRealPositionClockMs < 0L) return false
        if (now - lastRealPositionClockMs < UNANCHORED_RECOVERY_MS) return false
        if (now - lastUnanchoredAnchorAttemptMs < UNANCHORED_ANCHOR_RETRY_MS) return false
        lastUnanchoredAnchorAttemptMs = now
        val title = currentSong?.name
        // 管理器不可用（单测/无通知权限）时不做标题校验；可用时只认同名在播会话。
        if (mediaSessionManager != null && !title.isNullOrBlank() &&
            !anySessionActiveFor(title)
        ) {
            return false
        }
        val recovered = probeMediaSessionPosition(now) ?: return false
        lastRealPositionMs = recovered
        lastRealPositionClockMs = now
        lastRealPositionUpdateMs = now
        currentPositionMs = recovered
        extrapolating = false
        positionUnknown = false
        positionAnchored = true
        heldAtSongEndStale = false
        songEndCleared = false
        staleFlushPendingValueMs = Long.MIN_VALUE
        AppLog.i(
            "LyriconLyricProducer",
            "position anchored via MediaSession after song change: pos=${recovered}ms"
        )
        return true
    }

    /**
     * 位置回调完全停发（回调链死）时的第二位置源续命：看门狗每 5s 主动探测 MediaSession，
     * 拿到前进位置就重锚并重新发射状态。放在看门狗里而不是 advanceExtrapolation 里，
     * 是因为后者只有 onPositionChanged 到达才会执行——回调彻底停发时它永远不跑。
     */
    private fun maybeRecoverPositionFromMediaSession() {
        val now = clock()
        val last = lastPositionCallbackElapsedMs
        if (last < 0L || now - last < STALE_POSITION_THRESHOLD_MS) return
        if (!watchdogPlaying(isPlayingState, sessionPlayingObserved)) return
        val recovered = probeMediaSessionPosition(now) ?: return
        lastRealPositionMs = recovered
        lastRealPositionClockMs = now
        lastRealPositionUpdateMs = now
        currentPositionMs = recovered
        extrapolating = false
        positionUnknown = false
        // MediaSession 的权威位置已拿到:本歌时间线锚定,允许后续外推。
        positionAnchored = true
        heldAtSongEndStale = false
        songEndCleared = false
        staleFlushPendingValueMs = Long.MIN_VALUE
        recomputeAndEmit(force = true)
        AppLog.i(
            "LyriconLyricProducer",
            "position recovered via MediaSession (watchdog): pos=${recovered}ms"
        )
    }

    /**
     * 陈旧播放态死循环的自愈（2026-10-23 真机 80 分钟实证）：写端停更后 SDK 仍以 60Hz
     * 重发同一停更值，生产者每次都发新鲜状态，`playing=true` 永远不被推翻——无限期保活下
     * AOD 常亮、位置钉死造成「卡在一个字内反复」。写入端死透（外推/歌尾保持中）且
     * MediaSession 明确报告未播放时，把生产者标记为暂停，交给既有暂停驻留/停止检测链路。
     */
    internal fun maybeMarkPausedWhenStaleExtrapolating() {
        val now = clock()
        val audioActive = musicActiveReader()
        if (!shouldMarkPausedWhenStale(
                playing = isPlayingState,
                extrapolating = extrapolating,
                heldAtSongEndStale = heldAtSongEndStale,
                sessionPlaying = sessionPlayingObserved,
                audioActive = audioActive,
                lastRealClockMs = lastRealPositionClockMs,
                now = now
            )
        ) {
            maybeLogAudioActiveVeto(now, audioActive)
            return
        }
        isPlayingState = false
        AppLog.w(
            "LyriconLyricProducer",
            "MediaSession not playing while position stale; marking paused " +
                "(pos=${currentPositionMs}ms staleForMs=${now - lastRealPositionClockMs})"
        )
        recomputeAndEmit(force = true)
    }

    /**
     * 只留诊断：MediaSession 报未播放且位置陈旧，但音频流仍活跃，所以本轮不判暂停。
     * 5s 限频，现场可直接区分「真暂停」与「AOD 下 MediaSession 陈旧」。
     */
    private fun maybeLogAudioActiveVeto(now: Long, audioActive: Boolean?) {
        if (audioActive != true) return
        if (!isPlayingState) return
        if (!extrapolating && !heldAtSongEndStale) return
        if (sessionPlayingObserved != false) return
        if (lastRealPositionClockMs < 0L ||
            now - lastRealPositionClockMs < STALE_POSITION_THRESHOLD_MS
        ) return
        if (now - lastAudioActiveVetoLogMs < POSITION_HEALTH_LOG_MS) return
        lastAudioActiveVetoLogMs = now
        AppLog.i(
            "LyriconLyricProducer",
            "stale MediaSession not-playing ignored: music stream still active " +
                "(pos=${currentPositionMs}ms staleForMs=${now - lastRealPositionClockMs}); " +
                "keeping extrapolation"
        )
    }

    /**
     * 播放中位置停更的兜底推进（安全网）：不依赖 onPositionChanged 是否还在来。
     *
     * 回调链静默、回调被残留/冲刷判定吞掉、或写端冻结时，唯一会推进位置的
     * [advanceExtrapolation] 只在回调到达时执行；一旦回调本身停了，歌词行就会停在
     * 半句上（真机「播放一半卡住」）。看门狗检查：在播 + 已锚定 + 最后真实位置
     * 已过期时，主动按挂钟推进并重发行。advanceExtrapolation 每次都从
     * lastReal + sinceReal 重算，幂等，与回调路径重复执行不会多推。
     *
     * 冻结期间（[watchdogNeedsFastPoll]）看门狗按 1s 一拍，即使刚被 MediaSession 恢复
     * 刷新了 lastReal 也要继续推进并重发——否则恢复后的下一拍又退回 5s 间隔，3s 后
     * 仲裁层仍会判 stale 切源。
     */
    private fun maybeAdvanceStalledPosition() {
        val now = clock()
        val fast = watchdogNeedsFastPoll(now)
        if (!fast && !shouldAdvanceStalledPosition(
                playing = isPlayingState,
                anchored = positionAnchored,
                lastRealClockMs = lastRealPositionClockMs,
                now = now
            )
        ) return
        advanceExtrapolation(now, "watchdog stalled position")
        recomputeAndEmit(force = true)
        if (now - lastStalledAdvanceLogMs < POSITION_WATCHDOG_POLL_MS) return
        lastStalledAdvanceLogMs = now
        AppLog.w(
            "LyriconLyricProducer",
            "watchdog advanced stalled position to ${currentPositionMs}ms " +
                "(stale=${(now - lastRealPositionClockMs) / 1000}s)"
        )
    }

    /**
     * 冻结期是否需要每拍强制推进并重发（见 [shouldFastPollWatchdog]）。正常播放回调 60Hz
     * 到达，不触发，维持常规节拍。
     */
    private fun watchdogNeedsFastPoll(now: Long): Boolean = shouldFastPollWatchdog(
        playing = isPlayingState,
        anchored = positionAnchored,
        extrapolating = extrapolating,
        lastCallbackMs = lastPositionCallbackElapsedMs,
        lastRealClockMs = lastRealPositionClockMs,
        now = now
    )

    /**
     * 连续重订阅无效后，重建整个 subscriber 实例（不只是 subscribeActivePlayer）：
     * 真机 2026-10-19 22:06 连续 6/7 次 subscribeAccepted=true 但 10s 内零回调，
     * 说明 SDK 实例/回调链本身已死。先销毁旧实例再创建新实例（顺序执行，避免同一
     * (包名,进程名) 身份下新旧实例的注册顺序竞态）。
     */
    private fun rebuildSubscriberInstance(reason: String) {
        if (!started) return
        val ctx = contextRef ?: return
        AppLog.w("LyriconLyricProducer", "rebuilding subscriber instance ($reason)")
        val old = subscriber
        subscriber = null
        runCatching {
            old?.unsubscribeActivePlayer(playerListener)
            old?.removeConnectionListener(connectionListener)
            old?.unregister()
            old?.destroy()
        }.onFailure { AppLog.w("LyriconLyricProducer", "old subscriber cleanup failed", it) }
        val sub = runCatching { LyriconFactory.createSubscriber(ctx.applicationContext) }.getOrNull()
        if (sub == null) {
            AppLog.e("LyriconLyricProducer", "subscriber rebuild failed: factory returned null")
            return
        }
        subscriber = sub
        sub.addConnectionListener(connectionListener)
        val accepted = runCatching { sub.subscribeActivePlayer(playerListener) }.getOrDefault(false)
        lastResubscribeAccepted = accepted
        lastForcedResubscribeElapsedMs = clock()
        positionArrivedSinceResubscribe = false
        resubscribeOutcomeSettled = false
        lastPositionCallbackElapsedMs = clock()
        runCatching { sub.register() }
            .onFailure { AppLog.w("LyriconLyricProducer", "subscriber register failed after rebuild", it) }
        AppLog.i("LyriconLyricProducer", "subscriber rebuilt accepted=$accepted")
    }

    /**
     * Recovery action for a silent position feed: unsubscribe + re-subscribe the active player
     * listener, which re-arms the SDK's internal poller/callback registration. Idempotent-safe
     * via the cooldown in the decision function; failures are logged and retried after cooldown.
     */
    internal fun maybeResubscribeOnPositionSilence() {
        if (subscriber == null) return
        val last = lastPositionCallbackElapsedMs
        if (last < 0L) return // never saw a position callback: nothing to compare yet
        val now = clock()
        val silenceMs = now - last
        val playing = watchdogPlaying(isPlayingState, sessionPlayingObserved)
        val cooldown = resubscribeCooldownMs(consecutiveResubscribeFailures)
        val sinceLastAttempt = now - lastForcedResubscribeElapsedMs
        val blindSpot = shouldForceResubscribePositionBlindSpot(
            playing = playing,
            playingStateUnknown = sessionPlayingObserved == null,
            hasSong = currentSong != null,
            silenceMs = silenceMs,
            sinceLastAttemptMs = sinceLastAttempt,
            cooldownMs = cooldown
        )
        if (!shouldForceResubscribePositionFeed(
                silenceMs = silenceMs,
                playing = playing,
                sinceLastAttemptMs = sinceLastAttempt,
                // 2.10:连续无效重建后退避(见 resubscribeCooldownMs)。
                cooldownMs = cooldown
            ) && !blindSpot
        ) {
            return
        }
        // Re-anchor the heartbeat so the same silence doesn't re-trigger before the next poll.
        lastPositionCallbackElapsedMs = now
        forceResubscribeActivePlayer(
            if (blindSpot) {
                "position feed silent for ${silenceMs}ms with playback state unknown; " +
                    "blind-spot rebuild"
            } else {
                "position feed silent for ${silenceMs}ms while playing"
            }
        )
    }

    /**
     * issue #64:「位置在推、歌曲缺失」半死状态的恢复动作。触发条件(全部成立,见
     * [shouldForceResubscribeSongFeed]):播放中 + 位置值仍在推进(证明播放器真在播、
     * SDK 位置通道活着)+ 歌曲缺席超阈值(或 provider 切换后等歌超宽限)+ 冷却期外。
     * 强制重建订阅后 SDK 会对当前在播歌曲补发 onSongChanged,与重启等效(见 #56)。
     */
    internal fun maybeResubscribeOnSongFeed() {
        if (subscriber == null) return
        val now = clock()
        val songAbsentMs = songAbsentSinceMs.let { if (it < 0L) -1L else now - it }
        val providerPendingMs = providerSyncPendingSinceMs.let { if (it < 0L) -1L else now - it }
        val positionAdvancing = lastAdvancingPositionClockMs >= 0L &&
            now - lastAdvancingPositionClockMs < SONG_FEED_POSITION_FRESH_MS
        if (!shouldForceResubscribeSongFeed(
                playing = watchdogPlaying(isPlayingState, sessionPlayingObserved),
                songAbsentMs = songAbsentMs,
                providerSyncPendingMs = providerPendingMs,
                positionAdvancing = positionAdvancing,
                sinceLastAttemptMs = now - lastForcedResubscribeElapsedMs,
                // 2.10:与位置侧共用同一退避冷却(同一条重建动作链)。
                cooldownMs = resubscribeCooldownMs(consecutiveResubscribeFailures)
            )
        ) {
            return
        }
        // 重锚缺席/宽限起点:一次失败的重建不会在冷却后按同一纪元反复重试刷屏;
        // 若歌曲通道真的恢复,onSongChanged 会把它们清成 -1(见 issue #64)。
        if (songAbsentSinceMs >= 0L) songAbsentSinceMs = now
        if (providerSyncPendingSinceMs >= 0L) providerSyncPendingSinceMs = now
        forceResubscribeActivePlayer(
            "song feed missing while position advancing " +
                "(absent=${songAbsentMs}ms providerPending=${providerPendingMs}ms)"
        )
    }

    /**
     * 2.10:结算上一次强制重建的成败 —— 「重建后 [RESUBSCRIBE_VERIFY_WINDOW_MS] 内是否收到
     * onPositionChanged」。判定本身是纯函数 [classifyResubscribeOutcome](可注入时钟、可单测);
     * 本方法只负责推进失败计数与升级告警。由看门狗循环每次轮询调用(单协程,结算一次)。
     *
     * 注意:判据只看位置通道。歌曲侧看门狗发起的重建(位置本来就在推进)会立即被判为
     * 成功 —— 它要验证的 onSongChanged 补发由歌曲侧状态(songAbsentSinceMs 等)自行跟踪,
     * 这里不重复建模。
     */
    internal fun verifyPendingResubscribe() {
        if (resubscribeOutcomeSettled) return
        val now = clock()
        val outcome = classifyResubscribeOutcome(
            subscribeAccepted = lastResubscribeAccepted,
            positionArrivedSinceResubscribe = positionArrivedSinceResubscribe,
            sinceRebuildMs = now - lastForcedResubscribeElapsedMs,
            playing = watchdogPlaying(isPlayingState, sessionPlayingObserved)
        )
        when (outcome) {
            ResubscribeOutcome.PENDING -> return
            ResubscribeOutcome.RECOVERED -> {
                resubscribeOutcomeSettled = true
                if (consecutiveResubscribeFailures > 0) {
                    AppLog.i(
                        "LyriconLyricProducer",
                        "forced resubscribe recovered the position feed; " +
                            "failure streak reset from $consecutiveResubscribeFailures"
                    )
                    consecutiveResubscribeFailures = 0
                }
            }
            ResubscribeOutcome.FAILED -> {
                resubscribeOutcomeSettled = true
                val failures = ++consecutiveResubscribeFailures
                AppLog.w(
                    "LyriconLyricProducer",
                    "forced resubscribe ineffective: no onPositionChanged within " +
                        "${RESUBSCRIBE_VERIFY_WINDOW_MS}ms (subscribeAccepted=$lastResubscribeAccepted); " +
                        "consecutive failures=$failures"
                )
                if (failures >= RESUBSCRIBE_FAILURE_ESCALATION_N) {
                    escalateResubscribeFailures(failures)
                }
                // 重订阅连续无效：升级为整体重建 subscriber 实例（60s 冷却，避免抖动）。
                if (failures >= 1 && now - lastFullRebuildMs >= FULL_REBUILD_COOLDOWN_MS) {
                    lastFullRebuildMs = now
                    rebuildSubscriberInstance("resubscribe failed ${failures}x")
                }
            }
            ResubscribeOutcome.INCONCLUSIVE -> {
                resubscribeOutcomeSettled = true
                AppLog.i(
                    "LyriconLyricProducer",
                    "forced resubscribe verdict inconclusive (not playing during verify window); " +
                        "failure streak=$consecutiveResubscribeFailures kept"
                )
            }
        }
    }

    /**
     * 2.10 升级路径:连续 [RESUBSCRIBE_FAILURE_ESCALATION_N] 次重建均无效后的处置。
     *
     * 只做更强告警 + 冷却退避；整体重建 subscriber 实例已由 [rebuildSubscriberInstance]
     * 在每次重订阅失败后执行（[FULL_REBUILD_COOLDOWN_MS] 冷却）。真机 2026-10-19 22:06
     * 连续 6/7 次 subscribeAccepted=true 但 10s 内零回调，证明只重订阅无法恢复；实例重建
     * 顺序执行（先 destroy 旧实例再 create），避免同一 (包名,进程名) 身份下的注册竞态。
     */
    private fun escalateResubscribeFailures(failures: Int) {
        // AppLog.e 直连底层 android.util.Log(不走 traceEnabled 门控、不做容错):重建链路已在
        // 故障态,告警自身不得成为新的故障源(看门狗协程抛异常会打死重建循环;JVM 单测里
        // android.util.Log 未桩化同样会抛)。
        runCatching {
            AppLog.e(
                "LyriconLyricProducer",
                "forced resubscribe ineffective $failures times in a row (subscribe rejected or no " +
                    "onPositionChanged within ${RESUBSCRIBE_VERIFY_WINDOW_MS}ms); backing off rebuild " +
                    "cooldown to ${resubscribeCooldownMs(failures)}ms — instance-level subscriber rebuild " +
                    "not attempted (CentralServiceReceiver is a process singleton; stop/start owns teardown)"
            )
        }
    }

    /**
     * Shared forced-resubscribe action: rebuild the active-player subscription so the SDK
     * re-arms its poller and re-delivers the current song/state. Applies the shared attempt
     * timestamp so every watchdog respects the same cooldown window.
     *
     * 2.10:记录 `subscribeActivePlayer` 的返回值并武装成败判据(旧实现丢弃返回值,失败重建
     * 与成功无从区分);失败尝试同样重锚静默基线 —— 下一次尝试由冷却(见
     * [resubscribeCooldownMs])与失败计数约束,而不是靠旧静默值立刻重触发。
     */
    private fun forceResubscribeActivePlayer(reason: String) {
        val sub = subscriber ?: return
        lastForcedResubscribeElapsedMs = clock()
        AppLog.w("LyriconLyricProducer", "$reason; rebuilding subscription")
        // issue #56:重建订阅后 SDK 会对当前在播歌曲补发 onSongChanged,与重启等效 —— 在
        // 订阅动作处武装重同步判定窗口,补发按重同步处理(不归零、门控保持敞开)。
        songSeenSinceSubscribe = false
        val accepted = runCatching {
            sub.unsubscribeActivePlayer(playerListener)
            sub.subscribeActivePlayer(playerListener)
        }.onFailure { AppLog.w("LyriconLyricProducer", "forced resubscribe failed", it) }
            .getOrDefault(false)
        positionArrivedSinceResubscribe = false
        lastResubscribeAccepted = accepted
        resubscribeOutcomeSettled = false
        if (!accepted) {
            AppLog.w(
                "LyriconLyricProducer",
                "forced resubscribe rejected by SDK (subscribeActivePlayer=false); " +
                    "this attempt cannot restore the callback path ($reason)"
            )
        }
        // 重建后静默基线从本次订阅起算(与 start 一致)。
        lastPositionCallbackElapsedMs = clock()
    }

    /**
     * 整首歌快照：直接取内存里的排序行数组（与 TimingNavigator 同源，onSongChanged 时
     * 已按 begin 排序），行自带真实 begin/end 与可选 translation/roma/words。trackUri 与
     * emit() 的构造保持同一表达式，保证会话三元组校验成立。实现是纯读 + 一次映射，
     * 管线只在新会话首次进入插件链时调用。
     */
    override fun fullSongSnapshot(): LyricSongSnapshot? {
        val song = currentSong ?: return null
        val lines = navigator?.source ?: return null
        if (lines.isEmpty()) return null
        return LyricSongSnapshot(
            producerId = PRODUCER_ID,
            generation = generation.get(),
            trackUri = "lyricon:${song.id ?: song.name}",
            durationMs = song.duration,
            rows = LyricTimelineSanitizer.sanitizeSnapshotRows(
                lines.mapIndexed { index, line ->
                    LyricSongRow(
                        startMs = line.begin,
                        endMs = line.end,
                        text = line.text.orEmpty(),
                        // 翻译冗余对随行过桥:文本兜底取文(effectiveTranslation)+词表原样携带,
                        // 只带 translationWords 的源在插件链输入侧不丢译文。
                        translation = line.effectiveTranslation(),
                        translationWords = line.toTranslationWords(),
                        roma = line.roma.orEmpty(),
                        words = line.toLyricWords()?.takeIf { it.isNotEmpty() },
                        // 对唱分侧随行进入插件链(取元数据身份版,与状态里 alignedRight 同源)。
                        alignedRight = identityAlignedRight(index)
                    )
                }
            )
        )
    }

    companion object {
        internal const val PRODUCER_ID = "lyricon"

        /**
         * Window after [onSeekTo] during which incoming positions that exactly match the pre-seek
         * position are rejected as lingering shared-memory values. Short (the player writes the
         * post-seek position within a second or two); generous enough to cover the write gap.
         */
        internal const val SEEK_RESIDUAL_REJECTION_WINDOW_MS = 3_000L

        /**
         * If no real position update arrives from shared memory for this duration, the writer
         * is considered completely dead (not just screen-off frozen). A one-shot warning is
         * logged so the arbiter can consider falling back to another producer.
         */
        internal const val STALE_POSITION_THRESHOLD_MS = 15_000L

        /** 共享内存停写后，第二位置源（MediaSession）的探测节流。 */
        internal const val MEDIA_SESSION_POSITION_PROBE_MS = 1_000L

        /** 位置停写期间的健康度采样日志节流（定位卡死现场用）。 */
        internal const val POSITION_HEALTH_LOG_MS = 5_000L

        /**
         * Wall-clock budget after which a silent position source is treated with suspicion while
         * playing. Past this: extrapolation CONTINUES while it stays within the song duration
         * (Doze freezes the shared-memory writer for the whole song while playback continues —
         * the canonical AOD scenario, see issue #3); only once the extrapolation passes the song
         * end (or the duration is unknown) is the writer declared dead and [positionUnknown] set
         * (the active line is cleared) instead of fabricating progress past the song.
         */
        internal const val MAX_EXTRAPOLATION_MS = 45_000L

        /** Poll interval for the position-silence watchdog when idle/paused. */
        private const val POSITION_WATCHDOG_POLL_MS = 5_000L

        /** 播放中(AOD/写入端冻结时)的看门狗快拍间隔,必须小于仲裁层 3s stale 阈值。 */
        private const val POSITION_WATCHDOG_FAST_POLL_MS = 1_000L
        /** 看门狗心跳日志周期。 */
        private const val WATCHDOG_HEARTBEAT_MS = 60_000L
        /** 切歌后超过该时长仍锚不住 → 用 MediaSession 位置锚定。 */
        internal const val UNANCHORED_RECOVERY_MS = 3_000L
        /** 上述锚定尝试的节流（60Hz 回调里不做 Binder 查询）。 */
        private const val UNANCHORED_ANCHOR_RETRY_MS = 1_000L

        /**
         * issue #27: poll interval for the MediaSession stop detector. Multiple matched samples
         * are required before clearing (see [STOP_CONFIRMATIONS]) so a transient state blink on a
         * song change (the transport-gap non-playing edge) doesn't wipe the track.
         */
        internal const val STOP_DETECT_INTERVAL_MS = 4_000L

        /** issue #27: consecutive stopped samples before the track is cleared as stale. */
        internal const val STOP_CONFIRMATIONS = 3

        /**
         * No `onPositionChanged` at all for this long while playing → the SDK's callback path is
         * dead (not merely a frozen shared-memory writer, which still fires callbacks with the
         * stalled value at ~60 Hz). See [shouldForceResubscribePositionFeed].
         */
        internal const val POSITION_SILENCE_RESUBSCRIBE_MS = 20_000L

        /**
         * 播放态不可确认时的盲区兜底阈值（0.3.120 老病根）：回调链死后 isPlayingState
         * 冻结 false、MediaSession 也读不到（sessionPlayingObserved=null），此时「有歌 +
         * 回调全静默」却因 playing=false 永不重建订阅 —— 歌词从此断到进程重启。
         * 用更长阈值（60s）兜底，配合既有冷却防抖。
         */
        internal const val POSITION_SILENCE_BLIND_RESUBSCRIBE_MS = 60_000L

        /** Minimum gap between two forced resubscribes, so a persistent failure doesn't hammer IPC. */
        internal const val RESUBSCRIBE_COOLDOWN_MS = 30_000L

        /**
         * 2.10:重建成功判据的验证窗 —— 重建动作后该窗口内未收到 onPositionChanged 即判本次
         * 重建无效(见 [classifyResubscribeOutcome])。位置流被拉活后毫秒级就有回调,10s 已
         * 远超 SDK 轮询重挂 + IPC 的耗时;且明显小于 [POSITION_SILENCE_RESUBSCRIBE_MS](20s),
         * 保证每次失败在下一次重建尝试之前结算。
         */
        internal const val RESUBSCRIBE_VERIFY_WINDOW_MS = 10_000L

        /** 2.10:连续无效重建达到该次数后升级(更强告警 + 冷却退避)。 */
        internal const val RESUBSCRIBE_FAILURE_ESCALATION_N = 3

        /** 2.10:退避后的冷却上限(基础冷却按 2 的幂增长后的封顶)。 */
        internal const val RESUBSCRIBE_COOLDOWN_MAX_MS = 60_000L

        /** 整体重建 subscriber 实例的最小间隔。 */
        internal const val FULL_REBUILD_COOLDOWN_MS = 60_000L

        /**
         * 陈旧冲刷判定：写端沉默超过该时长后收到的落后值才进入观察（短暂停更交给
         * 既有的 300ms monotonicResume 容差，不启用本判定）。
         */
        internal const val STALE_FLUSH_MIN_SILENCE_MS = 3_000L

        /**
         * 冲刷追赶的单拍跨进阈值：观察位之后的值一拍跨进 ≥1.5s（缓冲位置按写入间隔
         * ~2-3s 压缩在毫秒级送达）视为冲刷在追赶；正常 60Hz 节奏一拍只前进 ~17ms。
         */
        internal const val STALE_FLUSH_RACE_STEP_MS = 1_500L

        /**
         * 值落后最后真实基准 ≥ 该幅度时无条件进入冲刷判定（不看外推状态/沉默时长）：
         * MediaSession 兜底刚把基准恢复到真实位置时，写端送来的冻结残留值落后可达
         * 分钟级，必须拒收（2026-10-24 Lyricon 实测落后 150s）。
         */
        internal const val STALE_FLUSH_BEHIND_BASE_MS = 5_000L

        /**
         * issue #64:位置通道活跃但歌曲数据长期缺席(半死)时,强制重建订阅前的缺席阈值。
         * 正常切歌/(重)连补发的 onSongChanged 在数秒内到达;播放中 30s 无歌且位置值仍在
         * 推进即异常。必须明显大于正常切歌间隙,并大于 [PROVIDER_SYNC_GRACE_MS]。
         */
        internal const val SONG_ABSENCE_RESUBSCRIBE_MS = 30_000L

        /**
         * issue #64:provider 切换后等待 SDK 补发 onSongChanged 的宽限期;超过仍未到(且
         * 位置在推进、播放中)判定歌曲通道半死,由歌曲侧看门狗强制重建订阅。
         */
        internal const val PROVIDER_SYNC_GRACE_MS = 10_000L

        /**
         * issue #64:判定「位置仍在推进」的新鲜度窗口 —— 窗口内有变化的位置值才证明播放器
         * 真在播。已停止/被冻结的播放器只会重复同一值,不应期待新歌,看门狗不得触发。
         */
        internal const val SONG_FEED_POSITION_FRESH_MS = 10_000L

        /**
         * When the player's position stream resumes after a stall, how far below our extrapolated
         * position it may be before we treat it as a real rewind (seek / wrap-around / pause)
         * rather than resume-stage jitter. The Lyricon feed from NetEase is delivered in bursts
         * (~60 Hz with frequent stall/resume), so a small backward drift is normal and must not
         * rewind the active line. Any drop beyond this (a genuine seek or the song resetting to
         * 0 on wrap-around) is honored as a rewind.
         */
        internal const val EXTRAPOLATION_RESUME_TOLERANCE_MS = 300L

        /**
         * Minimum silence from the last REAL position update before a repeated
         * (same-value) position callback counts as a writer stall and extrapolation
         * engages. The SDK re-delivers the last written value between writer updates
         * (on-device 2026-09-28: writes every ~40 ms, a duplicate ~20 ms after each);
         * without this floor every duplicate tripped stall->extrapolate->resume within
         * a single frame - two Info logs and two state emissions per real update
         * (~45 log lines/s rotating diagnostic-trace.log away within minutes).
         * Genuine stalls (Doze writer freeze) persist for seconds, far above this
         * floor, so stall recovery is unchanged.
         */
        internal const val STALL_EXTRAPOLATION_MIN_MS = 500L

        /**
         * issue #11: tolerance for the post-song-change plausibility bound — covers song-change
         * detection lag (SDK poll interval) and position base timestamp skew. Must stay well
         * below the typical old-timeline residual offset (≈ the previous song's duration) so
         * residuals are rejected, and well above the detection lag so genuine positions pass.
         */
        internal const val SONG_START_PLAUSIBILITY_TOLERANCE_MS = 10_000L

        /**
         * issue #11: a real position may slightly exceed the metadata duration near the song's
         * true end (metadata underestimates the audio); within this tolerance it is capped to
         * the duration, beyond it the writer is deemed untrustworthy (stale timeline) and the
         * value is treated as stalled (extrapolate from the last good base).
         */
        internal const val BEYOND_DURATION_TOLERANCE_MS = 2_000L

        /** issue #11: clamp for the residual-advance rate estimate (NetEase speed range). */
        internal const val GATE_RATE_MIN_X = 0.5
        internal const val GATE_RATE_MAX_X = 3.0

        /** issue #11: minimum wall-time span before a rate sample is trusted (div-noise guard). */
        internal const val GATE_RATE_MIN_DELTA_MS = 500L

        /** Default render modes when customization is unavailable; matches SpicyBridgeState defaults. */
        internal fun defaultRenderModes() = ProducerRenderModes(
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
 * 纯函数：便于 JVM 单测覆盖真值表，不依赖 Android 运行时。
 */
internal fun resolveSessionPlayingObserved(
    state: Int?,
    queriedSessionExists: Boolean,
    hasSong: Boolean,
    sameTitlePlaying: Boolean
): Boolean? = when {
    state != null -> classifyActivePlayerPlayback(state) == ActivePlayerPlayback.PLAYING
    queriedSessionExists -> false // 会话在、播放态空 = 该播放器没在播
    hasSong -> sameTitlePlaying // 会话查不到：只认同名在播会话
    else -> null // 无歌、无信息：保持未知，不误触发
}

/**
 * 看门狗是否应主动推进停更的位置：在播、时间线已锚定、且最后真实位置已过期
 * [WATCHDOG_STALLED_POSITION_MS]。暂停（playing=false）时位置本就该冻结；
 * 切歌后尚未锚定时也必须等真实位置（见 positionAnchored）。
 */
internal fun shouldAdvanceStalledPosition(
    playing: Boolean,
    anchored: Boolean,
    lastRealClockMs: Long,
    now: Long,
    minStaleMs: Long = WATCHDOG_STALLED_POSITION_MS
): Boolean = playing && anchored && lastRealClockMs >= 0L &&
    now - lastRealClockMs >= minStaleMs

/** 看门狗兜底推进的停更阈值：正常回调每 ~17ms 一次，2s 不动即视为停更。 */
internal const val WATCHDOG_STALLED_POSITION_MS = 2_000L

/**
 * 冻结期强制外推/重发的停更阈值：比 [WATCHDOG_STALLED_POSITION_MS] 早半拍，留出 1s 快拍
 * 的调度抖动余量，保证冻结后最迟 ~2s 重发一次，始终早于仲裁层 3s stale 阈值。
 */
internal const val WATCHDOG_FAST_POLL_STALE_MS = 1_500L

/**
 * 冻结期快拍判定：播放中 + 已锚定，且位置源冻结/静默（正在外推，或真实位置停更、
 * 回调静默 ≥ [WATCHDOG_FAST_POLL_STALE_MS]）。
 *
 * 不能只看真实位置停更：AOD 下看门狗会用 MediaSession 位置恢复并刷新 lastRealClockMs，
 * 若恢复后立刻退回 5s 节拍，下一发就晚于 3s stale 阈值，仲裁层会把正在播的同一句切到
 * 备用源，AOD 画布因 trackGeneration 变化反复播换行过渡（"像是计时器"）。回调静默或
 * 外推中任一条件成立都应继续每拍心跳重发。
 */
internal fun shouldFastPollWatchdog(
    playing: Boolean,
    anchored: Boolean,
    extrapolating: Boolean,
    lastCallbackMs: Long,
    lastRealClockMs: Long,
    now: Long,
    staleMs: Long = WATCHDOG_FAST_POLL_STALE_MS
): Boolean {
    if (!playing || !anchored) return false
    if (extrapolating) return true
    val callbackSilent = lastCallbackMs >= 0L && now - lastCallbackMs >= staleMs
    val realStale = lastRealClockMs >= 0L && now - lastRealClockMs >= staleMs
    return callbackSilent || realStale
}

/**
 * 陈旧外推期是否应把生产者标成暂停（纯函数，单测钉住）。
 *
 * 只有「MediaSession 明确未播放 + 系统音频流不活跃 + 最后真实位置陈旧超过阈值 +
 * 正在外推/歌尾保持」才判暂停。AOD/Doze 下 MediaSession 播放态会停更甚至误报未播放
 * （实测网易云音频仍在播、外推 22.56s 后真实恢复位置 93071ms 仅差约 6ms），音频活跃
 * 作为独立反证阻止误判，避免 frozen-paused → snapshot not-renderable → AOD 隐藏歌词。
 */
internal fun shouldMarkPausedWhenStale(
    playing: Boolean,
    extrapolating: Boolean,
    heldAtSongEndStale: Boolean,
    sessionPlaying: Boolean?,
    audioActive: Boolean?,
    lastRealClockMs: Long,
    now: Long,
    staleThresholdMs: Long = LyriconLyricProducer.STALE_POSITION_THRESHOLD_MS
): Boolean {
    if (!playing) return false
    if (!extrapolating && !heldAtSongEndStale) return false
    if (sessionPlaying != false) return false
    if (audioActive == true) return false
    // 注意判据用「最后真实位置时刻」而不是「最后回调时刻」：写端停更后 SDK 仍以
    // 60Hz 重发同一停更值，回调一直是新鲜的，只有真实位置时钟暴露停更。
    return lastRealClockMs >= 0L && now - lastRealClockMs >= staleThresholdMs
}
