package com.eza.hyperglow.aod

import com.eza.hyperglow.customization.CompiledCustomization
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.TransitionPreset
import com.eza.hyperglow.producer.LyricDuetLine
import com.eza.hyperglow.producer.LyricKind
import com.eza.hyperglow.producer.LyricLayoutGroup
import com.eza.hyperglow.producer.LyricProducerState
import com.eza.hyperglow.producer.LyricRuby
import com.eza.hyperglow.producer.LyricWord
import com.eza.hyperglow.producer.ProducerRenderModes
import com.eza.hyperglow.producer.withInlineHarmony
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [projectToDisplay] 单测：Phase 1 纯函数映射层的测试基线。
 *
 * 覆盖原 `AodProjectionEngine.project()` 的全部映射分支，按 [LyricKind] 维度组织：
 * - NONE / UNSYNCED → "🎶"、空罗马音/翻译、transition="None"(NONE)
 * - LINE / SYLLABLE → 活动行原文、per-word、lineLevelSync 语义
 * - 位置投影、渲染模式透传、保活、trackGeneration/wakeSignal 同构性
 *
 * 不依赖 Android 框架（`prefs`/`compiled` 直接构造），可纯 JVM 运行。
 */
class AodStateProjectorTest {

    private val prefs = AodRenderConfig(
        aodEnabled = true,
        alignment = "center",
        secondaryMode = "Translation",
        weight = "Bold",
        textSize = "large",
        textSizeCustom = 140,
        fontFamily = "spotify",
        animation = "Minimal",
        glow = "On",
        keepAwake = true,
        keepAwakeUnsynced = false,
        keepAwakeDurationMs = -1L,
        experimentalPositionFollowing = true,
        burnInPattern = "four_corner",
        burnInIntervalMs = 60_000L,
        metadataVisible = "show",
        metadataAnchor = "bottom"
    )

    private val compiled: CompiledCustomization = CompiledCustomization(
        version = 1,
        revision = 1L,
        hash = "h",
        sourceId = "src",
        linkSurfaces = false,
        profiles = linkedMapOf(
            SceneCompiler.SURFACE_LOCKSCREEN to aodProfile(enabled = false, metadataVisible = false),
            SceneCompiler.SURFACE_AOD to aodProfile(enabled = true, metadataVisible = true)
        )
    )

    private fun aodProfile(
        enabled: Boolean = true,
        metadataVisible: Boolean = true
    ) = CompiledSurfaceProfile(
        surface = SceneCompiler.SURFACE_AOD,
        enabled = enabled,
        anchor = "below_stock_clock",
        widthFraction = 0.9f,
        maxHeightFraction = 0.5f,
        verticalBias = 0.5f,
        collisionPolicy = "avoid",
        widgets = emptyList(),
        transition = TransitionPreset(),
        alignment = "auto",
        secondaryMode = "Main only",
        metadataVisible = metadataVisible,
        metadataAnchor = "top",
        weight = "Medium",
        textSize = "normal",
        textSizeCustom = 100,
        fontFamily = "spotify",
        animation = "Gradient",
        glow = "Off",
        lineSyncFillMode = "Top to bottom",
        overflow = "Wrap",
        adaptiveSectioning = true,
        palette = emptyMap()
    )

    private fun renderModes() = ProducerRenderModes(
        weight = "Bold",
        textSize = "large",
        textSizeCustom = 140,
        secondary = "Translation",
        animation = "Minimal",
        glow = "On",
        lineSyncFill = "Top to bottom",
        overflow = "Wrap",
        transition = "Crossfade",
        font = "spotify"
    )

    private fun state(
        lyricKind: LyricKind = LyricKind.SYLLABLE,
        line: String = "",
        romanizedLine: String = "",
        translatedLine: String = "",
        lineIndex: Int = -1,
        words: List<LyricWord>? = null,
        translationWords: List<LyricWord> = emptyList(),
        alignedRight: Boolean = false,
        lineStartMs: Long = 0L,
        lineEndMs: Long = 0L,
        ruby: List<LyricRuby> = emptyList(),
        layoutGroups: List<LyricLayoutGroup> = emptyList(),
        hasTimedLyrics: Boolean = true,
        nextLineStartMs: Long? = null,
        nextLine: String = "",
        nextLineRomanized: String = "",
        nextLineTranslated: String = "",
        language: String = "",
        positionMs: Long = 0L,
        durationMs: Long = 180_000L,
        sampledAtElapsedMs: Long = 0L,
        speed: Float = 1f,
        playing: Boolean = true,
        status: String = "ready",
        producerId: String = "spicy-prod",
        generation: Int = 1,
        trackUri: String = "spotify:track:abc",
        title: String = "Title",
        artist: String = "Artist",
        album: String = ""
    ) = LyricProducerState(
        producerId = producerId,
        generation = generation,
        sequence = 1L,
        status = status,
        trackUri = trackUri,
        title = title,
        artist = artist,
        album = album,
        imageId = "",
        line = line,
        romanizedLine = romanizedLine,
        translatedLine = translatedLine,
        lineIndex = lineIndex,
        positionMs = positionMs,
        durationMs = durationMs,
        sampledAtElapsedMs = sampledAtElapsedMs,
        speed = speed,
        playing = playing,
        receivedAtElapsedMs = sampledAtElapsedMs,
        words = words,
        translationWords = translationWords,
        renderModes = renderModes(),
        lyricKind = lyricKind,
        alignedRight = alignedRight,
        lineStartMs = lineStartMs,
        lineEndMs = lineEndMs,
        ruby = ruby,
        layoutGroups = layoutGroups,
        hasTimedLyrics = hasTimedLyrics,
        nextLineStartMs = nextLineStartMs,
        nextLine = nextLine,
        nextLineRomanized = nextLineRomanized,
        nextLineTranslated = nextLineTranslated,
        language = language
    )

    private fun project(
        state: LyricProducerState,
        now: Long = 0L,
        compiled: CompiledCustomization? = this.compiled,
        noLyrics: Boolean = state.lyricKind == LyricKind.NONE,
        tailEligible: Boolean = false
    ): AodDisplayState =
        projectToDisplay(
            state = state,
            now = now,
            prefs = prefs,
            compiled = compiled,
            metadataIntroPolicy = SongMetadataIntroPolicy(),
            powerSessionPolicy = AodPowerSessionPolicy(),
            userId = 0,
            noLyrics = noLyrics,
            tailEligible = tailEligible
        )

    @Test
    fun tailEligibleIsForwardedToDisplayState() {
        // 投影层只透传尾奏上下文;延迟到点与三态解释在渲染映射层(见 LyricCanvasMapper)。
        val s = state(line = "last", lineIndex = 0, lineStartMs = 0L, lineEndMs = 5_000L)
        assertTrue(project(s, tailEligible = true).tailEligible)
        assertFalse(project(s, tailEligible = false).tailEligible)
    }

    // --- 插件逐字翻译词表(translationWords,翻译辅助行按真实词窗点亮)---

