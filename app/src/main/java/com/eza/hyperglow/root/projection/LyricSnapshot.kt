package com.eza.hyperglow.root.projection

import com.eza.hyperglow.aod.AOD_ROTATION_MODE_PORTRAIT
import com.eza.hyperglow.aod.AodStateWireDuetLine
import com.eza.hyperglow.aod.AodStateWireLimits
import com.eza.hyperglow.aod.AodStateWireMessage
import com.eza.hyperglow.aod.DEFAULT_CANVAS_PADDING_PERCENT
import com.eza.hyperglow.aod.DEFAULT_FULLSCREEN_SAFE_MARGIN_PERCENT
import com.eza.hyperglow.aod.normalizeAodBurnInInterval
import com.eza.hyperglow.aod.normalizeAodBurnInPattern
import com.eza.hyperglow.aod.normalizeAodCanvasAnchor
import com.eza.hyperglow.aod.normalizeAodCanvasPaddingPercent
import com.eza.hyperglow.aod.normalizeAodFullscreenSafeMarginPercent
import com.eza.hyperglow.aod.normalizeAodLandscapeTextScale
import com.eza.hyperglow.aod.normalizeAodRotationMode
import com.eza.hyperglow.aod.normalizeAodRotationSettleMs
import com.eza.hyperglow.aod.normalizePauseLingerMs

internal data class LyricWord(
    val text: String,
    val romanized: String,
    val startMs: Long,
    val endMs: Long,
    val boundaryAfter: Boolean,
    val sourceStart: Int = -1,
    val sourceEnd: Int = -1
)

internal data class LyricRuby(val start: Int, val end: Int, val reading: String)

internal data class LyricLayoutGroup(
    val start: Int,
    val end: Int,
    val kind: String,
    val keepTogether: Boolean,
    val confidence: Double
)

/**
 * 对唱并发行(仅息屏消费):与主行播放窗口重叠的另一唱词行,画布在主行下方同时渲染。
 * v1 不携带 ruby/layoutGroups(三个接入源中只有 Spicy 可产,normalize 侧还要为文本 trim
 * 重算区间;并入 v2 再评估)。
 */
internal data class LyricDuetLine(
    val text: String = "",
    val romanized: String = "",
    val translated: String = "",
    /** 分侧(元数据身份版);渲染面按本面「识别对唱标记」开关在两版之间选用。 */
    val alignedRight: Boolean = false,
    /** 分侧(标记识别版)。 */
    val alignedRightMarkers: Boolean = false,
    /**
     * 和声行(插件行 role=BG 的 x-bg 回声):渲染面走辅助行车道,不与对唱同款
     * (语义见 [com.eza.hyperglow.producer.LyricDuetLine.harmony])。
     */
    val harmony: Boolean = false,
    val lineStartMs: Long = 0L,
    val lineEndMs: Long = 0L,
    val words: List<LyricWord> = emptyList()
)

