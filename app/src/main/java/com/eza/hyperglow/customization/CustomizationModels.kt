package com.eza.hyperglow.customization

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlin.math.pow

@Serializable
data class CustomizationDocument(
    val version: Int = CURRENT_CUSTOMIZATION_VERSION,
    val id: String = "default_continuity",
    val name: String = "Seamless Default",
    val linkSurfaces: Boolean = false,
    /**
     * 歌曲信息显示部分(歌名/歌手/专辑),见 [METADATA_PARTS] 与 [normalizeMetadataParts];
     * 顺序即显示顺序(可自定义排序)。**文档级默认值**:各 surface 未显式设置时继承本值,
     * 显式设置后由 [SurfaceProfile.metadataParts] 分别承载、互不联动。
     */
    val metadataParts: String = METADATA_PARTS_DEFAULT,
    /**
     * 相邻两个显示部分之间的分隔符 token 列表(逗号分隔,第 i 项为第 i 与第 i+1 部分之间的
     * 分隔符,逐槽独立选择),见 [METADATA_SEPARATORS]。**文档级默认值**,同 [metadataParts]。
     */
    val metadataSeparators: String = METADATA_SEPARATORS_DEFAULT,
    /**
     * 旧版单一分隔符 token;仅作旧文档迁移载体:读取时按槽位展开进 [metadataSeparators] 并清空,
     * 回写文档时不再携带(保证只播种一次)。
     */
    val metadataSeparator: String? = null,
    /**
     * 专辑与歌名一致时隐藏专辑:**文档级默认值**:各 surface 未显式设置时继承本值,
     * 显式设置后由 [SurfaceProfile.hideAlbumWhenSameAsTitle] 分别承载、互不联动。开启后
     * 当专辑名与歌名相同(去两端空白后逐字相等)时,歌曲信息组装丢弃专辑切片,避免重复显示。
     */
    val hideAlbumWhenSameAsTitle: Boolean = false,
    /**
     * 识别对唱标记:行首「（男）/（女）/（合）」演唱者标记被识别为演唱者身份——显示时
     * 隐去标记文本,并作为对唱左右分侧的身份输入(元数据身份恒优先,
     * 见 [com.eza.hyperglow.producer.resolveDuetAlignment]);「（副歌）/（间奏）」等段落标记
     * 同样隐去但不作身份、不参与分侧;关闭则原样显示、标记不参与分侧。
     * **文档级默认值**:各 surface 未显式设置时继承本值,显式设置后由
     * [SurfaceProfile.duetMarkers] 分别承载、互不联动。
     */
    val duetMarkers: Boolean = true,
    /**
     * 歌词时间偏移(毫秒;文档级全局):时间轴源生产者在发射边界把「播放位置 − 偏移」作为
     * 显示时间轴(选行、行窗、词级扫光与 nextLine 同步平移),正数延后显示、负数提前显示,
     * 参考 HyperLyric 同名能力。范围 ±5000ms、50ms 量化,编译时经
     * [com.eza.hyperglow.customization.LyricTimeOffset.normalize] 规范化;同时作用于息屏与锁屏。
     */
    val lyricTimeOffsetMs: Int = 0,
    /**
     * 旧版歌曲图片显示开关(文档级全局)。歌曲图片自本版起为 per-surface 设置,由
     * [SurfaceProfile.artworkVisible]/[SurfaceProfile.artworkShape]/[SurfaceProfile.artworkSpin]
     * 分别承载(锁屏与息屏各自独立);本字段仅作旧文档迁移载体:读取时一次性播种到两个曲面,
     * 回写文档时清空(见 CustomizationRepository.migrateDocument)。
     */
    val artworkVisible: Boolean? = null,
    /** 旧版歌曲图片形状 token,见 [ARTWORK_SHAPES];仅作旧文档迁移载体,见 [artworkVisible]。 */
    val artworkShape: String? = null,
    /** 旧版圆形歌曲图片旋转开关;仅作旧文档迁移载体,见 [artworkVisible]。 */
    val artworkSpin: Boolean? = null,
    val profiles: Map<String, SurfaceProfile> = emptyMap()
)

