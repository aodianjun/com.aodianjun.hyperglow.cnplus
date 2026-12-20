package com.eza.hyperglow.aod

import com.eza.hyperglow.customization.CompiledCustomization
import com.eza.hyperglow.customization.METADATA_PARTS_DEFAULT
import com.eza.hyperglow.customization.METADATA_SEPARATORS_DEFAULT
import com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.composeSongMetadata
import com.eza.hyperglow.customization.resolveLineTransition
import com.eza.hyperglow.producer.LyricKind
import com.eza.hyperglow.producer.LyricProducerState
import com.eza.hyperglow.producer.sameDuetLyricText
import com.eza.hyperglow.producer.LyricLayoutGroup
import com.eza.hyperglow.producer.LyricRuby
import com.eza.hyperglow.producer.LyricWord
import com.eza.hyperglow.producer.classifyCreditLines
import com.eza.hyperglow.root.HookLogger

/**
 * 播放中无歌词 / 纯音乐 / 间奏时的占位符。用 🎶 明确表示「音乐正在播放」，
 * 与暂停时冻结的最后快照（或不可见态）区分开，避免播放中看起来像暂停。
 */
internal const val PLAYING_PLACEHOLDER = "🎶"

/**
 * 纯函数映射层：把 [LyricProducerState]（生产者边界）映射成 [AodDisplayState]（SystemUI 投递载荷）。
 *
 * 这是 `AodProjectionEngine.project()` 历史映射逻辑的提取，作为 Phase 1 纯重构的一步：
 * - **入参只有 [LyricProducerState]**，不再读 `SpicyBridgeState` / `SpicyBridgeDocumentStore`
 *   （spec clause 8：projection MUST NOT re-select the active line）。活动行、per-word 时序、
 *   渲染模式、下一行起点等全部由生产者预先计算好，本函数只做格式转换。
 * - **纯函数、无 Android 框架依赖**（`prefs`/`compiled` 作为入参注入），可单测覆盖全部分支。
 * - Phase 1 阶段引擎暂不调用本函数（仍走原 `project(state: SpicyBridgeState, ...)`），
 *   本函数先建立测试基线；Phase 3 引擎切换 `arbiter.active` 后作为唯一映射入口启用。
 *
 * 行为与原 `project()` 的映射分支严格对齐（见 [projectToDisplay] 内联注释引用的原判定），
 * 以便 Phase 3 切换时做字段级 diff 验证零回归。
 *
 * @param state 生产者发出的当前状态（已含活动行信息）。
 * @param now 当前单调时钟（`SystemClock.elapsedRealtime`），用于位置前向投影。
 * @param prefs AOD 渲染偏好（`aodEnabled`/`keepAwake`/`keepAwakeDurationMs`/`burnIn` 等，
 *   原引擎从 `appContext` 读取，这里注入以保持纯函数）。
 * @param compiled 编译后的定制配置（`profiles[SURFACE_AOD]` 决定 `aodEnabled`/`metadataVisible`
 *   的覆盖，原引擎从 `appContext` 读取，这里注入）。
 * @param metadataIntroPolicy 大元数据引导策略（有状态，注入以复用引擎实例）。
 * @param powerSessionPolicy 保活会话策略（有状态，注入以复用引擎实例）。
 * @param userId 当前进程用户 id（原引擎内联调用 `currentProcessUserId()`，此处注入以保持
 *   纯函数性——`currentProcessUserId()` 依赖 `android.os.UserHandle`/`android.os.Process`，
 *   在 JVM 单测里是 stub，调用会抛 `RuntimeException("Stub!")`）。
 */
