package com.eza.hyperglow.plugin

import com.eza.hyperglow.producer.LyricDuetLine
import com.eza.hyperglow.producer.LyricProducerState
import com.eza.hyperglow.producer.ProducerRenderModes
import com.lidesheng.hyperlyric.plugin.api.PluginLyricField
import com.lidesheng.hyperlyric.plugin.api.PluginLyricLine
import com.lidesheng.hyperlyric.plugin.api.PluginMetadata
import com.lidesheng.hyperlyric.plugin.api.PluginSong
import com.lidesheng.hyperlyric.plugin.api.PluginSongField
import com.lidesheng.hyperlyric.plugin.api.PluginWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 插件链替换歌词后按**最终行表**重选并发行（[PluginSongBridge.enrichState] 的 LYRICS 分支）。
 *
 * AMLL TTML 的对唱 agent 行与 x-bg 和声行只存在于插件返回的行表里（生产者行表在 REPLACE
 * 后不被采纳，见类注释），而生产者侧的候选只从它自己的行表选——源行表首尾相接（网易云 LRC
 * 常态，`end == next.begin`）时恒为 -1，并发行永远不出现。本组用例钉住：重选发生在插件链
 * 之后、和声身份(role=BG → `harmony`)随行下发、且不影响未替换歌词的会话。
 *
 * 对唱行表按**声部槽位**选行（owner 2026-10-08「每行钉在一个声部上」，见
 * [PluginVoiceSlotTest] / VoiceSlotAssignment）：主行恒取槽位 0、并发行恒取槽位 1 的当前行；
 * 单声部行表（所有非 BG 行落槽位 0）仍走老的纯时间窗重叠判定。
 */
class PluginDuetConcurrentTest {

    private fun renderModes() = ProducerRenderModes(
        weight = "Medium", textSize = "normal", textSizeCustom = 100,
        secondary = "Main only", animation = "Karaoke fill", glow = "Off",
        lineSyncFill = "Top to bottom", overflow = "Wrap", transition = "Fade up",
        font = "spotify"
    )

    private fun state(positionMs: Long) = LyricProducerState(
        producerId = "lyricinfo",
        generation = 1,
        sequence = 1L,
        status = "ready",
        trackUri = "lyricinfo:song",
        title = "song", artist = "", album = "", imageId = "",
        line = "main", romanizedLine = "", translatedLine = "",
        lineIndex = 0, positionMs = positionMs, durationMs = 30_000L,
        sampledAtElapsedMs = 0L, speed = 1f, playing = true,
        receivedAtElapsedMs = 0L, words = null, renderModes = renderModes()
    )

    private fun row(
        begin: Long,
        end: Long,
        text: String,
        role: String,
        words: List<PluginWord>? = null,
        agent: String? = null
    ) = PluginLyricLine(
        begin = begin, end = end, duration = end - begin,
        metadata = PluginMetadata(values = buildMap {
            put("role", role)
            agent?.let { put("agent", it) }
        }),
        text = text, words = words
    )

    /**
     * 复刻生产字段集：`PluginPipeline.diff()` 会把 LYRICS 从 songFields 里过滤掉，REPLACE 整表
     * 替换只按新表内容标 `changedLyricFields`（TEXT/WORDS…）。用例必须用这套真实字段，否则
     * 会像 #223 首版那样「测试通过、真机不生效」（当时用 `setOf(PluginSongField.LYRICS)`，
     * 而生产环境永远不会出现该组合）。
     */
    private fun patched(
        rows: List<PluginLyricLine>,
        st: LyricProducerState,
        lyricFields: Set<PluginLyricField> = setOf(PluginLyricField.TEXT, PluginLyricField.WORDS),
        songFields: Set<PluginSongField> = emptySet()
    ) = PatchedSong(
        sessionKey = PluginSongBridge.sessionKey(st),
        song = PluginSong(lyrics = rows),
        changedSongFields = songFields,
        changedLyricFields = lyricFields
    )

