package com.eza.hyperglow.root.aod

import com.eza.hyperglow.customization.METADATA_LAYOUT_STACKED
import com.eza.hyperglow.customization.SpectrumSpec

internal data class AodCanvasLayoutGroup(
    val start: Int,
    val end: Int,
    val kind: String,
    val keepTogether: Boolean,
    val confidence: Double
)

internal data class RubySpanGeometry(
    val spanX: Float,
    val spanWidth: Float,
    val baseX: Float,
    val baseWidth: Float,
    val extraWidth: Float,
    val rubyCenterX: Float
)

internal data class MetadataLayoutBounds(
    val metadataBaseline: Float,
    val lyricStart: Float,
    val lyricEnd: Float
)

internal enum class SpotlightWordState { SUNG, ACTIVE, UNSUNG }

/** 画布底部频谱条的运行时配置（已由 SceneCompiler/SystemUiCustomizationValidator 归一化）。 */
internal data class AodCanvasSpectrum(
    val enabled: Boolean = false,
    val style: String = "bars",
    val barCount: Int = 24,
    val heightPercent: Int = 100,
    val sensitivity: Int = 100,
    val color: String = "accent",
    val source: String = "rhythm",
    val background: Boolean = true,
    val opacity: Int = 40,
    val yOffsetPercent: Int = 0,
    val customColor: String = "",
    /** 频谱内叠加的音乐进度条开关（仅息屏画布消费）。 */
    val progressBar: Boolean = false
)

internal fun SpectrumSpec.toAodCanvasSpectrum(enabledOverride: Boolean = enabled): AodCanvasSpectrum =
    AodCanvasSpectrum(
        enabled = enabledOverride,
        style = style,
        barCount = barCount,
        heightPercent = heightPercent,
        sensitivity = sensitivity,
        color = color,
        source = source,
        background = background,
        opacity = opacity,
        yOffsetPercent = yOffsetPercent,
        customColor = customColor,
        progressBar = progressBar
    )