@Suppress("unused") // Phase 1：仅单测引用，Phase 3 引擎切换后启用
internal fun projectToDisplay(
    state: LyricProducerState,
    now: Long,
    prefs: AodRenderConfig,
    compiled: CompiledCustomization?,
    metadataIntroPolicy: SongMetadataIntroPolicy,
    powerSessionPolicy: AodPowerSessionPolicy,
    userId: Int,
    artworkJpeg: ByteArray = ByteArray(0),
    artworkKey: String = "",
    /**
     * 曲目级纯音乐结论(见 `producer.resolvePureMusic`):整首歌词只有「纯音乐请欣赏」
     * 标记时为真。由引擎从整首快照/当前行判定后注入(纯函数保持无生产者依赖),随快照下发,
     * 各渲染面按本面「无歌词/纯音乐歌词行为」消费。
     */
    pureMusic: Boolean = false,
    /**
     * 真无歌词结论(producer `lyricKind == NONE`,整首没有任何歌词行):纯音乐标记行是
     * LINE,不会落进本标记。渲染面按本面「无歌词/纯音乐歌词行为」消费;默认从 [state]
     * 派生,调用方也可显式注入(引擎按 effectiveState 传入)。
     */
    noLyrics: Boolean = state.lyricKind == LyricKind.NONE,
    /**
     * 尾奏上下文(投影层 [TailLineRetentionPolicy] 的判定结果):快照只携带「是否处于尾奏」
     * 这一事实,延迟到点与否由渲染面按本面 `tailTimeoutDelaySeconds` 计算。
     */
    tailEligible: Boolean = false
): AodDisplayState {
    val position = projectedPosition(state, now)

    // 息屏外推防护：数据源（如网易云）停写位置后，切歌/重播/缓冲会让外推位置错位并被
    // projectedPosition 钳制在末行。当外推不可信时，清空活动行，避免 AOD 长期显示旧歌末尾行。
    val extrapolationInvalid = !extrapolationReliable(
        positionMs = state.positionMs,
        sampledAtElapsedMs = state.sampledAtElapsedMs,
        speed = state.speed,
        playing = state.playing,
        durationMs = state.durationMs,
        now = now
    )

    // --- 活动行判定（原 project() 用 document/row 派生，现直接读 producer 预计算字段）---
    val kind = state.lyricKind
    val unsynced = kind == LyricKind.UNSYNCED
    val noLyricsKind = kind == LyricKind.NONE
    // 位置外推不可信时不再清空活动行：保持生产者最后选中的行（屏幕上最后一句可见歌词），
    // 只把 extrapolationReliable 标记下发给渲染面；真实位置回来后再按新位置选行。
    // 旧行为会让 AOD 在写端停写+外推到歌尾时直接变占位/消失（0.3.169 实测）。
    val hasActiveLine = state.lineIndex >= 0 && state.line.isNotBlank()
    val hasTimedLyrics = state.hasTimedLyrics
    // 原 fallbackLine 条件：!unsynced && !noLyricsKind && document == null && status == "ready" && it.isNotBlank()
    // document==null 对应 producer 无行级数据（lyricKind==NONE 但 line 非空 → 生产者塞了无时序一行）。
    // 行首标记(对唱（男）/（女）/（合）与段落（副歌）/（间奏）等)识别:显示侧隐去与否改由
    // 各渲染面自己的「识别对唱标记」开关决定(见 root/aod/LyricCanvasMapper)。此处只下发原始
    // 文本,不再按文档级开关预先剥离——快照为息屏/锁屏共用,剥离必须推迟到按面渲染时才做。
    val fallbackLine = state.line.takeIf {
        !extrapolationInvalid && !unsynced && !noLyricsKind && kind == LyricKind.NONE && state.status == "ready" && it.isNotBlank()
    }
    // --- 「不显示非歌词内容(作词/作曲等)」---
    // 开关关闭(默认)时本节空转(activeIsCredit/nextLineIsCredit 恒 false),保持历史行为。
    // 分类由 producer 侧共享纯函数给出,App 内预览走同一函数,避免两边判定分叉。
    val creditFlags = classifyCreditLines(state.line, state.nextLine, prefs.hideCreditLines)
    // 活动行本身是制作名单时的处理与间奏保持一致:名单行占位会让屏幕在开场几行一直显示
    // 「作词：…」这类非歌词文本;这里把名单行当作「无活动行」,交给下方既有的空档预览/
    // 占位逻辑接手(有下一行则提前显示下一行,否则显示 🎶)。
    val activeIsCredit = hasActiveLine && creditFlags.lineIsCredit
    val effectiveHasActiveLine = hasActiveLine && !activeIsCredit
    // 下一行同样是名单时不把它顶到主行/下一行槽位,继续回退到占位符。
    val nextLineIsCredit = creditFlags.nextLineIsCredit
    val presentable = effectiveHasActiveLine || fallbackLine != null

    // --- 元数据（原始歌名/歌手/专辑随状态下发，由各渲染面按自己的「歌曲信息内容」组装）---
    // 保持一份文档级默认组装值作为兜底(旧消费方/降级),真正的按面组装在渲染侧完成。
    val metadata = composeSongMetadata(
        title = state.title,
        artist = state.artist,
        album = state.album,
        parts = compiled?.metadataParts ?: METADATA_PARTS_DEFAULT,
        separators = compiled?.metadataSeparators ?: METADATA_SEPARATORS_DEFAULT,
        hideAlbumWhenSameAsTitle = compiled?.hideAlbumWhenSameAsTitle ?: false
    )

    // --- 引导大元数据状态（原 project() 的 lyricState 四分支）---
    val lyricState = when {
        unsynced || noLyricsKind -> SongIntroLyricState.NONE
        presentable -> SongIntroLyricState.ACTIVE
        hasTimedLyrics -> SongIntroLyricState.INTERLUDE
        else -> SongIntroLyricState.UNKNOWN
    }
    val showLargeMetadata = metadataIntroPolicy.shouldShowLargeMetadata(
        SongMetadataIntroInput(
            session = ProjectionSessionIdentity.from(state),
            metadataAvailable = metadata.isNotBlank(),
            lyricState = lyricState,
            positionMs = position,
            nextLyricStartMs = state.nextLineStartMs,
            speed = state.speed,
            nowElapsedMs = now
        )
    )

    // --- 原文/罗马音/翻译（原 project() 的 original/romanized/translated 分支）---
    // 文本一律下发原始形态(含行首标记);隐去标记与否由渲染面按自己的开关决定。
    val presentedLineText = state.line.takeIf { effectiveHasActiveLine && !showLargeMetadata }
    // 中文歌被错误标注日语假名注音(网易云常见:中文歌词配日语 furigana/罗马音),AOD 上
    // 显示出来既难看又误导。语言为 zh 且 ruby 注音含假名时,拒绝整行的 ruby/罗马音
    // (上游 8422d78)。
    val rejectJapaneseReading = effectiveHasActiveLine && hasLanguageInconsistentKanaRuby(
        state.language,
        state.ruby.map { it.reading }
    )
    // 空档预览:无活动行(前奏/间奏/行间空档)且确有下一行文本时,主行提前显示下一行,
    // 替代 🎶 占位符(owner 2026-10-06 定案)。外推不可信(数据源停写、外推越界/过长)时
    // 保持占位符——预览行同样来自过期快照,不能让空档把「清空旧行」的外推防护绕过去。
    // 活动行被「不显示非歌词内容」判为制作名单时同样适用(名单不当主行显示),
    // 但下一行本身也是名单时不开预览,避免把名单从主行搬到主行的位置。
    val previewNextLine = !effectiveHasActiveLine && !extrapolationInvalid &&
        hasTimedLyrics && state.status != "loading" && state.nextLine.trim().isNotEmpty() &&
        !nextLineIsCredit
    // 大元数据引导时,占位符交给渲染面用本面「歌曲信息内容」组装后的文本替换(见 largeMetadata)。
    val original = when {
        unsynced || noLyricsKind -> PLAYING_PLACEHOLDER
        presentedLineText != null -> presentedLineText
        previewNextLine -> state.nextLine
        hasTimedLyrics || state.status == "loading" -> PLAYING_PLACEHOLDER
        fallbackLine != null -> fallbackLine
        else -> PLAYING_PLACEHOLDER
    }
    // 空档预览:主行现在是下一行,辅助文字跟着换到下一行的那份(沿用原门控)。
    val romanized = when {
        showLargeMetadata || unsynced || noLyricsKind || rejectJapaneseReading -> ""
        previewNextLine -> state.nextLineRomanized
        else -> state.romanizedLine
    }
    val translated = when {
        showLargeMetadata || unsynced || noLyricsKind -> ""
        previewNextLine -> state.nextLineTranslated
        else -> state.translatedLine
    }
    // 空档预览:主行已占用下一行 → 下一行槽位清空,避免同一句同时出现在主行与下一行两处。
    val nextLine = if (showLargeMetadata || unsynced || noLyricsKind || previewNextLine) {
        ""
    } else if (nextLineIsCredit) {
        // 下一行是制作名单时不进「下一行」槽位,避免名单从主行搬到下一行。
        ""
    } else {
        state.nextLine
    }
    // 下一行的辅助文字(音标/翻译):与下一行同门控;文本不剥离对唱标记(与 translatedLine 同口径)。
    val nextLineRomanized = if (
        showLargeMetadata || unsynced || noLyricsKind || previewNextLine || nextLineIsCredit
    ) {
        ""
    } else {
        state.nextLineRomanized
    }
    val nextLineTranslated = if (
        showLargeMetadata || unsynced || noLyricsKind || previewNextLine || nextLineIsCredit
    ) {
        ""
    } else {
        state.nextLineTranslated
    }
    // 空档预览的行窗口取下一行起点(退化窗 [nextLineStartMs, nextLineStartMs]):空档期
    // position < nextLineStartMs,而 timedWordProgress 对退化窗恒返回 0(未唱),正是
    // 「下一行还没开始唱」的观感;该行真正开始时窗口换成真实行窗,进度从 0 起填。
    // 只在预览生效且未展示大元数据时覆盖:大元数据引导靠「窗口在过去 → 全亮」呈现亮色
    // 歌曲信息,不能被改成暗色。窗口未知(nextLineStartMs == null)时保持原值(0/0)。
    val previewWindowMs = state.nextLineStartMs.takeIf { previewNextLine && !showLargeMetadata }

    // --- 渲染模式（原 project() 从 state.liveCard* + prefs 混合取，现统一从 renderModes 取）---
    // 原 project() 里 weight/textSize/textSizeCustom/secondaryMode/animationMode/glowMode/
    // overflowMode/fontFamily/alignmentMode/burnIn* 全部来自 prefs；
    // lineSyncFillMode/transitionMode 来自 state.liveCard*。
    // 取值优先级：**编译后的 AOD profile > state.renderModes > （隐含）prefs**。
    // profile 优先是「预览即实机」的前提——应用内预览读的就是这份 profile
    // （见 PreviewComponents 的 betterLyrics = profile.animation == "BetterLyrics"）。
    // 历史上这里只读 renderModes，而全仓只有 Lyricon 一个生产者会从 profile 回填它
    // （producer/LyriconRenderModeMapping.toProducerRenderModes 是唯一调用点）：
    // LyricInfo / SuperLyric 发的是硬编码默认值，Spicy 的桥白名单
    // （bridge/SpicyBridgeStore.normalizeSpicyBridgeRenderModes）又不含 BetterLyrics，
    // 于是这些源下「逐字动画」等设置永远到不了息屏——表现即「设置只在预览生效、实机不变」。
    // compiled 缺失（降级 / 旧文档）时仍回落 renderModes，行为与改前一致。
    val modes = state.renderModes
    val aodProfile = compiled?.profiles?.get(SceneCompiler.SURFACE_AOD)
    val lockscreenProfile = compiled?.profiles?.get(SceneCompiler.SURFACE_LOCKSCREEN)
    val aodEnabled = aodProfile?.enabled ?: prefs.aodEnabled
    val lockscreenEnabled = lockscreenProfile?.enabled ?: prefs.lockscreenEnabled

    // --- 保活（原 project() 的 persistentKeepAlive + powerDecision）---
    val persistentKeepAlive = shouldKeepAodAliveFor(
        playing = state.playing,
        aodEnabled = aodEnabled,
        keepAwake = prefs.keepAwake,
        keepAwakeUnsynced = prefs.keepAwakeUnsynced,
        hasTimedLyrics = hasTimedLyrics
    )
    val powerDecision = powerSessionPolicy.resolve(
        state = SpicyPowerSessionState(
            session = ProjectionSessionIdentity.from(state),
            playing = state.playing,
            aodEnabled = aodEnabled,
            keepAwake = prefs.keepAwake,
            keepAliveDurationMs = prefs.keepAwakeDurationMs
        ),
        nowElapsedMs = now,
        persistentKeepAlive = persistentKeepAlive
    )

    // --- per-word（透传真实词级数据）---
    // 真实词级时间戳随 words 下发：统一扫光管线以其计算整块进度（无行级时间时），
    // 逐字卡拉OK路径（逐字源+关闭发光）以逐词时间驱动缩放/渐变。
    val effectiveWords = if (showLargeMetadata || !effectiveHasActiveLine) {
        emptyList()
    } else {
        state.words.orEmpty()
    }

    // --- 行级同步标志（统一走整行水平扫光）---
    // 有活动歌词行时一律行级同步，以整行水平扫光为主要效果；
    // NONE/UNSYNCED 无活动行 → false。
    val lineLevelSync = effectiveHasActiveLine && !showLargeMetadata

    // --- ruby / layoutGroup（原 presentedRow.words/ruby/layoutGroups）---
    val words = if (showLargeMetadata || !effectiveHasActiveLine) {
        emptyList()
    } else {
        effectiveWords.map {
            toDisplayWord(it).let { word ->
                if (rejectJapaneseReading) word.copy(romanized = "") else word
            }
        }
    }
    val ruby = if (showLargeMetadata || !effectiveHasActiveLine || rejectJapaneseReading) {
        emptyList()
    } else {
        state.ruby.map(::toDisplayRuby)
    }
    // 插件逐字翻译词表:与 words 同一门控(大元数据引导/无活动行时不下发);「拒绝日语假名
    // 注音」只作用于音标,翻译片段原样下发(它不来自注音通道)。
    val translationWords = if (showLargeMetadata || !effectiveHasActiveLine) {
        emptyList()
    } else {
        state.translationWords.map(::toDisplayWord)
    }
    val layoutGroups = if (showLargeMetadata || !effectiveHasActiveLine) {
        emptyList()
    } else {
        state.layoutGroups.map(::toDisplayLayoutGroup)
    }

    // --- 对唱并发行与和声辅助行(息屏 + 锁屏卡片)---
    // 生产者已按时间轴重叠预计算候选(契约:投影不选行),这里只做策略与格式转换。
    // [duetLine] 只承载**对唱并发行**(文本不同的另一声部),是否显示由各面「显示并发歌词
    // (对唱)」开关门控;和声/伴唱独立走 [harmonyLines] 辅助文字车道(与翻译/转写并列),
    // 不再占用唯一的并发行槽位——同一拍可以既有并发对唱又有和声辅助行。
    // 诊断探针:并发行/和声行在投影层的入口/出口。
    val harmonyEnabled = com.eza.hyperglow.customization.auxHarmonyShown(
        aodProfile?.secondaryMode ?: "Main only"
    ) || com.eza.hyperglow.customization.auxHarmonyShown(
        lockscreenProfile?.secondaryMode ?: "Main only"
    )
    HookLogger.iThrottled("duet-proj", 5_000L, "AodStateProjector") {
        val incoming = state.duetLine
        val incomingHarmony = state.harmonyLines
        "Duet proj: in=${incoming?.text?.take(16)} inWin=${incoming?.lineStartMs}..${incoming?.lineEndMs} " +
            "harmony=${incomingHarmony.size} harmonyEnabled=$harmonyEnabled " +
            "duetConcurrent=${(aodProfile?.duetConcurrent ?: true) || (lockscreenProfile?.duetConcurrent ?: true)} " +
            "largeMeta=$showLargeMetadata active=$hasActiveLine duration=${state.durationMs}"
    }
    val duetConcurrent = (aodProfile?.duetConcurrent ?: true) ||
        (lockscreenProfile?.duetConcurrent ?: true)
    fun toDisplayDuetLine(line: com.eza.hyperglow.producer.LyricDuetLine): AodDisplayDuetLine =
        AodDisplayDuetLine(
            text = line.text,
            romanized = if (rejectJapaneseReading) "" else line.romanized,
            translated = line.translated,
            alignedRight = line.alignedRight,
            alignedRightMarkers = line.alignedRightMarkers,
            harmony = line.harmony,
            lineStartMs = line.lineStartMs,
            lineEndMs = line.lineEndMs,
            words = line.words.map(::toDisplayWord)
        )
    val incomingDuet = state.duetLine?.takeIf { !it.harmony }
    val duetLine = if (!duetConcurrent || showLargeMetadata || !effectiveHasActiveLine) {
        null
    } else {
        incomingDuet?.takeIf { line ->
            line.text.isNotBlank() && !sameDuetLyricText(line.text, original)
        }?.let(::toDisplayDuetLine)
    }
    val incomingHarmony = buildList {
        addAll(state.harmonyLines)
        state.duetLine?.takeIf { it.harmony }?.let(::add) // 兼容旧生产者仍把和声放 duetLine
    }
    val harmonyLines = if (!harmonyEnabled || showLargeMetadata || !effectiveHasActiveLine) {
        emptyList()
    } else {
        val seen = ArrayList<String>(4)
        incomingHarmony.mapNotNull { line ->
            val text = line.text
            if (text.isBlank() || sameDuetLyricText(text, original)) return@mapNotNull null
            if (seen.any { sameDuetLyricText(it, text) }) return@mapNotNull null
            seen += text
            toDisplayDuetLine(line.copy(harmony = true))
        }.take(AodStateWireLimits.MAX_HARMONY_LINES)
    }

    // --- 长间奏倒计时窗口(参考 HyperLyric「歌词长间奏显示倒计时圆点」)---
    // 本行 end 与下一行 start 之间的空隙 ≥4s 时携带原始窗口;延迟(1s)与 per-surface 开关
    // 在渲染映射层解析(见 root.aod.interludeDotsWindow——「显示下一行」的面从空隙起点即
    // 开始,对应参考实现开了歌词预览的档位)。两条取舍:
    // ① 大元数据引导(showLargeMetadata)显示期间不下发——既有「开场/间奏大元数据」行为
    //    零改动,圆点让位于引导,引导结束后按剩余窗口继续(窗口进度按位置算,可从中段进入);
    // ② 两面开关都关闭时源头撤走(与 duetConcurrent 同式:画布无 per-build 间奏状态)。
    // 外推不可信时不启动(与空档预览同口径,不让过期快照驱动假的间奏动画)。
    val interludeGap = interludeSpan(
        lineStartMs = state.lineStartMs,
        lineEndMs = state.lineEndMs,
        hasActiveLine = effectiveHasActiveLine,
        nextLineStartMs = state.nextLineStartMs,
        extrapolationReliable = !extrapolationInvalid
    )
    val interludeCountdownEnabled = (aodProfile?.interludeCountdown != false) ||
        (lockscreenProfile?.interludeCountdown != false)
    val interlude = interludeGap.takeIf { interludeCountdownEnabled && !showLargeMetadata }
    // 多行栈「未唱几行」:与 nextLine 同一套门控。空档预览时下一行已占用主行槽位,
    // 未唱行从第 2 条起;大元数据/无歌词/未同步时整组为空(与 nextLine="" 同语义)。
    val upcomingLines = when {
        showLargeMetadata || unsynced || noLyricsKind -> emptyList()
        previewNextLine -> state.upcomingLines.drop(1).take(MULTI_LINE_NEXT_LINES_MAX)
        else -> state.upcomingLines.take(MULTI_LINE_NEXT_LINES_MAX)
    }

    return AodDisplayState(
        visible = original.isNotBlank(),
        playbackActive = state.playing,
        userId = userId,
        trackGeneration = trackGeneration(state),
        aodEnabled = aodEnabled,
        lockscreenEnabled = lockscreenEnabled,
        keepAlive = powerDecision.keepAlive,
        keepAliveExpired = powerDecision.keepAliveExpired,
        positionFollowingEnabled = prefs.experimentalPositionFollowing,
        burnInPattern = prefs.burnInPattern,
        burnInIntervalMs = prefs.burnInIntervalMs,
        suppressStockAodContent = prefs.suppressStockAodContent,
        aodRotateWithDevice = prefs.aodRotateWithDevice,
        aodRotationMode = prefs.aodRotationMode,
        aodRotationSettleMs = prefs.aodRotationSettleMs,
        aodCanvasAnchorLandscape = prefs.aodCanvasAnchorLandscape,
        aodLandscapeTextScale = prefs.aodLandscapeTextScale,
        aodLandscapeHideStock = prefs.aodLandscapeHideStock,
        aodLandscapeFullscreen = prefs.aodLandscapeFullscreen,
        aodLandscapeFullscreenSafeMarginPercent = prefs.aodLandscapeFullscreenSafeMarginPercent,
        aodDebugShowCanvasFrame = prefs.aodDebugShowCanvasFrame,
        aodCanvasPaddingPortraitXPercent = prefs.aodCanvasPaddingPortraitXPercent,
        aodCanvasPaddingPortraitYPercent = prefs.aodCanvasPaddingPortraitYPercent,
        aodCanvasPaddingLandscapeXPercent = prefs.aodCanvasPaddingLandscapeXPercent,
        aodCanvasPaddingLandscapeYPercent = prefs.aodCanvasPaddingLandscapeYPercent,
        wakeSignal = sessionWakeSignal(state, hasTimedLyrics),
        original = original,
        romanized = romanized,
        translated = translated,
        nextLine = nextLine,
        nextLineRomanized = nextLineRomanized,
        nextLineTranslated = nextLineTranslated,
        upcomingLines = upcomingLines,
        metadata = metadata,
        title = state.title,
        artist = state.artist,
        album = state.album,
        largeMetadata = showLargeMetadata,
        pureMusic = pureMusic,
        noLyrics = noLyrics,
        tailEligible = tailEligible,
        alignedRight = state.alignedRight,
        alignedRightMarkers = state.alignedRightMarkers,
        lineLevelSync = lineLevelSync,
        // 空档预览时行窗口取下一行起点(退化窗 → 进度恒 0 = 未唱);其余无活动行时刻保持 0/0。
        lineStartMs = if (effectiveHasActiveLine) state.lineStartMs else previewWindowMs ?: 0L,
        lineEndMs = if (effectiveHasActiveLine) state.lineEndMs else previewWindowMs ?: 0L,
        durationMs = state.durationMs,
        positionMs = position,
        sampledAtElapsedMs = now,
        speed = state.speed,
        words = words,
        translationWords = translationWords,
        ruby = ruby,
        layoutGroups = layoutGroups,
        duetLine = duetLine,
        harmonyLines = harmonyLines,
        weight = aodProfile?.weight ?: modes.weight,
        textSizeMode = aodProfile?.textSize ?: modes.textSize,
        textSizeCustom = aodProfile?.textSizeCustom ?: modes.textSizeCustom,
        secondaryMode = aodProfile?.secondaryMode ?: modes.secondary,
        animationMode = aodProfile?.animation ?: modes.animation,
        glowMode = aodProfile?.glow ?: modes.glow,
        lineSyncFillMode = aodProfile?.lineSyncFillMode ?: modes.lineSyncFill,
        overflowMode = aodProfile?.overflow ?: modes.overflow,
        // 换行动画与 producer 侧同一归一：profile.lineTransition 的 "Auto" 退默认 "Fade up"
        // （不能借用场景过渡 preset id，那是 AOD↔锁屏联动的词表，语义不同）。
        transitionMode = if (noLyricsKind) {
            "None"
        } else {
            aodProfile?.let { resolveLineTransition(it.lineTransition, "Fade up") } ?: modes.transition
        },
        fontFamily = aodProfile?.fontFamily ?: modes.font,
        // 以下三项历史上同属「从 prefs 混合取」，而 ui/ 已无任何写入方
        // （SettingsPrefs.updateAlignment/updateMetadataAnchor/updateAdaptiveSectioning
        //  在 ui/ 下零调用点），于是恒读旧 SharedPreferences 的残留值 = 恒取默认值，
        // 表现同样是「设置只在预览生效、实机不变」。一并改走 profile，prefs 留作兜底。
        alignmentMode = aodProfile?.alignment ?: prefs.alignment,
        metadataVisible = aodProfile?.metadataVisible ?: (prefs.metadataVisible != "hide"),
        metadataAnchor = aodProfile?.metadataAnchor ?: prefs.metadataAnchor,
        adaptiveSectioning = aodProfile?.adaptiveSectioning ?: prefs.adaptiveSectioning,
        artworkJpeg = artworkJpeg,
        artworkKey = artworkKey,
        interludeStartMs = interlude?.first ?: 0L,
        interludeEndMs = interlude?.last ?: 0L
    )
}