    @Test
    fun pluginTranslationWordsAreForwardedForActiveLine() {
        val s = state(
            line = "I love you",
            translatedLine = "我爱你",
            lineIndex = 0,
            lineStartMs = 0L,
            lineEndMs = 2_000L,
            words = listOf(LyricWord("I love you", "", 0L, 2_000L, true)),
            translationWords = listOf(
                LyricWord("我", "", 0L, 600L, true),
                LyricWord(" 爱", "", 600L, 1_200L, true),
                LyricWord(" 你", "", 1_200L, 2_000L, true)
            )
        )
        val out = project(s)

        assertEquals(3, out.translationWords.size)
        assertEquals(listOf("我", " 爱", " 你"), out.translationWords.map { it.text })
        assertEquals(600L, out.translationWords[1].startMs)
        assertEquals(2_000L, out.translationWords[2].endMs)
    }

    /** 无活动行(空档占位符)时不携带逐字翻译词表——与 words 同一门控。 */
    @Test
    fun pluginTranslationWordsAreDroppedWithoutActiveLine() {
        val s = state(
            line = "",
            translatedLine = "我爱你",
            lineIndex = -1,
            translationWords = listOf(LyricWord("我", "", 0L, 600L, true))
        )
        val out = project(s)

        assertTrue(out.translationWords.isEmpty())
    }

    // --- 语言不一致的日语假名注音(上游 8422d78)---

    @Test
    fun chineseLineWithKanaRubyDropsRubyAndRomanization() {
        val s = state(
            line = "晴天",
            lineIndex = 0,
            words = listOf(LyricWord("晴天", "せいてん", 0L, 2_000L, false)),
            ruby = listOf(LyricRuby(0, 1, "せい")),
            language = "zh",
            romanizedLine = "seiten"
        )
        val out = project(s)

        assertEquals("晴天", out.original)
        assertEquals("", out.romanized)
        assertTrue(out.ruby.isEmpty())
        assertTrue(out.words.all { it.romanized.isEmpty() })
    }

    @Test
    fun japaneseLineKeepsKanaRuby() {
        val s = state(
            line = "晴天",
            lineIndex = 0,
            words = listOf(LyricWord("晴天", "せいてん", 0L, 2_000L, false)),
            ruby = listOf(LyricRuby(0, 1, "せい")),
            language = "ja",
            romanizedLine = "seiten"
        )
        val out = project(s)

        assertEquals("晴天", out.original)
        assertEquals("seiten", out.romanized)
        assertTrue(out.ruby.isNotEmpty())
        assertTrue(out.words.all { it.romanized.isNotEmpty() })
    }

    @Test
    fun chineseLineWithPinyinRubyKeepsRuby() {
        val s = state(
            line = "晴天",
            lineIndex = 0,
            ruby = listOf(LyricRuby(0, 1, "qíng")),
            language = "zh-Hant"
        )
        val out = project(s)

        assertTrue(out.ruby.isNotEmpty())
    }

    @Test
    fun languageInconsistentKanaRubyNormalizesLanguageTags() {
        assertTrue(hasLanguageInconsistentKanaRuby("zh", listOf("せい")))
        assertTrue(hasLanguageInconsistentKanaRuby("zh-Hant", listOf("カナ")))
        assertTrue(hasLanguageInconsistentKanaRuby("zh_CN", listOf("ﾃｽﾄ")))
        assertFalse(hasLanguageInconsistentKanaRuby("zh", listOf("qíng")))
        assertFalse(hasLanguageInconsistentKanaRuby("ja", listOf("せい")))
        assertFalse(hasLanguageInconsistentKanaRuby("", listOf("せい")))
        assertFalse(hasLanguageInconsistentKanaRuby("zh", emptyList()))
    }

    // --- lyricKind = NONE ---

    @Test
    fun noneKind_rendersMusicalNoteAndForcesNoneTransition() {
        val s = state(
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false,
            line = "",
            lineIndex = -1,
            title = "",
            artist = ""
        )
        val out = project(s)
        assertEquals("🎶", out.original)
        assertEquals("", out.romanized)
        assertEquals("", out.translated)
        assertEquals("None", out.transitionMode)
        assertFalse(out.lineLevelSync)
        assertTrue(out.words.isEmpty())
        // 真无歌词:lyricKind==NONE 直接下发 noLyrics=true,渲染面据此走三态门控。
        assertTrue(out.noLyrics)
        assertFalse(out.pureMusic)
    }