internal data class AodCanvasContent(
    val trackGeneration: Long,
    val metadata: String,
    val original: String,
    val romanized: String,
    val translated: String,
    val nextLine: String = "",
    /** 下一行歌词的辅助文字(音标/翻译,按 secondaryMode 取用;「显示第二行辅助文字」开启时有内容才显示)。 */
    val nextLineRomanized: String = "",
    val nextLineTranslated: String = "",
    val alignedRight: Boolean,
    val lineLevelSync: Boolean,
    val lineStartMs: Long,
    val lineEndMs: Long,
    val positionMs: Long,
    /** 当前曲目总时长（毫秒）；<=0 表示未知，频谱进度条据此隐藏。 */
    val durationMs: Long = 0L,
    val sampledAtElapsedMs: Long,
    /**
     * 快照的投递时间基准(producer 侧 `updatedAtElapsedMs`):画布用它判「过期旧账」——
     * 年龄超过一次过渡总时长时跳过换行三段动画(见 [shouldSkipLineTransition])。
     * 0 = 未知(预览/直接构造),年龄判据不生效。
     */
    val updatedAtElapsedMs: Long = 0L,
    val speed: Float,
    val words: List<AodCanvasWord>,
    /**
     * 插件提供的逐字翻译词表(词级译文 + 时间窗,见 `PluginLyricField.TRANSLATION_WORDS`):
     * 「辅助文字逐字效果」开启时翻译辅助行按这些真实词窗点亮,片段文本直接相连构成整行译文
     * (分隔符由插件写在片段内)。空表 = 回落行窗口 + 行内几何合成(历史行为)。
     */
    val translationWords: List<AodCanvasWord> = emptyList(),
    val ruby: List<AodCanvasRuby>,
    val layoutGroups: List<AodCanvasLayoutGroup>,
    val weight: String,
    val textSizeMode: String,
    val textSizeCustom: Int,
    val secondaryMode: String,
    val animationMode: String,
    /**
     * 自定义单词效果(声明式 DSL);非 null 时覆盖 [animationMode] 的内置三档,
     * 由共享解释器逐词求值。来自 per-surface 编译档,随配置通道下发。
     */
    val wordEffect: com.eza.hyperglow.customization.WordEffectSpec? = null,
    val glowMode: String,
    val motionMode: String,
    val lineSyncFillMode: String,
    val overflowMode: String,
    val transitionMode: String,
    /** 换行动画速率档(Slowest/Slow/Normal/Fast/Fastest),等比缩放退场/入场/晋级位移时长;默认 Normal。 */
    val lineTransitionSpeed: String = "Normal",
    val fontFamily: String,
    val alignmentMode: String,
    val metadataVisible: Boolean,
    val metadataAnchor: String,
    val metadataSizePercent: Int = 100,
    /**
     * 歌曲信息布局(`stacked` / `single`;上游 amarinne/hyperglow 99ba119 项 #1):
     * `single` 把所有切片用行内中点分隔符并成一行(整行按歌名字号),`stacked` 按本面
     * 分隔符组装(含换行槽位时歌名在上、歌手/专辑各占一行)。未知值按 stacked 处理。
     * 两种布局下过宽的切片都换行到后续行,而不是把整块缩小。
     */
    val metadataLayout: String = METADATA_LAYOUT_STACKED,
    /**
     * 堆叠式歌曲信息的歌手行字号百分比(40..100,默认 80;上游 amarinne/hyperglow
     * 84a0c9ce 项 #2):按本面有效 parts/separators 组装出多行堆叠时,第 0 行(歌名)之后的
     * 各行按该字号渲染;行内分隔符并成一行(或 [metadataLayout] 为 single)时整行按歌名
     * 字号,本值不参与。
     */
    val metadataArtistSizePercent: Int =
        com.eza.hyperglow.customization.DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT,
    val adaptiveSectioning: Boolean,
    val palette: Map<String, String>,
    val secondaryTextBright: Boolean = true,
    /** 辅助文字逐字效果:见 SurfaceProfile.secondaryWordKaraoke。 */
    val secondaryWordKaraoke: Boolean = false,
    /** 辅助文字字号倍率(相对主行百分比),见 SurfaceProfile.secondaryTextSizePercent。 */
    val secondaryTextSizePercent: Int = com.eza.hyperglow.customization.SECONDARY_TEXT_SIZE_PERCENT_DEFAULT,
    /** 辅助文字自适应大小(装不下时缩到可读性下限),见 SurfaceProfile.secondaryAutoSize。 */
    val secondaryAutoSize: Boolean = true,
    /** 主歌词自适应大小(按字数/宽度适配设定行数),见 SurfaceProfile.lyricAutoSize。 */
    val lyricAutoSize: Boolean = false,
    /** 字体投影开关(编译后的本面有效值),见 SurfaceProfile.lyricTextShadow。 */
    val lyricTextShadow: Boolean = false,
    /** 字体投影参数(不透明度/模糊/偏移),见 SurfaceProfile.lyricTextShadow*。 */
    val lyricTextShadowStyle: LyricTextEffects.TextShadowStyle =
        LyricTextEffects.TextShadowStyle(),
    /** 歌词分状态不透明度(0..100%),见 SurfaceProfile.lyric*OpacityPercent。 */
    val lyricActiveSungOpacityPercent: Int =
        com.eza.hyperglow.customization.LYRIC_ACTIVE_SUNG_OPACITY_DEFAULT,
    val lyricActiveUnsungOpacityPercent: Int =
        com.eza.hyperglow.customization.LYRIC_ACTIVE_UNSUNG_OPACITY_DEFAULT,
    val lyricUnsungOpacityPercent: Int =
        com.eza.hyperglow.customization.LYRIC_UNSUNG_OPACITY_DEFAULT,
    val lyricSungOpacityPercent: Int =
        com.eza.hyperglow.customization.LYRIC_SUNG_OPACITY_DEFAULT,
    /** 玻璃字体开关,见 SurfaceProfile.lyricGlassFont。 */
    val lyricGlassFont: Boolean = false,
    /** 主歌词自适应最小字号百分比(50..100),见 SurfaceProfile.lyricAutoSizeMinPercent。 */
    val lyricAutoSizeMinPercent: Int =
        com.eza.hyperglow.customization.LYRIC_AUTO_SIZE_MIN_PERCENT_DEFAULT,
    /** 主歌词自适应最大字号百分比(100..200),见 SurfaceProfile.lyricAutoSizeMaxPercent。 */
    val lyricAutoSizeMaxPercent: Int =
        com.eza.hyperglow.customization.LYRIC_AUTO_SIZE_MAX_PERCENT_DEFAULT,
    val lyricLineLimit: Int = 3,
    val showNextLine: Boolean = false,
    /** 辅助文字显示第二行歌词:见 SurfaceProfile.secondaryNextLine。 */
    val secondaryNextLine: Boolean = false,
    /** 显示第二行辅助文字:以第二行歌词行实际显示为前提;见 SurfaceProfile.nextLineAux。 */
    val nextLineAux: Boolean = false,
    /** 歌曲信息对齐(auto/start/center/end),auto 跟随主对齐解析;见 SurfaceProfile.metadataAlignment。 */
    val metadataAlignment: String = "auto",
    /** 第二行歌词对齐(auto/start/center/end),auto 跟随主对齐解析;见 SurfaceProfile.nextLineAlignment。 */
    val nextLineAlignment: String = "auto",
    /** 歌曲图片帧(有界 JPEG,空数组=无封面);仅经包名/曲目校对的封面非空。 */
    val artworkJpeg: ByteArray = ByteArray(0),
    /** 封面稳定键;空串=无封面,画布按帧缓存解码位图。 */
    val artworkKey: String = "",
    /** 歌曲图片显示开关(per-surface profile 配置,见 ArtworkDisplayConfig)。 */
    val artworkVisible: Boolean = false,
    /** 歌曲图片形状 token(square/circle),见 [com.eza.hyperglow.customization.ARTWORK_SHAPES]。 */
    val artworkShape: String = "square",
    /** 圆形歌曲图片是否旋转;仅圆形生效(见 ArtworkDisplayConfig.spins)。 */
    val artworkSpin: Boolean = false,
    /** 暂停驻留期间是否继续旋转(见 SurfaceProfile.artworkSpinWhenPaused)。 */
    val artworkSpinWhenPaused: Boolean = false,
    /** 歌曲图片自适应缩放(见 ArtworkDisplayConfig.adaptiveScale):关闭时边长取固定 [artworkSizeDp]。 */
    val artworkAdaptiveScale: Boolean = true,
    /** 自定义歌曲图片边长(dp);仅 [artworkAdaptiveScale] 关闭时生效。 */
    val artworkSizeDp: Int = com.eza.hyperglow.customization.ARTWORK_SIZE_DEFAULT_DP,
    /** 当前快照是否为暂停驻留的冻结帧(pauseRetentionEligible):为真时旋转默认停。 */
    val playbackPaused: Boolean = false,
    /** 对唱并发行(仅息屏);null = 无并发行或「显示并发歌词(对唱)」已关。 */
    val duetLine: AodCanvasDuetLine? = null,
    /** 和声/伴唱辅助文字行(独立于对唱并发行,走辅助文字车道)。 */
    val harmonyLines: List<AodCanvasDuetLine> = emptyList(),
    /**
     * 本面生效的长间奏倒计时圆点窗口(已按本面「长间奏倒计时圆点」开关与「显示下一行」
     * 延迟映射;0/0 = 无,见 [interludeDotsWindow])。渲染期按前向投影位置判定生效
     * ([interludeDotsActive]):窗口起点之前保持原有上一行滞留/下一行预览呈现,窗口内
     * 歌词行槽位(原文 + 其辅助行)改画倒计时圆点,下一行/并发行车道不受影响。
     */
    val interludeDotsStartMs: Long = 0L,
    val interludeDotsEndMs: Long = 0L,
    /** 歌词源是否正在播放：合成频谱只认“音乐播放”，暂停/加载边不跳动。 */
    val playbackActive: Boolean = false,
    /** 本面音乐频谱条配置；非 enabled 时不预留高度、不绘制。 */
    val spectrum: AodCanvasSpectrum = AodCanvasSpectrum(),
    /**
     * 附加字号倍率:多行锁屏栈把当前在唱行画布按「整体字号 × 在唱字号比例」放大/缩小,
     * 1 = 历史字号(默认);AOD/单行画布保持 1。
     */
    val textScaleMultiplier: Float = 1f
)