@Serializable
data class SurfaceProfile(
    val enabled: Boolean = true,
    val anchor: String = "below_stock_clock",
    /** 息屏画布几何是否跟随锁屏歌词(宽度/高度/纵向位置)。仅 AOD profile 使用。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val aodAlignLockscreenLayout: Boolean = false,
    /** 时钟跟随模式:true=实时跟随实际时钟位置定位歌词;false=锚定防抖(默认,避免时钟振荡导致歌词跳动)。仅作旧版迁移载体,运行时以 aod_render prefs 的 aod_clock_follow 为准。 */
    val aodClockFollow: Boolean = false,
    val widthFraction: Float = 0.88f,
    val maxHeightFraction: Float = 0.46f,
    val verticalBias: Float = 0.5f,
    val collisionPolicy: String = "avoid",
    val widgets: List<WidgetSpec> = listOf(WidgetSpec("lyrics")),
    val transition: TransitionPreset = TransitionPreset(),
    val alignment: String = "auto",
    val secondaryMode: String = "Main only",
    val secondaryTextBright: Boolean = true,
    /**
     * 辅助文字逐字效果:第一行辅助文字行(音标/翻译)随歌词逐字点亮——未唱暗、唱到逐字
     * 变亮并带词内扫光,「BetterLyrics」档下同主行一样有浮动/长块放大/辉光(整档不做逐字
     * 扫光、整块亮起;共享渲染核心)。
     * 源带逐字音标时间时按真实词窗,否则按行窗口 + 行内几何合成(同主行行级源)。
     * 只作用于第一行辅助文字;第二行歌词及其辅助行不参与。默认关,关闭时逐字行为零变化。
     */
    val secondaryWordKaraoke: Boolean = false,
    /**
     * 辅助文字字号(相对主行的倍率百分比,50..150):100 = 历史值(与既有逐值相等)。
     * 倍率只作用于 0.48×主行 的比例项,可读性下限不随之缩放,结果硬顶 0.62×主行
     * (见 root.aod.secondaryReadingTextSizeSp),「辅助行不得逼近主行」的性格线不回退。
     */
    val secondaryTextSizePercent: Int = SECONDARY_TEXT_SIZE_PERCENT_DEFAULT,
    /**
     * 辅助文字自适应大小(每个 surface 独立):装得下恒用设定字号(既有呈现逐像素不变);
     * 装不下时在 [可读性下限, 设定字号] 内缩小到刚好装下;到下限仍装不下取下限
     * (接受溢出/裁切,与 overflow=Clip 口径一致)。
     */
    val secondaryAutoSize: Boolean = true,
    /**
     * 主歌词自适应大小(每个 surface 独立):按实测字数/宽度缩放主歌词字号,使其放进
     * 「歌词行数」设定(Clip 档固定一行),缩放幅度限制在
     * [lyricAutoSizeMinPercent]..[lyricAutoSizeMaxPercent]。默认关,关闭时沿用历史字号档。
     * 行数档为「不限制」(0)且 Wrap 时不介入(没有行数上限可适配)。
     */
    val lyricAutoSize: Boolean = false,
    /** 主歌词自适应大小允许的最小字号百分比(50..100),见 [lyricAutoSize]。 */
    val lyricAutoSizeMinPercent: Int = LYRIC_AUTO_SIZE_MIN_PERCENT_DEFAULT,
    /** 主歌词自适应大小允许的最大字号百分比(100..200),见 [lyricAutoSize]。 */
    val lyricAutoSizeMaxPercent: Int = LYRIC_AUTO_SIZE_MAX_PERCENT_DEFAULT,
    val lyricLineLimit: Int = DEFAULT_LYRIC_LINE_LIMIT,
    /** Show the upcoming next lyric line dimmed below the active line. */
    val showNextLine: Boolean = false,
    /**
     * 辅助文字显示第二行歌词:开启后下一行歌词以辅助文字样式(辅助行颜色+高亮辅助文字+
     * 音标行字号公式)绘制在主行下方,并取代「显示下一行歌词」的独立行(同一行不重复出现)。
     */
    val secondaryNextLine: Boolean = false,
    val metadataVisible: Boolean = false,
    val metadataAnchor: String = "top",
    /**
     * 歌曲信息布局(`stacked` / `single`;上游 amarinne/hyperglow 99ba119 项 #1):
     * `stacked` 按本面分隔符组装,含换行槽位时歌名在上、歌手/专辑各占一行;
     * `single` 把所有切片用行内中点分隔符并成一行(整行按歌名字号)。
     * 未知值一律按 `stacked` 处理(见 [normalizeMetadataLayout])。
     */
    val metadataLayout: String = METADATA_LAYOUT_STACKED,
    val metadataSizePercent: Int = 100,
    /**
     * 堆叠式歌曲信息的歌手行字号(相对歌名行的百分比,40..100,默认 80;上游
     * amarinne/hyperglow 84a0c9ce 项 #2)。仅当歌曲信息按换行分隔符堆叠成多行时生效
     * (见 [metadataStacksArtistLine]);行内分隔符(如 ` · `)把歌名/歌手并成一行时整行按
     * 歌名字号,本值不参与。越界值经 [normalizeSongInfoArtistSizePercent] 回落默认值而非钳制。
     */
    val metadataArtistSizePercent: Int = DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT,
    /**
     * 歌曲信息(歌名/歌手)对齐:auto/start/center/end。"auto" 跟随主歌词对齐的解析结果
     * (见 resolveRowAlignmentMode),显式值独立于主对齐生效。
     */
    val metadataAlignment: String = "auto",
    /**
     * 第二行歌词对齐:auto/start/center/end。"auto" 跟随主歌词对齐的解析结果
     * (见 resolveRowAlignmentMode),显式值独立于主对齐生效,两种呈现形态(辅助文字/
     * 独立下一行行)共用。
     */
    val nextLineAlignment: String = "auto",
    /**
     * 显示第二行辅助文字:在第二行歌词行之后,再按 [secondaryMode] 追加该行自己的辅助
     * 文字行(音标/翻译,有内容才显示)——四行呈现:第一行歌词、第一行辅助文字、
     * 第二行歌词、第二行辅助文字。以第二行歌词行实际显示为前提([showNextLine] 或
     * [secondaryNextLine] 任一开启);开启时第二行歌词行本身也按辅助文字形态呈现
     * (即使 [secondaryNextLine] 关闭——此时以 [showNextLine] 为前提;第二行歌词行以
     * 独立下一行行呈现时同样追加其辅助行)。
     */
    val nextLineAux: Boolean = false,
    /** 歌曲图片显示开关:歌曲信息左侧显示系统播放窗口的专辑图(经包名/曲目校对,见 SongArtworkRepository);每个 surface 独立设置,锁屏与息屏互不联动。 */
    val artworkVisible: Boolean = false,
    /** 歌曲图片形状 token,见 [ARTWORK_SHAPES];每个 surface 独立设置。 */
    val artworkShape: String = ARTWORK_SHAPE_SQUARE,
    /** 圆形歌曲图片是否旋转;仅 [artworkShape] 为 [ARTWORK_SHAPE_CIRCLE] 时生效(设置界面同样只在圆形下露出),每个 surface 独立设置。 */
    val artworkSpin: Boolean = false,
    /** 音乐暂停驻留期间圆形封面是否继续旋转;仅 [artworkSpin] 开启时有意义。默认关(暂停即停转,驻留期无逐帧开销)。 */
    val artworkSpinWhenPaused: Boolean = false,
    /**
     * 歌曲图片自适应缩放:开启(默认)时边长随歌曲信息字号等比缩放(字号 × 1.6,历史行为);
     * 关闭时用固定自定义边长 [artworkSizeDp],不随字号变化。每个 surface 独立设置。
     */
    val artworkAdaptiveScale: Boolean = true,
    /** 自定义歌曲图片边长(dp);仅 [artworkAdaptiveScale] 关闭时生效,见 [normalizeArtworkSizeDp]。 */
    val artworkSizeDp: Int = ARTWORK_SIZE_DEFAULT_DP,
    /**
     * 对唱分侧:开启时按行级 `alignedRight`(歌词源显式值,或由演唱者身份元数据推导,
     * 见 [com.eza.hyperglow.producer.resolveDuetAlignment])把该行画到左/右一侧;
     * 关闭时忽略分侧、全部行按 [alignment] 解析。主对齐为显式 start/center/end 时本开关无效果。
     */
    val duetAlignment: Boolean = true,
    /**
     * 显示并发歌词(对唱):主行播放窗口与另一唱词行重叠 ≥1s 时,该行作为并发行在主行
     * 下方同时显示(纯时间轴重叠判定,见 [com.eza.hyperglow.producer.selectDuetLineIndex];
     * 移植上游 amarinne/hyperglow 99ba119d4 的 duet/secondLine 特性)。仅息屏面生效,
     * 锁屏恒 solo;关闭后快照不携带并发行,呈现与关闭前 solo 行为逐字一致。默认开(上游同值)。
     */
    val duetConcurrent: Boolean = true,
    /**
     * 长间奏倒计时圆点(参考 HyperLyric limczhh/HyperLyric 同名方案):本行 end 与下一行
     * start 之间的空隙 ≥4s 时,歌词行槽位改画三个倒计时圆点(逐点点亮 + 末段渐隐),
     * 取代上一行滞留/下一行预览。per-surface 开关,锁屏与息屏各自独立;默认开。
     * 详见 root.aod.InterludeDots / aod.InterludeCountdown。
     */
    val interludeCountdown: Boolean = true,
    /**
     * 无歌词/纯音乐歌词行为(参考 HyperLyric 同名能力):整首只有「纯音乐请欣赏」标记的
     * 纯音乐曲目,该标记行的呈现方式——[NO_LYRICS_BEHAVIOR_KEEP] 保持原标记(默认)、
     * [NO_LYRICS_BEHAVIOR_MUSIC_INFO] 替换为歌曲信息、[NO_LYRICS_BEHAVIOR_RESTORE_DEFAULT]
     * 交还系统默认(不显示任何内容并解除系统内容抑制)。per-surface 设置,锁屏与息屏各自独立;
     * 标记的语义解释放在渲染映射层(见 root.aod.LyricCanvasMapper),与「识别对唱标记」同式。
     */
    val noLyricsBehavior: String = NO_LYRICS_BEHAVIOR_KEEP,
    /**
     * 纯音乐识别(实测调研 2026-11:HyperGlow CN+ 纯音乐识别):
     * 开启时投影层在「标记文本命中」之外补「整首无歌词行」兜底——整首快照存在但没有任何
     * 歌词行,或 producer 歌级声明 lyricKind == NONE(Lyricon `lines=0` 的稳定信号,实测
     * 4/4 纯音乐、无反例;它对空歌词不产出快照,只能走歌级声明)且曲目时长有效、播放越过
     * 确认窗口(`producer.PURE_MUSIC_EMPTY_ROWS_CONFIRM_MS`)后按纯音乐处理;渲染面在歌词
     * 位置改画 [pureMusicText](空回落默认「纯音乐，请欣赏」),并接管本面 noLyricsBehavior
     * 三态(RESTORE_DEFAULT 不再交还系统默认——本面有内容可画)。关闭时历史行为零变化:
     * 仅标记文本命中,呈现完全交回 noLyricsBehavior。per-surface 设置,锁屏与息屏各自独立。
     */
    val pureMusicDisplay: Boolean = false,
    /**
     * 纯音乐显示文本:纯音乐曲目在歌词位置显示的内容;空白回落 [PURE_MUSIC_TEXT_DEFAULT]
     * (「纯音乐，请欣赏」)。与 [pureMusicDisplay] 配套;per-surface 设置。
     */
    val pureMusicText: String = "",
    /**
     * 尾奏超时行为(参考 HyperLyric 7.9 `fdeb94f` 同名能力):最后一句歌词结束后,等待
     * [tailTimeoutDelaySeconds] 秒再按本档处理该行——[TAIL_TIMEOUT_BEHAVIOR_KEEP] 保留最后
     * 一行(默认,历史行为零变化)、[TAIL_TIMEOUT_BEHAVIOR_MUSIC_INFO] 换成歌曲信息、
     * [TAIL_TIMEOUT_BEHAVIOR_RESTORE_DEFAULT] 交还系统默认。per-surface 设置;投影层只标记
     * 尾奏上下文([com.eza.hyperglow.root.projection.LyricSnapshot.tailEligible]),三态在渲染映射层
     * 解释(见 root.aod.LyricCanvasMapper)。
     */
    val tailTimeoutBehavior: String = TAIL_TIMEOUT_BEHAVIOR_KEEP,
    /** 尾奏超时延迟秒数(0-30,默认 3);与 [tailTimeoutBehavior] 配套,per-surface 设置。 */
    val tailTimeoutDelaySeconds: Int = TAIL_TIMEOUT_DELAY_SECONDS_DEFAULT,
    val rubyVisible: Boolean = true,
    val weight: String = "Medium",
    val textSize: String = "normal",
    val textSizeCustom: Int = 100,
    val fontFamily: String = "spotify",
    val animation: String = "Gradient",
    /**
     * 多行歌词栈(AMLL 风格):锁屏面用前后行堆叠绘制,而不是单行焦点。仅锁屏消费;
     * 息屏仍走 canvas 单行。见 [com.eza.hyperglow.root.lockscreen.HmcLyricStackView]。
     */
    val multiLineLyrics: Boolean = false,
    /**
     * 锁屏歌词内嵌原生媒体卡:开启后不再显示独立歌词卡片/多行栈,而是把当前歌词绘制进
     * 系统锁屏媒体卡(album/title/artist 下方),卡片随歌词高度伸展。仅锁屏原版样式生效;
     * 多行歌词栈优先,两者不叠加。
     */
    val embedInMediaCard: Boolean = false,
    /** 内嵌媒体卡时是否保留卡片底部的进度条与时间标签(关闭则隐藏,歌词可用到卡片底边)。 */
    val embedShowProgressBar: Boolean = true,
    /** 内嵌媒体卡时是否保留被歌词替换的播放控制按钮(保留时歌词改放到进度条下方)。 */
    val embedShowControls: Boolean = false,
    /**
     * 多行歌词栈:当前行上方保留的已唱行数(0-[MULTI_LINE_HISTORY_LINES_MAX],默认 1,
     * 与历史行为一致)。仅锁屏多行栈消费;0 = 只显示当前行与未唱行。
     */
    val multiLineHistoryLines: Int = MULTI_LINE_HISTORY_LINES_DEFAULT,
    /**
     * 多行歌词栈:当前行下方显示的未唱行数(0-[MULTI_LINE_NEXT_LINES_MAX],默认 1)。
     * 第 2 行起的未唱行需要歌词源提供后续行(见 wire 的 upcomingLines),不足时按实际条数显示。
     */
    val multiLineNextLines: Int = MULTI_LINE_NEXT_LINES_DEFAULT,
    /**
     * 多行歌词栈的背景虚化(API 37 的 SurfaceView 模糊区域):
     * [MULTI_LINE_BLUR_OFF] / [MULTI_LINE_BLUR_FULLSCREEN] / [MULTI_LINE_BLUR_LYRICS]。
     * 仅锁屏多行栈消费;低版本系统自动忽略。
     */
    val multiLineBlur: String = MULTI_LINE_BLUR_OFF,
    /**
     * 多行栈行间距(额外 dp,[MULTI_LINE_LINE_SPACING_MIN]..[MULTI_LINE_LINE_SPACING_MAX],
     * 默认 0 = 历史间距;负值收紧行距)。叠加在每行基础槽位高度之上。
     */
    val multiLineLineSpacing: Int = MULTI_LINE_LINE_SPACING_DEFAULT,
    /**
     * 当前演唱行在锁屏多行栈中的纵向锚点百分比(10..90,默认 55 = 历史位置):
     * 百分比相对多行栈可视高度,越大越靠下。仅锁屏多行栈消费。
     */
    val multiLineActiveYPercent: Int = MULTI_LINE_ACTIVE_Y_PERCENT_DEFAULT,
    /**
     * 其他歌词随距离虚化:非当前行距离当前行越远,文字模糊越强(景深效果)。默认关。
     */
    val multiLineDistanceBlur: Boolean = false,
    /**
     * 多行栈背景虚化强度比例(50..200,默认 100)。按比例缩放 API 37 的模糊半径
     * (全屏/歌词后两档同用),100 = 历史半径。
     */
    val multiLineBlurScalePercent: Int = MULTI_LINE_BLUR_SCALE_DEFAULT,
    /**
     * 其他歌词距离虚化开始行(1..[MULTI_LINE_DISTANCE_BLUR_START_MAX],默认 1):
     * 距离当前行达到该行数才开始虚化,1 = 紧邻的已唱/未唱行即开始(历史行为)。
     */
    val multiLineDistanceBlurStartLine: Int = MULTI_LINE_DISTANCE_BLUR_START_DEFAULT,
    /**
     * 歌词背景自动压暗比例(0..200%,默认 100):在材质亮度曲线结果上再乘的比例,
     * 0 关闭压暗,100 保持原值,200 最多压到两倍。仅锁屏多行背景虚化层消费。
     */
    val multiLineDarkenPercent: Int = MULTI_LINE_DARKEN_PERCENT_DEFAULT,
    /** 多行歌词整体字号比例(50..200%,默认 100),同时作用于在唱行与已唱/未唱行。 */
    val multiLineTextSizePercent: Int = MULTI_LINE_TEXT_SIZE_PERCENT_DEFAULT,
    /** 在唱行字号比例(50..200%,默认 100),叠加在整体字号上,仅作用于当前演唱行。 */
    val multiLineActiveTextSizePercent: Int = MULTI_LINE_ACTIVE_TEXT_SIZE_PERCENT_DEFAULT,
    /** 已唱/未唱行字号比例(50..200%,默认 100),叠加在整体字号上,作用于非当前行。 */
    val multiLineInactiveTextSizePercent: Int = MULTI_LINE_INACTIVE_TEXT_SIZE_PERCENT_DEFAULT,
    /** 多行歌词文字投影开关(默认开,保持历史柔光投影观感)。 */
    val multiLineTextShadow: Boolean = MULTI_LINE_TEXT_SHADOW_DEFAULT,
    /**
     * 字体投影:null = 沿用旧口径(多行栈跟随 [multiLineTextShadow],原版/AOD 默认关);
     * true/false = 显式开启/关闭。统一控制本面歌词文字投影。
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadow: Boolean? = null,
    /** 字体投影不透明度(0..100%,默认 59)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowOpacityPercent: Int = LYRIC_TEXT_SHADOW_OPACITY_DEFAULT,
    /** 字体投影模糊半径比例(0..200%,默认 100;0 = 无模糊硬投影)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowBlurPercent: Int = LYRIC_TEXT_SHADOW_BLUR_DEFAULT,
    /** 字体投影水平偏移比例(-100..100%,默认 0;100% = 3.2% 字号)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowOffsetXPercent: Int = LYRIC_TEXT_SHADOW_OFFSET_X_DEFAULT,
    /** 字体投影垂直偏移比例(-100..300%,默认 100;100% = 向下 3.2% 字号)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowOffsetYPercent: Int = LYRIC_TEXT_SHADOW_OFFSET_Y_DEFAULT,
    /** 在唱已唱部分不透明度(0..100%,默认 100)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricActiveSungOpacityPercent: Int = LYRIC_ACTIVE_SUNG_OPACITY_DEFAULT,
    /** 在唱歌词未唱部分不透明度(0..100%,默认 75)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricActiveUnsungOpacityPercent: Int = LYRIC_ACTIVE_UNSUNG_OPACITY_DEFAULT,
    /** 未唱歌词行不透明度(多行栈/下一行,0..100%,默认 70)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricUnsungOpacityPercent: Int = LYRIC_UNSUNG_OPACITY_DEFAULT,
    /** 已唱歌词行不透明度(多行已唱历史行,0..100%,默认 80)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricSungOpacityPercent: Int = LYRIC_SUNG_OPACITY_DEFAULT,
    /** 玻璃字体:半透明高光渐变填充 + 亮边 + 柔光投影。默认关。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricGlassFont: Boolean = false,
    /** 时钟在歌词/岛可见时收缩让位;null = 跟随 [multiLineLyrics]。 */
    val clockCollapse: Boolean? = null,
    /** 锁屏胶囊总开关(媒体 + 通知);null = 跟随 [multiLineLyrics]。 */
    val musicIsland: Boolean? = null,
    /** 息屏↔锁屏歌词过渡动画:保留在唱歌词平滑移动,其余内容渐隐/渐显。默认开。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val surfaceTransitionAnimation: Boolean = true,
    /** HMC 堆叠胶囊:小胶囊叠在主胶囊后方(HMC style=stack),关=横向排列。默认关。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val stackedCapsule: Boolean = false,
    /** 岛的上拉/下拉/点按手势;null = 跟随 [multiLineLyrics]。 */
    val islandGestures: Boolean? = null,
    /** 媒体卡标题点击播放/暂停;null = 跟随 [multiLineLyrics]。 */
    val mediaCardTitleTap: Boolean? = null,
    /** 媒体胶囊边缘光效进度条(HyperLyric 风格):在胶囊边缘绘制播放进度光环。默认关。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val islandProgressGlow: Boolean = false,
    /** 边缘光效从当前封面提取进度/轨道颜色;关闭时使用默认蓝色。默认关。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val islandGlowCoverColor: Boolean = false,
    /** 边缘光效进度条使用封面提取的双色横向渐变。默认关。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val islandProgressGradient: Boolean = false,
    /** 边缘光效进度条自定义颜色(#RRGGBB/#AARRGGBB);空 = 跟随封面色或默认蓝色。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val islandProgressColor: String = "",
    /** 进度轨道样式(0..6):顶部/右侧/底部/左侧顺时针及左侧/顶部/底部双向。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val islandProgressStyle: Int = ISLAND_PROGRESS_STYLE_TOP_CLOCKWISE,
    /**
     * 自定义单词效果(声明式动画 DSL,见 [WordEffectSpec])。非 null 时覆盖 [animation]
     * 的三档内置分支,由共享解释器逐词求值;null = 使用内置档,行为逐值不变。
     * 随配置文档/配置备份保存,并随 `CompiledCustomizationBundleCodec` 的 JSON 配置通道
     * 下发到 SystemUI,不占用逐帧 wire 的样式串预算。
     */
    val wordEffect: WordEffectSpec? = null,
    val glow: String = "Off",
    val lineSyncFillMode: String = "Left to right (main only)",
    val overflow: String = "Wrap",
    /** 换行动画,见 [LINE_TRANSITION_MODES]。"Auto"=跟随歌词源自身的偏好。 */
    val lineTransition: String = LINE_TRANSITION_AUTO,
    /** 换行动画速率,见 [LINE_TRANSITION_SPEEDS];等比缩放各段时长(退场/入场/晋级位移),不改帧配方。 */
    val lineTransitionSpeed: String = LINE_TRANSITION_SPEED_NORMAL,
    val adaptiveSectioning: Boolean = true,
    val palette: Map<String, String> = emptyMap(),
    val backgroundStyle: String = "auto",
    /** 卡片背景不透明度,0-100。0 完全透明,100 完全不透明。 */
    val cardAlpha: Int = 85,
    /** 卡片背景色 token,见 [CARD_COLOR_VALUES]。 */
    val cardColor: String = "black",
    /**
     * 锁屏歌词卡片材质 token,见 [CARD_MATERIAL_VALUES]。默认 solid = 既有纯色卡片;
     * 其余档位使用材质自带的模糊底与透明度,不再读取 [cardColor]/[cardAlpha]。
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardMaterial: String = DEFAULT_CARD_MATERIAL,
    /** 卡片 HDR 高光:增强边缘高光峰值与光晕;默认关,保持旧版卡片观感。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardHdrHighlight: Boolean = false,
    /** 玻璃材质模糊层的不透明度,0-100;仅 cardMaterial != solid 时生效。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardMaterialAlpha: Int = DEFAULT_CARD_MATERIAL_ALPHA,
    /**
     * 玻璃材质的完整调节参数,字段与默认值对齐 HyperIsland 的材质页
     * (blur 之外的全部滑条)。默认对象不落盘,保持旧配置哈希。
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardMaterialTuning: CardMaterialTuning = CardMaterialTuning(),
    /**
     * 歌曲信息显示部分(歌名/歌手/专辑),顺序即显示顺序;每个 surface 独立设置,
     * 修改本面不影响另一面。null = 继承文档级 [CustomizationDocument.metadataParts]
     * (旧配置升级时的默认值,见 SceneCompiler 的解析)。
     */
    val metadataParts: String? = null,
    /** 逐槽分隔符序列,见 [METADATA_SEPARATORS];每个 surface 独立设置,null = 继承文档级。 */
    val metadataSeparators: String? = null,
    /**
     * 专辑与歌名一致时隐藏专辑:开启后当专辑名与歌名相同(去两端空白后逐字相等)时,歌曲信息
     * 组装丢弃专辑切片。每个 surface 独立设置,null = 继承文档级
     * [CustomizationDocument.hideAlbumWhenSameAsTitle]。
     */
    val hideAlbumWhenSameAsTitle: Boolean? = null,
    /**
     * 识别对唱标记(行首「（男）/（女）/（合）」演唱者标记),每个 surface 独立设置;
     * null = 继承文档级 [CustomizationDocument.duetMarkers]。
     */
    val duetMarkers: Boolean? = null,
    /** AOD/锁屏底部的音乐频谱条。默认值不落盘，保持旧版配置/旧 SystemUI 的哈希兼容。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val spectrum: SpectrumSpec = SpectrumSpec()
)

@Serializable
data class WidgetSpec(
    val type: String,
    val style: String = "primary",
    val optional: Boolean = false,
    val visible: Boolean = true
)

@Serializable
data class TransitionPreset(
    val id: String = "continuity",
    val durationMs: Int = 320,
    val easing: String = "fast_out_slow_in"
)

@Serializable
data class CompiledCustomization(
    val version: Int,
    val revision: Long,
    val hash: String,
    val sourceId: String,
    val linkSurfaces: Boolean,
    /** 文档级默认歌曲信息显示部分;仅作各面未显式设置时的兜底(真实生效值见 [CompiledSurfaceProfile.metadataParts])。 */
    val metadataParts: String = METADATA_PARTS_DEFAULT,
    /** 文档级默认歌曲信息逐槽分隔符;仅作各面未显式设置时的兜底。 */
    val metadataSeparators: String = METADATA_SEPARATORS_DEFAULT,
    /** 文档级默认「专辑与歌名一致时隐藏专辑」;仅作各面未显式设置时的兜底(真实生效值见 [CompiledSurfaceProfile.hideAlbumWhenSameAsTitle])。 */
    val hideAlbumWhenSameAsTitle: Boolean = false,
    /** 文档级默认识别对唱标记;仅作各面未显式设置时的兜底(真实生效值见 [CompiledSurfaceProfile.duetMarkers])。 */
    val duetMarkers: Boolean = true,
    /** 歌词时间偏移(毫秒);全局生效,由 [CustomizationDocument.lyricTimeOffsetMs] 编译而来。 */
    val lyricTimeOffsetMs: Int = 0,
    val profiles: Map<String, CompiledSurfaceProfile>,
    val pauseLingerMs: Long = 5_000L,
    /** 暂停时显示歌曲信息、歌词:App 端运行时开关,随配置下发到 SystemUI,同时作用于息屏与锁屏驻留。 */
    val pauseShowContent: Boolean = false,
    val diagnosticLogging: Boolean = false,
    val lockscreenKeepAwake: Boolean = false,
    val raiseToAod: Boolean = false,
    val suppressLockscreenEditorLongPress: Boolean = false,
    /** 隐藏锁屏指纹图案与呼吸动画;App 端开关,随配置下发到 SystemUI 的 FingerprintHider。 */
    val hideFingerprint: Boolean = false,
    /**
     * 「歌词固定在音乐卡下方」:媒体卡可见时歌词卡钉在卡下,通知栈下移;
     * 默认关闭,关闭时走原有避让布局。
     */
    val lockscreenReserveBelowMediaCard: Boolean = false,
    /** AOD 亮度增强:App 端运行时开关,随配置下发给 AOD 进程的 AodBrightnessController。 */
    val aodBrightnessBoost: Boolean = true,
    /**
     * AOD 亮度增强模式:false=按场景自动化钳制到可读亮度;true=用 [aodBrightnessLevel]
     * 固定的自定义亮度覆盖。仅当 [aodBrightnessBoost] 为 true 时生效。
     */
    val aodBrightnessOverride: Boolean = false,
    /** 自定义 AOD 亮度(10-255),仅在 [aodBrightnessOverride] 为 true 时生效。 */
    val aodBrightnessLevel: Int = 255,
    /**
     * 自定义系统时钟钉住位置的垂直偏移(px,负值上移、正值下移)。
     * 仅关闭「实时跟随系统时钟」且 AOD 渲染时生效,叠加到被钉住的系统时钟 Y 上。
     */
    val aodClockYOffset: Int = 0,
    /**
     * 渲染刷新率上限档(issue #68 #12):0=跟随现有行为(16ms);30/60/90/120=用户可选
     * 上限。App 端运行时开关,随配置下发到 SystemUI 侧 AodLyricCanvasView 帧调度。
     */
    val aodRefreshRateCap: Int = 0,
    /**
     * 「息屏省电降帧」开关(默认开启):电量低或设备过热时把息屏逐字动画降为粗粒度
     * 步进(约 5fps);关闭后始终按 [aodRefreshRateCap] 的帧上限渲染。App 端运行时
     * 开关,随配置下发到 SystemUI 侧 AodLyricCanvasView 的降帧总闸。
     */
    val aodPowerSaver: Boolean = true,
    /**
     * 锁屏歌词卡相对系统媒体卡的位置:
     * - `clock`：沿用按系统时钟避让的旧布局；
     * - `above_media`：歌词卡在媒体卡上方，媒体卡与通知栈整体上移让位；
     * - `below_media`：歌词卡在媒体卡下方，卡片高度变化只推动下面的通知。
     *
     * 由 `AodRenderPreferences.lockscreenCardPlacement` 下发；[lockscreenReserveBelowMediaCard]
     * 仅作为旧版本布尔值的兼容镜像保留。
     */
    val lockscreenCardPlacement: String = "clock",
    /**
     * 材质跟随 HyperLight:App 端运行时开关,随配置下发到 SystemUI。开启后锁屏单行歌词卡与
     * 胶囊/岛改由 HyperLight 柔光玻璃的统一参数经系统 Bionics 渲染;默认关闭,关闭时使用本地材质。
     */
    val hyperLightGlassSync: Boolean = false
)