internal data class LyricSnapshot(
    val revision: Long = 0L,
    val userId: Int = 0,
    val trackGeneration: Long = 0L,
    val updatedAtElapsedMs: Long = 0L,
    /** 隐藏但仍在播放的传输间隙首边(投影侧盖章,见 [stampTransportGapEdge]);0 表示非间隙态。 */
    val transportGapStartedAtElapsedMs: Long = 0L,
    val visible: Boolean = false,
    val playbackActive: Boolean = false,
    val pauseRetentionEligible: Boolean = false,
    val aodEnabled: Boolean = true,
    val lockscreenEnabled: Boolean = false,
    val keepAlive: Boolean = false,
    /**
     * 有限时长保活（「保持息屏活动 N 分钟」）已到点。渲染面据此停掉绘制唤醒与 AOD
     * 重唤醒——只放行 hide 不够，表面仍会持续点亮 AOD 直到播放停止。
     */
    val keepAliveExpired: Boolean = false,
    val positionFollowingEnabled: Boolean = false,
    val burnInPattern: String = "static_bottom",
    val burnInIntervalMs: Long = 60_000L,
    val suppressStockAodContent: Boolean = false,
    val aodRotateWithDevice: Boolean = false,
    val aodRotationMode: String = AOD_ROTATION_MODE_PORTRAIT,
    val aodRotationSettleMs: Long = 1_000L,
    val aodCanvasAnchorLandscape: Float = 0.5f,
    val aodLandscapeTextScale: Float = 1f,
    val aodLandscapeHideStock: Boolean = false,
    val aodLandscapeFullscreen: Boolean = false,
    val aodLandscapeFullscreenSafeMarginPercent: Float = DEFAULT_FULLSCREEN_SAFE_MARGIN_PERCENT,
    val aodDebugShowCanvasFrame: Boolean = false,
    val aodCanvasPaddingPortraitXPercent: Float = DEFAULT_CANVAS_PADDING_PERCENT,
    val aodCanvasPaddingPortraitYPercent: Float = DEFAULT_CANVAS_PADDING_PERCENT,
    val aodCanvasPaddingLandscapeXPercent: Float = DEFAULT_CANVAS_PADDING_PERCENT,
    val aodCanvasPaddingLandscapeYPercent: Float = DEFAULT_CANVAS_PADDING_PERCENT,
    val wakeSignal: Long = 0L,
    val original: String = "",
    val romanized: String = "",
    val translated: String = "",
    val nextLine: String = "",
    /** 下一行歌词的辅助文字(音标/翻译);「显示第二行辅助文字」消费。 */
    val nextLineRomanized: String = "",
    val nextLineTranslated: String = "",
    /**
     * 当前行之后的连续未唱行文本(多行栈「未唱几行」消费;第 1 条与 [nextLine] 同源)。
     * 歌词源只提供单行前瞻时为空,栈回落到 [nextLine]。
     */
    val upcomingLines: List<String> = emptyList(),
    val metadata: String = "",
    /** 原始歌名/歌手/专辑:渲染面按本面「歌曲信息内容」重新组装(per-surface)。 */
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    /** 大元数据引导态:渲染面用本面组装后的歌曲信息替换 original 占位符。 */
    val largeMetadata: Boolean = false,
    /**
     * 纯音乐曲目(整首歌词只有「纯音乐请欣赏」标记,见 producer.PureMusicLyrics):渲染面按
     * 本面「无歌词/纯音乐歌词行为」在保持原标记/替换歌曲信息/交还系统默认间选择(per-surface)。
     */
    val pureMusic: Boolean = false,
    /**
     * 真无歌词曲目(producer `lyricKind == NONE`,整首没有任何歌词行):渲染面按本面
     * 「无歌词/纯音乐歌词行为」在保持原占位/替换歌曲信息/交还系统默认间选择(per-surface)。
     * 纯音乐标记行是 LINE,不会落进本标记,两者互斥。
     */
    val noLyrics: Boolean = false,
    /**
     * 尾奏上下文:最后一句歌词结束后 producer 已清行、投影层补回最后一行,或最后一行仍在
     * 且没有下一行。**不表示延迟已到点**;渲染面按本面 `tailTimeoutDelaySeconds` 用
     * `tailTimeoutActive` 计算后再解释三态。纯音乐/真无歌词由各自标记优先接管。
     */
    val tailEligible: Boolean = false,
    /** 分侧(元数据身份版);标记识别版见 [alignedRightMarkers]。 */
    val alignedRight: Boolean = false,
    /** 分侧(标记识别版);「识别对唱标记」开启的面取本值,否则取 [alignedRight]。 */
    val alignedRightMarkers: Boolean = false,
    val lineLevelSync: Boolean = false,
    val lineStartMs: Long = 0L,
    val lineEndMs: Long = 0L,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val sampledAtElapsedMs: Long = 0L,
    val speed: Float = 1f,
    val words: List<LyricWord> = emptyList(),
    /**
     * 插件提供的逐字翻译词表(词级译文 + 时间窗,见 `PluginLyricField.TRANSLATION_WORDS`):
     * 翻译辅助行按真实词窗点亮。空表 = 无词级数据,渲染侧回落行窗口合成。
     */
    val translationWords: List<LyricWord> = emptyList(),
    val ruby: List<LyricRuby> = emptyList(),
    val layoutGroups: List<LyricLayoutGroup> = emptyList(),
    val weight: String = "Medium",
    val textSizeMode: String = "normal",
    val textSizeCustom: Int = 100,
    val secondaryMode: String = "Main only",
    val animationMode: String = "Gradient",
    val glowMode: String = "Off",
    val motionMode: String = "Fluid",
    val lineSyncFillMode: String = "Top to bottom",
    val overflowMode: String = "Wrap",
    val transitionMode: String = "Fade up",
    val fontFamily: String = "noto",
    val alignmentMode: String = "auto",
    val metadataVisible: Boolean = true,
    val metadataAnchor: String = "top",
    val adaptiveSectioning: Boolean = true,
    /** 歌曲图片帧(有界 JPEG,空数组=无封面):经包名/曲目校对的当前播放音乐软件封面。 */
    val artworkJpeg: ByteArray = ByteArray(0),
    /** 封面稳定键(包名+曲目身份);空串=无封面,渲染侧按帧缓存解码位图。 */
    val artworkKey: String = "",
    /** 对唱并发行(仅息屏消费);null = 无并发行或「显示并发歌词(对唱)」已关。 */
    val duetLine: LyricDuetLine? = null,
    /**
     * 当前行的和声/伴唱辅助文字内容(与 [duetLine] 独立并存,渲染侧走辅助文字车道)。
     */
    val harmonyLines: List<LyricDuetLine> = emptyList(),
    /**
     * 长间奏窗口(上一行 end .. 下一行 start 的原始空隙;0/0 = 无)。渲染面按本面
     * 「长间奏倒计时圆点」开关与「显示下一行」延迟映射解析成圆点窗口
     * (见 root.aod.interludeDotsWindow)。
     */
    val interludeStartMs: Long = 0L,
    val interludeEndMs: Long = 0L
) {
    fun renderContent(): LyricRenderContent = LyricRenderContent(
        trackGeneration,
        original,
        romanized,
        translated,
        nextLine,
        nextLineRomanized,
        nextLineTranslated,
        metadata,
        title,
        artist,
        album,
        largeMetadata,
        pureMusic,
        noLyrics,
        tailEligible,
        alignedRight,
        alignedRightMarkers,
        lineLevelSync,
        lineStartMs,
        lineEndMs,
        durationMs,
        positionMs,
        sampledAtElapsedMs,
        speed,
        words,
        translationWords,
        ruby,
        layoutGroups,
        weight,
        textSizeMode,
        textSizeCustom,
        secondaryMode,
        animationMode,
        glowMode,
        motionMode,
        lineSyncFillMode,
        overflowMode,
        transitionMode,
        fontFamily,
        alignmentMode,
        metadataVisible,
        metadataAnchor,
        adaptiveSectioning,
        artworkKey,
        duetLine,
        interludeStartMs,
        interludeEndMs,
        harmonyLines
    )
}