/**
 * 对唱并发行(画布模型,仅息屏消费):与主行播放窗口重叠的另一唱词行,在主行下方
 * 同尺寸堆叠渲染,各画各的词级扫光。v1 不携带 ruby/layoutGroups。
 * [harmony] 为真时是插件行 role=BG 的 x-bg 回声,改走辅助行车道(小字号辅助行),
 * 不再同尺寸堆叠——两条一样的大字行是错观感(真机 2026-10-07 反馈)。
 */
internal data class AodCanvasDuetLine(
    val text: String,
    val romanized: String = "",
    val translated: String = "",
    val alignedRight: Boolean = false,
    /** 和声行标记;渲染侧据此选辅助行车道,见 [AodCanvasContent.duetLine]。 */
    val harmony: Boolean = false,
    val lineStartMs: Long = 0L,
    val lineEndMs: Long = 0L,
    val words: List<AodCanvasWord> = emptyList()
)

/**
 * 对唱共享缩放:并发行加入后内容块超出画布内容区时,整块(主行+并发行)按同一比例缩小,
 * 0.3 为绝对下限(低于下限不再缩,超出部分被裁——下限不保证容纳,上游同语义);
 * 内容装得下时不缩放(nobody shrinks unless the combined content exceeds the canvas)。
 */