@Serializable
data class CompiledSurfaceProfile(
    val surface: String,
    val enabled: Boolean,
    val anchor: String,
    /** 息屏几何跟随锁屏开关,由 [SurfaceProfile.aodAlignLockscreenLayout] 编译。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val aodAlignLockscreenLayout: Boolean = false,
    /** 时钟跟随模式:true=实时跟随实际时钟;false=锚定防抖。由 SurfaceProfile.aodClockFollow 编译而来,RuntimeCustomization.loadCompiled 会以 aod_render prefs 的 aod_clock_follow 覆盖。 */
    val aodClockFollow: Boolean = false,
    val widthFraction: Float,
    val maxHeightFraction: Float,
    val verticalBias: Float,
    val collisionPolicy: String,
    val widgets: List<WidgetSpec>,
    val transition: TransitionPreset,
    val alignment: String,
    val secondaryMode: String,
    val metadataVisible: Boolean,
    val metadataAnchor: String,
    val weight: String,
    val textSize: String,
    val textSizeCustom: Int,
    val fontFamily: String,
    val animation: String,
    /** 多行歌词栈开关,由 [SurfaceProfile.multiLineLyrics] 编译而来;仅锁屏消费。 */
    val multiLineLyrics: Boolean = false,
    /** 歌词内嵌原生媒体卡开关,由 [SurfaceProfile.embedInMediaCard] 编译而来;仅锁屏原版样式消费。 */
    val embedInMediaCard: Boolean = false,
    /** 内嵌样式:保留进度条与时间标签,由 [SurfaceProfile.embedShowProgressBar] 编译而来。 */
    val embedShowProgressBar: Boolean = true,
    /** 内嵌样式:保留播放控制按钮(歌词移到进度条下方),由 [SurfaceProfile.embedShowControls] 编译而来。 */
    val embedShowControls: Boolean = false,
    /** 多行栈已唱行数,由 [SurfaceProfile.multiLineHistoryLines] 归一化编译而来。 */
    val multiLineHistoryLines: Int = MULTI_LINE_HISTORY_LINES_DEFAULT,
    /** 多行栈未唱行数,由 [SurfaceProfile.multiLineNextLines] 归一化编译而来。 */
    val multiLineNextLines: Int = MULTI_LINE_NEXT_LINES_DEFAULT,
    /** 多行栈背景虚化档,由 [SurfaceProfile.multiLineBlur] 归一化编译而来。 */
    val multiLineBlur: String = MULTI_LINE_BLUR_OFF,
    /** 多行栈行间距(额外 dp),由 [SurfaceProfile.multiLineLineSpacing] 归一化编译而来。 */
    val multiLineLineSpacing: Int = MULTI_LINE_LINE_SPACING_DEFAULT,
    /** 在唱行纵向锚点百分比,由 [SurfaceProfile.multiLineActiveYPercent] 归一化编译而来。 */
    val multiLineActiveYPercent: Int = MULTI_LINE_ACTIVE_Y_PERCENT_DEFAULT,
    /** 其他歌词随距离虚化开关,由 [SurfaceProfile.multiLineDistanceBlur] 编译而来。 */
    val multiLineDistanceBlur: Boolean = false,
    /** 背景虚化半径比例(%),由 [SurfaceProfile.multiLineBlurScalePercent] 归一化编译而来。 */
    val multiLineBlurScalePercent: Int = MULTI_LINE_BLUR_SCALE_DEFAULT,
    /** 距离虚化开始行,由 [SurfaceProfile.multiLineDistanceBlurStartLine] 归一化编译而来。 */
    val multiLineDistanceBlurStartLine: Int = MULTI_LINE_DISTANCE_BLUR_START_DEFAULT,
    /** 背景压暗比例(%),由 [SurfaceProfile.multiLineDarkenPercent] 归一化编译而来。 */
    val multiLineDarkenPercent: Int = MULTI_LINE_DARKEN_PERCENT_DEFAULT,
    /** 整体字号比例(%),由 [SurfaceProfile.multiLineTextSizePercent] 归一化编译而来。 */
    val multiLineTextSizePercent: Int = MULTI_LINE_TEXT_SIZE_PERCENT_DEFAULT,
    /** 在唱行字号比例(%),由 [SurfaceProfile.multiLineActiveTextSizePercent] 归一化编译而来。 */
    val multiLineActiveTextSizePercent: Int = MULTI_LINE_ACTIVE_TEXT_SIZE_PERCENT_DEFAULT,
    /** 已唱/未唱行字号比例(%),由 [SurfaceProfile.multiLineInactiveTextSizePercent] 归一化编译而来。 */
    val multiLineInactiveTextSizePercent: Int = MULTI_LINE_INACTIVE_TEXT_SIZE_PERCENT_DEFAULT,
    /** 文字投影开关,由 [SurfaceProfile.multiLineTextShadow] 编译而来。 */
    val multiLineTextShadow: Boolean = MULTI_LINE_TEXT_SHADOW_DEFAULT,
    /** 字体投影显式开关;null = 旧口径(多行跟随 multiLineTextShadow,画布默认关)。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadow: Boolean? = null,
    /** 字体投影参数,由 [SurfaceProfile.lyricTextShadow*] 归一化编译而来。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowOpacityPercent: Int = LYRIC_TEXT_SHADOW_OPACITY_DEFAULT,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowBlurPercent: Int = LYRIC_TEXT_SHADOW_BLUR_DEFAULT,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowOffsetXPercent: Int = LYRIC_TEXT_SHADOW_OFFSET_X_DEFAULT,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricTextShadowOffsetYPercent: Int = LYRIC_TEXT_SHADOW_OFFSET_Y_DEFAULT,
    /** 歌词分状态不透明度,由 [SurfaceProfile.lyric*OpacityPercent] 归一化编译而来。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricActiveSungOpacityPercent: Int = LYRIC_ACTIVE_SUNG_OPACITY_DEFAULT,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricActiveUnsungOpacityPercent: Int = LYRIC_ACTIVE_UNSUNG_OPACITY_DEFAULT,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricUnsungOpacityPercent: Int = LYRIC_UNSUNG_OPACITY_DEFAULT,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricSungOpacityPercent: Int = LYRIC_SUNG_OPACITY_DEFAULT,
    /** 玻璃字体开关,由 [SurfaceProfile.lyricGlassFont] 编译而来。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lyricGlassFont: Boolean = false,
    /** 时钟收缩开关;仅在多行歌词启用时编译为开。 */
    val clockCollapse: Boolean = false,
    /** 胶囊总开关(媒体 + 通知),由 [SurfaceProfile.musicIsland] 编译。 */
    val musicIsland: Boolean = false,
    /** 息屏↔锁屏歌词过渡动画,由 [SurfaceProfile.surfaceTransitionAnimation] 编译。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val surfaceTransitionAnimation: Boolean = true,
    /** HMC 堆叠胶囊样式,由 [SurfaceProfile.stackedCapsule] 编译。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val stackedCapsule: Boolean = false,
    /** 岛手势开关,由 [SurfaceProfile.islandGestures] 编译。 */
    val islandGestures: Boolean = false,
    /** 媒体卡标题点击开关,由 [SurfaceProfile.mediaCardTitleTap] 编译。 */
    val mediaCardTitleTap: Boolean = false,
    /** 媒体胶囊边缘光效进度条开关。 */
    val islandProgressGlow: Boolean = false,
    /** 边缘光效封面色开关。 */
    val islandGlowCoverColor: Boolean = false,
    /** 边缘光效封面渐变色开关。 */
    val islandProgressGradient: Boolean = false,
    /** 边缘光效进度条自定义颜色(#RRGGBB/#AARRGGBB),空 = 跟随封面色或默认色。 */
    val islandProgressColor: String = "",
    /** 进度轨道样式(0..6)。 */
    val islandProgressStyle: Int = ISLAND_PROGRESS_STYLE_TOP_CLOCKWISE,
    /** 自定义单词效果;由 [SurfaceProfile.wordEffect] 经 [normalizeWordEffectSpec] 编译而来。 */
    val wordEffect: WordEffectSpec? = null,
    val glow: String,
    val lineSyncFillMode: String,
    val overflow: String,
    /** 换行动画,见 [LINE_TRANSITION_MODES];由 [SurfaceProfile.lineTransition] 编译而来。 */
    val lineTransition: String = LINE_TRANSITION_AUTO,
    /** 换行动画速率,见 [LINE_TRANSITION_SPEEDS];由 [SurfaceProfile.lineTransitionSpeed] 编译而来。 */
    val lineTransitionSpeed: String = LINE_TRANSITION_SPEED_NORMAL,
    val adaptiveSectioning: Boolean,
    val palette: Map<String, String>,
    val backgroundStyle: String = "none",
    /** 卡片背景不透明度,0-100。仅当 backgroundStyle=="card" 时生效。 */
    val cardAlpha: Int = 85,
    /** 卡片背景色 token,见 [CARD_COLOR_VALUES]。仅当 backgroundStyle=="card" 时生效。 */
    val cardColor: String = "black",
    /** 卡片材质 token,见 [CARD_MATERIAL_VALUES];default 省略以保持旧配置哈希。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardMaterial: String = DEFAULT_CARD_MATERIAL,
    /** 卡片 HDR 高光开关;default false 省略。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardHdrHighlight: Boolean = false,
    /** 玻璃材质模糊层不透明度,0-100;仅 cardMaterial != solid 时生效。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardMaterialAlpha: Int = DEFAULT_CARD_MATERIAL_ALPHA,
    /** 玻璃材质完整调节参数,见 [CardMaterialTuning];默认对象不落盘。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cardMaterialTuning: CardMaterialTuning = CardMaterialTuning(),
    val metadataSizePercent: Int = 100,
    /** 歌曲信息布局(stacked/single),见 [SurfaceProfile.metadataLayout];编译时经 [normalizeMetadataLayout] 归一。 */
    val metadataLayout: String = METADATA_LAYOUT_STACKED,
    /** 堆叠式歌曲信息的歌手行字号百分比,见 [SurfaceProfile.metadataArtistSizePercent];编译时经 [normalizeSongInfoArtistSizePercent] 归一。 */
    val metadataArtistSizePercent: Int = DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT,
    val rubyVisible: Boolean = true,
    val secondaryTextBright: Boolean = true,
    /** 辅助文字逐字效果,见 [SurfaceProfile.secondaryWordKaraoke]。 */
    val secondaryWordKaraoke: Boolean = false,
    /** 辅助文字字号倍率,见 [SurfaceProfile.secondaryTextSizePercent];编译时经 [normalizeSecondaryTextSizePercent] 归一。 */
    val secondaryTextSizePercent: Int = SECONDARY_TEXT_SIZE_PERCENT_DEFAULT,
    /** 辅助文字自适应大小,见 [SurfaceProfile.secondaryAutoSize]。 */
    val secondaryAutoSize: Boolean = true,
    /** 主歌词自适应大小,见 [SurfaceProfile.lyricAutoSize]。 */
    val lyricAutoSize: Boolean = false,
    /** 主歌词自适应最小字号百分比,见 [SurfaceProfile.lyricAutoSizeMinPercent]。 */
    val lyricAutoSizeMinPercent: Int = LYRIC_AUTO_SIZE_MIN_PERCENT_DEFAULT,
    /** 主歌词自适应最大字号百分比,见 [SurfaceProfile.lyricAutoSizeMaxPercent]。 */
    val lyricAutoSizeMaxPercent: Int = LYRIC_AUTO_SIZE_MAX_PERCENT_DEFAULT,
    val lyricLineLimit: Int = DEFAULT_LYRIC_LINE_LIMIT,
    /** Show the upcoming next lyric line dimmed below the active line. */
    val showNextLine: Boolean = false,
    /** 辅助文字显示第二行歌词,见 [SurfaceProfile.secondaryNextLine]。 */
    val secondaryNextLine: Boolean = false,
    /** 歌曲信息对齐,见 [SurfaceProfile.metadataAlignment]。 */
    val metadataAlignment: String = "auto",
    /** 第二行歌词对齐,见 [SurfaceProfile.nextLineAlignment]。 */
    val nextLineAlignment: String = "auto",
    /** 显示第二行辅助文字,见 [SurfaceProfile.nextLineAux]。 */
    val nextLineAux: Boolean = false,
    /** 歌曲图片显示开关,见 [SurfaceProfile.artworkVisible];每个 surface 独立承载。 */
    val artworkVisible: Boolean = false,
    /** 歌曲图片形状 token,见 [ARTWORK_SHAPES];由 [SurfaceProfile.artworkShape] 编译而来。 */
    val artworkShape: String = ARTWORK_SHAPE_SQUARE,
    /** 圆形歌曲图片旋转开关;仅圆形生效,由 [SurfaceProfile.artworkSpin] 编译而来。 */
    val artworkSpin: Boolean = false,
    /** 暂停驻留期间是否继续旋转,由 [SurfaceProfile.artworkSpinWhenPaused] 编译而来。 */
    val artworkSpinWhenPaused: Boolean = false,
    /** 歌曲图片自适应缩放,由 [SurfaceProfile.artworkAdaptiveScale] 编译而来。 */
    val artworkAdaptiveScale: Boolean = true,
    /** 自定义歌曲图片边长(dp),由 [SurfaceProfile.artworkSizeDp] 编译而来。 */
    val artworkSizeDp: Int = ARTWORK_SIZE_DEFAULT_DP,
    /** 对唱分侧,见 [SurfaceProfile.duetAlignment]。 */
    val duetAlignment: Boolean = true,
    /** 对唱并发行开关,见 [SurfaceProfile.duetConcurrent];仅息屏面消费,锁屏编译进档但不渲染。 */
    val duetConcurrent: Boolean = true,
    /** 长间奏倒计时圆点开关,见 [SurfaceProfile.interludeCountdown];每个 surface 独立生效。 */
    val interludeCountdown: Boolean = true,
    /** 无歌词/纯音乐歌词行为,见 [SurfaceProfile.noLyricsBehavior];每个 surface 独立生效。 */
    val noLyricsBehavior: String = NO_LYRICS_BEHAVIOR_KEEP,
    /** 纯音乐识别开关,见 [SurfaceProfile.pureMusicDisplay];每个 surface 独立生效。 */
    val pureMusicDisplay: Boolean = false,
    /** 纯音乐显示文本,见 [SurfaceProfile.pureMusicText];编译时经 [normalizePureMusicText] 归一。 */
    val pureMusicText: String = "",
    /** 尾奏超时行为,见 [SurfaceProfile.tailTimeoutBehavior];每个 surface 独立生效。 */
    val tailTimeoutBehavior: String = TAIL_TIMEOUT_BEHAVIOR_KEEP,
    /** 尾奏超时延迟秒数,见 [SurfaceProfile.tailTimeoutDelaySeconds];编译时钳到 0-30。 */
    val tailTimeoutDelaySeconds: Int = TAIL_TIMEOUT_DELAY_SECONDS_DEFAULT,
    /** 歌曲信息显示部分;由该 surface 的 [SurfaceProfile.metadataParts] 解析(空则继承文档级)编译而来。 */
    val metadataParts: String = METADATA_PARTS_DEFAULT,
    /** 歌曲信息逐槽分隔符序列;由该 surface 的 [SurfaceProfile.metadataSeparators] 解析编译而来。 */
    val metadataSeparators: String = METADATA_SEPARATORS_DEFAULT,
    /** 专辑与歌名一致时隐藏专辑;由该 surface 的 [SurfaceProfile.hideAlbumWhenSameAsTitle] 解析编译而来。 */
    val hideAlbumWhenSameAsTitle: Boolean = false,
    /** 识别对唱标记;由该 surface 的 [SurfaceProfile.duetMarkers] 解析编译而来,每个 surface 独立生效。 */
    val duetMarkers: Boolean = true,
    /** 音乐频谱条配置;由 [SurfaceProfile.spectrum] 经 [normalizeSpectrum] 编译而来。 */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val spectrum: SpectrumSpec = SpectrumSpec()
)