internal data class LyricRenderContent(
    val trackGeneration: Long,
    val original: String,
    val romanized: String,
    val translated: String,
    val nextLine: String,
    val nextLineRomanized: String = "",
    val nextLineTranslated: String = "",
    val metadata: String,
    /** 原始歌名/歌手/专辑:渲染面按本面「歌曲信息内容」重新组装(per-surface)。 */
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    /** 大元数据引导态:渲染面用本面组装后的歌曲信息替换 original 占位符。 */
    val largeMetadata: Boolean = false,
    /**
     * 纯音乐曲目标记(见 [LyricSnapshot.pureMusic])。纳入变更指纹:同曲目下纯音乐标记
     * 单独出现/消失(整首快照到达)时,控制器也要重投内容。
     */
    val pureMusic: Boolean = false,
    /**
     * 真无歌词曲目(见 [LyricSnapshot.noLyrics])。纳入变更指纹:同曲目下无歌词标记
     * 单独出现/消失时,控制器也要重投内容。
     */
    val noLyrics: Boolean = false,
    /**
     * 尾奏上下文(见 [LyricSnapshot.tailEligible])。纳入变更指纹:进入/离开尾奏时即使
     * 行文本不变,控制器也要重投内容(延迟到点由渲染映射层按本面配置计算)。
     */
    val tailEligible: Boolean = false,
    val alignedRight: Boolean,
    /** 分侧(标记识别版);「识别对唱标记」开启的面取本值,否则取 [alignedRight]。 */
    val alignedRightMarkers: Boolean = false,
    val lineLevelSync: Boolean,
    val lineStartMs: Long,
    val lineEndMs: Long,
    val durationMs: Long,
    val positionMs: Long,
    val sampledAtElapsedMs: Long,
    val speed: Float,
    val words: List<LyricWord>,
    /** 插件逐字翻译词表(见 [LyricSnapshot.translationWords]);空表 = 回落行窗口合成。 */
    val translationWords: List<LyricWord> = emptyList(),
    val ruby: List<LyricRuby>,
    val layoutGroups: List<LyricLayoutGroup>,
    val weight: String,
    val textSizeMode: String,
    val textSizeCustom: Int,
    val secondaryMode: String,
    val animationMode: String,
    val glowMode: String,
    val motionMode: String,
    val lineSyncFillMode: String,
    val overflowMode: String,
    val transitionMode: String,
    val fontFamily: String,
    val alignmentMode: String,
    val metadataVisible: Boolean,
    val metadataAnchor: String,
    val adaptiveSectioning: Boolean,
    /**
     * 变更指纹只带封面键不带 JPEG 字节:每次 wire 解码都会产出新 ByteArray,
     * 按内容比对会让逐帧重渲染判定失效,按键比对则同帧重播仍是「无变化」。
     */
    val artworkKey: String = "",
    /**
     * 对唱并发行(锁屏/息屏各自按自己的开关门控后)。纳入变更指纹:主行不变而并发行
     * 单独加入/离开时,控制器也要重投内容(与 artworkKey 同为内容级指纹)。
     */
    val duetLine: LyricDuetLine? = null,
    /**
     * 长间奏窗口(原始空隙两端;0/0 = 无)。纳入变更指纹:窗口单独出现/消失/平移时
     * 控制器也要重投内容(渲染面按本面开关解析成圆点窗口)。
     */
    val interludeStartMs: Long = 0L,
    val interludeEndMs: Long = 0L,
    /** 和声/伴唱辅助文字行(独立于 [duetLine],走辅助文字车道)。 */
    val harmonyLines: List<LyricDuetLine> = emptyList()
)