internal fun duetSharedFitScale(combinedHeightPx: Float, availableHeightPx: Float): Float =
    if (availableHeightPx <= 0f || combinedHeightPx <= availableHeightPx) {
        1f
    } else {
        (availableHeightPx / combinedHeightPx).coerceIn(0.3f, 1f)
    }

/** 下一行歌词的呈现方式;同一行只会以其中一种形态出现,不叠加。 */
internal enum class SecondLinePresentation { NONE, AS_SECONDARY, STANDALONE }

/**
 * 第一行辅助文字是否实际显示(与实机行装配、预览 previewSecondaryLines 同源):
 * 按辅助文字模式取音标/翻译,该行内容非空即成立。
 */
internal fun hasFirstLineAuxText(
    secondaryMode: String,
    romanized: String,
    translated: String
): Boolean {
    val showReading = com.eza.hyperglow.customization.auxShowsReading(secondaryMode)
    val showTranslation = com.eza.hyperglow.customization.auxShowsTranslation(secondaryMode)
    return (showReading && romanized.isNotBlank()) || (showTranslation && translated.isNotBlank())
}

/**
 * 下一行歌词呈现决策(实机 AodLyricCanvasView 与预览 PreviewComponents 同源):
 * 「辅助文字显示第二行歌词」仅在第一行辅助文字实际显示时生效——此时第二行以辅助文字
 * 样式绘制并取代独立的「显示下一行歌词」行;第一行没有辅助文字时该开关不产生第二行
 * 呈现,独立下一行行按「显示下一行歌词」照常。「显示第二行辅助文字」开启时,第二行
 * 歌词行本身也按辅助文字形态呈现(即使 [secondaryNextLine] 关闭——此时以「显示下一行
 * 歌词」为前提;两个第二行开关都关闭时不产生第二行呈现),并在成立时追加其自身的
 * 辅助文字行(见 [secondLineAuxRows],独立下一行行形态同样追加)。
 * 样式与颜色解耦:辅助文字形态只借辅助文字的字号/亮度档,颜色恒走「下一行颜色」
 * (见 [secondLineColorArgb]),否则该颜色设置对辅助文字形态失效。
 */
internal fun secondLinePresentation(
    secondaryNextLine: Boolean,
    showNextLine: Boolean,
    hasLine: Boolean,
    hasFirstLineAux: Boolean,
    nextLineAux: Boolean
): SecondLinePresentation = when {
    !hasLine -> SecondLinePresentation.NONE
    secondLineRendersAsSecondary(
        secondaryNextLine,
        showNextLine,
        hasLine,
        hasFirstLineAux,
        nextLineAux
    ) ->
        SecondLinePresentation.AS_SECONDARY
    showNextLine -> SecondLinePresentation.STANDALONE
    else -> SecondLinePresentation.NONE
}