const val CURRENT_CUSTOMIZATION_VERSION = 1
const val DEFAULT_LYRIC_LINE_LIMIT = 3
const val NO_LYRIC_LINE_LIMIT = 0

/** 主歌词自适应字号允许范围:两端均可调 50..200%(100=基准字号),上下限可自由设定。 */
const val LYRIC_AUTO_SIZE_MIN_PERCENT_MIN = 50
const val LYRIC_AUTO_SIZE_MIN_PERCENT_MAX = 200
const val LYRIC_AUTO_SIZE_MAX_PERCENT_MIN = 50
const val LYRIC_AUTO_SIZE_MAX_PERCENT_MAX = 200
const val LYRIC_AUTO_SIZE_MIN_PERCENT_DEFAULT = 70
const val LYRIC_AUTO_SIZE_MAX_PERCENT_DEFAULT = 100

internal fun normalizeLyricAutoSizeMinPercent(value: Int): Int =
    value.coerceIn(LYRIC_AUTO_SIZE_MIN_PERCENT_MIN, LYRIC_AUTO_SIZE_MIN_PERCENT_MAX)

internal fun normalizeLyricAutoSizeMaxPercent(value: Int): Int =
    value.coerceIn(LYRIC_AUTO_SIZE_MAX_PERCENT_MIN, LYRIC_AUTO_SIZE_MAX_PERCENT_MAX)