    /** AMLL TTML 形态：x-bg 和声行嵌在主行窗口内 → 与主行共享窗口 ≥1s → 并发行。 */
    @Test
    fun harmonyRowNestedInMainLineBecomesDuetLine() {
        val st = state(positionMs = 4_500L)
        val rows = listOf(
            row(0L, 10_000L, "main line", "LEAD"),
            row(
                4_000L, 6_000L, "harmony", "BG",
                words = listOf(PluginWord(begin = 4_000L, end = 5_000L, duration = 1_000L, text = "har"))
            ),
            row(10_000L, 14_000L, "next line", "LEAD")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        // 和声走独立辅助文字行,不占用对唱并发行槽位。
        assertNull(out.duetLine)
        val harmony = out.harmonyLines.single()
        assertEquals("harmony", harmony.text)
        assertEquals(4_000L, harmony.lineStartMs)
        assertEquals(6_000L, harmony.lineEndMs)
        assertEquals(1, harmony.words.size)
        assertEquals(true, harmony.harmony)
    }

    /**
     * 不同演唱者的对唱行(时间窗重叠、非 BG 角色)不带和声标记:渲染侧保持主行同款并排——
     * 和声与对唱的分野是行角色,不是文本是否相同(重合文本的对唱不得被降级成辅助行)。
     * 并发行钉在自己的窗口上(owner 2026-10-08):窗口开始前不在场(不再预加入),开唱后
     * 在场且不带和声标记。
     */
    @Test
    fun overlappingLeadRowStaysConcurrentWithoutHarmonyFlag() {
        val rows = listOf(
            row(0L, 10_000L, "main line", "LEAD"),
            row(4_000L, 6_000L, "second singer", "LEAD")
        )
        // 第二声部的窗口还没开始:并发行不在场(两行的内容各由本声部的窗口决定)。
        val before = state(positionMs = 3_000L)
        assertNull(PluginSongBridge.enrichState(before, patched(rows, before)).duetLine)

        val st = state(positionMs = 4_500L)
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        val duet = out.duetLine
        assertEquals("second singer", duet?.text)
        assertEquals(false, duet?.harmony)
    }

    /** 普通顺序行表（首尾相接）不产生并发行——与生产者侧同一判定，不误报相邻行。 */
    @Test
    fun sequentialPluginRowsProduceNoDuetLine() {
        val st = state(positionMs = 4_500L)
        val rows = listOf(
            row(0L, 5_000L, "first", "LEAD"),
            row(5_000L, 10_000L, "second", "LEAD")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertNull(out.duetLine)
    }

    /** 共享窗口短于 1s 不算并发（避免行尾一瞬间闪出双行段）。 */
    @Test
    fun shortOverlapIsNotADuetLine() {
        val st = state(positionMs = 9_500L)
        val rows = listOf(
            row(0L, 10_000L, "main", "LEAD"),
            row(9_500L, 12_000L, "tail", "LEAD")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertNull(out.duetLine)
    }

    /** 插件替换歌词且最终行表无重叠时，清掉生产者留下的陈旧候选（避免与替换后的行表不一致）。 */
    @Test
    fun replacingLyricsWithoutOverlapClearsStaleCandidate() {
        val st = state(positionMs = 4_500L).copy(
            duetLine = LyricDuetLine(text = "stale", lineStartMs = 1_000L, lineEndMs = 2_000L)
        )
        val rows = listOf(
            row(0L, 10_000L, "main", "LEAD"),
            row(10_000L, 20_000L, "next", "LEAD")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertNull(out.duetLine)
    }

    /** 未声明 LYRICS 的插件结果（如只改翻译）不动生产者的并发行候选。 */
    @Test
    fun nonLyricsPluginResultKeepsProducerCandidate() {
        val st = state(positionMs = 4_500L).copy(
            duetLine = LyricDuetLine(text = "producer duet", lineStartMs = 1_000L, lineEndMs = 9_000L)
        )
        val rows = listOf(row(0L, 10_000L, "main", "LEAD"))
        val out = PluginSongBridge.enrichState(st, patched(rows, st, setOf(PluginLyricField.TRANSLATION)))
        assertEquals("producer duet", out.duetLine?.text)
    }

    /**
     * 位置落在插件行表的**间隙**里时（实测：生产者行 170.2–190.8s、插件 TTML 该句只有
     * 170.5–175.7s，其后到 190.6s 是空白段，状态位置 184.8s）仍按**行身份**认行，
     * 并挂上同句和声行——与 HyperLyric 的呈现边界模型一致。
     */
    @Test
    fun gapPositionResolvesLineAndHarmonyByIdentity() {
        val st = state(positionMs = 184_800L).copy(line = "人间百相 总让我神往", words = null)
        val rows = listOf(
            row(170_500L, 175_700L, "人间百相总让我神往", "LEAD",
                words = listOf(PluginWord(begin = 170_500L, end = 172_000L, duration = 1_500L, text = "人间"))),
            row(170_500L, 175_700L, "(人间百相回声)", "BG"),
            row(190_600L, 197_200L, "唤长风燃云苍", "LEAD")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        // 文本归一化后命中同一句 → 内容按插件行回填（含词表，位置间隙不再整段跳过）
        assertEquals("人间百相总让我神往", out.line)
        assertEquals(1, out.words?.size)
        // 同句和声行挂到活动行的辅助文字车道（不要求位置落在和声自己的窗口内）
        assertNull(out.duetLine)
        val harmony = out.harmonyLines.single()
        assertEquals("(人间百相回声)", harmony.text)
        assertEquals(170_500L, harmony.lineStartMs)
        assertEquals(175_700L, harmony.lineEndMs)
        assertEquals(true, harmony.harmony)
    }

    /** 别的句子的和声行不会被挂到当前活动行上（按行身份配对，不是见到 BG 就拿）。 */
    @Test
    fun harmonyRowOfAnotherLineIsNotAttached() {
        val st = state(positionMs = 1_000L).copy(line = "第一句")
        val rows = listOf(
            row(0L, 5_000L, "第一句", "LEAD"),
            row(5_000L, 10_000L, "第二句", "LEAD"),
            row(5_000L, 10_000L, "(第二句)", "BG")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertNull(out.duetLine)
    }

    /**
     * 和声行不被晋级成主行（owner 2026-10-07）：主行窗口比插件行粗（实测同一句生产者
     * 20.6s vs 插件 5.2s），换行间隙里只有和声行覆盖位置——此时主行必须保持生产者那一句
     * （按文本回退找同句 LEAD 行），不能取和声行的文本（那正是「第二行的歌词还没唱完就
     * 换到第一行」）。真机形态：《乐鸣东方》主行 86.7–89.7 + 和声 88.6–90.5，位置 89.7 落
     * 在两句之间的间隙里；和声行故意排在行表最前，钉住「不按行表顺序认主行」。
     */
    @Test
    fun harmonyRowNeverBecomesTheMainLineDuringGap() {
        val st = state(positionMs = 89_700L).copy(line = "少年狂")
        val rows = listOf(
            row(88_600L, 90_500L, "(少年狂)", "BG"),
            row(86_700L, 89_700L, "少年狂", "LEAD"),
            row(90_400L, 97_400L, "唤炽心无双千秋同所向", "LEAD")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("少年狂", out.line)
        // 同文 echo 不再作为并发行重复上屏(去括号/空白后与主行同句)。
        assertNull(out.duetLine)
    }

    @Test
    fun sameTextBackgroundEchoIsNotShownAsDuet() {
        val st = state(positionMs = 5_000L).copy(line = "少年狂")
        val rows = listOf(
            row(0L, 10_000L, "少年狂", "LEAD"),
            row(0L, 10_000L, "(少年狂)", "BG")
        )
        assertNull(PluginSongBridge.enrichState(st, patched(rows, st)).duetLine)
    }

    @Test
    fun realConcurrentVoiceWinsOverBackgroundEcho() {
        val st = state(positionMs = 5_000L).copy(line = "主唱")
        val rows = listOf(
            row(0L, 10_000L, "主唱", "LEAD", agent = "v1"),
            row(0L, 10_000L, "(和声回声)", "BG", agent = "v1"),
            row(4_000L, 9_000L, "第二声部", "LEAD", agent = "v2")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("主唱", out.line)
        assertEquals("第二声部", out.duetLine?.text)
        assertEquals(false, out.duetLine?.harmony)
        // 真并发对唱与和声辅助行可以同一拍并存,互不抢占槽位。
        assertEquals("(和声回声)", out.harmonyLines.single().text)
    }

    /**
     * **另一声部的行**恒在并发行车道,不因生产者行表与插件行窗错位而接管主行(owner
     * 2026-10-08 真机「第二行没唱完就换到第一行」的根因 + 同日「每行钉在一个声部上」的
     * 决定)。《乐鸣东方》对唱段的真实形态(生产者行表与 AMLL TTML 行窗逐值取自真机 /
     * 曲库,两行都没有 `ttm:agent` → 宿主自动分配默认两个声部):
     *
     * - 生产者(Lyricon/网易云)：`哈啊 金石击起辉光` 152.130–155.980s（idx=52）
     * - 插件 v1 `乐鸣东方` 147.444–154.300s、v2 `哈啊 流水破开寒霜` 148.651–151.783s、
     *   v2 `哈啊 金石击起辉光` 152.223–155.802s
     *
     * 位置 152.150s 落在 v1 长行内、却在 v2 本句开唱前 73ms:钉槽位后主行恒为槽位 0
     * (第一声部)的当前行 `乐鸣东方`,生产者当前句(v2 那一句)落在并发行车道上——而 v2
     * 本句还没开唱,并发行此刻仍是 v2 上一句(两句之间 440ms 的小停顿不塌行),152.223s
     * 起才换到 `哈啊 金石击起辉光`。无论哪种,两行的内容都不再互换。
     */
    @Test
    fun otherVoiceLineIsPinnedToTheDuetLaneOnWindowSkew() {
        val rows = listOf(
            row(147_444L, 154_300L, "乐鸣东方", "LEAD"),
            row(148_651L, 151_783L, "哈啊 流水破开寒霜", "LEAD"),
            row(152_223L, 155_802L, "哈啊 金石击起辉光", "LEAD")
        )
        val st = state(positionMs = 152_150L).copy(line = "哈啊 金石击起辉光")
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("乐鸣东方", out.line)
        assertEquals("哈啊 流水破开寒霜", out.duetLine?.text)
        assertEquals(false, out.duetLine?.harmony)

        // 第二声部下一句开唱:并发行换到新句,主行仍是槽位 0 的 `乐鸣东方`。
        val next = state(positionMs = 152_400L).copy(line = "哈啊 金石击起辉光")
        val nextOut = PluginSongBridge.enrichState(next, patched(rows, next))
        assertEquals("乐鸣东方", nextOut.line)
        assertEquals("哈啊 金石击起辉光", nextOut.duetLine?.text)
    }

    @Test
    fun pinnedMainRow_takesPluginWindow_notProducerWindow() {
        // 并发段主行被钉在另一声部的长行上;生产者下发的行窗属于它自己的当前句(另一声部)。
        // 主行没有逐词窗口时按行窗扫光,继续用生产者窗口会让整段并发停在 0
        // (真机「并发的时候可能卡住不动」)。
        val rows = listOf(
            row(147_444L, 154_300L, "乐鸣东方", "LEAD"),
            row(148_651L, 151_783L, "哈啊 流水破开寒霜", "LEAD"),
            row(152_223L, 155_802L, "哈啊 金石击起辉光", "LEAD")
        )
        val st = state(positionMs = 150_000L).copy(
            line = "哈啊 金石击起辉光",
            lineStartMs = 152_130L,
            lineEndMs = 155_980L
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("乐鸣东方", out.line)
        assertEquals(147_444L, out.lineStartMs)
        assertEquals(154_300L, out.lineEndMs)
        assertEquals("哈啊 流水破开寒霜", out.duetLine?.text)
    }

    @Test
    fun interjectionOnlyDifference_keepsProducerWordingInDuet() {
        // 真机:生产者 `咚咚 流水破开寒霜`,TTML `哈啊 流水破开寒霜`。逐字比失配,
        // 并发行取到 TTML 的措辞,生产者的 `咚咚…` 整句不出现(owner「这句被吞」)。
        val rows = listOf(
            row(147_444L, 154_300L, "乐鸣东方", "LEAD"),
            row(148_651L, 151_783L, "哈啊 流水破开寒霜", "LEAD"),
            row(152_223L, 155_802L, "哈啊 金石击起辉光", "LEAD")
        )
        val st = state(positionMs = 150_000L).copy(
            line = "咚咚 流水破开寒霜",
            lineStartMs = 149_160L,
            lineEndMs = 152_130L
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("乐鸣东方", out.line)
        assertEquals("咚咚 流水破开寒霜", out.duetLine?.text)
        // 词表字形仍是 TTML 的 `哈啊…`,与替换后的文本不符 → 这一行走行级扫光。
        assertEquals(true, out.duetLine?.words?.isEmpty())
    }

    @Test
    fun interjectionOnlyDifference_keepsProducerTextOnMain() {
        // 单声部表:生产者措辞保留,行窗取插件行,词表不被覆盖。
        val rows = listOf(
            row(148_651L, 151_783L, "哈啊 流水破开寒霜", "LEAD"),
            row(152_223L, 155_802L, "哈啊 金石击起辉光", "LEAD")
        )
        val st = state(positionMs = 150_000L).copy(
            line = "咚咚 流水破开寒霜",
            lineStartMs = 149_160L,
            lineEndMs = 152_130L
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("咚咚 流水破开寒霜", out.line)
        assertEquals(148_651L, out.lineStartMs)
        assertEquals(151_783L, out.lineEndMs)
    }

    /**
     * **位置落在行间缝隙** + **只有第二声部在场** 的组合（owner 2026-10-09「退出并发的时候
     * 歌词排序有问题」的第二种形态）：缝隙里按位置取不到行，行身份就成了唯一的认行手段；
     * 候选集若还收窄在槽位 0 上，主行就冻在第一声部那一行。
     *
     * 真机形态：《乐鸣东方》v1 `乐鸣东方` 147.444–154.300 唱完后，v1 下一句 `万籁添情长…`
     * 要等到 155.802，而 v2 `咚咚 金石击起辉光` 152.223–155.802 仍在唱；位置 154.500 落在
     * v1 两行之间的 502ms 缝隙里，音频正在唱 v2 那一句。
     */
    @Test
    fun mainLineFollowsTheAudioWhenThePositionFallsInAGap() {
        val rows = listOf(
            row(147_444L, 154_300L, "乐鸣东方", "LEAD"),
            row(152_223L, 155_802L, "咚咚 金石击起辉光", "LEAD")
        )
        // 154.500:v1 那一行已结束(154.300)、v1 下一句未到 → 位置在缝隙里,第一声部不在场。
        val st = state(positionMs = 154_500L).copy(line = "咚咚 金石击起辉光")
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("咚咚 金石击起辉光", out.line)
    }

    /**
     * 生产者与插件对同一个字用了**不同字形**时仍按行身份认行：《乐鸣东方》生产者侧是
     * `归巣为依`（巣 U+5DE3，旧字形），曲库 TTML 是 `归巢为依`（巢 U+5DE2，规范字形），
     * 其余码位全同。两侧来源不同（LRC 手抄 vs 曲库编排）时这类差异是常态。
     *
     * Kotlin/Java 的字符串相等走 Unicode 码位、**不做兼容等价**，所以这个差异真的会让
     * [activeRowByText] 落空。位置落在行间小停顿时（这里是 120.557→121.000 的 443ms）
     * 按位置取也取不到行，主行就只能保持生产者那一句——字形差异因此直接变成「认不出
     * 正在唱的是哪一句」。本用例钉住归一化后仍能命中。
     */
    @Test
    fun variantCharacterInTheProducerLineStillMatchesTheRow() {
        val rows = listOf(
            row(104_547L, 108_999L, "乐鸣东方", "LEAD"),
            row(105_686L, 120_557L, "天地为引 归巢为依", "LEAD"),
            row(121_000L, 125_000L, "我随雨唤醒庙堂", "LEAD")
        )
        // 生产者用旧字形 巣(U+5DE3)，插件行用规范字形 巢(U+5DE2)；位置落在两句之间的停顿里。
        val st = state(positionMs = 120_600L).copy(line = "天地为引 归巣为依")
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("天地为引 归巢为依", out.line)
    }

    /**
     * 同一句在行表里出现多次（副歌重复）时，行身份匹配取**覆盖位置**的那一次，
     * 而不是行表里第一次出现的那一次——否则主行的词级时间轴会跳回第一段副歌的。
     */
    @Test
    fun repeatedLineMatchesTheOccurrenceCoveringThePosition() {
        val st = state(positionMs = 200_000L).copy(line = "少年狂")
        val first = listOf(PluginWord(begin = 20_000L, end = 25_000L, duration = 5_000L, text = "早"))
        val second = listOf(PluginWord(begin = 199_000L, end = 201_000L, duration = 2_000L, text = "晚"))
        val rows = listOf(
            row(20_000L, 30_000L, "少年狂", "LEAD", words = first),
            row(60_000L, 70_000L, "别的句子", "LEAD"),
            row(199_000L, 205_000L, "少年狂", "LEAD", words = second),
            row(205_000L, 210_000L, "再一句", "LEAD")
        )
        val out = PluginSongBridge.enrichState(st, patched(rows, st))
        assertEquals("少年狂", out.line)
        assertEquals(199_000L, out.words?.firstOrNull()?.startMs ?: -1L)
    }
}
