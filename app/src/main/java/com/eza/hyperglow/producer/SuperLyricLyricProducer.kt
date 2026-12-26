package com.eza.hyperglow.producer

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import com.eza.hyperglow.AppLog
import com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX
import com.hchen.superlyricapi.LyricListener
import com.hchen.superlyricapi.LyricView
import com.hchen.superlyricapi.Receiver
import com.hchen.superlyricapi.SuperLyric
import com.hchen.superlyricapi.SuperLyricData
import com.hchen.superlyricapi.SuperLyricLine
import com.hchen.superlyricapi.SuperLyricWord
import com.hchen.superlyricapi.model.Line as ApiLine
import com.hchen.superlyricapi.model.Lyric as ApiLyric
import com.hchen.superlyricapi.model.PlaybackState as ApiPlaybackState
import com.hchen.superlyricapi.model.Stop
import com.hchen.superlyricapi.model.Word as ApiWord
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
import kotlin.math.abs

/**
 * [LyricProducer] backed by the SuperLyric Xposed module, consumed through SuperLyricApi **4.0**.
 *
 * The SuperLyric module (system-service level, "super_lyric.v4") publishes whole lyrics via
 * Binder. This producer registers a [com.hchen.superlyricapi.LyricListener] through
 * [SuperLyric.receiver] and maps each [LyricView] frame into a [LyricProducerState].
 *
 * 4.0 的帧模型：
 * - v4 服务端在换歌/跳转/注册时发一次 FULL（整首 `Lyric`），行切换只发 STATE（index/
 *   position/speed/state），不再每行重发整曲包——3.7 时期「整曲包 + 增量包」的合成逻辑
 *   （`SuperLyricCache.resolve`）已经由 SDK 承担；
 * - 旧 3.x 服务端由 SDK 的 `LegacyTransport` 提升成同一帧模型，所以单测与运行期都不再需要
 *   `hasAllLyrics` / `currentLyricIndex` 的逐字段防护；
 * - 本类把帧还原成内部沿用的 `SuperLyricData` 形状（见 [toSuperLyricData]），选行/翻译/
 *   罗马音/下一行/快照逻辑与 3.7 时期保持一致；
 * - 持有整首行表时经 [fullSongSnapshot] 直接提供快照，插件链直读；
 * - 注册成功与「重启歌词源」成功后主动 [com.hchen.superlyricapi.Receiver.latest] 一次，
 *   冷启动立即出词（见 [maybePullLatestLyric]）。
 *
 * Contract (see `docs/LYRIC_PRODUCER_CONTRACT.md`):
 * - Requires the SuperLyric module active in the system service. Its absence MUST NOT crash
 *   HyperGlow: until the service is reachable, [connection] stays [ProducerConnection.DISCONNECTED]
 *   and [state] stays null, so the arbiter falls back automatically.
 * - [SuperLyric.isAvailable] is polled periodically to track connection; any delivered
 *   [com.hchen.superlyricapi.LyricListener.onLyric] additionally confirms a live connection.
 * - The `spotify:track:` constraint is NOT imposed here (it stays in SpicyBridgeStateReducer).
 *
 * Threading: Binder callbacks arrive on Binder threads; [MutableStateFlow] is thread-safe, so
 * emitting from any callback is safe. [fullSongSnapshot] 可能被管线协程调用，其缓存读写用锁保护。
 *
 * @param clock injectable monotonic clock (millis); defaults to [SystemClock.elapsedRealtime].
 *   Injected in unit tests so emissions run without Android's [SystemClock].
 */