/** 锁屏歌词卡片背景色可选 token。 */
val CARD_COLOR_VALUES = setOf("black", "dark_gray", "white", "accent", "blur")
const val DEFAULT_CARD_ALPHA = 85
const val DEFAULT_CARD_COLOR = "black"

/**
 * 锁屏歌词卡片材质 token。solid 保持既有纯色卡片;其余档位在底色上叠加
 * 高斯模糊底纹、定向高光边、液态高光或柔光晕。
 */
val CARD_MATERIAL_VALUES = setOf(
    CARD_MATERIAL_SOLID,
    CARD_MATERIAL_GAUSSIAN,
    CARD_MATERIAL_HIGHLIGHT,
    CARD_MATERIAL_LIQUID,
    CARD_MATERIAL_SOFT
)
const val CARD_MATERIAL_SOLID = "solid"
const val CARD_MATERIAL_GAUSSIAN = "gaussian"
const val CARD_MATERIAL_HIGHLIGHT = "highlight_glass"
const val CARD_MATERIAL_LIQUID = "liquid_glass"
const val CARD_MATERIAL_SOFT = "soft_glass"

/** 材质压暗起始点:从哪一档背景亮度开始进入曲线。 */
const val DARKEN_START_SHADOW = "shadow"
const val DARKEN_START_MID = "mid"
const val DARKEN_START_HIGHLIGHT = "highlight"
const val DARKEN_START_WHITE = "white"

val DARKEN_START_VALUES = listOf(
    DARKEN_START_SHADOW,
    DARKEN_START_MID,
    DARKEN_START_HIGHLIGHT,
    DARKEN_START_WHITE
)

/** 壁纸亮度采样间隔(ms);0 = 每次打开锁屏只采一次。 */
val DARKEN_SAMPLE_VALUES = listOf(0, 500, 1000, 2000, 5000)
const val DEFAULT_DARKEN_SAMPLE_MS = 1000
const val DEFAULT_CARD_MATERIAL = CARD_MATERIAL_SOLID
const val DEFAULT_CARD_MATERIAL_ALPHA = 100

/**
 * 玻璃材质的完整调节参数,字段名/默认值与 HyperIsland 材质页一一对应
 * (`blur` 由既有 [SurfaceProfile.cardMaterialAlpha] 承载)。
 *
 * 玻璃组(highlight/liquid)直接映射到卡片边缘 shader:edgeThickness/refraction/
 * reflectionStrength/darker/lightDirection/dispersion。柔光组在自绘 shader 上取
 * 可表达的字段,`backgroundSaturation`/`backgroundBrightness` 另用于静态壁纸预模糊;
 * 系统级实时模糊由 SurfaceFlinger 合成,无法逐像素改色,这两个值只影响回落路径。
 */
@Serializable
data class CardMaterialTuning(
    val softLight: Float = 0f,
    val saturation: Float = 0f,
    val brightness: Float = 0f,
    val softDarker: Float = 0f,
    val transparency: Float = -0.57f,
    val burn: Float = 0f,
    val softRefraction: Float = 0f,
    val softEdgeThickness: Float = 0.8f,
    val softShapeEdgeWidth: Float = 0f,
    val softShapeEdgePower: Float = 0f,
    val softReflectionLighten: Float = 0f,
    val softReflection: Float = 0f,
    val directionalLightIntensity: Float = 1f,
    val backgroundSaturation: Float = 0f,
    val backgroundBrightness: Float = 0.04f,
    val refraction: Int = 16,
    val edgeThickness: Int = 16,
    val reflectionStrength: Int = 42,
    val darker: Int = 14,
    val lightDirection: Int = 243,
    val dispersion: Int = 18,
    val blendColor: String = "#FFFFFF",
    val blendOpacity: Int = 0,
    val highlight: Boolean = true,
    /** 白底压暗的最大透明度(0..100);0 关闭自动压暗。 */
    val whiteDarkenMax: Int = 10,
    /** 白底压暗灵敏度(0..100):越高越容易被浅色背景触发。 */
    val whiteDarkenSensitivity: Int = 50,
    /** 压暗起始点,见 [DARKEN_START_VALUES]。 */
    val darkenStart: String = DARKEN_START_MID,
    /** 壁纸亮度采样间隔(ms),见 [DARKEN_SAMPLE_VALUES];0 = 打开时采一次。 */
    val darkenSampleMs: Int = DEFAULT_DARKEN_SAMPLE_MS
)

private val MATERIAL_BLEND_COLOR = Regex("""^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$""")

/** 只接受 `#RRGGBB`/`#AARRGGBB`(可省略 #);非法值回落白色,避免把坏色带进 shader。 */
internal fun normalizeMaterialBlendColor(raw: String): String {
    val trimmed = raw.trim()
    val token = if (trimmed.startsWith("#")) trimmed else "#$trimmed"
    return if (MATERIAL_BLEND_COLOR.matches(token)) token.uppercase() else "#FFFFFF"
}

/** 与 HyperIsland 的 optInt/optDouble 同域钳制;旧配置缺字段时保持数据类默认值。 */
internal fun normalizeCardMaterialTuning(value: CardMaterialTuning): CardMaterialTuning {
    fun decimal(raw: Float): Float = raw.coerceIn(-50f, 50f)
    return CardMaterialTuning(
        softLight = decimal(value.softLight),
        saturation = decimal(value.saturation),
        brightness = decimal(value.brightness),
        softDarker = decimal(value.softDarker),
        transparency = decimal(value.transparency),
        burn = decimal(value.burn),
        softRefraction = decimal(value.softRefraction),
        softEdgeThickness = decimal(value.softEdgeThickness),
        softShapeEdgeWidth = decimal(value.softShapeEdgeWidth),
        softShapeEdgePower = decimal(value.softShapeEdgePower),
        softReflectionLighten = decimal(value.softReflectionLighten),
        softReflection = decimal(value.softReflection),
        directionalLightIntensity = decimal(value.directionalLightIntensity),
        backgroundSaturation = decimal(value.backgroundSaturation),
        backgroundBrightness = decimal(value.backgroundBrightness),
        refraction = value.refraction.coerceIn(0, 40),
        edgeThickness = value.edgeThickness.coerceIn(4, 40),
        reflectionStrength = value.reflectionStrength.coerceIn(0, 100),
        darker = value.darker.coerceIn(0, 100),
        lightDirection = ((value.lightDirection % 360) + 360) % 360,
        dispersion = value.dispersion.coerceIn(0, 100),
        blendColor = normalizeMaterialBlendColor(value.blendColor),
        blendOpacity = value.blendOpacity.coerceIn(0, 100),
        highlight = value.highlight,
        whiteDarkenMax = value.whiteDarkenMax.coerceIn(0, 100),
        whiteDarkenSensitivity = value.whiteDarkenSensitivity.coerceIn(0, 100),
        darkenStart = value.darkenStart.takeIf { it in DARKEN_START_VALUES }
            ?: DARKEN_START_MID,
        darkenSampleMs = value.darkenSampleMs.takeIf { it in DARKEN_SAMPLE_VALUES }
            ?: DEFAULT_DARKEN_SAMPLE_MS
    )
}

/**
 * 材质压暗曲线:背景越亮,曲线斜率越高,压暗增长越快。
 * - 上限 [CardMaterialTuning.whiteDarkenMax]:纯白背景的最大黑层 alpha
 * - 灵敏度 [CardMaterialTuning.whiteDarkenSensitivity]:曲线指数 1..3,越高越只压亮部
 * 返回 0..1 的黑层 alpha,由调用方按“起始点”做空间渐变。
 */
internal fun darkenCurveAlpha(luminance: Float, tuning: CardMaterialTuning): Float {
    val max = tuning.whiteDarkenMax.coerceIn(0, 100) / 100f
    if (max <= 0f) return 0f
    val brightness = luminance.coerceIn(0f, 1f)
    val start = when (tuning.darkenStart) {
        DARKEN_START_SHADOW -> 0.15f
        DARKEN_START_HIGHLIGHT -> 0.55f
        DARKEN_START_WHITE -> 0.75f
        else -> 0.35f
    }
    if (brightness <= start) return 0f
    val sensitivity = tuning.whiteDarkenSensitivity.coerceIn(0, 100) / 100f
    val exponent = 1f + sensitivity * 2f
    val progress = ((brightness - start) / (1f - start)).coerceIn(0f, 1f)
    return (max * progress.pow(exponent)).coerceIn(0f, 1f)
}

internal fun normalizeCardAlpha(value: Int): Int = value.coerceIn(0, 100)

internal fun normalizeCardMaterialAlpha(value: Int): Int = value.coerceIn(0, 100)

internal fun normalizeCardColor(value: String): String =
    value.takeIf { it in CARD_COLOR_VALUES } ?: DEFAULT_CARD_COLOR

internal fun normalizeCardMaterial(value: String): String =
    value.takeIf { it in CARD_MATERIAL_VALUES } ?: DEFAULT_CARD_MATERIAL

internal fun normalizeLyricLineLimit(value: Int): Int = when (value) {
    NO_LYRIC_LINE_LIMIT,
    in 1..5 -> value
    else -> DEFAULT_LYRIC_LINE_LIMIT
}

/**
 * 无歌词/纯音乐歌词行为词表(参考 HyperLyric limczhh/HyperLyric「无歌词/纯音乐歌词行为」):
 * - [NO_LYRICS_BEHAVIOR_KEEP]:保持原标记(默认,历史行为零变化)——整首只有
 *   「纯音乐请欣赏」标记的曲目照常把该行当歌词渲染。
 * - [NO_LYRICS_BEHAVIOR_MUSIC_INFO]:替换为歌曲信息——标记行位置改显示本面按
 *   「歌曲信息内容」组装后的歌名/歌手。
 * - [NO_LYRICS_BEHAVIOR_RESTORE_DEFAULT]:交还系统默认——不显示任何歌词/占位,
 *   并解除对本面系统内容(息屏系统时钟等)的抑制。
 * 每个 surface 独立设置,锁屏与息屏各自生效。
 */
const val NO_LYRICS_BEHAVIOR_KEEP = "keep"
const val NO_LYRICS_BEHAVIOR_MUSIC_INFO = "music_info"
const val NO_LYRICS_BEHAVIOR_RESTORE_DEFAULT = "restore_default"