internal data class LyricKeepAliveSignal(
    val revision: Long,
    val updatedAtElapsedMs: Long,
    val keepAlive: Boolean,
    val keepAliveExpired: Boolean = false,
    val wakeSignal: Long,
    val playbackActive: Boolean = false,
    val pauseRetentionEligible: Boolean = false,
    val userId: Int = 0
)

internal fun LyricSnapshot.freezeAt(
    nowElapsedMs: Long,
    keepAliveWhileFrozen: Boolean
): LyricSnapshot {
    val elapsedMs = (nowElapsedMs - sampledAtElapsedMs).coerceAtLeast(0L)
    val projectedPosition = positionMs + (elapsedMs * speed.coerceAtLeast(0f)).toLong()
    val frozenPosition = if (durationMs > 0L) {
        projectedPosition.coerceIn(0L, durationMs)
    } else {
        projectedPosition.coerceAtLeast(0L)
    }
    return copy(
        updatedAtElapsedMs = nowElapsedMs,
        visible = true,
        keepAlive = keepAliveWhileFrozen,
        positionMs = frozenPosition,
        sampledAtElapsedMs = nowElapsedMs,
        speed = 0f
    )
}

internal fun pauseLingerRemainingMs(
    pausedAtElapsedMs: Long,
    configuredDurationMs: Long,
    nowElapsedMs: Long
): Long? {
    val durationMs = normalizePauseLingerMs(configuredDurationMs)
    if (durationMs < 0L) return Long.MAX_VALUE
    val elapsedMs = (nowElapsedMs - pausedAtElapsedMs).coerceAtLeast(0L)
    return (durationMs - elapsedMs).takeIf { it > 0L }
}

/**
 * 驻留回合的隐藏首边,以及它开启的是哪一种驻留(暂停驻留还是传输间隙)。
 *
 * 上报的 `updatedAtElapsedMs` 是 producer 发消息的时刻,不是播放停止的时刻,而且 producer
 * 会在 Spotify 每次修订同一暂停态时重发——一次进度更新、另一个应用接管媒体会话都会触发。
 * 把冻结快照锚定到每条到达的消息上,会让有限时长的驻留计时被无限重置:一首早已暂停的
 * 歌词在会话被任何东西"碰一下"时就再驻留一整轮,于是过期歌词盖在了显示另一个播放器的
 * AOD 上。驻留回合只认第一条隐藏边,直到可见快照或终止隐藏态结束它。
 */
internal data class LyricRetentionAnchor(
    val pauseRetentionEligible: Boolean,
    val atElapsedMs: Long
)

internal fun nextLyricRetentionAnchor(
    incoming: LyricSnapshot,
    anchor: LyricRetentionAnchor?,
    nowElapsedMs: Long
): LyricRetentionAnchor? {
    if (incoming.visible) return null
    val eligible = when {
        incoming.pauseRetentionEligible -> true
        incoming.playbackActive -> false
        else -> return null
    }
    return anchor?.takeIf { it.pauseRetentionEligible == eligible }
        ?: LyricRetentionAnchor(
            eligible,
            if (eligible) {
                incoming.updatedAtElapsedMs.coerceIn(0L, nowElapsedMs)
            } else {
                incoming.transportGapStartedAtElapsedMs
                    .takeIf { it > 0L }
                    ?.coerceAtMost(nowElapsedMs)
                    ?: incoming.updatedAtElapsedMs.coerceIn(0L, nowElapsedMs)
            }
        )
}

/**
 * 在投影侧为传输间隙盖章:隐藏+仍在播放且非暂停驻留的快照,其首边继承自同曲目同间隙态的
 * 上一条快照,否则取本条消息的上报时刻。可见/暂停态一律清零。
 */
internal fun stampTransportGapEdge(
    current: LyricSnapshot?,
    incoming: LyricSnapshot
): LyricSnapshot {
    if (incoming.visible || !incoming.playbackActive || incoming.pauseRetentionEligible) {
        return incoming.copy(transportGapStartedAtElapsedMs = 0L)
    }
    val sameGap = current?.takeIf {
        !it.visible && it.playbackActive && !it.pauseRetentionEligible &&
            it.trackGeneration == incoming.trackGeneration
    }
    val edge = sameGap?.transportGapStartedAtElapsedMs?.takeIf { it > 0L }
        ?: incoming.updatedAtElapsedMs
    return incoming.copy(transportGapStartedAtElapsedMs = edge)
}

internal fun LyricRetentionAnchor?.edgeFor(
    pauseRetentionEligible: Boolean,
    fallbackElapsedMs: Long
): Long = this?.takeIf { it.pauseRetentionEligible == pauseRetentionEligible }?.atElapsedMs
    ?: fallbackElapsedMs