/**
 * 中文歌的 ruby 注音含日语假名 → 语言不一致,拒绝显示 ruby/罗马音(上游 8422d78)。
 * 数据源(网易云)常给中文歌词错误标注日语 furigana,显示出来既难看又误导。
 * 只对 zh 语言生效;日语歌的假名注音是正确数据,原样保留。
 */
internal fun hasLanguageInconsistentKanaRuby(
    language: String,
    rubyReadings: List<String>
): Boolean {
    val normalized = language
        .substringBefore('-')
        .substringBefore('_')
    if (!normalized.equals("zh", ignoreCase = true)) return false
    return rubyReadings.any { reading -> reading.any(::isKana) }
}

/** 假名块(平假名 U+3040-309F + 片假名 U+30A0-30FF)与半角片假名(U+FF66-FF9F)。 */
private fun isKana(character: Char): Boolean =
    character in '\u3040'..'\u30ff' || character in '\uff66'..'\uff9f'

/** [LyricWord] → [AodDisplayWord]（与原 presentedRow.words.map 同构）。 */
private fun toDisplayWord(word: LyricWord) = AodDisplayWord(
    text = word.text,
    romanized = word.romanized,
    startMs = word.startMs,
    endMs = word.endMs,
    boundaryAfter = word.boundaryAfter,
    sourceStart = word.sourceStart,
    sourceEnd = word.sourceEnd
)