class SuperLyricLyricProducer(
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : LyricProducer {

    override val id: LyricSource = LyricSource.SUPERLYRIC

    private val mutableConnection = MutableStateFlow(ProducerConnection.DISCONNECTED)
    override val connection: StateFlow<ProducerConnection> = mutableConnection.asStateFlow()

    private val mutableState = MutableStateFlow<LyricProducerState?>(null)
    override val state: StateFlow<LyricProducerState?> = mutableState.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var started = false

    /**
     * 后台循环开关（JVM/Robolectric 单测缝）。单测没有 SuperLyric 服务：availability 循环
     * 会立刻把注入的歌词判成「服务消失」清掉，1s 活性循环也会与手动驱动的探测抢拍。
     * 单测在 [start] 前置 false，只保留 receiver 注入与 [maybeProbeSessionLiveness] 直调。
     */
    internal var backgroundLoopsEnabled: Boolean = true

    // start(context) 保存的应用上下文：MediaSession 查询需要它构造 ComponentName。
    @Volatile
    private var contextRef: Context? = null
    private var mediaSessionManager: MediaSessionManager? = null
    private var notificationListenerComponent: ComponentName? = null

    // Session/sequence for arbiter dedup (producerId:generation:sequence).
    private var generation: Int = 0
    private var sequence: Long = 0L

    // Monotonic time of the last delivered lyric (0 = never received / not playing). Used as a
    // heartbeat: if lyrics stop being delivered while we were previously receiving them, we force
    // re-register to recover the IPC callback path (guards against service-side silent drops).
    private var lastLyricElapsedMs: Long = 0L
    private var lastForceReRegisterElapsed: Long = 0L

    /**
     * 当前歌词流的所有者:SuperLyric 服务端把发布方包名作为 `publisher` 传入。
     * null = 尚无 owner(冷启动,或旧服务端只推 `publisher=null`)。第三方 publisher
     * (如 SuperLyric App 的测试发布端 `com.hchen.superlyric`)不得在 owner 仍在播时抢走
     * 歌词流,也不得用空包/`onStop` 清掉 owner 的状态;见 [receiver] 的 onLyric/onStop。
     */
    @Volatile
    private var activePublisher: String? = null

    // 冷启动主动拉取（getLatestLyric）的限流状态，见 [maybePullLatestLyric]。
    private var lastPullLatestElapsedMs: Long = 0L
    private var pulledLatestOnce = false

    /**
     * 「CONNECTED 但 state=null」周期重拉的节流与诊断日志节流（见 [maybeRecoverNullState]）。
     */
    @Volatile
    private var lastNullStatePullElapsedMs: Long = 0L
    @Volatile
    private var lastNullStatePullLogElapsedMs: Long = 0L

    /**
     * `SuperLyric.receiver().latest()` 读取缝：默认走真实 Binder 服务；单测可替换注入
     * 固定帧或 null，不需要真实的 SuperLyric system service。
     */
    internal var latestLyricReader: () -> LyricView? = {
        SuperLyric.receiver().latest()
    }

    // 最近一笔携带全曲（allLyrics）的数据（resolve 合成后的视图），[fullSongSnapshot] 直读。
    // 只进不出：后续不带 allLyrics 的增量包不清掉它；换歌时被新的全曲包覆盖。
    @Volatile
    private var latestFullData: SuperLyricData? = null

    // --- 1s 级 MediaSession 活性探测状态（见 [maybeProbeSessionLiveness]） ---
    /** 最近一次真正发起 MediaSession 查询的时刻（1s 节流）。 */
    private var lastSessionProbeElapsedMs: Long = 0L

    /**
     * 暂停驻留起点（0 = 无）。探测确认 owner 只是暂停时设置；owner 恢复推送/停止/切源时清除。
     * 暂停态 `playing=false`，仅靠 [lastLyricElapsedMs] 会让 owner 很快被判「不新鲜」，
     * 第三方 publisher 的测试包就能抢走歌词流；见 [isActivePublisherLive]。
     */
    @Volatile
    private var pausedResidencySinceMs: Long = 0L

    /**
     * MediaSession 播放态读取缝（Robolectric/JVM 单测）：包名 → [PlaybackState.state]。
     * 默认实现走 [readSessionPlaybackState]；单测替换本缝以注入固定值，避免真实 MediaSession。
     */
    internal var mediaSessionPlaybackStateReader: (String) -> Int? =
        { readSessionPlaybackState(it) }

    /**
     * MediaSession 位置读取缝（Robolectric/JVM 单测）：包名 → 当前播放位置（仅
     * [PlaybackState.STATE_PLAYING] 时返回）。默认实现走 [readSessionPosition]。
     */
    internal var mediaSessionPositionReader: (String) -> Long? =
        { readSessionPosition(it) }

    // [fullSongSnapshot] 结果缓存：会话三元组 + 歌长 + 「数组身份或内容指纹」，任一失配即重建。
    // - 旧模块（≤3.7 发布端）复用同一 allLyrics 实例：增量包经 SuperLyricCache 合成时
    //   `setAllLyrics(cached.getAllLyrics())` 搬的是同一个数组，引用比较直接命中，不付指纹开销；
    // - SuperLyric 4.2 起服务端每跨一行重发整曲包（新数组 + 新行对象，内容不变）：身份必然变化，
    //   由 [contentSignature] 判定内容未变并复用快照，否则插件链与 AOD 投影会每行重算一次；
    // - 行内容真变化（行级译/副文本补到、词表细化、整曲替换）指纹失配，照常重建。
    private val snapshotLock = Any()
    private var snapshotSource: Any? = null
    private var snapshotSignature: Long = 0L
    private var snapshotTrackUri: String? = null
    private var snapshotDurationMs: Long = -1L
    private var snapshotGeneration: Int = -1

    @Volatile
    private var snapshotCache: LyricSongSnapshot? = null

    /**
     * 4.0 订阅端：[LyricListener] 收 [LyricView] 帧。v4 服务端只在换歌/跳转/注册时发 FULL，
     * 行切换发 STATE（复用同一 [ApiLyric] 实例）；旧 3.x 服务端由 SDK 的 LegacyTransport
     * 提升成同一帧模型。适配层把帧还原成内部沿用的 [SuperLyricData] 形状，下面的选行/发射/
     * 快照逻辑与 3.7 时期保持一致。
     */
    internal val listener = object : LyricListener {
        override fun onLyric(view: LyricView) {
            val publisher = view.publisher
            AppLog.i(
                "SuperLyricLyricProducer",
                "onLyric: publisher=$publisher title=${view.lyric.title} " +
                    "line=${view.line?.text?.take(24)} lines=${view.lyric.lineCount} " +
                    "index=${view.index}"
            )
            // 空包(无标题/无 id/无行)直接忽略:探测包、第三方 publisher 的空推送
            // 不得把正在播放的歌词清空或顶成空元数据。
            if (view.lyric.title.isBlank() && view.lyric.id.isBlank() &&
                view.lyric.lines.isEmpty()
            ) {
                AppLog.i(
                    "SuperLyricLyricProducer",
                    "onLyric: ignoring contentless push (publisher=$publisher)"
                )
                return
            }
            val now = clock()
            val owner = activePublisher
            when {
                // 旧服务端/未知 publisher:兼容接受,不抢占也不改写 owner(null 时保持 null)。
                publisher == null -> Unit
                owner == null -> activePublisher = publisher
                owner != publisher -> {
                    if (isActivePublisherLive(now)) {
                        // owner 仍在播且心跳新鲜:第三方 publisher 的整首/增量包一律丢弃,
                        // 不刷新 lastLyricElapsedMs、不改 state —— 否则会顶掉 owner 的歌词,
                        // 或用别人的推送掩盖真实源停更。
                        AppLog.i(
                            "SuperLyricLyricProducer",
                            "onLyric: ignoring publisher=$publisher (owner=$owner still live)"
                        )
                        return
                    }
                    switchPublisher(publisher, now)
                }
                // owner == publisher:正常接受。
            }
            lastLyricElapsedMs = now
            pausedResidencySinceMs = 0L
            mutableConnection.value = ProducerConnection.CONNECTED
            handleIncoming(view)
        }

        override fun onStop(stop: Stop) {
            val publisher = stop.publisher
            AppLog.i(
                "SuperLyricLyricProducer",
                "onStop: publisher=$publisher reason=${stop.reason}"
            )
            val owner = activePublisher
            if (publisher != null && owner != null && publisher != owner) {
                // 第三方 publisher 的 stop 与 owner 无关:不动 state/心跳,避免误清歌词。
                AppLog.i(
                    "SuperLyricLyricProducer",
                    "onStop: ignoring publisher=$publisher (owner=$owner)"
                )
                return
            }
            // Playback paused/stopped: clear the active state so the arbiter can fall back / idle.
            // owner 自己停止(或旧服务端 publisher=null / 尚无 owner)时释放所有权。
            lastLyricElapsedMs = 0L
            pausedResidencySinceMs = 0L
            mutableState.value = null
            activePublisher = null
        }
    }

    // 帧内 [ApiLyric] 实例 → 3.x 行数组的转换缓存:STATE 帧复用同一 Lyric,行内容不变,
    // 复用数组后 [fullSongSnapshot] 走引用快路径,不必每行算指纹。
    private var convertedLyric: ApiLyric? = null
    private var convertedLines: Array<SuperLyricLine>? = null

    private fun toSuperLyricData(view: LyricView): SuperLyricData {
        val lyric = view.lyric
        val lines = if (lyric === convertedLyric && convertedLines != null) {
            convertedLines!!
        } else {
            lyric.lines.map(::toSuperLyricLine).toTypedArray().also {
                convertedLyric = lyric
                convertedLines = it
            }
        }
        return SuperLyricData().apply {
            setTitle(lyric.title)
            setArtist(lyric.artist)
            setAlbum(lyric.album)
            setLyricId(lyric.id)
            if (lyric.duration > 0L) setDuration(lyric.duration)
            setPosition(view.position.coerceAtLeast(0L))
            setCurrentLyricIndex(view.index)
            setAllLyrics(lines)
            view.line?.let { line ->
                setLyric(toSuperLyricLine(line))
                line.translation?.takeIf { it.isNotBlank() }?.let {
                    setTranslation(SuperLyricLine(it, line.start, line.end))
                }
                line.phonetic?.takeIf { it.isNotBlank() }?.let {
                    setSecondary(SuperLyricLine(it, line.start, line.end))
                }
            }
        }
    }

    private fun toSuperLyricLine(line: ApiLine): SuperLyricLine =
        SuperLyricLine(
            line.text,
            line.words?.map { SuperLyricWord(it.text, it.start, it.end) }?.toTypedArray(),
            line.translation,
            line.phonetic,
            line.start,
            line.end
        )

    /**
     * owner 是否仍在播且心跳新鲜。只有这种情况下才拒绝其他 publisher 的推送;
     * 无状态/暂停/超过 [PUBLISHER_SWITCH_GRACE_MS] 未推送时允许合法切源。
     *
     * 暂停驻留（[pausedResidencySinceMs]）单独处理：探测已确认 owner 只是暂停，此时
     * `state.playing=false` 不代表 owner 不新鲜——在 [PAUSED_RESIDENCY_OWNER_HOLD_MS] 内
     * 仍保留所有权，避免第三方 publisher 的测试包把暂停中的歌词顶掉；窗口过后允许其他
     * 播放器接管。播放中的判定与原有宽限逐字节一致。
     */
    private fun isActivePublisherLive(now: Long): Boolean {
        val current = mutableState.value ?: return false
        val last = lastLyricElapsedMs
        val freshPush = last > 0L && now - last < PUBLISHER_SWITCH_GRACE_MS
        if (current.playing) return freshPush
        if (freshPush) return true
        val pausedSince = pausedResidencySinceMs
        return pausedSince > 0L && now - pausedSince < PAUSED_RESIDENCY_OWNER_HOLD_MS
    }

    /**
     * 合法切源:新 publisher 认领歌词流。generation 递增、sequence 归零,清掉上一 owner 的
     * 全曲数据与快照缓存([clearFullSongData] 不碰 [activePublisher]),再接受本笔推送。
     */
    private fun switchPublisher(publisher: String, now: Long) {
        val previous = activePublisher
        AppLog.i(
            "SuperLyricLyricProducer",
            "publisher switch: $previous -> $publisher (previous source not live)"
        )
        generation++
        sequence = 0L
        activePublisher = publisher
        clearFullSongData()
        lastLyricElapsedMs = now
        pausedResidencySinceMs = 0L
    }

    override fun start(context: Context) {
        if (started) {
            AppLog.i("SuperLyricLyricProducer", "start: already started (no-op)")
            return
        }
        started = true
        contextRef = context.applicationContext
        // 跨应用 MediaSession 查询需要通知使用权（授权后 LyricInfoNotificationListener 才会被
        // 绑定）。拿不到时 getActiveSessions 抛 SecurityException，由 reader 的 runCatching
        // 吞掉并返回 null —— 探测静默 no-op，不影响歌词主链路。
        mediaSessionManager = runCatching {
            context.applicationContext.getSystemService(MediaSessionManager::class.java)
        }.getOrNull()
        notificationListenerComponent = runCatching {
            ComponentName(context.applicationContext, LyricInfoNotificationListener::class.java)
        }.getOrNull()
        AppLog.i("SuperLyricLyricProducer", "start: registering receiver")
        ensureReceiverRegistered()
        // 冷启动立即出词：注册后主动拉一次（旧服务端/无播放时静默忽略）。
        maybePullLatestLyric("start")
        // 诊断：服务端实现的 API 版本（v4 返回版本号；3.x 服务端/不可用时返回 0）。
        scope.launch {
            val serverApiVersion = runCatching { SuperLyric.serverApiVersion() }.getOrDefault(0)
            AppLog.i(
                "SuperLyricLyricProducer",
                "serverApiVersion=$serverApiVersion"
            )
        }
        // Poll the service availability so the arbiter can fall back when SuperLyric is absent.
        if (backgroundLoopsEnabled) scope.launch { availabilityLoop() }
        // 1s 级 MediaSession 活性探测：丢行推送时暂停驻留 / 本地重选行（见 maybeProbeSessionLiveness）。
        if (backgroundLoopsEnabled) scope.launch { sessionLivenessLoop() }
    }

    override fun stop() {
        if (!started) {
            AppLog.i("SuperLyricLyricProducer", "stop: not started (no-op)")
            return
        }
        started = false
        runCatching { SuperLyric.receiver().unregister(listener) }
            .onFailure { AppLog.w("SuperLyricLyricProducer", "stop: unregister error", it) }
        scope.cancel()
        mutableConnection.value = ProducerConnection.DISCONNECTED
        mutableState.value = null
        lastLyricElapsedMs = 0L
        pausedResidencySinceMs = 0L
        lastSessionProbeElapsedMs = 0L
        activePublisher = null
        clearFullSongData()
        AppLog.i("SuperLyricLyricProducer", "stop: done")
    }

    /**
     * 「重启歌词源」:注销并重新注册 Binder 接收器,重新武装服务端回调路径。
     * 与 [maybeForceReRegisterOnStall] 同一动作,但由用户显式触发、不看停滞阈值。
     */
    override fun restart() {
        if (!started) {
            AppLog.i("SuperLyricLyricProducer", "restart: not started (no-op)")
            return
        }
        scope.launch {
            val ok = runCatching {
                val receiver = SuperLyric.receiver()
                receiver.unregister(listener)
                receiver.register(listener) == Receiver.RegisterResult.OK &&
                    receiver.isRegistered(listener)
            }.getOrDefault(false)
            if (ok) {
                mutableConnection.value = ProducerConnection.RECONNECTED
                AppLog.i("SuperLyricLyricProducer", "restart: receiver re-registered")
                // 重建回调链后同样主动拉一次:重建到下一次行切换之间不再空窗。
                maybePullLatestLyric("restart")
            } else {
                AppLog.w("SuperLyricLyricProducer", "restart: re-register failed")
            }
        }
    }

    /**
     * 跨源 seek 转发（[LyricProducer.onExternalSeek]）：Lyricon/LyricInfo 先观测到拖动进度条
     * 时把权威位置递过来，SuperLyric 不再等自己的下一次行推送（模块只在跨行时广播，真机
     * 实测拖动后歌词可滞后十余秒）。
     *
     * 只在持有全曲包（allLyrics）时生效：旧模块的逐行推送没有整首行表，无法按位置重选。
     * 选行口径与 [handleIncoming] 的 currentLyricIndex 一致——最后一条 `start <= position`
     * 的行；全量包的 `lyric` 是首行，不能拿它当当前行。
     *
     * 注意：seek 来自其他源，**不代表** SuperLyric 的推送通道还活着，所以这里只更新 state，
     * 不刷新 [lastLyricElapsedMs]（否则一次 seek 会把 60s 停滞重挂/120s 强制拉取掩盖掉）。
     */
    override fun onExternalSeek(positionMs: Long) {
        if (mutableState.value == null) return
        val data = latestFullData ?: return
        val lines = data.takeIf { it.hasAllLyrics() }?.allLyrics ?: return
        if (lines.isEmpty()) return
        val durationMs = durationOf(data, lines)
        if (positionMs < 0L || positionMs > durationMs + EXTERNAL_SEEK_DURATION_TOLERANCE_MS) {
            return
        }
        val index = lineIndexAt(lines, positionMs)
        AppLog.i(
            "SuperLyricLyricProducer",
            "external seek: pos=${positionMs}ms line=$index/${lines.size} " +
                "text=${lines[index].text.take(24)}"
        )
        pausedResidencySinceMs = 0L
        emit(
            line = lines[index],
            data = data,
            indexedRow = true,
            activeIndexOverride = index,
            positionMsOverride = positionMs,
            playingOverride = true,
            speedOverride = 1f,
            sampledAtOverrideMs = clock()
        )
    }

    /**
     * Registers [receiver] with SuperLyric, tolerating the SuperLyric module being absent.
     * 3.4 及更早的 API 在管理器未挂载时 `registerReceiver` 抛 `IllegalStateException`
     * （3.7 起改为静默忽略），所以调用点不设防会在无 SuperLyric 的设备上崩启动；
     * 注册失败保持 DISCONNECTED，由 availability 循环在服务可达后重试。
     */
    private fun ensureReceiverRegistered() {
        val receiver = SuperLyric.receiver()
        val already = runCatching { receiver.isRegistered(listener) }.getOrDefault(false)
        if (already) {
            if (mutableConnection.value != ProducerConnection.CONNECTED &&
                mutableConnection.value != ProducerConnection.RECONNECTED
            ) {
                mutableConnection.value = ProducerConnection.CONNECTED
            }
            return
        }
        val ok = runCatching {
            receiver.register(listener) == Receiver.RegisterResult.OK &&
                receiver.isRegistered(listener)
        }.getOrDefault(false)
        if (ok) {
            mutableConnection.value = ProducerConnection.CONNECTED
            AppLog.i("SuperLyricLyricProducer", "receiver registered")
            // 晚到的注册（模块后于宿主可用）同样补一次主动拉取。
            maybePullLatestLyric("registered")
        } else {
            AppLog.w(
                "SuperLyricLyricProducer",
                "receiver registration deferred; SuperLyric manager not attached"
            )
        }
    }

    private suspend fun availabilityLoop() {
        while (scope.isActive) {
            val available = runCatching { SuperLyric.isAvailable() }.getOrDefault(false)
            if (available) {
                ensureReceiverRegistered()
                maybeRecoverNullState()
                maybeForceReRegisterOnStall()
            } else {
                if (mutableConnection.value != ProducerConnection.DISCONNECTED) {
                    AppLog.i("SuperLyricLyricProducer", "service gone -> DISCONNECTED")
                    mutableConnection.value = ProducerConnection.DISCONNECTED
                    mutableState.value = null
                    // 服务消失:歌词流所有权一并释放,服务恢复后由首个 publisher 重新认领。
                    lastLyricElapsedMs = 0L
                    pausedResidencySinceMs = 0L
                    lastSessionProbeElapsedMs = 0L
                    activePublisher = null
                    clearFullSongData()
                }
            }
            delay(AVAILABILITY_POLL_MS)
        }
    }

    /** 1s 周期驱动 [maybeProbeSessionLiveness]；内部自带节流与逾期判据，未逾期时只读内存。 */
    private suspend fun sessionLivenessLoop() {
        while (scope.isActive) {
            delay(SESSION_LIVENESS_PROBE_MS)
            runCatching { maybeProbeSessionLiveness(clock()) }
                .onFailure {
                    AppLog.w("SuperLyricLyricProducer", "session liveness probe failed", it)
                }
        }
    }

    /**
     * 1s 级 MediaSession 活性探测（只在「推送逾期」时查 owner 的会话）。
     *
     * 背景：SuperLyric 只在跨行时推送。丢行推送后要等 60s 重挂 / 120s 强制拉取，期间
     * AOD 会停在旧行（`playing = line != null` 恒 true），暂停也不会冻结。
     *
     * 判据（全部满足才查询）：
     * - [started] 且 [activePublisher] 非空（只查当前 owner 的包名）；
     * - 当前 state 在播、[latestFullData] 带全曲行表；
     * - 距 owner 最后一笔推送已超过「当前行剩余时长 + 1s」（行 end 未知时 3s）；
     * - 距上次查询 ≥ 1s（[SESSION_LIVENESS_PROBE_MS]）。
     *
     * 结果：
     * - PAUSED/STOPPED/NONE → 暂停驻留态：保留当前行，`playing=false`、`speed=0`，
     *   AOD 冻结而不是继续前进；不清行、不释放 publisher 所有权。
     * - PLAYING 且位置越过当前行 end + 500ms，或与 state 位置差 > 2s（seek）→ 从全曲包
     *   本地重选行并发射，`playing=true`。
     * - 位置正常推进 → 不动作，等真实推送（真实推送到达后 [lastLyricElapsedMs] 更新，
     *   逾期判据自然失效，探测让位）。
     *
     * 无通知使用权时 reader 返回 null，本方法静默 no-op（不会崩、不会误判）。
     */
    internal fun maybeProbeSessionLiveness(now: Long) {
        if (!started) return
        val pkg = activePublisher ?: return
        val current = mutableState.value ?: return
        if (!current.playing) return
        val data = latestFullData?.takeIf { it.hasAllLyrics() } ?: return
        val lines = data.allLyrics ?: return
        if (lines.isEmpty()) return
        if (lastLyricElapsedMs <= 0L) return
        if (now - lastSessionProbeElapsedMs < SESSION_LIVENESS_PROBE_MS) return
        if (now - lastLyricElapsedMs < probeOverdueAfterMs(current)) return

        lastSessionProbeElapsedMs = now
        val playbackState = mediaSessionPlaybackStateReader(pkg) ?: return
        when (playbackState) {
            PlaybackState.STATE_PAUSED,
            PlaybackState.STATE_STOPPED,
            PlaybackState.STATE_NONE -> emitPausedResidency(current, data, now)

            PlaybackState.STATE_PLAYING -> {
                val position = mediaSessionPositionReader(pkg) ?: return
                val lineEnd = current.lineEndMs
                val advancedPastLine = lineEnd > 0L &&
                    position > lineEnd + SESSION_PROBE_LINE_END_MARGIN_MS
                val jumped = abs(position - current.positionMs) > SESSION_PROBE_SEEK_JUMP_MS
                if (!advancedPastLine && !jumped) return
                val index = lineIndexAt(lines, position)
                AppLog.i(
                    "SuperLyricLyricProducer",
                    "session probe: owner=$pkg pos=${position}ms line=$index/${lines.size} " +
                        "(overdue=${now - lastLyricElapsedMs}ms)"
                )
                pausedResidencySinceMs = 0L
                emit(
                    line = lines[index],
                    data = data,
                    indexedRow = true,
                    activeIndexOverride = index,
                    positionMsOverride = position,
                    playingOverride = true,
                    speedOverride = 1f,
                    sampledAtOverrideMs = now
                )
            }

            else -> Unit
        }
    }

    /**
     * 推送逾期阈值：当前行剩余可唱时长（行 end - 当前点位）+ 1s 宽限。行 end 未知（0）时
     * 退化为 3s。用「剩余时长」而不是行 end 的绝对时间戳——后者在歌曲后段会把阈值拉到
     * 数分钟，丢行推送后迟迟不探测。
     */
    private fun probeOverdueAfterMs(state: LyricProducerState): Long {
        val lineEnd = state.lineEndMs
        if (lineEnd <= 0L) return SESSION_PROBE_UNKNOWN_LINE_MS
        val remaining = (lineEnd - state.positionMs).coerceAtLeast(0L)
        return remaining + SESSION_PROBE_OVERDUE_GRACE_MS
    }

    /** 暂停驻留：保留当前行，只把 playing/speed 改成冻结语义，并登记暂停起点供所有权判定。 */
    private fun emitPausedResidency(
        current: LyricProducerState,
        data: SuperLyricData,
        now: Long
    ) {
        val lines = data.allLyrics ?: return
        val index = indexOfStateLine(lines, current)
        if (index < 0) return
        pausedResidencySinceMs = now
        AppLog.i(
            "SuperLyricLyricProducer",
            "session probe: owner paused, holding line=$index text=${current.line.take(24)}"
        )
        emit(
            line = lines[index],
            data = data,
            indexedRow = true,
            activeIndexOverride = index,
            positionMsOverride = current.positionMs,
            playingOverride = false,
            speedOverride = 0f,
            sampledAtOverrideMs = now
        )
    }

    /** 在当前全曲行表里定位 state 的活动行：下标可信时用下标，否则按行文本/起点兜底。 */
    private fun indexOfStateLine(
        lines: Array<SuperLyricLine>,
        state: LyricProducerState
    ): Int {
        val index = state.lineIndex
        if (index in lines.indices && lines[index].text == state.line) return index
        val byStart = lines.indexOfFirst {
            it.text == state.line && it.startTime == state.lineStartMs
        }
        if (byStart >= 0) return byStart
        if (index in lines.indices) return index
        return lines.indexOfFirst { it.text == state.line }
    }

    /**
     * 按播放位置选行：最后一条 `startTime <= position` 的行（与 currentLyricIndex 语义一致）。
     * 位置早于首行时回落首行；allLyrics 未按时间排序时仍取扫描中最后命中的一条。
     */
    private fun lineIndexAt(lines: Array<SuperLyricLine>, positionMs: Long): Int {
        var index = -1
        for (i in lines.indices) {
            if (lines[i].startTime <= positionMs) index = i
        }
        return if (index >= 0) index else 0
    }

    /**
     * Read the owner's MediaSession [PlaybackState.state]. Requires notification access so
     * [MediaSessionManager.getActiveSessions] can see cross-app sessions; returns null when
     * unavailable (no match / no permission / query error) so the probe safely no-ops.
     */
    private fun readSessionPlaybackState(packageName: String): Int? {
        val manager = mediaSessionManagerOrNull() ?: return null
        val component = mediaSessionComponent() ?: return null
        return runCatching {
            manager.getActiveSessions(component)
                .firstOrNull { it.packageName == packageName }
                ?.playbackState
                ?.state
        }.getOrNull()
    }

    /** Read the owner's MediaSession position; only meaningful while STATE_PLAYING. */
    private fun readSessionPosition(packageName: String): Long? {
        val manager = mediaSessionManagerOrNull() ?: return null
        val component = mediaSessionComponent() ?: return null
        return runCatching {
            manager.getActiveSessions(component)
                .firstOrNull { it.packageName == packageName }
                ?.playbackState
                ?.takeIf { it.state == PlaybackState.STATE_PLAYING }
                ?.position
        }.getOrNull()
    }

    /** 懒取 [MediaSessionManager]（start 已初始化；服务/上下文缺失时 null → 探测 no-op）。 */
    private fun mediaSessionManagerOrNull(): MediaSessionManager? {
        mediaSessionManager?.let { return it }
        val context = contextRef ?: return null
        return runCatching { context.getSystemService(MediaSessionManager::class.java) }
            .getOrNull()
            ?.also { mediaSessionManager = it }
    }

    /** 懒取通知监听组件（与 [LyricInfoNotificationListener] 同源，通知使用权授予后才可用）。 */
    private fun mediaSessionComponent(): ComponentName? {
        notificationListenerComponent?.let { return it }
        val context = contextRef ?: return null
        return runCatching { ComponentName(context, LyricInfoNotificationListener::class.java) }
            .getOrNull()
            ?.also { notificationListenerComponent = it }
    }

    /**
     * Recovers from a "frozen lyrics" state: if we have previously received lyrics (so the user is
     * clearly playing) but no `onLyric` has arrived for a long time, the service-side IPC delivery
     * may have been silently dropped while `isReceiverRegistered` still reports registered. Force a
     * fresh unregister+register to re-arm the callback path.
     *
     * 这条路径只重新武装回调，不主动拉取（与 [maybePullLatestLyric] 不叠加）：停滞时拉回的
     * 是同一笔旧行，只会和 12s 停滞窗口的语义打架。
     */
    private fun maybeForceReRegisterOnStall() {
        val last = lastLyricElapsedMs
        if (last <= 0L) return // never received lyrics / not playing: nothing to stall on
        val now = clock()
        val stalledFor = now - last
        if (stalledFor < STALL_RECOVERY_MS) return
        if (now - lastForceReRegisterElapsed < FORCE_RE_REGISTER_COOLDOWN_MS) return
        lastForceReRegisterElapsed = now
        val ok = runCatching {
            val receiver = SuperLyric.receiver()
            receiver.unregister(listener)
            receiver.register(listener) == Receiver.RegisterResult.OK &&
                receiver.isRegistered(listener)
        }.getOrDefault(false)
        if (ok) {
            mutableConnection.value = ProducerConnection.RECONNECTED
            AppLog.i(
                "SuperLyricLyricProducer",
                "force re-register after $stalledFor ms without lyric (recovered)"
            )
            if (stalledFor >= HARD_STALL_RECOVERY_MS) {
                // 长时间停更：回调重挂仍无词。模块只在跨行时广播，重挂后不会补发当前行，
                // 主动拉一次当前全量数据；先清掉陈旧状态，避免「同曲同行」去重把拉回值挡掉。
                //
                // 但只有 owner 真在播放才拉：暂停/停止时「长时间无推送」是正常状态
                // （2026-10-24 实测：暂停 27 分钟，每 ~15s 强拉一次旧行 → 仲裁器在
                // superlyric/lyricon 间来回切，AOD 反复点亮旧行）。owner 未在播时
                // 不清状态、不拉取，交给既有暂停驻留/停止检测链路。
                val pkg = activePublisher
                val ownerPlaying = pkg != null &&
                    mediaSessionPlaybackStateReader(pkg) ==
                        android.media.session.PlaybackState.STATE_PLAYING
                if (ownerPlaying) {
                    mutableState.value = null
                    maybePullLatestLyric("stall-${stalledFor}ms", force = true)
                } else {
                    AppLog.i(
                        "SuperLyricLyricProducer",
                        "stall ${stalledFor}ms with owner not playing; skip pull " +
                            "(pkg=${pkg ?: "unknown"})"
                    )
                }
            }
        } else {
            AppLog.w(
                "SuperLyricLyricProducer",
                "force re-register failed after $stalledFor ms stall; will retry"
            )
        }
    }

    /**
     * CONNECTED 但 state 恒 null 的周期自救（首选源 SuperLyric nullState）。
     *
     * SuperLyric 只在换行/状态变化时推送；若本进程注册前服务端已发布当前行，或冷启动时
     * 丢了首帧，state 会一直停在 null，仲裁器每次都走 `pref=SUPERLYRIC conn=CONNECTED but
     * nullState -> fallback`。原先只有注册/启动时拉一次 `latest()`，之后不再补拉；这里在
     * availability 循环（5s 一拍）里按 [NULL_STATE_PULL_INTERVAL_MS] 重拉：服务端已有当前帧
     * 就能直接出词；若确实没有发布者（模块未注入音乐 App / LSPosed 未勾选该 App），
     * `latest()` 返回 null，只留限频诊断（见 [maybePullLatestLyric]），不影响既有回退。
     */
    /**
     * 诊断：绕过 SDK 4.0 的 ReceiverImpl/LyricCache，直接经 BinderHub 的 Transport 读取
     * 原始 Frame，区分「模块确实没有发布」「只发了 STATE（无整首 doc，4.0 客户端会丢弃）」
     * 「已有 FULL 但 SDK latest/回调没有产出」三种情况。仅 nullState 诊断日志同拍调用。
     */
    private fun logRawLatestFrame(reason: String) {
        val summary = runCatching {
            val hubClass = Class.forName("com.hchen.superlyricapi.internal.BinderHub")
            val hub = hubClass.getField("INSTANCE").get(null)
            val transport = hubClass.getMethod("transport").invoke(hub)
                ?: return@runCatching "transport=null"
            val transportApi = Class.forName("com.hchen.superlyricapi.internal.Transport")
            val frame = transportApi.getMethod("latest").invoke(transport)
                ?: return@runCatching "latest=null"
            val frameClass = frame.javaClass
            val kind = frameClass.getMethod("getKind").invoke(frame)?.toString() ?: "null"
            val doc = frameClass.getMethod("getDoc").invoke(frame)
            val state = frameClass.getMethod("getState").invoke(frame)
            val publisher = frameClass.getMethod("getPublisher").invoke(frame)
            val docInfo = doc?.let {
                val c = it.javaClass
                "doc(id=${c.getMethod("getId").invoke(it)}, " +
                    "lines=${c.getMethod("getLineCount").invoke(it)})"
            } ?: "doc=null"
            val stateInfo = state?.let {
                val c = it.javaClass
                "state(id=${c.getMethod("getId").invoke(it)}, " +
                    "idx=${c.getMethod("getIndex").invoke(it)}, " +
                    "pos=${c.getMethod("getPosition").invoke(it)})"
            } ?: "state=null"
            "kind=$kind $docInfo $stateInfo publisher=$publisher"
        }.getOrElse { "probe error: ${it.javaClass.simpleName}: ${it.message}" }
        AppLog.i("SuperLyricLyricProducer", "raw latest frame ($reason): $summary")
    }

    internal fun maybeRecoverNullState(reason: String = "connected-null-state") {
        if (!started) return
        if (mutableState.value != null) return
        val conn = mutableConnection.value
        if (conn != ProducerConnection.CONNECTED &&
            conn != ProducerConnection.RECONNECTED
        ) return
        val now = clock()
        if (lastNullStatePullElapsedMs != 0L &&
            now - lastNullStatePullElapsedMs < NULL_STATE_PULL_INTERVAL_MS
        ) return
        lastNullStatePullElapsedMs = now
        maybePullLatestLyric(reason)
    }

    /**
     * 冷启动自愈:注册成功后主动向服务端拉取当前在播曲目的全量数据(3.7 起提供)。
     * 服务端只在跨行时广播增量包——冷启动/接收器被杀重启后若不主动拉取,就要等下一次行切换
     * 才出词。旧服务端没有该事务(调用抛错)或当前无播放(返回 null)时静默忽略。
     *
     * 去重/限流:
     * - [PULL_LATEST_COOLDOWN_MS] 内不重复发起:availability 循环每 5s 走一次注册,
     *   「注册成功」分支在服务端反复丢注册状态时会被反复命中,限流防重复 IPC;
     * - 拉回的数据只在「当前无状态」或「曲目不同」时发射:同曲已有实时推送时拉取值更旧,
     *   不得回退覆盖(实时推送才是权威)。
     */
    private fun maybePullLatestLyric(reason: String, force: Boolean = false) {
        if (!started) return
        val now = clock()
        if (pulledLatestOnce && now - lastPullLatestElapsedMs < PULL_LATEST_COOLDOWN_MS) return
        pulledLatestOnce = true
        lastPullLatestElapsedMs = now
        scope.launch {
            val pulled = runCatching { latestLyricReader() }
                .onFailure {
                    AppLog.w(
                        "SuperLyricLyricProducer",
                        "pull latest failed ($reason); service=${mutableConnection.value}",
                        it
                    )
                }
                .getOrNull()
            if (!started) return@launch
            if (pulled == null) {
                if (force) {
                    AppLog.w(
                        "SuperLyricLyricProducer",
                        "stall pull returned no data ($reason)"
                    )
                    logRawLatestFrame(reason)
                } else {
                    // 服务可达但没有帧：通常是对应音乐 App 未被 SuperLyric 模块注入/未发布。
                    // 30s 限频留一条现场，避免每拍刷屏。
                    val logNow = clock()
                    if (logNow - lastNullStatePullLogElapsedMs >= NULL_STATE_PULL_LOG_MS) {
                        lastNullStatePullLogElapsedMs = logNow
                        AppLog.i(
                            "SuperLyricLyricProducer",
                            "pull latest: service reachable but returned no lyric yet ($reason)"
                        )
                        logRawLatestFrame(reason)
                    }
                }
                return@launch
            }
            val current = mutableState.value
            val pulledData = toSuperLyricData(pulled)
            if (!force && current != null && current.trackUri == trackUriOf(pulledData)) {
                AppLog.i(
                    "SuperLyricLyricProducer",
                    "cold-start pull: current track already live, skipped ($reason)"
                )
                return@launch
            }
            AppLog.i(
                "SuperLyricLyricProducer",
                "cold-start pull: emitting latest lyric ($reason) title=${pulled.lyric.title}"
            )
            // 拉回的数据没有 publisher:按当前 owner 的数据处理,不改 activePublisher;
            // 当前无 owner 时也照常接受(旧服务端/冷启动路径不变)。
            handleIncoming(pulled)
        }
    }

    /**
     * 处理一帧 [LyricView]:转成内部 3.x 形状后选取活动行并发射。
     *
     * 4.0 的 v4 帧本身已带整首 `Lyric` 与当前下标(行切换只更新 STATE),旧 3.x 服务端由
     * SDK 的 LegacyTransport 提升成同一形状——所以这里不再需要 3.7 时代的
     * `SuperLyricCache.resolve` 合成与「增量包下标不可信」判定。
     */
    private fun handleIncoming(view: LyricView) {
        val data = toSuperLyricData(view)
        if (data.hasAllLyrics()) {
            latestFullData = data
        }
        val indexedRow = data.hasAllLyrics() && data.hasCurrentLyricIndex()
        // 首句前(v4 index=-1)没有活动行:metadata-only 状态,由 lyricPending 兜住纯音乐误判。
        val line = if (view.index >= 0) selectActiveLine(data, indexedRow) else null
        val playingOverride = when (view.state) {
            ApiPlaybackState.PLAYING, ApiPlaybackState.BUFFERING -> true
            ApiPlaybackState.PAUSED, ApiPlaybackState.STOPPED, ApiPlaybackState.ERROR -> false
            null -> null
        }
        emit(
            line,
            data,
            indexedRow,
            playingOverride = playingOverride,
            speedOverride = view.speed.takeIf { it > 0f }
        )
    }

    /**
     * 活动行选取(3.7 全曲包的坑):
     * - [SuperLyricCache.resolve] 对全量包**原样返回 incoming**,而官方发布端约定全量包的
     *   `lyric` 是**首行**(Demo 注释:「增量包为当前行,全量包为首行」;发布示例
     *   `setLyric(allLines[0])`)——冷启动拿到的全量包若不看 `currentLyricIndex`,整首歌会被
     *   钉在第一行。故 [indexedRow] 为真时,活动行取 `getLyricAt(currentLyricIndex)`
     *   (getLyricAt 自带越界防护,取不到再回落 lyric)。
     * - 下标不可信(见 [handleIncoming] 的判定)时以推送行为准,等价于旧逐行语义。
     */
    private fun selectActiveLine(resolved: SuperLyricData?, indexedRow: Boolean): SuperLyricLine? {
        if (resolved == null) return null
        if (indexedRow) {
            resolved.getLyricAt(resolved.getCurrentLyricIndex())?.let { return it }
        }
        return resolved.getLyric()
    }

    /**
     * 整首歌快照:3.7+ 全曲包(allLyrics)直读,插件链每会话只取一次。行窗口语义与
     * SpicyBridgeDocument 一致,行级 translation/secondary 随行过桥(词表原样携带)。
     * 无 allLyrics(旧模块逐行推送)返回 null,管线自动回落到 LineStreamAggregator。
     *
     * 实现廉价:结果按「会话三元组 + 歌长 + 数组身份/内容指纹」缓存。旧模块的增量包复用
     * 同一 allLyrics 实例,只做引用比较;SuperLyric 4.2 每行重发整曲包时身份每行都变,由
     * [contentSignature] 判定内容未变后复用,不重新映射、不重建。会话三元组
     * (producerId/generation/trackUri)与 [emit] 用同一表达式构造,保证管线校验成立。
     */
    override fun fullSongSnapshot(): LyricSongSnapshot? {
        val data = latestFullData ?: return null
        val lines = data.getAllLyrics() ?: return null
        if (lines.isEmpty()) return null
        val trackUri = trackUriOf(data)
        val durationMs = durationOf(data, lines)
        // 旧模块路径：数组实例不变，引用比较直接命中，不算指纹（保持原有廉价性）。
        synchronized(snapshotLock) {
            val cached = snapshotCache
            if (cached != null && snapshotSource === lines && snapshotTrackUri == trackUri &&
                snapshotDurationMs == durationMs && snapshotGeneration == generation
            ) {
                return cached
            }
        }
        // 4.2 路径：数组每行都是新的，用内容指纹判定是否同一份行表（计算在锁外）。
        val signature = contentSignature(lines)
        synchronized(snapshotLock) {
            val cached = snapshotCache
            if (cached != null && snapshotTrackUri == trackUri &&
                snapshotDurationMs == durationMs && snapshotGeneration == generation &&
                snapshotSignature == signature
            ) {
                // 内容未变，只把缓存身份换成本次数组，后续同包回到引用比较。
                snapshotSource = lines
                return cached
            }
        }
        val snapshot = LyricSongSnapshot(
            producerId = PRODUCER_ID,
            generation = generation,
            trackUri = trackUri,
            durationMs = durationMs,
            // 与 Lyricon 同口径:快照行过一遍时间轴净化(词/行窗矛盾收敛、按起点排序),
            // 使插件链看到的行窗口与活动行在 emit 侧归一后的口径一致。
            rows = LyricTimelineSanitizer.sanitizeSnapshotRows(
                lines.map { line ->
                    LyricSongRow(
                        startMs = line.startTime,
                        endMs = line.endTime,
                        text = line.text,
                        translation = line.getTranslation().orEmpty(),
                        roma = line.getSecondary().orEmpty(),
                        words = line.words?.map { it.toLyricWord() }?.takeIf { it.isNotEmpty() }
                    )
                }
            )
        )
        synchronized(snapshotLock) {
            snapshotSource = lines
            snapshotSignature = signature
            snapshotTrackUri = trackUri
            snapshotDurationMs = durationMs
            snapshotGeneration = generation
            snapshotCache = snapshot
        }
        return snapshot
    }

    /** 快照歌长:优先服务端总时长,缺失时退回末行结束时间。 */
    private fun durationOf(data: SuperLyricData, lines: Array<SuperLyricLine>): Long =
        data.takeIf { it.hasDuration() }?.duration
            ?: lines.lastOrNull()?.endTime
            ?: 0L

    /**
     * 整曲行表内容指纹（64 位）。
     *
     * 只覆盖会进 [LyricSongRow] 的字段：行窗口、文本、行级译/副文本、词表。用途是识别
     * 「数组身份变了但内容没变」——SuperLyric 4.2 起每跨一行都把整曲包重新序列化一遍，
     * 接收侧拿到的是全新数组与全新行对象。旧发布端（≤3.7）的增量包经
     * `SuperLyricCache` 合成时复用缓存里的同一数组，走 [snapshotSource] 引用快路径，
     * 不会执行到这里之外的额外映射。
     *
     * 行内容真变化（译/副文本补到、词表细化、整曲替换）会让指纹失配，快照照常重建。
     */
    private fun contentSignature(lines: Array<SuperLyricLine>): Long {
        var hash = SIGNATURE_SEED
        hash = mixSignature(hash, lines.size.toLong())
        for (line in lines) {
            hash = mixSignature(hash, line.startTime)
            hash = mixSignature(hash, line.endTime)
            hash = mixSignature(hash, line.text.hashCode().toLong())
            hash = mixSignature(hash, line.getTranslation()?.hashCode()?.toLong() ?: -1L)
            hash = mixSignature(hash, line.getSecondary()?.hashCode()?.toLong() ?: -1L)
            val words = line.words
            hash = mixSignature(hash, (words?.size ?: -1).toLong())
            if (words != null) {
                for (word in words) {
                    hash = mixSignature(hash, word.startTime)
                    hash = mixSignature(hash, word.endTime)
                    hash = mixSignature(hash, word.word.hashCode().toLong())
                }
            }
        }
        return hash
    }

    /** 逐值混合（FNV-1a 变体），把「行数/时间/文本」压成一个 64 位指纹。 */
    private fun mixSignature(hash: Long, value: Long): Long {
        var mixed = hash xor value
        mixed *= SIGNATURE_PRIME
        return mixed xor (mixed ushr 32)
    }

    /**
     * 会话标识:3.7 起 `lyricId` 是稳定身份(也是缓存自愈的键),优先用它;旧模块退回标题。
     */
    private fun trackUriOf(data: SuperLyricData?): String =
        data?.takeIf { it.hasLyricId() }?.lyricId
            ?.let { "superlyric:$it" }
            ?: "superlyric:${data?.title.orEmpty()}"

    /**
     * 会话结束后丢弃全曲数据与快照缓存(不跨会话保留整首行数组)。
     * 不触碰 [activePublisher]:换歌/切源时所有权由 onLyric/onStop 管理。
     */
    private fun clearFullSongData() {
        latestFullData = null
        synchronized(snapshotLock) {
            snapshotSource = null
            snapshotSignature = 0L
            snapshotTrackUri = null
            snapshotDurationMs = -1L
            snapshotGeneration = -1
            snapshotCache = null
        }
    }

    /**
     * Build and emit a [LyricProducerState] from the selected active [SuperLyricLine] (or null to
     * keep only metadata).
     *
     * 下一行:
     * - 3.7 全曲包路径(下标可信,[indexedRow] 为真):下一行取 `allLyrics[idx+1]`,起点用其
     *   真实 `startTime`(末行/无时间则诚实留空),行级罗马音/翻译一并下发。
     * - 旧路径(无 allLyrics,或下标不可信):`secondary` 是下一行(SuperLyricApi-3.4 反编译
     *   语义,12:34 抓取时 arbiter 回落到本通道、nextLine 却写死空串的病因)。发布方不推
     *   secondary 时 nextLine 诚实留空,`nextLineStartMs` 用当前行结束时间近似(下一行 ≈
     *   当前行结束后开始)。
     *
     * Staleness: unlike Lyricon's ~60 Hz position feed, this channel only pushes ON LINE CHANGE.
     * Long interludes (instrumental bridges, spaced lyrics) legitimately produce >3 s gaps, which
     * the arbiter's uniform 3 s staleness misreads as a dead source, flapping the fallback chain
     * mid-song. A 12 s window tolerates line gaps while still falling back on a genuinely dead
     * publisher well inside a typical verse.
     *
     * @param activeIndexOverride 本地重选行（跨源 seek / MediaSession 探测）时强制使用的
     *   allLyrics 下标；null = 沿用推送的 currentLyricIndex（[indexedRow] 为真时）。
     * @param positionMsOverride 权威位置（seek/探测）；null = 沿用推送的 position / 行首。
     * @param playingOverride / @param speedOverride / @param sampledAtOverrideMs
     *   暂停驻留态需要把 playing 置 false、speed 置 0、采样时刻取探测时刻。
     */
    private fun emit(
        line: SuperLyricLine?,
        data: SuperLyricData?,
        indexedRow: Boolean,
        activeIndexOverride: Int? = null,
        positionMsOverride: Long? = null,
        playingOverride: Boolean? = null,
        speedOverride: Float? = null,
        sampledAtOverrideMs: Long? = null
    ) {
        val now = clock()
        if (line == null) {
            if (data == null) {
                mutableState.value = null
                return
            }
            // Metadata-only push (no active line): still surface the track so the UI has a title.
        }
        val words = line?.words?.map { it.toLyricWord() }
            ?.takeIf { it.isNotEmpty() }
        // 行窗/词窗基准统一(见 [LyricTimelineNormalizer]):同一行两阶段下发(带/不带词表,
        // 真机实测同一行窗 words=13 ↔ words=0)时,带词表的一笔不得给出与词窗自相矛盾的行窗。
        // 只治词窗越出行窗(并集扩展)与行窗远超可唱估时(向词对齐);正常拖尾与无词表一笔原样。
        val window = line?.let {
            LyricTimelineNormalizer.normalizeLineWindow(
                beginMs = it.startTime,
                endMs = it.endTime,
                wordBeginMs = words?.minOf { word -> word.startMs },
                wordEndMs = words?.maxOf { word -> word.endMs },
                estimatedSingMs = LyricTimelineNormalizer.estimatedSingMs(it.text)
            )
        }
        // SuperLyric pushes only the active line, so per-word timing implies SYLLABLE karaoke.
        val lyricKind = when {
            line == null -> LyricKind.NONE
            words != null -> LyricKind.SYLLABLE
            else -> LyricKind.LINE
        }

        // ---- 3.7 全曲包通道:下标/整曲元数据可用时优先取用,旧路径逐字节保持 ----
        val allLyrics = data?.takeIf { it.hasAllLyrics() }?.allLyrics
        val lyricIndex = when {
            activeIndexOverride != null -> activeIndexOverride
            indexedRow && data != null -> data.currentLyricIndex
            else -> -1
        }
        val nextAll = if (lyricIndex >= 0) allLyrics?.getOrNull(lyricIndex + 1) else null
        // 旧路径(无 allLyrics 或下标不可信):`secondary` 是下一行,保留旧启发式。
        val legacySecondary = data?.takeIf { it.hasSecondary() }?.secondary
        // 多行栈「未唱几行」:全曲包路径从下一行起连续取非空行,最多 MULTI_LINE_NEXT_LINES_MAX 条,
        // 第 1 条与 nextLine 同源。旧路径只有单行前瞻,诚实留空,由多行栈回落到 nextLine。
        val upcomingLines = if (lyricIndex >= 0 && allLyrics != null) {
            buildList {
                var index = lyricIndex + 1
                while (index < allLyrics.size && size < MULTI_LINE_NEXT_LINES_MAX) {
                    val text = allLyrics[index].text.orEmpty()
                    if (text.isNotBlank()) add(text)
                    index++
                }
            }
        } else {
            emptyList()
        }

        // 翻译/罗马音:全曲包路径优先行级字段(3.7 行模型),缺失时回落 data 级;旧路径沿用
        // data 级翻译、罗马音恒空(旧版模块 data.secondary 是下一行,不能当罗马音用)。
        val translatedLine = if (allLyrics != null) {
            line?.takeIf { it.hasTranslation() }?.translation
                ?: data?.takeIf { it.hasTranslation() }?.translation?.text.orEmpty()
        } else {
            data?.translation?.text.orEmpty()
        }
        val romanizedLine = if (allLyrics != null) {
            line?.takeIf { it.hasSecondary() }?.secondary
                ?: data?.takeIf { it.hasSecondary() }?.secondary?.text.orEmpty()
        } else {
            ""
        }

        // 歌长/进度:3.7 起服务端给出整曲时长与当前点位;缺失(旧模块)保持旧值(行末/行首)。
        // 歌长下限钳到行窗末尾、进度钳进 [0, 歌长]:AOD 快照校验要求 lineEndMs ≤ durationMs、
        // positionMs ∈ [0, durationMs],否则整帧被拒收(歌词整段不刷新)。
        val durationMs = data?.takeIf { it.hasDuration() }?.duration
            ?.coerceAtLeast(window?.endMs ?: 0L)
            ?: (line?.endTime ?: 0L)
        val positionMs = positionMsOverride
            ?.coerceIn(0L, durationMs)
            ?: data?.takeIf { it.hasPosition() }?.position
                ?.coerceIn(0L, durationMs)
            ?: (line?.startTime ?: 0L)

        sequence++
        mutableState.value = LyricProducerState(
            producerId = PRODUCER_ID,
            generation = generation,
            sequence = sequence,
            status = "ready",
            trackUri = trackUriOf(data),
            title = data?.title.orEmpty(),
            artist = data?.artist.orEmpty(),
            album = data?.album.orEmpty(),
            imageId = "",
            line = line?.text.orEmpty(),
            romanizedLine = romanizedLine,
            translatedLine = translatedLine,
            // 全曲包路径下发真实行下标;旧路径保持 0(既有行为,AodStateProjector 以 >=0 判活动行)。
            lineIndex = if (lyricIndex >= 0) lyricIndex else 0,
            positionMs = positionMs,
            durationMs = durationMs,
            sampledAtElapsedMs = sampledAtOverrideMs ?: now,
            speed = speedOverride ?: 1f,
            playing = playingOverride ?: (line != null),
            receivedAtElapsedMs = now,
            words = words,
            renderModes = defaultRenderModes(),
            lyricKind = lyricKind,
            // 4.x 发布端首句前只发 metadata(index=-1、无 allLyrics),但 lyricId 已在:歌词
            // 文档存在、只是还没唱到第一行。长前奏下不能据此判纯音乐(见 lyricPending)。
            // 3.4/3.5 旧模块没有 lyricId,逐行包 line 恒非空,恒为 false,行为不变。
            lyricPending = line == null && data?.hasLyricId() == true,
            alignedRight = false,
            lineStartMs = window?.beginMs ?: 0L,
            lineEndMs = window?.endMs ?: 0L,
            ruby = emptyList(),
            layoutGroups = emptyList(),
            hasTimedLyrics = line != null,
            nextLineStartMs = if (lyricIndex >= 0) {
                nextAll?.startTime?.takeIf { it > 0L }
            } else {
                legacySecondary?.startTime ?: window?.endMs?.takeIf { it > 0L }
            },
            nextLine = if (lyricIndex >= 0) {
                nextAll?.text.orEmpty()
            } else {
                legacySecondary?.text.orEmpty()
            },
            nextLineRomanized = nextAll?.takeIf { it.hasSecondary() }?.secondary.orEmpty(),
            nextLineTranslated = nextAll?.takeIf { it.hasTranslation() }?.translation.orEmpty(),
            upcomingLines = upcomingLines,
            staleAfterMs = LINE_EVENT_STALE_AFTER_MS
        )
    }

    private fun SuperLyricWord.toLyricWord() = LyricWord(
        text = word,
        romanized = "",
        startMs = startTime,
        endMs = endTime,
        boundaryAfter = false
    )

    companion object {
        private const val PRODUCER_ID = "superlyric"
        private const val AVAILABILITY_POLL_MS = 5_000L

        /** [contentSignature] 的 64 位 FNV-1a 起点（0xcbf29ce484222325）与质数（0x100000001b3）。 */
        private const val SIGNATURE_SEED = -0x340d631b7bdddcdbL
        private const val SIGNATURE_PRIME = 0x100000001b3L

        /**
         * Staleness override for this channel: SuperLyric pushes only on line change, so a
         * >3 s gap is a normal interlude, not a dead source. 12 s 仍偏短——真机间奏常见
         * 15–30 s，超窗后仲裁器每十来秒在首选源与回退源之间往返一次，每次换整张行表
         * （62 行 ↔ 60 行）会跳掉正在过的句子。放宽到 30 s；真正的死链路由本插件的
         * 60s 重注册兜底，不靠 stale 回退。See [emit].
         */
        internal const val LINE_EVENT_STALE_AFTER_MS = 30_000L

        /**
         * 第三方 publisher 接管歌词流的心跳宽限:owner 的最后一笔推送在此时长内视为仍在播,
         * 其他 publisher 的推送一律丢弃(不刷新心跳、不改 state)。SuperLyric 只在跨行时
         * 推送,长间奏可能超过该窗口,此时允许合法切源(见 [isActivePublisherLive])。
         */
        internal const val PUBLISHER_SWITCH_GRACE_MS = 8_000L

        /** 1s 级 MediaSession 活性探测周期（也是查询节流）。 */
        internal const val SESSION_LIVENESS_PROBE_MS = 1_000L

        /** 推送逾期宽限：当前行剩余时长之外再多等 1s，避免行尾正常切换被探测抢跑。 */
        private const val SESSION_PROBE_OVERDUE_GRACE_MS = 1_000L

        /** 当前行 end 未知（0）时的逾期阈值。 */
        private const val SESSION_PROBE_UNKNOWN_LINE_MS = 3_000L

        /** MediaSession 位置越过当前行 end 这么多才算行切换。 */
        private const val SESSION_PROBE_LINE_END_MARGIN_MS = 500L

        /** MediaSession 位置与 state 位置差超过此值视为 seek。 */
        private const val SESSION_PROBE_SEEK_JUMP_MS = 2_000L

        /** 跨源 seek 允许越过歌长的容差。 */
        private const val EXTERNAL_SEEK_DURATION_TOLERANCE_MS = 2_000L

        /**
         * 暂停驻留期间保留 publisher 所有权的上限：探测确认 owner 暂停后，第三方 publisher
         * 的推送在该窗口内仍被丢弃，避免测试包/其他发布端把暂停中的歌词顶掉；窗口过后
         * 允许其他播放器接管。
         */
        internal const val PAUSED_RESIDENCY_OWNER_HOLD_MS = 30_000L

        /** No `onLyric` for this long while playing → the callback path is likely dropped. */
        private const val STALL_RECOVERY_MS = 60_000L

        /**
         * 停更超过该时长后，仅重挂回调已无法恢复（模块只在跨行广播，不会补发当前行）：
         * 升级为强制拉取当前全量数据，避免整首歌一直无词。
         */
        private const val HARD_STALL_RECOVERY_MS = 120_000L

        /** Minimum gap between two forced re-registers, so a persistent stall doesn't hammer IPC. */
        private const val FORCE_RE_REGISTER_COOLDOWN_MS = 30_000L

        /**
         * 冷启动主动拉取的最小间隔:覆盖 availability 循环两拍(2×5s),既能在注册后立刻补拉,
         * 又不会在服务端反复丢注册状态时反复拉取整首歌词。
         */
        private const val PULL_LATEST_COOLDOWN_MS = 10_000L

        /** CONNECTED+nullState 时周期重拉 latest() 的间隔（availability 循环 5s 一拍）。 */
        private const val NULL_STATE_PULL_INTERVAL_MS = 30_000L

        /** 服务可达但 latest() 无帧时的诊断日志限频。 */
        private const val NULL_STATE_PULL_LOG_MS = 30_000L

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