/**
 * 既无播放也无暂停驻留的隐藏态。共享快照契约称之为终止态:任何内容都不得由它呈现,
 * 它原本可以重建出的缓存可见快照也随它一并丢弃。
 */
internal fun LyricSnapshot.isTerminalHidden(): Boolean =
    !visible && !playbackActive && !pauseRetentionEligible

internal fun LyricSnapshot.isAuthorizedForPresentation(): Boolean =
    playbackActive || pauseRetentionEligible && speed == 0f

internal sealed interface LyricProjectionMessage {
    val revision: Long
    val updatedAtElapsedMs: Long
    val userId: Int

    data class Snapshot(val value: LyricSnapshot) : LyricProjectionMessage {
        override val revision: Long get() = value.revision
        override val updatedAtElapsedMs: Long get() = value.updatedAtElapsedMs
        override val userId: Int get() = value.userId
    }

    data class KeepAlive(val value: LyricKeepAliveSignal) : LyricProjectionMessage {
        override val revision: Long get() = value.revision
        override val updatedAtElapsedMs: Long get() = value.updatedAtElapsedMs
        override val userId: Int get() = value.userId
    }
}

internal fun normalizeLyricSnapshot(snapshot: LyricSnapshot): LyricSnapshot {
    val original = snapshot.original.trim().take(MAX_LYRIC_LENGTH)
    val trimOffset = snapshot.original.length - snapshot.original.trimStart().length
    val words = snapshot.words.asSequence().take(MAX_WORDS).map { word ->
        val range = normalizeSourceRange(
            snapshot.original.length,
            original.length,
            trimOffset,
            word.sourceStart,
            word.sourceEnd
        )
        word.copy(
            text = word.text.take(MAX_LYRIC_LENGTH),
            romanized = word.romanized.take(MAX_LYRIC_LENGTH),
            startMs = word.startMs.coerceAtLeast(0L),
            endMs = word.endMs.coerceAtLeast(word.startMs.coerceAtLeast(0L)),
            sourceStart = range.first,
            sourceEnd = range.second
        )
    }.toList()
    // 插件逐字翻译词表:条数/文本/时间轻量钳制(与 words 同口径);片段不指向原文,
    // source 范围不参与(恒 -1)。
    val translationWords = snapshot.translationWords.asSequence().take(MAX_WORDS).map { word ->
        val startMs = word.startMs.coerceAtLeast(0L)
        word.copy(
            text = word.text.take(MAX_LYRIC_LENGTH),
            romanized = "",
            startMs = startMs,
            endMs = word.endMs.coerceAtLeast(startMs),
            sourceStart = -1,
            sourceEnd = -1
        )
    }.toList()
    val ruby = snapshot.ruby.asSequence().take(MAX_RUBY).mapNotNull { item ->
        val start = (item.start - trimOffset).coerceAtLeast(0)
        val end = (item.end - trimOffset).coerceAtMost(original.length)
        if (end <= start) null else item.copy(
            start = start,
            end = end,
            reading = item.reading.take(MAX_LYRIC_LENGTH)
        )
    }.toList()
    val layoutGroups = snapshot.layoutGroups.asSequence().take(MAX_LAYOUT_GROUPS).mapNotNull { group ->
        val start = (group.start - trimOffset).coerceAtLeast(0)
        val end = (group.end - trimOffset).coerceAtMost(original.length)
        if (end <= start) null else group.copy(
            start = start,
            end = end,
            kind = group.kind.take(MAX_METADATA_LENGTH),
            confidence = group.confidence.coerceIn(0.0, 1.0)
        )
    }.toList()
    val position = snapshot.positionMs.coerceAtLeast(0L)
    val duration = snapshot.durationMs.coerceAtLeast(0L)
    // 歌曲图片:超限/半截帧整帧丢弃(与投影侧 normalizeAodDisplayState 同 fail-closed 口径)。
    val artworkJpeg = snapshot.artworkJpeg.takeIf {
        it.isNotEmpty() && it.size <= AodStateWireLimits.MAX_ARTWORK_BYTES
    } ?: ByteArray(0)
    val artworkKey = if (artworkJpeg.isEmpty()) {
        ""
    } else {
        snapshot.artworkKey.trim().take(AodStateWireLimits.MAX_ARTWORK_KEY_CHARS)
    }
    // 对唱并发行:文本 trim/钳制(空文本整条丢弃),时间窗钳到非负,词级条数/时间轻量钳制
    // (wire 侧 isValidSnapshot 已做过整包校验,这里只兜投影侧直接构造的快照)。
    val duetLine = snapshot.duetLine?.let { line ->
        val duetText = line.text.trim().take(MAX_LYRIC_LENGTH)
        if (duetText.isEmpty()) {
            null
        } else {
            line.copy(
                text = duetText,
                romanized = line.romanized.trim().take(MAX_LYRIC_LENGTH),
                translated = line.translated.trim().take(MAX_LYRIC_LENGTH),
                alignedRight = line.alignedRight,
                alignedRightMarkers = line.alignedRightMarkers,
                lineStartMs = line.lineStartMs.coerceAtLeast(0L),
                lineEndMs = line.lineEndMs.coerceAtLeast(line.lineStartMs.coerceAtLeast(0L)),
                words = line.words.asSequence().take(MAX_WORDS).map { word ->
                    word.copy(
                        text = word.text.take(MAX_LYRIC_LENGTH),
                        romanized = word.romanized.take(MAX_LYRIC_LENGTH),
                        startMs = word.startMs.coerceAtLeast(0L),
                        endMs = word.endMs.coerceAtLeast(word.startMs.coerceAtLeast(0L))
                    )
                }.toList()
            )
        }
    }
    fun normalizeHarmonyLine(line: LyricDuetLine): LyricDuetLine? {
        val text = line.text.trim().take(MAX_LYRIC_LENGTH)
        if (text.isEmpty()) return null
        return line.copy(
            text = text,
            romanized = line.romanized.trim().take(MAX_LYRIC_LENGTH),
            translated = line.translated.trim().take(MAX_LYRIC_LENGTH),
            alignedRight = line.alignedRight,
            alignedRightMarkers = line.alignedRightMarkers,
            harmony = true,
            lineStartMs = line.lineStartMs.coerceAtLeast(0L),
            lineEndMs = line.lineEndMs.coerceAtLeast(line.lineStartMs.coerceAtLeast(0L)),
            words = line.words.asSequence().take(MAX_WORDS).map { word ->
                word.copy(
                    text = word.text.take(MAX_LYRIC_LENGTH),
                    romanized = word.romanized.take(MAX_LYRIC_LENGTH),
                    startMs = word.startMs.coerceAtLeast(0L),
                    endMs = word.endMs.coerceAtLeast(word.startMs.coerceAtLeast(0L))
                )
            }.toList()
        )
    }
    val harmonyLines = snapshot.harmonyLines.asSequence()
        .take(AodStateWireLimits.MAX_HARMONY_LINES)
        .mapNotNull(::normalizeHarmonyLine)
        .toList()
    // 长间奏窗口:两端钳到歌长,半截/退化窗口整体清零(与投影侧 normalizeAodDisplayState
    // 同口径;wire 侧 isValidSnapshot 已做过整包校验,这里只兜直接构造的快照)。
    val interludeStartMs = snapshot.interludeStartMs.coerceAtLeast(0L).let {
        if (duration > 0L) it.coerceAtMost(duration) else it
    }
    val interludeEndMs = snapshot.interludeEndMs.coerceAtLeast(0L).let {
        if (duration > 0L) it.coerceAtMost(duration) else it
    }
    val interludeValid = interludeStartMs > 0L && interludeEndMs > interludeStartMs
    return snapshot.copy(
        revision = snapshot.revision.coerceAtLeast(0L),
        trackGeneration = snapshot.trackGeneration.coerceAtLeast(0L),
        updatedAtElapsedMs = snapshot.updatedAtElapsedMs.coerceAtLeast(0L),
        visible = snapshot.visible && original.isNotEmpty(),
        original = original,
        romanized = snapshot.romanized.trim().take(MAX_LYRIC_LENGTH),
        translated = snapshot.translated.trim().take(MAX_LYRIC_LENGTH),
        nextLine = snapshot.nextLine.trim().take(MAX_LYRIC_LENGTH),
        nextLineRomanized = snapshot.nextLineRomanized.trim().take(MAX_LYRIC_LENGTH),
        nextLineTranslated = snapshot.nextLineTranslated.trim().take(MAX_LYRIC_LENGTH),
        upcomingLines = snapshot.upcomingLines.asSequence()
            .map { it.trim().take(MAX_LYRIC_LENGTH) }
            .filter { it.isNotEmpty() }
            .take(com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX)
            .toList(),
        metadata = snapshot.metadata.trim().take(MAX_METADATA_LENGTH),
        title = snapshot.title.trim().take(MAX_METADATA_LENGTH),
        artist = snapshot.artist.trim().take(MAX_METADATA_LENGTH),
        album = snapshot.album.trim().take(MAX_METADATA_LENGTH),
        lineStartMs = snapshot.lineStartMs.coerceAtLeast(0L),
        lineEndMs = snapshot.lineEndMs.coerceAtLeast(snapshot.lineStartMs.coerceAtLeast(0L)),
        durationMs = duration,
        positionMs = if (duration > 0L) position.coerceAtMost(duration) else position,
        sampledAtElapsedMs = snapshot.sampledAtElapsedMs.coerceAtLeast(0L),
        speed = snapshot.speed.takeIf { it.isFinite() && it >= 0f } ?: 1f,
        burnInPattern = normalizeAodBurnInPattern(snapshot.burnInPattern),
        burnInIntervalMs = normalizeAodBurnInInterval(snapshot.burnInIntervalMs),
        aodRotationMode = normalizeAodRotationMode(snapshot.aodRotationMode),
        aodRotationSettleMs = normalizeAodRotationSettleMs(snapshot.aodRotationSettleMs),
        aodCanvasAnchorLandscape = normalizeAodCanvasAnchor(snapshot.aodCanvasAnchorLandscape),
        aodLandscapeTextScale = normalizeAodLandscapeTextScale(snapshot.aodLandscapeTextScale),
        aodLandscapeFullscreenSafeMarginPercent = normalizeAodFullscreenSafeMarginPercent(
            snapshot.aodLandscapeFullscreenSafeMarginPercent
        ),
        aodCanvasPaddingPortraitXPercent = normalizeAodCanvasPaddingPercent(
            snapshot.aodCanvasPaddingPortraitXPercent
        ),
        aodCanvasPaddingPortraitYPercent = normalizeAodCanvasPaddingPercent(
            snapshot.aodCanvasPaddingPortraitYPercent
        ),
        aodCanvasPaddingLandscapeXPercent = normalizeAodCanvasPaddingPercent(
            snapshot.aodCanvasPaddingLandscapeXPercent
        ),
        aodCanvasPaddingLandscapeYPercent = normalizeAodCanvasPaddingPercent(
            snapshot.aodCanvasPaddingLandscapeYPercent
        ),
        words = words,
        translationWords = translationWords,
        ruby = ruby,
        layoutGroups = layoutGroups,
        textSizeCustom = snapshot.textSizeCustom.coerceIn(0, 500),
        artworkJpeg = artworkJpeg,
        artworkKey = artworkKey,
        duetLine = duetLine,
        harmonyLines = harmonyLines,
        interludeStartMs = if (interludeValid) interludeStartMs else 0L,
        interludeEndMs = if (interludeValid) interludeEndMs else 0L
    )
}