/** 无歌词/纯音乐歌词行为可选集(顺序即设置页选项顺序)。 */
val NO_LYRICS_BEHAVIORS = listOf(
    NO_LYRICS_BEHAVIOR_KEEP,
    NO_LYRICS_BEHAVIOR_MUSIC_INFO,
    NO_LYRICS_BEHAVIOR_RESTORE_DEFAULT
)

/** 无歌词/纯音乐歌词行为归一:词表外(旧配置/损坏值)一律回落 [NO_LYRICS_BEHAVIOR_KEEP]。 */
internal fun normalizeNoLyricsBehavior(value: String): String =
    value.takeIf { it in NO_LYRICS_BEHAVIORS } ?: NO_LYRICS_BEHAVIOR_KEEP

/**
 * 纯音乐显示文本默认值:纯音乐曲目在歌词位置的占位文案(参考网易云音乐
 * 「纯音乐，请欣赏」)。自定义文本空白时渲染层回落本值,不画空行。
 */
const val PURE_MUSIC_TEXT_DEFAULT = "纯音乐，请欣赏"

/** 纯音乐显示文本长度上限(字符数);息屏画布单行,超长截断避免布局被一条占位撑爆。 */
const val PURE_MUSIC_TEXT_MAX_LENGTH = 60

/**
 * 纯音乐显示文本归一:去首尾空白、截断到 [PURE_MUSIC_TEXT_MAX_LENGTH]。
 * 结果允许为空(空 = 用户要默认文案),渲染层以 [PURE_MUSIC_TEXT_DEFAULT] 兜底。
 */
internal fun normalizePureMusicText(value: String): String =
    value.trim().take(PURE_MUSIC_TEXT_MAX_LENGTH)

/**
 * 尾奏超时行为词表(参考 HyperLyric 7.9 `fdeb94f`「尾奏超时行为」):
 * - [TAIL_TIMEOUT_BEHAVIOR_KEEP]:保留最后一行(默认;历史行为——最后一句结束后不清行)。
 * - [TAIL_TIMEOUT_BEHAVIOR_MUSIC_INFO]:超时后把最后一行替换为本面组装的歌曲信息。
 * - [TAIL_TIMEOUT_BEHAVIOR_RESTORE_DEFAULT]:超时后清空内容并解除系统内容抑制。
 * 超时前一律保留最后一行;纯音乐/真无歌词曲目由各自的「无歌词/纯音乐歌词行为」优先接管。
 */
const val TAIL_TIMEOUT_BEHAVIOR_KEEP = "keep"
const val TAIL_TIMEOUT_BEHAVIOR_MUSIC_INFO = "music_info"
const val TAIL_TIMEOUT_BEHAVIOR_RESTORE_DEFAULT = "restore_default"

/** 尾奏超时行为可选集(顺序即设置页选项顺序)。 */
val TAIL_TIMEOUT_BEHAVIORS = listOf(
    TAIL_TIMEOUT_BEHAVIOR_KEEP,
    TAIL_TIMEOUT_BEHAVIOR_MUSIC_INFO,
    TAIL_TIMEOUT_BEHAVIOR_RESTORE_DEFAULT
)

/** 尾奏超时行为归一:词表外(旧配置/损坏值)一律回落 [TAIL_TIMEOUT_BEHAVIOR_KEEP]。 */
internal fun normalizeTailTimeoutBehavior(value: String): String =
    value.takeIf { it in TAIL_TIMEOUT_BEHAVIORS } ?: TAIL_TIMEOUT_BEHAVIOR_KEEP

/** 尾奏超时延迟下限/上限/默认值(秒)。 */
const val TAIL_TIMEOUT_DELAY_SECONDS_MIN = 0
const val TAIL_TIMEOUT_DELAY_SECONDS_MAX = 30
const val TAIL_TIMEOUT_DELAY_SECONDS_DEFAULT = 3

/** 尾奏超时延迟归一:越界值钳到 [TAIL_TIMEOUT_DELAY_SECONDS_MIN]..[TAIL_TIMEOUT_DELAY_SECONDS_MAX]。 */
internal fun normalizeTailTimeoutDelaySeconds(value: Int): Int =
    value.coerceIn(TAIL_TIMEOUT_DELAY_SECONDS_MIN, TAIL_TIMEOUT_DELAY_SECONDS_MAX)

/**
 * 多行歌词栈:当前行上方最多保留的已唱行数。上限取 5 —— 再多行在锁屏带内会互相挤压,
 * 且滚动距离超过一屏后历史行本来就会移出绘制窗口。
 */
const val MULTI_LINE_HISTORY_LINES_MAX = 5

/** 默认保持历史行为(此前固定保留 1 行已唱);用户可在多行页调到 0-5。 */
const val MULTI_LINE_HISTORY_LINES_DEFAULT = 1

/** 多行歌词栈:当前行下方最多显示的未唱行数;wire 每拍最多携带 5 条后续行。 */
const val MULTI_LINE_NEXT_LINES_MAX = 5
const val MULTI_LINE_NEXT_LINES_DEFAULT = 1

internal fun normalizeMultiLineHistoryLines(value: Int): Int =
    value.coerceIn(0, MULTI_LINE_HISTORY_LINES_MAX)

internal fun normalizeMultiLineNextLines(value: Int): Int =
    value.coerceIn(0, MULTI_LINE_NEXT_LINES_MAX)

/** 多行栈背景虚化档:off(默认)/ fullscreen(整屏壁纸)/ lyrics(仅歌词行后方)。 */
const val MULTI_LINE_BLUR_OFF = "off"
const val MULTI_LINE_BLUR_FULLSCREEN = "fullscreen"
const val MULTI_LINE_BLUR_LYRICS = "lyrics"

internal fun normalizeMultiLineBlur(value: String): String = when (value) {
    MULTI_LINE_BLUR_FULLSCREEN, MULTI_LINE_BLUR_LYRICS -> value
    else -> MULTI_LINE_BLUR_OFF
}

/** 多行栈行间距:-20..40 额外 dp,默认 0(保持历史行距);负值收紧行距。 */
const val MULTI_LINE_LINE_SPACING_MIN = -20
const val MULTI_LINE_LINE_SPACING_MAX = 40
const val MULTI_LINE_LINE_SPACING_DEFAULT = 0

internal fun normalizeMultiLineLineSpacing(value: Int): Int =
    value.coerceIn(MULTI_LINE_LINE_SPACING_MIN, MULTI_LINE_LINE_SPACING_MAX)

/**
 * 在唱行纵向锚点百分比:10..90,默认 55（多行栈历史 ANCHOR=0.55）。下限/上限留出
 * 半行余量，避免当前行贴边被裁；针对象限相对多行栈自身高度。
 */
const val MULTI_LINE_ACTIVE_Y_PERCENT_MIN = 10
const val MULTI_LINE_ACTIVE_Y_PERCENT_MAX = 90
const val MULTI_LINE_ACTIVE_Y_PERCENT_DEFAULT = 55

internal fun normalizeMultiLineActiveYPercent(value: Int): Int =
    value.coerceIn(MULTI_LINE_ACTIVE_Y_PERCENT_MIN, MULTI_LINE_ACTIVE_Y_PERCENT_MAX)

/** 背景虚化半径比例(%):50..200,默认 100(保持历史半径)。 */
const val MULTI_LINE_BLUR_SCALE_MIN = 50
const val MULTI_LINE_BLUR_SCALE_MAX = 200
const val MULTI_LINE_BLUR_SCALE_DEFAULT = 100

internal fun normalizeMultiLineBlurScalePercent(value: Int): Int =
    value.coerceIn(MULTI_LINE_BLUR_SCALE_MIN, MULTI_LINE_BLUR_SCALE_MAX)

/** 距离虚化开始行:1..6,默认 1(紧邻当前行的已唱/未唱行就开始虚化)。 */
const val MULTI_LINE_DISTANCE_BLUR_START_MIN = 1
const val MULTI_LINE_DISTANCE_BLUR_START_MAX = 6
const val MULTI_LINE_DISTANCE_BLUR_START_DEFAULT = 1

internal fun normalizeMultiLineDistanceBlurStartLine(value: Int): Int =
    value.coerceIn(MULTI_LINE_DISTANCE_BLUR_START_MIN, MULTI_LINE_DISTANCE_BLUR_START_MAX)

/** 背景自动压暗比例(%):0..200,默认 100(保持原曲线压暗强度)。 */
const val MULTI_LINE_DARKEN_PERCENT_MIN = 0
const val MULTI_LINE_DARKEN_PERCENT_MAX = 200
const val MULTI_LINE_DARKEN_PERCENT_DEFAULT = 100

internal fun normalizeMultiLineDarkenPercent(value: Int): Int =
    value.coerceIn(MULTI_LINE_DARKEN_PERCENT_MIN, MULTI_LINE_DARKEN_PERCENT_MAX)

/** 多行歌词字号比例(%):50..200,默认 100;整体/在唱/已唱未唱三档同范围。 */
const val MULTI_LINE_TEXT_SIZE_PERCENT_MIN = 50
const val MULTI_LINE_TEXT_SIZE_PERCENT_MAX = 200
const val MULTI_LINE_TEXT_SIZE_PERCENT_DEFAULT = 100
const val MULTI_LINE_ACTIVE_TEXT_SIZE_PERCENT_DEFAULT = 100
const val MULTI_LINE_INACTIVE_TEXT_SIZE_PERCENT_DEFAULT = 100

internal fun normalizeMultiLineTextSizePercent(value: Int): Int =
    value.coerceIn(MULTI_LINE_TEXT_SIZE_PERCENT_MIN, MULTI_LINE_TEXT_SIZE_PERCENT_MAX)

/** 多行歌词文字投影默认开(保持历史柔光投影观感)。 */
const val MULTI_LINE_TEXT_SHADOW_DEFAULT = true

/** 字体投影可调参数(百分比口径,100% 为历史默认效果)。 */
const val LYRIC_TEXT_SHADOW_OPACITY_MIN = 0
const val LYRIC_TEXT_SHADOW_OPACITY_MAX = 100
const val LYRIC_TEXT_SHADOW_OPACITY_DEFAULT = 59
const val LYRIC_TEXT_SHADOW_BLUR_MIN = 0
const val LYRIC_TEXT_SHADOW_BLUR_MAX = 200
const val LYRIC_TEXT_SHADOW_BLUR_DEFAULT = 100
const val LYRIC_TEXT_SHADOW_OFFSET_X_MIN = -100
const val LYRIC_TEXT_SHADOW_OFFSET_X_MAX = 100
const val LYRIC_TEXT_SHADOW_OFFSET_X_DEFAULT = 0
const val LYRIC_TEXT_SHADOW_OFFSET_Y_MIN = -100
const val LYRIC_TEXT_SHADOW_OFFSET_Y_MAX = 300
const val LYRIC_TEXT_SHADOW_OFFSET_Y_DEFAULT = 100

internal fun normalizeLyricTextShadowOpacityPercent(value: Int): Int =
    value.coerceIn(LYRIC_TEXT_SHADOW_OPACITY_MIN, LYRIC_TEXT_SHADOW_OPACITY_MAX)

internal fun normalizeLyricTextShadowBlurPercent(value: Int): Int =
    value.coerceIn(LYRIC_TEXT_SHADOW_BLUR_MIN, LYRIC_TEXT_SHADOW_BLUR_MAX)

internal fun normalizeLyricTextShadowOffsetXPercent(value: Int): Int =
    value.coerceIn(LYRIC_TEXT_SHADOW_OFFSET_X_MIN, LYRIC_TEXT_SHADOW_OFFSET_X_MAX)

internal fun normalizeLyricTextShadowOffsetYPercent(value: Int): Int =
    value.coerceIn(LYRIC_TEXT_SHADOW_OFFSET_Y_MIN, LYRIC_TEXT_SHADOW_OFFSET_Y_MAX)

/** 歌词分状态不透明度(0..100%)。 */
const val LYRIC_ACTIVE_SUNG_OPACITY_DEFAULT = 100
const val LYRIC_ACTIVE_UNSUNG_OPACITY_DEFAULT = 75
const val LYRIC_UNSUNG_OPACITY_DEFAULT = 70
const val LYRIC_SUNG_OPACITY_DEFAULT = 80
const val LYRIC_LINE_OPACITY_MIN = 0
const val LYRIC_LINE_OPACITY_MAX = 100

internal fun normalizeLyricLineOpacityPercent(value: Int): Int =
    value.coerceIn(LYRIC_LINE_OPACITY_MIN, LYRIC_LINE_OPACITY_MAX)