/**
 * 第二行是否按辅助文字形态呈现(绘制期取色/亮度档与行装配共用本判定,防止两处漂移):
 * 「辅助文字显示第二行歌词」开启且第一行辅助文字实际显示;或「显示第二行辅助文字」开启
 * 且第二行歌词行会显示(「显示下一行歌词」开启)——后者即使「辅助文字显示第二行歌词」
 * 关闭也成立(owner 2026-10-04:第四行以第二行歌词行为前提,第二行歌词行本身沿用辅助
 * 文字形态,不区分其以哪种形态呈现)。
 */
internal fun secondLineRendersAsSecondary(
    secondaryNextLine: Boolean,
    showNextLine: Boolean,
    hasLine: Boolean,
    hasFirstLineAux: Boolean,
    nextLineAux: Boolean
): Boolean = hasLine && (
    (secondaryNextLine && hasFirstLineAux) ||
        (nextLineAux && showNextLine)
    )

/** 第二行歌词的辅助文字行(按辅助文字模式取音标/翻译,有内容才出)。 */
internal enum class SecondLineAuxRow { ROMANIZED, TRANSLATED }

/**
 * 「显示第二行辅助文字」的行清单(实机 AodLyricCanvasView 与预览 PreviewComponents 同源):
 * 按 [secondaryMode] 取该行自己的音标/翻译行,文本为空则跳过;开关关闭恒空。
 * 行序与主行辅助文字一致(音标在前、翻译在后)。
 */
/**
 * 第二行辅助行(音标/翻译)的换行档:跟随第二行歌词自身呈现的行数(至少 1 行),而不是主行行数
 * ——第二行短于/长于主行时,辅助行的折行跟随它所属的那一行(owner 2026-10-02 真机反馈:
 * 此前误用主行行数,短第二行的辅助文字被折成主行那么多行)。
 */
internal fun secondLineAuxPreferredLines(nextLineRenderedLineCount: Int): Int =
    nextLineRenderedLineCount.coerceAtLeast(1)

internal fun secondLineAuxRows(
    nextLineAux: Boolean,
    secondaryMode: String,
    nextLineRomanized: String,
    nextLineTranslated: String
): List<SecondLineAuxRow> {
    if (!nextLineAux) return emptyList()
    val rows = ArrayList<SecondLineAuxRow>(2)
    if (com.eza.hyperglow.customization.auxShowsReading(secondaryMode) &&
        nextLineRomanized.isNotBlank()
    ) {
        rows += SecondLineAuxRow.ROMANIZED
    }
    if (com.eza.hyperglow.customization.auxShowsTranslation(secondaryMode) &&
        nextLineTranslated.isNotBlank()
    ) {
        rows += SecondLineAuxRow.TRANSLATED
    }
    return rows
}

/**
 * 主对齐解析(实机 AodLyricCanvasView.setContent 与预览 PreviewComponents 同源):
 * 显式 start/center/end 直接生效;"auto" 按 alignedRight(歌词方向)右对齐,否则左对齐。
 */
internal fun resolveAlignmentMode(mode: String, alignedRight: Boolean): String = when (mode) {
    "start", "center", "end" -> mode
    else -> if (alignedRight) "end" else "start"
}

/**
 * 行级对齐解析(歌曲信息/第二行歌词独立对齐,实机 alignmentFor 与预览同源):
 * 显式 start/center/end 直接生效;"auto" 跟随主对齐的解析结果(见 [resolveAlignmentMode]),
 * 即默认与主歌词对齐保持一致;非法值按 "auto" 处理。
 */
internal fun resolveRowAlignmentMode(
    rowAlignment: String,
    mainAlignment: String,
    alignedRight: Boolean
): String = when (rowAlignment) {
    "start", "center", "end" -> rowAlignment
    else -> resolveAlignmentMode(mainAlignment, alignedRight)
}

/**
 * 对唱分侧门控(实机 [LyricSnapshot.toAodCanvasContent] 与预览同源):
 * 关闭时忽略行级 alignedRight,全部行按主对齐解析;开启时保留源显式值与演唱者身份推导结果
 * (见 [com.eza.hyperglow.producer.resolveDuetAlignment])。
 */
internal fun duetAlignedRight(alignedRight: Boolean, duetAlignment: Boolean): Boolean =
    alignedRight && duetAlignment