private fun AodStateWireDuetLine.toLyricDuetLine(): LyricDuetLine = LyricDuetLine(
    text = text,
    romanized = romanized,
    translated = translated,
    alignedRight = alignedRight,
    alignedRightMarkers = alignedRightMarkers,
    harmony = harmony,
    lineStartMs = lineStartMs,
    lineEndMs = lineEndMs,
    words = words.map { word ->
        LyricWord(
            text = word.text,
            romanized = word.romanized,
            startMs = word.startMs,
            endMs = word.endMs,
            boundaryAfter = word.boundaryAfter,
            sourceStart = word.sourceStart,
            sourceEnd = word.sourceEnd
        )
    }
)

internal fun AodStateWireMessage.toLyricProjectionMessage(): LyricProjectionMessage = when (this) {
    is AodStateWireMessage.Snapshot -> LyricProjectionMessage.Snapshot(
        LyricSnapshot(
            revision = revision,
            userId = userId,
            trackGeneration = value.trackGeneration,
            updatedAtElapsedMs = updatedAtElapsedMs,
            visible = true,
            playbackActive = playbackActive,
            pauseRetentionEligible = false,
            aodEnabled = value.aodEnabled,
            lockscreenEnabled = value.lockscreenEnabled,
            keepAlive = keepAlive,
            keepAliveExpired = keepAliveExpired,
            positionFollowingEnabled = value.positionFollowingEnabled,
            burnInPattern = value.burnInPattern,
            burnInIntervalMs = value.burnInIntervalMs,
            suppressStockAodContent = value.suppressStockAodContent,
            aodRotateWithDevice = value.aodRotateWithDevice,
            aodRotationMode = value.aodRotationMode,
            aodRotationSettleMs = value.aodRotationSettleMs,
            aodCanvasAnchorLandscape = value.aodCanvasAnchorLandscape,
            aodLandscapeTextScale = value.aodLandscapeTextScale,
            aodLandscapeHideStock = value.aodLandscapeHideStock,
            aodLandscapeFullscreen = value.aodLandscapeFullscreen,
            aodLandscapeFullscreenSafeMarginPercent =
                value.aodLandscapeFullscreenSafeMarginPercent,
            aodDebugShowCanvasFrame = value.aodDebugShowCanvasFrame,
            aodCanvasPaddingPortraitXPercent = value.aodCanvasPaddingPortraitXPercent,
            aodCanvasPaddingPortraitYPercent = value.aodCanvasPaddingPortraitYPercent,
            aodCanvasPaddingLandscapeXPercent = value.aodCanvasPaddingLandscapeXPercent,
            aodCanvasPaddingLandscapeYPercent = value.aodCanvasPaddingLandscapeYPercent,
            wakeSignal = wakeSignal,
            original = value.original,
            romanized = value.romanized,
            translated = value.translated,
            nextLine = value.nextLine,
            nextLineRomanized = value.nextLineRomanized,
            nextLineTranslated = value.nextLineTranslated,
            upcomingLines = value.upcomingLines,
            metadata = value.metadata,
            title = value.title,
            artist = value.artist,
            album = value.album,
            largeMetadata = value.largeMetadata,
            pureMusic = value.pureMusic,
            noLyrics = value.noLyrics,
            tailEligible = value.tailEligible,
            alignedRight = value.alignedRight,
            alignedRightMarkers = value.alignedRightMarkers,
            lineLevelSync = value.lineLevelSync,
            lineStartMs = value.lineStartMs,
            lineEndMs = value.lineEndMs,
            durationMs = value.durationMs,
            positionMs = value.positionMs,
            sampledAtElapsedMs = value.sampledAtElapsedMs,
            speed = value.speed,
            words = value.words.map { word ->
                LyricWord(
                    text = word.text,
                    romanized = word.romanized,
                    startMs = word.startMs,
                    endMs = word.endMs,
                    boundaryAfter = word.boundaryAfter,
                    sourceStart = word.sourceStart,
                    sourceEnd = word.sourceEnd
                )
            },
            translationWords = value.translationWords.map { word ->
                LyricWord(
                    text = word.text,
                    romanized = word.romanized,
                    startMs = word.startMs,
                    endMs = word.endMs,
                    boundaryAfter = word.boundaryAfter,
                    sourceStart = word.sourceStart,
                    sourceEnd = word.sourceEnd
                )
            },
            ruby = value.ruby.map { item ->
                LyricRuby(item.start, item.end, item.reading)
            },
            layoutGroups = value.layoutGroups.map { group ->
                LyricLayoutGroup(
                    start = group.start,
                    end = group.end,
                    kind = group.kind,
                    keepTogether = group.keepTogether,
                    confidence = group.confidence
                )
            },
            weight = value.weight,
            textSizeMode = value.textSizeMode,
            textSizeCustom = value.textSizeCustom,
            secondaryMode = value.secondaryMode,
            animationMode = value.animationMode,
            glowMode = value.glowMode,
            motionMode = value.motionMode,
            lineSyncFillMode = value.lineSyncFillMode,
            overflowMode = value.overflowMode,
            transitionMode = value.transitionMode,
            fontFamily = value.fontFamily,
            alignmentMode = value.alignmentMode,
            metadataVisible = value.metadataVisible,
            metadataAnchor = value.metadataAnchor,
            adaptiveSectioning = value.adaptiveSectioning,
            artworkJpeg = value.artworkJpeg.bytes,
            artworkKey = value.artworkKey,
            interludeStartMs = value.interludeStartMs,
            interludeEndMs = value.interludeEndMs,
            duetLine = value.duetLine?.toLyricDuetLine(),
            harmonyLines = value.harmonyLines.map { line -> line.toLyricDuetLine() }
        )
    )
    is AodStateWireMessage.Hidden -> LyricProjectionMessage.Snapshot(
        LyricSnapshot(
            revision = revision,
            userId = userId,
            updatedAtElapsedMs = updatedAtElapsedMs,
            visible = false,
            playbackActive = playbackActive,
            pauseRetentionEligible = pauseRetentionEligible && !playbackActive,
            keepAlive = keepAlive,
            keepAliveExpired = keepAliveExpired,
            wakeSignal = wakeSignal
        )
    )
    is AodStateWireMessage.KeepAlive -> LyricProjectionMessage.KeepAlive(
        LyricKeepAliveSignal(
            revision = revision,
            updatedAtElapsedMs = updatedAtElapsedMs,
            keepAlive = keepAlive,
            keepAliveExpired = keepAliveExpired,
            wakeSignal = wakeSignal,
            playbackActive = playbackActive,
            pauseRetentionEligible = false,
            userId = userId
        )
    )
}

private fun normalizeSourceRange(
    sourceLength: Int,
    trimmedLength: Int,
    trimOffset: Int,
    start: Int,
    end: Int
): Pair<Int, Int> {
    if (start == -1 && end == -1) return -1 to -1
    if (start < 0 || start >= end || end > sourceLength) return -1 to -1
    val trimmedStart = (start - trimOffset).coerceAtLeast(0)
    val trimmedEnd = (end - trimOffset).coerceAtMost(trimmedLength)
    return if (trimmedStart < trimmedEnd) trimmedStart to trimmedEnd else -1 to -1
}

private const val MAX_LYRIC_LENGTH = AodStateWireLimits.MAX_LYRIC_CHARS
private const val MAX_METADATA_LENGTH = AodStateWireLimits.MAX_METADATA_CHARS
private const val MAX_WORDS = AodStateWireLimits.MAX_WORDS
private const val MAX_RUBY = AodStateWireLimits.MAX_RUBY
private const val MAX_LAYOUT_GROUPS = AodStateWireLimits.MAX_LAYOUT_GROUPS