/** [LyricRuby] → [AodDisplayRuby]。 */
private fun toDisplayRuby(ruby: LyricRuby) = AodDisplayRuby(ruby.start, ruby.end, ruby.reading)

/** [LyricLayoutGroup] → [AodDisplayLayoutGroup]。 */
private fun toDisplayLayoutGroup(group: LyricLayoutGroup) = AodDisplayLayoutGroup(
    start = group.start,
    end = group.end,
    kind = group.kind,
    keepTogether = group.keepTogether,
    confidence = group.confidence
)

/**
 * [LyricProducerState] 适配的 trackGeneration——与引擎 [AodProjectionEngine.trackGeneration]
 * 的 SpicyBridgeState 版本同构（producerId\0generation\0trackUri 的 hash）。
 */
internal fun trackGeneration(state: LyricProducerState): Long {
    val identity = "${state.producerId}\u0000${state.generation}\u0000${state.trackUri}"
    return identity.hashCode().toLong() and Long.MAX_VALUE
}

/**
 * [LyricProducerState] 适配的 sessionWakeSignal——与引擎 [AodProjectionEngine.sessionWakeSignal]
 * 的 SpicyBridgeState 版本同构（producerId|generation|trackUri|phase 的 hash）。
 */
internal fun sessionWakeSignal(state: LyricProducerState, hasTimedLyrics: Boolean): Long {
    val phase = if (hasTimedLyrics) "timed" else "song"
    return "${state.producerId}|${state.generation}|${state.trackUri}|$phase"
        .hashCode()
        .toLong()
        .takeUnless { it == 0L } ?: 1L
}

/**
 * AOD 保活判定——与引擎 [AodProjectionEngine.shouldKeepAodAlive] 同构，提取为顶层以便
 * [projectToDisplay] 复用（纯函数，不依赖引擎单例状态）。命名加 `For` 后缀以避免与引擎
 * 成员函数同名产生歧义（引擎成员版本保留以兼容现有测试）。
 */
internal fun shouldKeepAodAliveFor(
    playing: Boolean,
    aodEnabled: Boolean,
    keepAwake: Boolean,
    // 保留参数以兼容调用点/测试。保活不再依赖歌词是否存在：改为「无限期保活 + 独立时长
    // 定时器」——位置源断供/歌词未加载时 keepAlive 不再提前变 false，AOD 不会被 smartHide
    // 提前收掉；时长到点由 keepAliveExpired 显式关闭歌词并释放时钟。
    @Suppress("UNUSED_PARAMETER") keepAwakeUnsynced: Boolean,
    @Suppress("UNUSED_PARAMETER") hasTimedLyrics: Boolean
): Boolean = playing && aodEnabled && keepAwake