    @Test
    fun noneKind_explicitNoLyricsParameterFlowsToDisplayState() {
        // 参数可显式注入(引擎按 effectiveState 传入):即便状态行是 LINE,也按入参下发。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "marker",
            lineIndex = 0,
            lineStartMs = 0L,
            lineEndMs = 1_000L
        )
        assertTrue(project(s, noLyrics = true).noLyrics)
        assertFalse(project(s, noLyrics = false).noLyrics)
    }

    // --- lyricKind = UNSYNCED ---

    @Test
    fun unsyncedKind_rendersMusicalNoteButKeepsTransitionFromProfile() {
        val s = state(
            lyricKind = LyricKind.UNSYNCED,
            hasTimedLyrics = false,
            line = "untimed one-liner",
            lineIndex = -1,
            title = "",
            artist = ""
        )
        val out = project(s)
        assertEquals("🎶", out.original)
        // UNSYNCED 不像 NONE 那样强制 "None"：取 profile.lineTransition 的解析值
        // （默认 "Auto" → "Fade up"）。renderModes 的 "Crossfade" 只在 compiled 缺失时才是答案。
        assertEquals("Fade up", out.transitionMode)
        assertFalse(out.lineLevelSync)
        // compiled 缺失时回落到 renderModes 的原值，确认兜底路径仍通。
        assertEquals("Crossfade", project(s, compiled = null).transitionMode)
    }

    // --- lyricKind = LINE (活动行无 words) ---

    @Test
    fun lineKind_withActiveLine_showsMetadataInsteadOfLineText() {
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "hello world",
            romanizedLine = "roma",
            translatedLine = "tr",
            lineIndex = 0,
            words = null,
            lineStartMs = 1_000L,
            lineEndMs = 3_000L,
            alignedRight = true
        )
        val out = project(s)
        // 有活动歌词行时优先显示歌词,而非歌名
        assertEquals("hello world", out.original)
        assertEquals("roma", out.romanized)
        assertEquals("tr", out.translated)
        // LINE 有活动行 → 保持行级同步(整行扫光)；无真实词级数据时不合成，words 为空
        assertTrue(out.lineLevelSync)
        assertEquals(1_000L, out.lineStartMs)
        assertEquals(3_000L, out.lineEndMs)
        assertTrue(out.alignedRight)
        assertTrue(out.words.isEmpty())
        // 纯音乐标记行是 LINE:不得被误判为真无歌词。
        assertFalse(out.noLyrics)
    }

    // --- lyricKind = SYLLABLE (活动行有 words) ---

    @Test
    fun syllableKind_withActiveLine_showsMetadataInsteadOfSyllables() {
        val words = listOf(
            LyricWord("he", "", 1_000L, 1_500L, false),
            LyricWord("llo", "", 1_500L, 2_000L, true)
        )
        val s = state(
            lyricKind = LyricKind.SYLLABLE,
            line = "hello",
            lineIndex = 0,
            words = words,
            lineStartMs = 1_000L,
            lineEndMs = 2_000L
        )
        val out = project(s)
        // 有活动歌词行时显示歌词;words 透传供"当前词微光"叠加,行级同步保持水平扫光
        assertEquals("hello", out.original)
        assertTrue(out.lineLevelSync) // 行级同步(整行水平扫光)
        assertEquals(2, out.words.size)
    }

    @Test
    fun syllableKind_withActiveLineButNoWords_lineLevelSyncEnabled() {
        // SYLLABLE 且无 words → 行级同步开启,但 words 为空
        val s = state(
            lyricKind = LyricKind.SYLLABLE,
            line = "hello",
            lineIndex = 0,
            words = null,
            lineStartMs = 1_000L,
            lineEndMs = 2_000L
        )
        val out = project(s)
        assertTrue(out.lineLevelSync)
        assertTrue(out.words.isEmpty())
    }

    // --- 位置投影 ---

    @Test
    fun positionIsForwardProjectedWhenPlaying() {
        val s = state(
            positionMs = 10_000L,
            sampledAtElapsedMs = 1_000L,
            speed = 2f,
            playing = true,
            lineIndex = -1,
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false
        )
        val out = project(s, now = 1_500L) // 0.5s * 2x = 1000ms 外推
        assertEquals(11_000L, out.positionMs)
        assertEquals(1_500L, out.sampledAtElapsedMs)
    }

    @Test
    fun positionIsClampedToDuration() {
        val s = state(
            positionMs = 179_000L,
            sampledAtElapsedMs = 0L,
            speed = 1f,
            playing = true,
            durationMs = 180_000L,
            lineIndex = -1,
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false
        )
        val out = project(s, now = 5_000L) // 179000 + 5000 = 184000 → clamp 180000
        assertEquals(180_000L, out.positionMs)
    }

    @Test
    fun extrapolationCrossingSongEnd_holdsActiveLineWhilePositionUnreliable() {
        // 息屏时网易云停写位置；外推越过歌曲结尾 → 位置不可信，但不能清空活动行（旧行为
        // 会让屏幕直接变 🎶/消失）。保持最后选中的行，等真实位置回来再按新位置选行。
        val s = state(
            positionMs = 179_000L,
            sampledAtElapsedMs = 0L,
            speed = 1f,
            playing = true,
            durationMs = 180_000L,
            lineIndex = 3,
            line = "stale last line",
            hasTimedLyrics = true,
            title = "",
            artist = ""
        )
        val out = project(s, now = 5_000L) // 179000 + 5000 = 184000 → 越界

        assertEquals("stale last line", out.original)
        assertEquals(180_000L, out.positionMs)
    }

    @Test
    fun extrapolationWithinBounds_keepsActiveLine() {
        // 正常息屏匀速播放：外推仍在歌曲内 → 活动行保留。
        val s = state(
            positionMs = 10_000L,
            sampledAtElapsedMs = 1_000L,
            speed = 1f,
            playing = true,
            durationMs = 180_000L,
            lineIndex = 2,
            line = "current line",
            lineStartMs = 9_000L,
            lineEndMs = 12_000L,
            hasTimedLyrics = true
        )
        val out = project(s, now = 2_000L)

        assertEquals("current line", out.original)
        assertEquals(9_000L, out.lineStartMs)
        assertEquals(12_000L, out.lineEndMs)
    }

    @Test
    fun positionHoldsWhenNotPlaying() {
        val s = state(
            positionMs = 42_000L,
            sampledAtElapsedMs = 0L,
            speed = 1f,
            playing = false,
            lineIndex = -1,
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false
        )
        val out = project(s, now = 10_000L)
        assertEquals(42_000L, out.positionMs)
    }

    // --- 渲染模式：编译后的 AOD profile 优先，producer renderModes 兜底 ---

    @Test
    fun compiledAodProfileOverridesProducerRenderModes() {
        // 渲染模式以编译后的 AOD profile 为准（预览读的就是这份 profile，两侧同源才谈得上
        // 所见即所得）；state.renderModes 降级为兜底。修复前这里只读 renderModes。
        val s = state(lyricKind = LyricKind.LINE, line = "x", lineIndex = 0, lineStartMs = 1, lineEndMs = 2)
        val out = project(s)
        val profile = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals(profile.weight, out.weight)
        assertEquals(profile.textSize, out.textSizeMode)
        assertEquals(profile.textSizeCustom, out.textSizeCustom)
        assertEquals(profile.secondaryMode, out.secondaryMode)
        assertEquals(profile.animation, out.animationMode)
        assertEquals(profile.glow, out.glowMode)
        assertEquals(profile.lineSyncFillMode, out.lineSyncFillMode)
        assertEquals(profile.overflow, out.overflowMode)
        assertEquals(profile.fontFamily, out.fontFamily)
        // 换行动画：profile.lineTransition 为 "Auto" 时退默认 "Fade up"，
        // 与 producer 侧 LyriconRenderModeMapping.toProducerRenderModes 同一归一。
        assertEquals("Fade up", out.transitionMode)
    }

    @Test
    fun betterLyricsFromProfileSurvivesProducerThatDoesNotRefillRenderModes() {
        // 「BetterLyrics 预览看得到、实机没有」的回归门：非 Lyricon 源的 renderModes 是硬编码
        // 默认值（此处模拟 "Karaoke fill"——normalizeAodAnimation 会把它退回 Gradient），
        // 而用户把逐字动画设成了 BetterLyrics。修复前 animationMode 恒为 Gradient。
        val betterLyrics = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)
            .copy(animation = "BetterLyrics", glow = "On")
        val compiledWithBetterLyrics = compiled.copy(
            profiles = compiled.profiles + (SceneCompiler.SURFACE_AOD to betterLyrics)
        )
        val s = state(
            lyricKind = LyricKind.SYLLABLE,
            line = "晴天",
            lineIndex = 0,
            words = listOf(LyricWord("晴天", "せいてん", 0L, 2_000L, false)),
            lineStartMs = 1,
            lineEndMs = 2
        ).copy(renderModes = renderModes().copy(animation = "Karaoke fill"))
        val out = project(s, compiled = compiledWithBetterLyrics)
        assertEquals("BetterLyrics", out.animationMode)
        assertEquals("On", out.glowMode)
    }

    @Test
    fun producerRenderModesRemainTheFallbackWhenCompiledProfileMissing() {
        // compiled 缺失（降级 / 旧文档）时仍回落 renderModes，行为与改前一致。
        val s = state(lyricKind = LyricKind.LINE, line = "x", lineIndex = 0, lineStartMs = 1, lineEndMs = 2)
        val out = project(s, compiled = null)
        val modes = renderModes()
        assertEquals(modes.weight, out.weight)
        assertEquals(modes.textSize, out.textSizeMode)
        assertEquals(modes.animation, out.animationMode)
        assertEquals(modes.glow, out.glowMode)
        assertEquals(modes.transition, out.transitionMode)
    }

    @Test
    fun aodEnabledFromCompiledProfileOverridesPrefs() {
        val s = state(lyricKind = LyricKind.LINE, line = "x", lineIndex = 0, lineStartMs = 1, lineEndMs = 2)
        val out = project(s)
        assertTrue(out.aodEnabled) // compiled AOD profile enabled=true 覆盖
        assertFalse(out.lockscreenEnabled) // compiled lockscreen enabled=false
    }

    @Test
    fun metadataVisibleFromCompiledProfileOverridesPrefs() {
        val s = state(lyricKind = LyricKind.NONE, hasTimedLyrics = false, line = "", lineIndex = -1)
        val out = project(s)
        assertTrue(out.metadataVisible) // compiled AOD metadataVisible=true
    }

    // --- trackGeneration / wakeSignal 同构性 ---

    @Test
    fun trackGenerationMatchesEngineSpicyVersionSemantics() {
        val s = state(producerId = "p", generation = 7, trackUri = "spotify:track:z")
        val expected = ("p\u00007\u0000spotify:track:z").hashCode().toLong() and Long.MAX_VALUE
        assertEquals(expected, trackGeneration(s))
    }

    @Test
    fun wakeSignalDistinguishesTimedAndSongPhase() {
        val base = state(producerId = "p", generation = 1, trackUri = "spotify:track:x")
        val timed = sessionWakeSignal(base, hasTimedLyrics = true)
        val song = sessionWakeSignal(base, hasTimedLyrics = false)
        assertTrue(timed != song)
        assertTrue(timed != 0L)
        assertTrue(song != 0L)
    }

    // --- ruby / layoutGroups 透传 ---

    @Test
    fun rubyAndLayoutGroupsPreservedDuringActiveLyric() {
        // 有活动歌词行时 ruby 和 layoutGroups 保留(不再被歌名清空)
        val ruby = listOf(LyricRuby(0, 2, "ha"))
        val groups = listOf(LyricLayoutGroup(0, 5, "word", true, 0.9))
        val s = state(
            lyricKind = LyricKind.SYLLABLE,
            line = "hello",
            lineIndex = 0,
            words = listOf(LyricWord("hello", "", 1, 2, false)),
            lineStartMs = 1,
            lineEndMs = 2,
            ruby = ruby,
            layoutGroups = groups
        )
        val out = project(s)
        assertEquals(ruby.size, out.ruby.size)
        assertEquals(groups.size, out.layoutGroups.size)
    }

    @Test
    fun rubyAndLayoutGroupsClearedWhenNoActiveLine() {
        val s = state(
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false,
            line = "",
            lineIndex = -1,
            ruby = listOf(LyricRuby(0, 2, "ha")),
            layoutGroups = listOf(LyricLayoutGroup(0, 5, "word", true, 0.9))
        )
        val out = project(s)
        assertTrue(out.ruby.isEmpty())
        assertTrue(out.layoutGroups.isEmpty())
    }

    // --- nextLineStartMs 透传到 metadataIntroPolicy ---

    @Test
    fun nextLineStartMsIsUsedByMetadataIntroPolicyForInterlude() {
        // 在间奏期（hasTimedLyrics=true，无活动行），nextLineStartMs 决定能否展示大元数据。
        // 这里只验证 nextLineStartMs 透传到了输出链路（policy 实际行为由其自身单测覆盖）。
        val s = state(
            lyricKind = LyricKind.LINE, // song-level，但 lineIndex=-1 → 间奏
            hasTimedLyrics = true,
            line = "",
            lineIndex = -1,
            nextLineStartMs = 5_000L,
            positionMs = 1_000L,
            title = "",
            artist = ""
        )
        val out = project(s)
        assertNotNull(out)
        // original 在间奏期且无大元数据时应为 "🎶"
        assertEquals("🎶", out.original)
    }

    // --- visible 标志 ---

    @Test
    fun visibleFollowsOriginalNonBlank() {
        val active = state(lyricKind = LyricKind.LINE, line = "hi", lineIndex = 0, lineStartMs = 1, lineEndMs = 2)
        assertTrue(project(active).visible)

        val none = state(lyricKind = LyricKind.NONE, hasTimedLyrics = false, line = "", lineIndex = -1)
        // "🎶" 非空 → visible=true
        assertTrue(project(none).visible)
    }

    // --- 集成：LINE 无 words 时仅整行扫光（不合成逐字）；有真实 words 时透传叠加 ---

    @Test
    fun lineKind_withoutWords_pureScanLight_noWordOverlay() {
        // 普通 LRC（lyricinfo 源）只有行级时间、无词级数据 → words 为空，纯整行扫光，
        // 不合成逐字；lineLevelSync 保持 true 以保留扫光发光
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "hello world",
            lineIndex = 0,
            words = null,
            lineStartMs = 1_000L,
            lineEndMs = 3_400L
        )
        val out = project(s)
        assertEquals("hello world", out.original)
        assertTrue(out.lineLevelSync) // LINE 保持行级同步(整行扫光)
        assertTrue(out.words.isEmpty()) // 无真实词级数据 → 不合成
    }

    @Test
    fun lineKind_existingWords_passedThroughWithLineLevelSync() {
        // 真实词级数据透传供"当前词微光"叠加，同时保持行级同步(整行水平扫光)
        val words = listOf(LyricWord("hello", "", 1_000L, 1_500L, false))
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "hello world",
            lineIndex = 0,
            words = words,
            lineStartMs = 1_000L,
            lineEndMs = 3_400L
        )
        val out = project(s)
        assertEquals(1, out.words.size) // words 透传
        assertEquals("hello", out.words[0].text)
        assertTrue(out.lineLevelSync) // 行级同步(整行水平扫光)
    }

    @Test
    fun lineKind_noActiveLine_wordsEmpty() {
        // 无活动行（lineIndex=-1）→ 无歌词，words 保持为空
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "hello world",
            lineIndex = -1,
            words = null,
            lineStartMs = 1_000L,
            lineEndMs = 3_400L
        )
        val out = project(s)
        assertTrue(out.words.isEmpty())
    }

    // --- shouldKeepAodAliveFor 顶层函数 ---

    @Test
    fun keepAliveRequiresPlayingAndAodAndKeepAwakeOnly() {
        // 无限期保活 + 时长定时器：歌词是否存在不再参与保活判定（避免位置源断供时提前熄灭）。
        assertTrue(shouldKeepAodAliveFor(true, true, true, false, true))
        assertTrue(shouldKeepAodAliveFor(true, true, true, false, false))
        assertTrue(shouldKeepAodAliveFor(true, true, true, true, false))
        assertFalse(shouldKeepAodAliveFor(false, true, true, true, true))
        assertFalse(shouldKeepAodAliveFor(true, false, true, true, true))
        assertFalse(shouldKeepAodAliveFor(true, true, false, true, true))
    }

    // --- 歌曲信息切片:显示部分与分隔符(文档级全局配置)---

    @Test
    fun metadataComposesTitleAndArtistWithNewlineByDefault() {
        val s = state(
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false,
            title = "蝴蝶",
            artist = "洛天依"
        )
        assertEquals("蝴蝶\n洛天依", project(s).metadata)
    }

    @Test
    fun metadataHonorsConfiguredPartsAndSeparator() {
        val s = state(
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false,
            title = "Song",
            artist = "Artist",
            album = "Album"
        )
        val out = project(
            s,
            compiled = compiled.copy(
                metadataParts = "title,artist,album",
                metadataSeparators = "dot,dot"
            )
        )
        assertEquals("Song · Artist · Album", out.metadata)
    }

    @Test
    fun metadataHonorsCustomOrderAndPerGapSeparators() {
        val s = state(
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false,
            title = "Song",
            artist = "Artist",
            album = "Album"
        )
        // 自定义排序(专辑→歌名→歌手)与逐槽分隔符(第一槽换行、第二槽行内)。
        val out = project(
            s,
            compiled = compiled.copy(
                metadataParts = "album,title,artist",
                metadataSeparators = "newline,dot"
            )
        )
        assertEquals("Album\nSong · Artist", out.metadata)
    }

    @Test
    fun metadataPartSelectionDropsUnselectedAndBlankParts() {
        val s = state(
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false,
            title = "Song",
            artist = "Artist",
            album = "Album"
        )
        assertEquals(
            "Album",
            project(s, compiled = compiled.copy(metadataParts = "album")).metadata
        )
        assertEquals(
            "Song\nAlbum",
            project(s, compiled = compiled.copy(metadataParts = "title,album")).metadata
        )
        // 未选部分即使有值也不参与组装;历史 jammed「歌名·歌手」仍按切片边界拆开。
        val jammed = state(
            lyricKind = LyricKind.NONE,
            hasTimedLyrics = false,
            title = "Song·Artist",
            artist = ""
        )
        assertEquals(
            "Song\nArtist",
            project(jammed, compiled = compiled.copy(metadataParts = "title")).metadata
        )
    }

    // --- 对唱标记(（男）/（女）/（合）)不再在投影层剥离(per-surface)---

    @Test
    fun duetMarkerTextPassesThroughRawForSurfaceRendering() {
        // 快照为息屏/锁屏共用,行首标记剥离推迟到按面渲染(各面按自己「识别对唱标记」决策),
        // 投影层只下发原始文本与词表。渲染侧行为见
        // AodCanvasLayoutTest.surfaceDuetMarkersStripAndSelectAlignmentIndependently。
        val s = state(
            line = "（女） 男共女的事总有人偏私",
            lineIndex = 0,
            words = listOf(
                LyricWord("（女）男共女", "", 0L, 1_000L, false),
                LyricWord("的事", "", 1_000L, 2_000L, false)
            )
        ).copy(nextLine = "（男） 男共女的事深究无意义")
        val out = project(s)

        assertEquals("（女） 男共女的事总有人偏私", out.original)
        assertEquals("（男） 男共女的事深究无意义", out.nextLine)
        assertEquals(listOf("（女）男共女", "的事"), out.words.map { it.text })
    }

    // --- 下一行辅助文字(「显示第二行辅助文字」)与下一行同门控 ---

    @Test
    fun nextLineAuxTextPassesWithNextLineAndClearsOnUnsynced() {
        // 正常活动行:下一行与其音标/翻译一并透传(不剥离标记,与 translatedLine 同口径)。
        val active = project(
            state(line = "current", lineIndex = 0).copy(
                nextLine = "next",
                nextLineRomanized = "next roma",
                nextLineTranslated = "next trans"
            )
        )
        assertEquals("next", active.nextLine)
        assertEquals("next roma", active.nextLineRomanized)
        assertEquals("next trans", active.nextLineTranslated)

        // 未同步歌词(UNSYNCED):下一行与其辅助文字一并清空(同一门控)。
        val unsynced = project(
            state(lyricKind = LyricKind.UNSYNCED, line = "flat", lineIndex = -1).copy(
                nextLine = "next",
                nextLineRomanized = "next roma",
                nextLineTranslated = "next trans"
            )
        )
        assertEquals("", unsynced.nextLine)
        assertEquals("", unsynced.nextLineRomanized)
        assertEquals("", unsynced.nextLineTranslated)
    }

    @Test
    fun duetMarkerRawTextIsKeptRegardlessOfDocumentFlag() {
        // 文档级开关不再是投影层的决策输入(剥离已推迟到按面渲染),两种取值下原文一致。
        val s = state(line = "（女） 男共女的事总有人偏私", lineIndex = 0)
            .copy(nextLine = "（男） 下一句")
        val on = project(s, compiled = compiled.copy(duetMarkers = true))
        val off = project(s, compiled = compiled.copy(duetMarkers = false))

        assertEquals("（女） 男共女的事总有人偏私", on.original)
        assertEquals("（女） 男共女的事总有人偏私", off.original)
        assertEquals("（男） 下一句", on.nextLine)
        assertEquals("（男） 下一句", off.nextLine)
    }

    @Test
    fun sectionMarkerTextPassesThroughRaw() {
        // 段落标记(（副歌）/（间奏）等)与对唱标记同源:投影层原样下发,词表同步保留标记文本。
        val s = state(
            line = "（副歌） 爱你一万年",
            lineIndex = 0,
            words = listOf(
                LyricWord("（副歌）爱你", "", 0L, 1_000L, false),
                LyricWord("一万年", "", 1_000L, 2_000L, false)
            )
        ).copy(nextLine = "（间奏） 轻快地弹奏")
        val out = project(s)

        assertEquals("（副歌） 爱你一万年", out.original)
        assertEquals("（间奏） 轻快地弹奏", out.nextLine)
        assertEquals(listOf("（副歌）爱你", "一万年"), out.words.map { it.text })
    }

    @Test
    fun sameTextDuetCandidateIsDroppedAtProjection() {
        val s = state(
            line = "主唱",
            lineIndex = 0,
            words = listOf(LyricWord("主唱", "", 0L, 2_000L, false))
        ).copy(
            duetLine = LyricDuetLine(text = "（主唱）", lineStartMs = 500L, lineEndMs = 3_000L)
        )
        assertNull(project(s).duetLine)
    }

    @Test
    fun inlineParentheticalHarmonyIsProjectedAsAuxiliaryHarmonyLine() {
        // 真机《乐鸣东方》Lyricon 行:和声嵌在主行全角括号内,投影前拆出为和声辅助行,
        // 主行不再带括号和声文本。
        val s = state(
            line = "万物皆有声 随风作乐章（万籁添情长 痴醉一生何妨）",
            lineIndex = 0,
            words = null,
            lineStartMs = 155_980L,
            lineEndMs = 162_990L
        )
        val out = project(s.withInlineHarmony())
        assertEquals("万物皆有声 随风作乐章", out.original)
        assertEquals("万籁添情长 痴醉一生何妨", out.harmonyLines.single().text)
        assertTrue(out.harmonyLines.single().harmony)
    }

    @Test
    fun harmonyLinesProjectIndependentlyAndCoexistWithDuet() {
        val s = state(
            line = "主唱",
            lineIndex = 0,
            words = listOf(LyricWord("主唱", "", 0L, 2_000L, false))
        ).copy(
            duetLine = LyricDuetLine(text = "第二声部", lineStartMs = 500L, lineEndMs = 3_000L),
            harmonyLines = listOf(
                LyricDuetLine(text = "回声", harmony = true, lineStartMs = 500L, lineEndMs = 3_000L),
                LyricDuetLine(text = "（主唱）", harmony = true, lineStartMs = 500L, lineEndMs = 3_000L)
            )
        )
        val out = project(s)
        assertEquals("第二声部", out.duetLine?.text)
        val harmony = out.harmonyLines.single()
        assertEquals("回声", harmony.text)
        assertTrue(harmony.harmony)
    }

    @Test
    fun harmonyLinesGatedByAuxHarmonyModeNotDuetSwitch() {
        val s = state(
            line = "主唱",
            lineIndex = 0,
            words = listOf(LyricWord("主唱", "", 0L, 2_000L, false))
        ).copy(
            harmonyLines = listOf(
                LyricDuetLine(text = "回声", harmony = true, lineStartMs = 500L, lineEndMs = 3_000L)
            )
        )
        val hidden = compiled.copy(
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to aodProfile(
                    enabled = false,
                    metadataVisible = false
                ).copy(secondaryMode = "Translation,NoHarmony"),
                SceneCompiler.SURFACE_AOD to aodProfile(
                    enabled = true,
                    metadataVisible = true
                ).copy(secondaryMode = "Translation,NoHarmony")
            )
        )
        assertTrue(project(s, compiled = hidden).harmonyLines.isEmpty())
        // 开对唱开关但辅助文字里未勾和声:和声仍然不显示(独立车道)。
        val duetOnly = compiled.copy(
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to aodProfile(
                    enabled = false,
                    metadataVisible = false
                ).copy(secondaryMode = "Translation,NoHarmony"),
                SceneCompiler.SURFACE_AOD to aodProfile(
                    enabled = true,
                    metadataVisible = true
                ).copy(secondaryMode = "Translation,NoHarmony", duetConcurrent = true)
            )
        )
        assertTrue(project(s, compiled = duetOnly).harmonyLines.isEmpty())
    }

    @Test
    fun legacyHarmonyDuetLineMovesToHarmonyLinesChannel() {
        val s = state(
            line = "主唱",
            lineIndex = 0,
            words = listOf(LyricWord("主唱", "", 0L, 2_000L, false))
        ).copy(
            duetLine = LyricDuetLine(
                text = "回声",
                harmony = true,
                lineStartMs = 500L,
                lineEndMs = 3_000L
            )
        )
        val out = project(s)
        assertNull(out.duetLine)
        assertEquals("回声", out.harmonyLines.single().text)
        assertTrue(out.harmonyLines.single().harmony)
    }

    @Test
    fun distinctDuetCandidateIsKeptByProjection() {
        val s = state(
            line = "主唱",
            lineIndex = 0,
            words = listOf(LyricWord("主唱", "", 0L, 2_000L, false))
        ).copy(
            duetLine = LyricDuetLine(text = "第二声部", lineStartMs = 500L, lineEndMs = 3_000L)
        )
        assertEquals("第二声部", project(s).duetLine?.text)
    }

    @Test
    fun duetConcurrentOffDropsCandidateAtSource() {
        val s = state(
            line = "main",
            lineIndex = 0,
            words = listOf(LyricWord("main", "", 0L, 2_000L, false))
        ).copy(
            duetLine = LyricDuetLine(text = "second", lineStartMs = 500L, lineEndMs = 3_000L)
        )
        // 两面都关闭 → 源头撤行(任一曲面开启即携带,见下一条用例)。
        val gated = compiled.copy(
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to
                    compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
                        .copy(duetConcurrent = false),
                SceneCompiler.SURFACE_AOD to
                    aodProfile(enabled = true, metadataVisible = true).copy(duetConcurrent = false)
            )
        )
        val out = project(s, compiled = gated)
        assertNull(out.duetLine)
    }

    @Test
    fun duetConcurrentCarriesCandidateWhenOnlyLockscreenWantsIt() {
        // 锁屏开、息屏关:数据面仍携带候选(锁屏 mapper 会渲染,息屏 mapper 按自己的档位撤下)。
        val s = state(
            line = "main",
            lineIndex = 0,
            words = listOf(LyricWord("main", "", 0L, 2_000L, false))
        ).copy(
            duetLine = LyricDuetLine(text = "second", lineStartMs = 500L, lineEndMs = 3_000L)
        )
        val lockscreenOnly = compiled.copy(
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to
                    compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN),
                SceneCompiler.SURFACE_AOD to
                    aodProfile(enabled = true, metadataVisible = true).copy(duetConcurrent = false)
            )
        )
        val out = project(s, compiled = lockscreenOnly)
        assertNotNull(out.duetLine)
        assertEquals("second", out.duetLine!!.text)
    }

    @Test
    fun duetConcurrentCarriesCandidateRawForSurfaceRendering() {
        val s = state(
            line = "main",
            lineIndex = 0,
            words = listOf(LyricWord("main", "", 0L, 2_000L, false))
        ).copy(
            duetLine = LyricDuetLine(
                text = "（男）second",
                lineStartMs = 500L,
                lineEndMs = 3_000L,
                words = listOf(LyricWord("（男）second", "", 500L, 3_000L, false))
            )
        )
        val out = project(s)
        assertNotNull(out.duetLine)
        // 并发行文本原样下发(含行首标记),剥离由渲染面按本面「识别对唱标记」处理。
        assertEquals("（男）second", out.duetLine!!.text)
        assertTrue(out.duetLine!!.words.isNotEmpty())
    }

    // --- 空档预览:无活动行时主行提前显示下一行,替代 🎶 占位符 ---

    @Test
    fun interludeWithNextLine_previewsNextLineInMainRow() {
        // 间奏/前奏态(LINE/SYLLABLE 源,无活动行)且确有下一行 → 主行提前显示下一行;
        // 行窗取下一行起点(退化窗,进度恒 0 = 未唱);下一行槽位清空防重复;辅助行换成
        // 下一行的那份;上一行的派生数据(words/ruby/layoutGroups)不与预览文本错配。
        val s = state(
            lyricKind = LyricKind.LINE,
            hasTimedLyrics = true,
            line = "",
            lineIndex = -1,
            lineStartMs = 0L,
            lineEndMs = 0L,
            positionMs = 3_000L,
            nextLineStartMs = 8_000L,
            words = listOf(LyricWord("上一句", "", 0L, 2_000L, false)),
            ruby = listOf(LyricRuby(0, 1, "shang")),
            layoutGroups = listOf(LyricLayoutGroup(0, 2, "word", true, 0.9)),
            romanizedLine = "shang yi ju",
            translatedLine = "previous line",
            title = "",
            artist = ""
        ).copy(
            nextLine = "下一句",
            nextLineRomanized = "xia yi ju",
            nextLineTranslated = "next line"
        )
        val out = project(s)

        assertEquals("下一句", out.original)
        assertTrue(out.visible)
        // 下一行槽位及其辅助文字清空(同一句不再同时出现在主行与下一行两处)
        assertEquals("", out.nextLine)
        assertEquals("", out.nextLineRomanized)
        assertEquals("", out.nextLineTranslated)
        // 辅助行跟着主行换到下一行的那份
        assertEquals("xia yi ju", out.romanized)
        assertEquals("next line", out.translated)
        // 行窗 = 下一行起点(退化窗 → timedWordProgress 恒 0,见 AodCanvasLayoutTest)
        assertEquals(8_000L, out.lineStartMs)
        assertEquals(8_000L, out.lineEndMs)
        // 上一行的派生数据清空
        assertTrue(out.words.isEmpty())
        assertTrue(out.ruby.isEmpty())
        assertTrue(out.layoutGroups.isEmpty())
        assertFalse(out.lineLevelSync)
    }

    @Test
    fun interludeWithoutNextLine_keepsPlaceholderAndZeroWindow() {
        // 回归保护:无下一行文本时保持原行为(🎶 + 0/0 窗口)。
        val s = state(
            lyricKind = LyricKind.LINE,
            hasTimedLyrics = true,
            line = "",
            lineIndex = -1,
            nextLineStartMs = 8_000L,
            positionMs = 3_000L,
            title = "",
            artist = ""
        )
        val out = project(s)

        assertEquals("🎶", out.original)
        assertEquals(0L, out.lineStartMs)
        assertEquals(0L, out.lineEndMs)
    }

    @Test
    fun interludeWhileLoading_keepsPlaceholder() {
        // status == "loading":下一行尚未就绪,即使槽位里有文本也保持占位符(与简报语义表一致)。
        val s = state(
            lyricKind = LyricKind.LINE,
            hasTimedLyrics = true,
            line = "",
            lineIndex = -1,
            status = "loading",
            nextLineStartMs = 8_000L,
            positionMs = 3_000L,
            title = "",
            artist = ""
        ).copy(nextLine = "下一句", nextLineRomanized = "x", nextLineTranslated = "y")
        val out = project(s)

        assertEquals("🎶", out.original)
        assertEquals(0L, out.lineStartMs)
        assertEquals(0L, out.lineEndMs)
        // 预览未生效 → 下一行槽位保持原门控行为(照常透传)
        assertEquals("下一句", out.nextLine)
    }

    // --- 长间奏倒计时圆点(参考 HyperLyric「歌词长间奏显示倒计时圆点」)---
    // 投影层只下发**原始空隙**两端(上一行 end .. 下一行 start);延迟与 per-surface
    // 开关都在渲染映射层解析(见 root.aod.interludeDotsWindow)。

    @Test
    fun interludeSpanIsCarriedWhenGapReachesFourSeconds() {
        // 活动行 end=7s,下一行 start=13s:空隙 6s ≥ 4s → 下发原始窗口。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "正在唱",
            lineIndex = 0,
            lineStartMs = 5_000L,
            lineEndMs = 7_000L,
            nextLineStartMs = 13_000L,
            positionMs = 6_000L
        )
        val out = project(s)
        assertEquals(7_000L, out.interludeStartMs)
        assertEquals(13_000L, out.interludeEndMs)
    }

    @Test
    fun interludeSpanIsOmittedForShortGaps() {
        // 空隙 3s(< 4s):不下发——3 个圆点在这么短的空隙里只是一闪而过的噪音。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "正在唱",
            lineIndex = 0,
            lineStartMs = 5_000L,
            lineEndMs = 7_000L,
            nextLineStartMs = 10_000L,
            positionMs = 6_000L
        )
        val out = project(s)
        assertEquals(0L, out.interludeStartMs)
        assertEquals(0L, out.interludeEndMs)
    }

    @Test
    fun interludeSpanIsOmittedWithoutNextLineStart() {
        // 缺下一行起点(生产者未给出):不臆造窗口终点。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "正在唱",
            lineIndex = 0,
            lineStartMs = 5_000L,
            lineEndMs = 7_000L,
            nextLineStartMs = null,
            positionMs = 6_000L
        )
        val out = project(s)
        assertEquals(0L, out.interludeStartMs)
        assertEquals(0L, out.interludeEndMs)
    }

    @Test
    fun interludeSpanIsDroppedWhenNoSurfaceWantsTheCountdown() {
        // 两面开关都关闭 → 源头撤走(与 duetConcurrent 同式:画布无 per-build 间奏状态)。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "正在唱",
            lineIndex = 0,
            lineStartMs = 5_000L,
            lineEndMs = 7_000L,
            nextLineStartMs = 13_000L,
            positionMs = 6_000L
        )
        val bothOff = compiled.copy(
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to
                    compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
                        .copy(interludeCountdown = false),
                SceneCompiler.SURFACE_AOD to
                    aodProfile(enabled = true, metadataVisible = true).copy(interludeCountdown = false)
            )
        )
        val out = project(s, compiled = bothOff)
        assertEquals(0L, out.interludeStartMs)
        assertEquals(0L, out.interludeEndMs)

        // 只开一面即携带(渲染面按自己的开关解析,数据面不做 per-surface 剪裁)。
        val lockscreenOnly = compiled.copy(
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to
                    compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN),
                SceneCompiler.SURFACE_AOD to
                    aodProfile(enabled = true, metadataVisible = true).copy(interludeCountdown = false)
            )
        )
        val carried = project(s, compiled = lockscreenOnly)
        assertEquals(7_000L, carried.interludeStartMs)
        assertEquals(13_000L, carried.interludeEndMs)
    }

    @Test
    fun interludeSpanYieldsToLargeMetadataIntro() {
        // 既有「开场/间奏大元数据」引导优先:引导显示期间不下发间奏窗口,既有元数据
        // 行为零改动(圆点让位于引导,引导结束后按剩余窗口继续)。
        // 构造:无活动行(行文本为空)但状态携带一条覆盖该位置的占位行窗口(Spicy 的
        // 空白间奏行),lyricState=INTERLUDE —— 策略在引导窗口内返回 true。
        fun state(metaAvailable: Boolean) = state(
            lyricKind = LyricKind.LINE,
            hasTimedLyrics = true,
            line = "",
            lineIndex = 0,
            lineStartMs = 2_000L,
            lineEndMs = 8_000L,
            positionMs = 1_000L,
            nextLineStartMs = 20_000L,
            title = if (metaAvailable) "Title" else "",
            artist = if (metaAvailable) "Artist" else ""
        )
        // 有元数据 → 引导显示中 → 窗口不下发(元数据仍占主行位置)。
        val withIntro = project(state(metaAvailable = true))
        assertTrue(withIntro.metadata.contains("Title"))
        assertTrue(withIntro.metadata.contains("Artist"))
        assertEquals(0L, withIntro.interludeStartMs)
        assertEquals(0L, withIntro.interludeEndMs)
        // 无元数据(引导不启动)→ 同一份状态照样拿到窗口:证明上面的 0/0 确实是大
        // 元数据门控造成的,而不是这条状态本身没有长间奏。
        val withoutIntro = project(state(metaAvailable = false))
        assertEquals(2_000L, withoutIntro.interludeStartMs)
        assertEquals(20_000L, withoutIntro.interludeEndMs)
    }

    @Test
    fun activeLineIgnoresPreviewEvenWithNextLinePresent() {
        // 有活动行 → 完全不变:主行/辅助行/下一行槽位/窗口都保持原行为。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "正在唱",
            lineIndex = 0,
            lineStartMs = 5_000L,
            lineEndMs = 7_000L,
            nextLineStartMs = 7_000L,
            positionMs = 6_000L,
            romanizedLine = "roma",
            translatedLine = "trans"
        ).copy(nextLine = "下一句", nextLineRomanized = "x", nextLineTranslated = "y")
        val out = project(s)

        assertEquals("正在唱", out.original)
        assertEquals("roma", out.romanized)
        assertEquals("trans", out.translated)
        assertEquals("下一句", out.nextLine)
        assertEquals("x", out.nextLineRomanized)
        assertEquals("y", out.nextLineTranslated)
        assertEquals(5_000L, out.lineStartMs)
        assertEquals(7_000L, out.lineEndMs)
        assertTrue(out.lineLevelSync)
    }

    @Test
    fun unsyncedAndNoneKindsKeepPlaceholderDespiteNextLine() {
        // UNSYNCED(整首无计时)与 NONE 都保持占位符:预览只在「有计时歌词且无活动行」的
        // 间奏态生效。NONE 覆盖 LyricInfo 前奏/尾奏态(该源无活动行时 kind=NONE),
        // 与简报优先级 1(unsynced || noLyrics → 占位符,不变)一致。
        val unsynced = project(
            state(
                lyricKind = LyricKind.UNSYNCED,
                hasTimedLyrics = false,
                line = "flat line",
                lineIndex = -1
            ).copy(nextLine = "下一句")
        )
        assertEquals("🎶", unsynced.original)

        val none = project(
            state(
                lyricKind = LyricKind.NONE,
                hasTimedLyrics = true,
                line = "",
                lineIndex = -1,
                nextLineStartMs = 8_000L,
                positionMs = 3_000L
            ).copy(nextLine = "下一句")
        )
        assertEquals("🎶", none.original)
    }

    @Test
    fun previewDoesNotOverrideWindowDuringLargeMetadata() {
        // 大元数据引导(歌曲信息)靠「窗口在过去 → 全亮」呈现亮色文本;预览的退化窗
        // (未唱 = 暗色)不能覆盖它 —— 窗口保持状态自带值(0/0),大元数据标记仍为真。
        val s = state(
            lyricKind = LyricKind.LINE,
            hasTimedLyrics = true,
            line = "",
            lineIndex = -1,
            nextLineStartMs = 10_000L,
            positionMs = 0L,
            title = "蝴蝶",
            artist = "洛天依"
        ).copy(nextLine = "下一句")
        val out = project(s)

        assertTrue(out.largeMetadata)
        assertEquals(0L, out.lineStartMs)
        assertEquals(0L, out.lineEndMs)
    }

    @Test
    fun previewWithoutKnownNextLineStart_keepsZeroWindow() {
        // nextLineStartMs == null(窗口未知):仍提前显示下一行文本,但行窗保持 0/0。
        val s = state(
            lyricKind = LyricKind.LINE,
            hasTimedLyrics = true,
            line = "",
            lineIndex = -1,
            nextLineStartMs = null,
            title = "",
            artist = ""
        ).copy(nextLine = "下一句")
        val out = project(s)

        assertEquals("下一句", out.original)
        assertEquals(0L, out.lineStartMs)
        assertEquals(0L, out.lineEndMs)
    }

    @Test
    fun untrustworthyExtrapolationKeepsPlaceholderInsteadOfStaleNextLine() {
        // 数据源停写位置、外推越过歌曲结尾:活动行与「下一行」都来自过期快照,预览一并
        // 让位给占位符(外推防护的既有语义),不让空档把旧内容重新拉上台。
        val s = state(
            lyricKind = LyricKind.LINE,
            hasTimedLyrics = true,
            line = "",
            lineIndex = -1,
            positionMs = 179_000L,
            durationMs = 180_000L,
            sampledAtElapsedMs = 0L,
            speed = 1f,
            playing = true,
            nextLineStartMs = 190_000L
        ).copy(nextLine = "下一句")
        val out = project(s, now = 5_000L) // 179000 + 5000 = 184000 → 越界

        assertEquals("🎶", out.original)
        assertEquals(0L, out.lineStartMs)
        assertEquals(0L, out.lineEndMs)
    }

    // --- 「不显示非歌词内容(作词/作曲等)」---

    private fun creditPrefs(hideCreditLines: Boolean) = prefs.copy(hideCreditLines = hideCreditLines)

    private fun projectWithPrefs(
        state: LyricProducerState,
        hideCreditLines: Boolean,
        now: Long = 0L
    ): AodDisplayState =
        projectToDisplay(
            state = state,
            now = now,
            prefs = creditPrefs(hideCreditLines),
            compiled = compiled,
            metadataIntroPolicy = SongMetadataIntroPolicy(),
            powerSessionPolicy = AodPowerSessionPolicy(),
            userId = 0
        )

    @Test
    fun creditLinesAreShownWhenTheSwitchIsOff() {
        // 默认(关闭)零行为变化:名单行照常显示——历史行为与 LyricOpeningFilter 的
        // 保守语义(作词/作曲不隐藏)都由本用例钉住。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "作词：张三",
            lineIndex = 0,
            lineStartMs = 1_000L,
            lineEndMs = 3_000L
        )
        val out = projectWithPrefs(s, hideCreditLines = false)
        assertEquals("作词：张三", out.original)
    }

    @Test
    fun creditLineIsReplacedByNextLyricWhenTheSwitchIsOn() {
        // 名单行不当主行:与实机的空档预览同口径,主行提前显示下一行真实歌词。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "作词：张三",
            lineIndex = 0,
            lineStartMs = 1_000L,
            lineEndMs = 3_000L,
            nextLine = "真正的第一句歌词",
            nextLineStartMs = 3_000L
        )
        val out = projectWithPrefs(s, hideCreditLines = true)
        assertEquals("真正的第一句歌词", out.original)
        // 下一行已被顶到主行 → 「下一行」槽位清空,同一句不出现两次。
        assertEquals("", out.nextLine)
        assertFalse(out.lineLevelSync)
        assertTrue(out.words.isEmpty())
    }

    @Test
    fun creditLineFallsBackToPlaceholderWhenNoRealNextLineExists() {
        // 名单行且下一行也是名单 → 不把名单搬到主行/下一行,回落到播放占位符。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "作词：张三",
            lineIndex = 0,
            lineStartMs = 1_000L,
            lineEndMs = 3_000L,
            nextLine = "作曲：李四",
            nextLineStartMs = 3_000L
        )
        val out = projectWithPrefs(s, hideCreditLines = true)
        assertEquals("🎶", out.original)
        assertEquals("", out.nextLine)
    }

    @Test
    fun creditNextLineIsDroppedFromTheNextLineSlot() {
        // 主行是正常歌词、下一行是名单:下一行槽位清空,主行不变。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "真正的歌词",
            lineIndex = 0,
            lineStartMs = 1_000L,
            lineEndMs = 3_000L,
            nextLine = "作曲：李四",
            nextLineRomanized = "zuò qǔ",
            nextLineTranslated = "composer",
            nextLineStartMs = 3_000L
        )
        val out = projectWithPrefs(s, hideCreditLines = true)
        assertEquals("真正的歌词", out.original)
        assertEquals("", out.nextLine)
        assertEquals("", out.nextLineRomanized)
        assertEquals("", out.nextLineTranslated)
        // 关闭开关时同状态下发原值(零回归)。
        val off = projectWithPrefs(s, hideCreditLines = false)
        assertEquals("作曲：李四", off.nextLine)
        assertEquals("zuò qǔ", off.nextLineRomanized)
    }

    @Test
    fun normalLyricsAreUnaffectedByTheSwitch() {
        // 普通歌词:开关开与关逐字段一致(保守原则的外层验证)。
        val s = state(
            lyricKind = LyricKind.LINE,
            line = "真正的歌词",
            romanizedLine = "roma",
            translatedLine = "tr",
            lineIndex = 0,
            lineStartMs = 1_000L,
            lineEndMs = 3_000L,
            nextLine = "下一句歌词",
            nextLineStartMs = 3_000L
        )
        val on = projectWithPrefs(s, hideCreditLines = true)
        val off = projectWithPrefs(s, hideCreditLines = false)
        assertEquals("真正的歌词", on.original)
        assertEquals(off.original, on.original)
        assertEquals(off.romanized, on.romanized)
        assertEquals(off.translated, on.translated)
        assertEquals(off.nextLine, on.nextLine)
        assertEquals(off.lineStartMs, on.lineStartMs)
        assertEquals(off.lineEndMs, on.lineEndMs)
        assertTrue(on.lineLevelSync)
    }
}