internal data class AodCanvasLineIdentity(
    val trackGeneration: Long,
    val lineStartMs: Long,
    val lineEndMs: Long,
    val original: String
)

/**
 * 并发行是否进入本面画布内容(实机 LyricCanvasMapper 与预览 previewDuetVisible 同源):
 * 同尺寸并发行只认本面「显示并发歌词(对唱)」开关;和声行两段门控——①候选携带:对唱开关
 * 开启或勾了「和声」内容档(见 auxHarmonyAsAux,与投影层同判据);②和声显示:多选里取消
 * 勾选「和声」即隐藏(见 auxHarmonyShown)。两段缺一都会让预览与实机不一致。
 */
internal fun duetLineCarried(
    duetConcurrent: Boolean,
    harmony: Boolean,
    secondaryMode: String
): Boolean = if (harmony) {
    (duetConcurrent || com.eza.hyperglow.customization.auxHarmonyAsAux(secondaryMode)) &&
        com.eza.hyperglow.customization.auxHarmonyShown(secondaryMode)
} else {
    duetConcurrent
}

internal fun aodCanvasLineIdentity(content: AodCanvasContent): AodCanvasLineIdentity =
    AodCanvasLineIdentity(
        content.trackGeneration,
        content.lineStartMs,
        content.lineEndMs,
        content.original
    )

/**
 * 「同曲同文」判据(纯函数):主行文本未变,只是行时间窗更新——空档预览行在真正开始时
 * 正是这一形态(预览退化窗 [nextLineStartMs, nextLineStartMs] → 真实行窗
 * [lineStartMs, lineEndMs])。屏上文本未变的更新不是换行,不应触发换行动画,否则同一句
 * 会播两次入场动画(空档开始一次、开唱一次);文本相同但曲目不同(trackGeneration 变化)
 * 不算,换歌/重播仍照常播换行动画。见 [AodLyricCanvasView.setContent] 的行变更判定。
 *
 * **窗口必须还是同一个实例**:判据加上「旧窗退化(预览占位)或新窗起点仍落在旧窗内」。
 * 同文的**下一次出现**(副歌重复)窗口整体后移,是新的实例——真机《乐鸣东方》3:40 处
 * 主行 `乐鸣东方`→`乐鸣东方` 只有窗口从 219.12–224.35 换成 224.35–231.04,曾被判成
 * 「没换行」而静默不播;同一刻并发行文本真的变了照常播,屏上就成了「第二行动、第一行
 * 不动」(owner 2026-10-09 真机反馈)。窗口细化的判据用「起点仍在旧窗内」而不是等值比较:
 * 生产者中途修正行窗(起点微调、终点延长)仍属同一实例,不该补播一次入场。
 */
internal fun isSameLineTextUpdate(
    previous: AodCanvasLineIdentity,
    next: AodCanvasLineIdentity
): Boolean {
    if (previous.original.isBlank() || previous.original != next.original) return false
    // 完全同一个行窗 + 同一句文本,只有 trackGeneration 变了(例如 AOD 下首选源短暂
    // stale 被切到备用源):内容并没有变,不补播换行动画。
    if (previous.lineStartMs == next.lineStartMs && previous.lineEndMs == next.lineEndMs) {
        return true
    }
    return previous.trackGeneration == next.trackGeneration &&
        (previous.lineEndMs <= previous.lineStartMs || next.lineStartMs < previous.lineEndMs)
}

/**
 * 画布与 App 内预览共用的播放位置外推(实机 `AodLyricCanvasView.projectedPosition`
 * 同一公式):快照位置 + 采样以来的挂钟时间 × 播放速率。预览实时态的扫光/逐字据此
 * 对齐真实播放时间;两处各写一套公式就是「预览与实机不同拍」那类漂移的来源。
 * 采样时刻晚于当前(时钟回拨/快照迟到)时按 0 计,不倒推。
 */
internal fun projectedPositionMs(
    positionMs: Long,
    sampledAtElapsedMs: Long,
    speed: Float,
    nowElapsedMs: Long
): Long {
    val elapsed = (nowElapsedMs - sampledAtElapsedMs).coerceAtLeast(0L)
    return positionMs + (elapsed * speed).toLong()
}