const val ISLAND_PROGRESS_STYLE_TOP_CLOCKWISE = 0
const val ISLAND_PROGRESS_STYLE_RIGHT_CLOCKWISE = 1
const val ISLAND_PROGRESS_STYLE_BOTTOM_CLOCKWISE = 2
const val ISLAND_PROGRESS_STYLE_LEFT_CLOCKWISE = 3
const val ISLAND_PROGRESS_STYLE_LEFT_BIDIRECTIONAL = 4
const val ISLAND_PROGRESS_STYLE_TOP_BIDIRECTIONAL = 5
const val ISLAND_PROGRESS_STYLE_BOTTOM_BIDIRECTIONAL = 6

internal fun normalizeIslandProgressStyle(value: Int): Int =
    value.coerceIn(
        ISLAND_PROGRESS_STYLE_TOP_CLOCKWISE,
        ISLAND_PROGRESS_STYLE_BOTTOM_BIDIRECTIONAL
    )

internal fun normalizeIslandProgressColor(value: String): String {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return ""
    return trimmed.takeIf {
        Regex("^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$").matches(it)
    } ?: ""
}

/** 本面实际生效的文字投影:显式值优先;未显式设置时多行沿用旧默认,原版/AOD 默认关。 */
internal val CompiledSurfaceProfile.effectiveLyricTextShadow: Boolean
    get() = lyricTextShadow ?: (multiLineLyrics && multiLineTextShadow)

/** 设置页编辑态的同口径解析(编辑中的 SurfaceProfile 尚未编译)。 */
internal fun SurfaceProfile.effectiveLyricTextShadow(multiLineStyle: Boolean): Boolean =
    lyricTextShadow ?: (multiLineStyle && multiLineTextShadow)

/** 辅助文字字号倍率下限(相对主行百分比)。 */
const val SECONDARY_TEXT_SIZE_PERCENT_MIN = 50

/**
 * 辅助文字字号倍率上限:0.48×1.5 = 0.72 会被 0.62×主行的硬顶截住,上限天然饱和
 * (上限本身就是「倍率项不失真」的边界)。
 */
const val SECONDARY_TEXT_SIZE_PERCENT_MAX = 150

/** 辅助文字字号默认倍率(100% = 与历史字号公式逐值相等)。 */
const val SECONDARY_TEXT_SIZE_PERCENT_DEFAULT = 100

/**
 * 辅助文字内容档「和声」:x-bg 回声(插件行 role=BG)作为辅助行内容——音标/翻译不取,
 * 和声行照常走辅助行车道。与「显示并发歌词(对唱)」开关解耦:选中本档时和声候选不再要求
 * 该开关(参考 HyperLyric 把和声与对唱拆成两个开关;CN+ 此前两者共用一个)。
 */
const val SECONDARY_MODE_BACKGROUND_VOCAL = "BackgroundVocal"

/**
 * 辅助文字内容档「不要和声」:多选样式的显式关闭位。词表里恒有且只有一个和声状态位
 * ([SECONDARY_MODE_BACKGROUND_VOCAL] 或本值),历史四档(不含状态位)按「显示和声」解释
 * ——既保历史行为逐字节不变,也让多选写出的值永不与历史档撞名(见 [normalizeAuxMode])。
 */
const val SECONDARY_MODE_NO_HARMONY = "NoHarmony"

/** 辅助文字内容词表(多选样式的条目,顺序即摘要与规范序)。 */
val SECONDARY_CONTENT_TOKENS = listOf(
    "Transliteration",
    "Translation",
    SECONDARY_MODE_BACKGROUND_VOCAL
)

/** 历史四档 + #246 的和声档:按「显示和声」解释,归一化时原样保留(不与多选值混同)。 */
private val SECONDARY_LEGACY_MODES = setOf(
    "Main only",
    "Transliteration",
    "Translation",
    "Both",
    SECONDARY_MODE_BACKGROUND_VOCAL
)

private fun auxTokenSet(mode: String): Set<String> =
    mode.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

/** 第一行辅助行是否取音标(转写)。历史档与多选档同源判据。 */
fun auxShowsReading(mode: String): Boolean =
    mode == "Transliteration" || mode == "Both" || "Transliteration" in auxTokenSet(mode)

/** 第一行辅助行是否取翻译。历史档与多选档同源判据。 */
fun auxShowsTranslation(mode: String): Boolean =
    mode == "Translation" || mode == "Both" || "Translation" in auxTokenSet(mode)

/**
 * 和声辅助行是否显示:历史档恒显示(行为不变);多选档按状态位——显式关闭位
 * [SECONDARY_MODE_NO_HARMONY] 在则隐藏。
 */
fun auxHarmonyShown(mode: String): Boolean =
    mode in SECONDARY_LEGACY_MODES || SECONDARY_MODE_NO_HARMONY !in auxTokenSet(mode)

/**
 * 和声候选是否与「显示并发歌词(对唱)」解耦放行:历史和声档(选中即放行)或多选里勾了和声
 * ——此时即使本面关掉对唱开关也要拿到和声候选(见 AodStateProjector / LyricCanvasMapper)。
 */
fun auxHarmonyAsAux(mode: String): Boolean =
    mode == SECONDARY_MODE_BACKGROUND_VOCAL ||
        SECONDARY_MODE_BACKGROUND_VOCAL in auxTokenSet(mode)

/**
 * 辅助文字模式归一(编译 / SystemUI 二次校验 / AOD 归一化 / Spicy 桥 / 设置页共用一份,
 * 各处不一致会让 wire 的 validate_rewrote_fields 拒收整份配置):
 * 历史档原样保留;多选值按词表规范化(去重、定序、和声状态位恒有且只有一个)。
 */
fun normalizeAuxMode(value: String?): String {
    val v = value?.trim().orEmpty()
    if (v.isEmpty()) return "Main only"
    if (v in SECONDARY_LEGACY_MODES) return v
    val tokens = auxTokenSet(v)
    val hasContent = "Transliteration" in tokens || "Translation" in tokens
    val hasHarmonyState = SECONDARY_MODE_BACKGROUND_VOCAL in tokens ||
        SECONDARY_MODE_NO_HARMONY in tokens
    // 词表外的值(历史遗留/损坏配置)按历史缺省「仅主歌词」处理,不臆造内容档。
    if (!hasContent && !hasHarmonyState) return "Main only"
    val harmonyOff = SECONDARY_MODE_NO_HARMONY in tokens
    val out = ArrayList<String>(3)
    if ("Transliteration" in tokens) out += "Transliteration"
    if ("Translation" in tokens) out += "Translation"
    out += if (harmonyOff) SECONDARY_MODE_NO_HARMONY else SECONDARY_MODE_BACKGROUND_VOCAL
    return out.joinToString(",")
}

/**
 * 多选样式的勾选态:内容条目在 [mode] 下是否选中(设置页与摘要共用同一判据)。
 */
fun auxContentChecked(mode: String, token: String): Boolean = when (token) {
    "Transliteration" -> auxShowsReading(mode)
    "Translation" -> auxShowsTranslation(mode)
    SECONDARY_MODE_BACKGROUND_VOCAL -> auxHarmonyShown(mode)
    else -> false
}

/**
 * 多选样式的一次勾选/取消:在 [mode] 上翻转 [token] 后按 [normalizeAuxMode] 规范落地。
 * 非词表条目原样返回(防误写)。
 */
fun toggleAuxContent(mode: String, token: String): String {
    if (token !in SECONDARY_CONTENT_TOKENS) return mode
    val tokens = auxTokenSet(mode).toMutableSet()
    // 历史档先展开成显式集合:历史档恒含和声,展开后与多选语义同源。
    if (mode in SECONDARY_LEGACY_MODES) {
        tokens.clear()
        if (mode == "Transliteration" || mode == "Both") tokens += "Transliteration"
        if (mode == "Translation" || mode == "Both") tokens += "Translation"
        tokens += SECONDARY_MODE_BACKGROUND_VOCAL
    }
    if (token in tokens) tokens -= token else tokens += token
    if (token == SECONDARY_MODE_BACKGROUND_VOCAL && token in tokens) {
        tokens -= SECONDARY_MODE_NO_HARMONY
    }
    if (token == SECONDARY_MODE_BACKGROUND_VOCAL && token !in tokens) {
        tokens += SECONDARY_MODE_NO_HARMONY
    }
    return normalizeAuxMode(tokens.joinToString(","))
}


/**
 * 辅助文字字号倍率归一:compile 与 SystemUI 二次校验必须调用同一份(两处归一不一致会让
 * wire 的 validate_rewrote_fields 拒收整份配置,实机表现为「设置页正常、实机毫无变化」)。
 */
internal fun normalizeSecondaryTextSizePercent(value: Int): Int =
    value.coerceIn(SECONDARY_TEXT_SIZE_PERCENT_MIN, SECONDARY_TEXT_SIZE_PERCENT_MAX)

/** 换行动画的「跟随音源」哨兵值:不覆盖歌词源自带的过渡偏好。 */
const val LINE_TRANSITION_AUTO = "Auto"

/**
 * 画布换行动画词表(profile 可选集);"Auto" 仅存在于 profile 层。
 * AodStateWire.transitionMode 只会产出历史档,未知值 fail-safe `Fade up`,不受新增档影响。
 * 小写 snake_case 档为 HyperLyric(limczhh/HyperLyric)「歌词切换动画」预设 id 原名复刻
 * (25 个,退场→换字→进场序列,配方见 root.aod LINE_TRANSITION_PRESETS);历史档保持不变。
 */
val LINE_TRANSITION_MODES = listOf(
    LINE_TRANSITION_AUTO,
    "Fade up",
    "Crossfade",
    "Slide up",
    "Slide left",
    "Zoom",
    "fade_out_fade_in",
    "fade_out_up_fade_in_up",
    "fade_out_down_fade_in_down",
    "fade_out_left_fade_in_right",
    "fade_out_left_fade_in_up",
    "fade_out_left_zoom_in",
    "fade_out_left_landing",
    "fade_out_right_fade_in_left",
    "fade_out_right_fade_in_up",
    "fade_out_right_zoom_in",
    "fade_out_right_landing",
    "fade_out_left_zoom_in_right",
    "fade_out_right_zoom_in_left",
    "slide_out_left_slide_in_right",
    "slide_out_left_fade_in_up",
    "slide_out_left_zoom_in",
    "slide_out_left_landing",
    "slide_out_right_slide_in_left",
    "slide_out_right_fade_in_up",
    "slide_out_right_zoom_in",
    "slide_out_right_landing",
    "flip_out_x_flip_in_x",
    "flip_out_y_flip_in_y",
    "rotate_out_rotate_in",
    "zoom_out_zoom_in",
    "None"
)

/**
 * #95 短名档的规范别名:与对应 HyperLyric 预设同配方,归一到预设 id 避免词表重复;
 * 只在 profile 层归一,wire 词表不受影响。
 */
private val LINE_TRANSITION_ALIASES = mapOf(
    "Fade left" to "fade_out_left_fade_in_right",
    "Landing" to "fade_out_left_landing",
    "Slide swap" to "slide_out_left_slide_in_right"
)

internal fun normalizeLineTransition(value: String): String {
    val canonical = LINE_TRANSITION_ALIASES[value] ?: value
    return canonical.takeIf { it in LINE_TRANSITION_MODES } ?: LINE_TRANSITION_AUTO
}

/** 换行动画速率档默认值:保持基准时长(退场 130ms / 入场 210ms / 晋级位移 220ms)。 */
const val LINE_TRANSITION_SPEED_NORMAL = "Normal"

/**
 * 换行动画速率词表(五档,由慢到快):Slowest / Slow / Normal / Fast / Fastest。
 * 只等比缩放退场/入场/晋级位移时长(见 root.aod lineTransitionDurationScale:
 * 2.0× / 1.5× / 1.0× / 0.6× / 0.4×),不动帧配方与缓动曲线;
 * "None" 换行动画下无动画,速率无从生效。无"跟随源"语义——速率是纯视觉偏好。
 * 历史三档(Slow/Normal/Fast)的值与倍率保持不变,已存配置行为不变。
 */
val LINE_TRANSITION_SPEEDS = listOf(
    "Slowest",
    "Slow",
    LINE_TRANSITION_SPEED_NORMAL,
    "Fast",
    "Fastest"
)

internal fun normalizeLineTransitionSpeed(value: String): String =
    value.takeIf { it in LINE_TRANSITION_SPEEDS } ?: LINE_TRANSITION_SPEED_NORMAL

/**
 * 换行动画解析:profile 显式选择优先于歌词源偏好(设置即所得),`"Auto"` 沿用源值。
 * 源值来自投影层归一化后的画布词表(wire 出口 [com.eza.hyperglow.aod.normalizeAodTransition]
 * 已保证规范形),此处只做选择,不再二次归一。
 */
internal fun resolveLineTransition(profileValue: String?, sourceValue: String): String = when {
    profileValue == null || profileValue == LINE_TRANSITION_AUTO -> sourceValue
    else -> profileValue
}

// --- 歌曲信息切片:显示部分与分隔符 ---

/** 歌曲信息切片部分 token。 */
const val METADATA_PART_TITLE = "title"
const val METADATA_PART_ARTIST = "artist"
const val METADATA_PART_ALBUM = "album"

/** 部分 token 的规范词表(用于白名单校验与补全;显示顺序由用户选择决定,见 [normalizeMetadataParts])。 */
val METADATA_PARTS = listOf(METADATA_PART_TITLE, METADATA_PART_ARTIST, METADATA_PART_ALBUM)

const val METADATA_PARTS_DEFAULT = "title,artist"

/** 每个切片独立成行(历史默认行为)。 */
const val METADATA_SEPARATOR_NEWLINE = "newline"

/** 默认逐槽分隔符序列(默认两部分之间一个换行)。 */
const val METADATA_SEPARATORS_DEFAULT = METADATA_SEPARATOR_NEWLINE

// --- 歌曲信息布局:stacked / single(上游 amarinne/hyperglow 99ba119 项 #1) ---

/** 堆叠布局:含换行槽位时歌名在上、歌手/专辑各占一行(历史默认行为)。 */
const val METADATA_LAYOUT_STACKED = "stacked"

/** 单行布局:所有切片用行内中点分隔符并成一行,整行按歌名字号。 */
const val METADATA_LAYOUT_SINGLE = "single"

/** 歌曲信息布局 token 词表(设置界面选项来源)。 */
val METADATA_LAYOUTS = listOf(METADATA_LAYOUT_STACKED, METADATA_LAYOUT_SINGLE)

/** 布局归一:只有 `single` 走单行,其余(含未知/空值)一律按 [METADATA_LAYOUT_STACKED]。 */
internal fun normalizeMetadataLayout(value: String?): String =
    if (value == METADATA_LAYOUT_SINGLE) METADATA_LAYOUT_SINGLE else METADATA_LAYOUT_STACKED

/** 歌曲信息分隔符 token 词表;"newline" 为换行,其余为行内分隔符(见 [metadataSeparatorText])。 */
val METADATA_SEPARATORS = listOf(
    METADATA_SEPARATOR_NEWLINE,
    "dot",
    "hyphen",
    "pipe",
    "dunhao",
    "slash"
)

/** 分隔符 token 对应的连接文本;"newline" 产出换行符,由画布按行切片。 */
internal fun metadataSeparatorText(value: String): String = when (value) {
    "dot" -> " · "
    "hyphen" -> " - "
    "pipe" -> " | "
    "dunhao" -> "、"
    "slash" -> " / "
    else -> "\n"
}

/** 归一化:按用户给定顺序保留、去重、丢弃未知 token;全空回落默认。 */
internal fun normalizeMetadataParts(value: String?): String {
    val requested = value?.split(',')
        ?.map { it.trim() }
        ?.filter { it in METADATA_PARTS }
        ?.distinct()
        .orEmpty()
    return requested.takeIf { it.isNotEmpty() }?.joinToString(",") ?: METADATA_PARTS_DEFAULT
}

internal fun normalizeMetadataSeparator(value: String?): String =
    value?.takeIf { it in METADATA_SEPARATORS } ?: METADATA_SEPARATOR_NEWLINE

/** 已选部分数量 - 1,即部分之间可独立选择的分隔符槽位数。 */
internal fun metadataGapCount(parts: String): Int =
    (normalizeMetadataParts(parts).split(',').size - 1).coerceAtLeast(0)

/**
 * 分隔符序列归一化:槽位数由 [parts] 推出,逐槽取对应 token,缺项/非法项回落换行;
 * 序列过长截断、过短补换行,保证长度恒等于槽位数。单部分(0 槽)返回空串。
 */
internal fun normalizeMetadataSeparators(value: String?, parts: String): String {
    val gaps = metadataGapCount(parts)
    if (gaps <= 0) return ""
    val requested = value?.split(',')?.map { it.trim() }.orEmpty()
    return (0 until gaps).joinToString(",") { index ->
        normalizeMetadataSeparator(requested.getOrNull(index))
    }
}

/**
 * 歌曲信息组装:按 [parts](歌名/歌手/专辑,顺序即显示顺序)取切片,相邻部分之间用
 * [separators] 对应槽位的分隔符连接,逐槽独立(槽位不足回落换行)。每个部分文本内的 `·`
 * 仍视作切片边界(历史行为:部分音源把「歌名·歌手」塞进单字段),同一切片内部与部分之间
 * 共用该部分之后的槽位分隔符;最后一个部分之后无槽位,回落换行。切片两端空白裁剪,空切片丢弃。
 * [hideAlbumWhenSameAsTitle] 开启且专辑名与歌名(去两端空白后逐字相等)一致时,专辑切片按空
 * 处理丢弃(该槽位不再产出)。
 */
internal fun composeSongMetadata(
    title: String,
    artist: String,
    album: String,
    parts: String,
    separators: String,
    hideAlbumWhenSameAsTitle: Boolean = false
): String {
    val effectiveAlbum = album.takeIf {
        !(hideAlbumWhenSameAsTitle && it.trim().isNotEmpty() && it.trim() == title.trim())
    }.orEmpty()
    val source = mapOf(
        METADATA_PART_TITLE to title,
        METADATA_PART_ARTIST to artist,
        METADATA_PART_ALBUM to effectiveAlbum
    )
    val gapTokens = normalizeMetadataSeparators(separators, parts)
        .split(',')
        .filter { it.isNotEmpty() }
    val builder = StringBuilder()
    var pendingSeparator = ""
    var firstPiece = true
    normalizeMetadataParts(parts).split(',').forEachIndexed { partIndex, part ->
        val slices = source.getValue(part).split('·')
            .map { it.trim() }
            .filter { it.isNotBlank() }
        slices.forEachIndexed { sliceIndex, slice ->
            if (firstPiece) {
                builder.append(slice)
                firstPiece = false
            } else {
                val separator = if (sliceIndex == 0) {
                    pendingSeparator
                } else {
                    metadataSeparatorText(gapTokens.getOrNull(partIndex) ?: METADATA_SEPARATOR_NEWLINE)
                }
                builder.append(separator).append(slice)
            }
        }
        if (slices.isNotEmpty()) {
            pendingSeparator =
                metadataSeparatorText(gapTokens.getOrNull(partIndex) ?: METADATA_SEPARATOR_NEWLINE)
        }
    }
    return builder.toString()
}

/**
 * 组装后歌曲信息相对「两行」静态预算的额外行数:换行槽位超过 1 个时才超出两行预算;
 * 行内分隔符按单行预算(超宽自动折行属于渲染期行为,不计入静态预算)。
 */
internal fun metadataExpectedExtraLines(parts: String, separators: String): Int {
    val newlineGaps = normalizeMetadataSeparators(separators, parts)
        .split(',')
        .count { it == METADATA_SEPARATOR_NEWLINE }
    return (newlineGaps - 1).coerceAtLeast(0)
}

// --- 歌曲信息:堆叠式歌手字号(上游 amarinne/hyperglow 84a0c9ce 项 #2) ---

/**
 * 堆叠式歌曲信息的歌手行默认字号(相对歌名行的百分比):80 复刻出厂的小字号歌手行,
 * 设置界面把范围收在 40..100,歌手段永不大于其上方歌名。
 */
const val DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT = 80
const val MIN_SONG_INFO_ARTIST_SIZE_PERCENT = 40
const val MAX_SONG_INFO_ARTIST_SIZE_PERCENT = 100

/**
 * 堆叠式歌手行字号归一:越界/零值回落出厂默认而非钳制(上游同语义)——坏文档渲染出默认的
 * 层级关系,而不是被钳到 0 变成零高行(行盒按字号量 ascent/descent,零字号行高为 0)。
 * compile 与 SystemUI 二次校验必须调用同一份(两处归一不一致会让 wire 的
 * validate_rewrote_fields 拒收整份配置,实机表现为「设置页正常、实机毫无变化」)。
 */
internal fun normalizeSongInfoArtistSizePercent(value: Int): Int =
    if (value in MIN_SONG_INFO_ARTIST_SIZE_PERCENT..MAX_SONG_INFO_ARTIST_SIZE_PERCENT) {
        value
    } else {
        DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT
    }

/**
 * 歌曲信息是否堆叠出独立的歌手行(第 0 行歌名之后的各行按歌手字号渲染):
 * [layout] 为 `single`(全部切片并成一行)时恒为 false;否则按本面有效 parts/separators
 * 组装后至少含一个换行槽位、且显示部分 ≥2 个。行内分隔符(如 ` · `)把各部分并成一行时
 * 同样恒为 false —— 整行按歌名字号,歌手字号设置对结果无影响(设置界面据此隐藏该项)。
 */
internal fun metadataStacksArtistLine(
    parts: String,
    separators: String,
    layout: String = METADATA_LAYOUT_STACKED
): Boolean =
    normalizeMetadataLayout(layout) == METADATA_LAYOUT_STACKED &&
        metadataGapCount(parts) > 0 &&
        normalizeMetadataSeparators(separators, parts)
            .split(',')
            .any { it == METADATA_SEPARATOR_NEWLINE }

// --- 歌曲图片:形状与旋转 ---

/** 方形歌曲图片(默认):直角矩形裁切,不旋转。 */
const val ARTWORK_SHAPE_SQUARE = "square"

/** 圆形歌曲图片:圆形裁切,可选旋转(见 [SurfaceProfile.artworkSpin])。 */
const val ARTWORK_SHAPE_CIRCLE = "circle"

/** 歌曲图片形状 token 词表。 */
val ARTWORK_SHAPES = listOf(ARTWORK_SHAPE_SQUARE, ARTWORK_SHAPE_CIRCLE)

/** 自定义歌曲图片边长下限(dp)。 */
const val ARTWORK_SIZE_MIN_DP = 12

/** 自定义歌曲图片边长上限(dp)。 */
const val ARTWORK_SIZE_MAX_DP = 96

/** 自定义歌曲图片默认边长(dp):与 100% 歌曲信息字号下的自适应边长一致。 */
const val ARTWORK_SIZE_DEFAULT_DP = 22

internal fun normalizeArtworkSizeDp(value: Int): Int =
    value.coerceIn(ARTWORK_SIZE_MIN_DP, ARTWORK_SIZE_MAX_DP)

internal fun normalizeArtworkShape(value: String?): String =
    value?.takeIf { it in ARTWORK_SHAPES } ?: ARTWORK_SHAPE_SQUARE

/**
 * 旋转开关的生效值:仅圆形可旋转(设置界面也只在圆形下露出旋转开关)。
 * 方形下即使文档里残留 spin=true 也不生效,渲染/预览统一读本函数的返回值。
 */
internal fun effectiveArtworkSpin(shape: String, spin: Boolean): Boolean =
    spin && normalizeArtworkShape(shape) == ARTWORK_SHAPE_CIRCLE

/**
 * 歌曲图片显示配置(渲染/预览的统一入口):由 surface profile 派生(per-surface,
 * 锁屏与息屏各读自己的 profile),渲染侧与 Compose 预览共用,保证所见即所得。
 * [spins] 为旋转生效值(仅圆形可转)。
 */
internal data class ArtworkDisplayConfig(
    val visible: Boolean = false,
    val shape: String = ARTWORK_SHAPE_SQUARE,
    val spin: Boolean = false,
    /** 自适应缩放:true 时边长随歌曲信息字号缩放,false 时取固定 [sizeDp]。 */
    val adaptiveScale: Boolean = true,
    /** 自定义边长(dp);仅 [adaptiveScale] 关闭时生效。 */
    val sizeDp: Int = ARTWORK_SIZE_DEFAULT_DP
) {
    val spins: Boolean
        get() = effectiveArtworkSpin(shape, spin)
}

internal fun artworkDisplayConfig(profile: CompiledSurfaceProfile?): ArtworkDisplayConfig =
    ArtworkDisplayConfig(
        visible = profile?.artworkVisible == true,
        shape = normalizeArtworkShape(profile?.artworkShape),
        spin = profile?.artworkSpin == true,
        adaptiveScale = profile?.artworkAdaptiveScale != false,
        sizeDp = normalizeArtworkSizeDp(profile?.artworkSizeDp ?: ARTWORK_SIZE_DEFAULT_DP)
    )
