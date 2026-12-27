package com.eza.hyperglow.ui

import com.eza.hyperglow.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索匹配是纯逻辑:这里直接构造 [GlobalSearchDocument],不加载 Android 资源,
 * 因此不需要 Robolectric 的 `isIncludeAndroidResources`(打开它会拖慢并影响插件运行时测试)。
 */
class GlobalSearchTest {

    private fun doc(
        title: String,
        summary: String? = null,
        section: String = "状态",
        tab: String = "状态",
        keywords: String = "",
        requiresExperimental: Boolean = false,
        anchor: String? = null
    ): GlobalSearchDocument = GlobalSearchDocument(
        entry = GlobalSearchEntry(
            titleRes = 0,
            sectionLabelRes = 0,
            tab = SettingsTab.STATUS,
            keywords = keywords,
            anchor = anchor,
            requiresExperimental = requiresExperimental
        ),
        title = title,
        summary = summary,
        sectionLabel = section,
        tabLabel = tab
    )

    private val sourceDoc = doc(
        title = "歌词来源",
        summary = "选择歌词来源",
        section = "歌词源",
        keywords = "歌词 来源 选源 lyric source",
        anchor = GlobalSearchAnchor.STATUS_SOURCE
    )

    @Test
    fun exactTitleStillMatches() {
        val results = filterGlobalSearchDocuments(listOf(sourceDoc), "歌词来源")
        assertTrue(results.any { it.anchor == GlobalSearchAnchor.STATUS_SOURCE })
    }

    @Test
    fun subsequenceFuzzyMatchFindsSkippedCharacters() {
        // 「歌源」不是连续子串,但按顺序命中「歌词来源」。
        val results = filterGlobalSearchDocuments(listOf(sourceDoc), "歌源")
        assertTrue(results.any { it.anchor == GlobalSearchAnchor.STATUS_SOURCE })
    }

    @Test
    fun twoLetterAsciiQueryDoesNotSpraySubsequenceHits() {
        // 「sg」是 settings 的跳字子序列;旧实现会把所有带 settings 的条目都捞回来。
        // 两字母英文只做连续子串匹配,这里没有任何文案含 "sg",应为空。
        val settingsDoc = doc(title = "设置", keywords = "settings")
        assertTrue(filterGlobalSearchDocuments(listOf(settingsDoc), "sg").isEmpty())
    }

    @Test
    fun singleChineseCharacterStillMatchesContiguousText() {
        assertTrue(filterGlobalSearchDocuments(listOf(sourceDoc), "歌").isNotEmpty())
    }

    @Test
    fun multiTokenQueryRequiresEveryToken() {
        val results = filterGlobalSearchDocuments(listOf(sourceDoc), "歌词 来源")
        assertTrue(results.any { it.anchor == GlobalSearchAnchor.STATUS_SOURCE })
        assertTrue(filterGlobalSearchDocuments(listOf(sourceDoc), "歌词 zzzzz").isEmpty())
    }

    @Test
    fun typoInEnglishKeywordStillMatches() {
        // spotifx → spotify:替换一个字符,不是跳字子序列,只能靠编辑距离命中。
        val spotifyDoc = doc(title = "Spotify", keywords = "spotify")
        assertTrue(filterGlobalSearchDocuments(listOf(spotifyDoc), "spotifx").isNotEmpty())
    }

    @Test
    fun completionsReturnTitlesContainingInput() {
        val titles = listOf("歌词来源", "歌词增强", "实时状态")
        val completions = globalSearchCompletionsFromTitles(titles, "歌词")
        assertTrue(completions.isNotEmpty())
        assertTrue(completions.all { it.contains("歌词") })
    }

    @Test
    fun embedMediaCardRowsRouteToEmbedStyleAndHaveAnchors() {
        val progress = GLOBAL_SEARCH_ENTRIES.first {
            it.rowAnchor == SearchRowKeys.APPEARANCE_EMBED_SHOW_PROGRESS
        }
        assertEquals(1, progress.appearanceSection)
        assertEquals(LockscreenStyle.EMBED_MEDIA_CARD, progress.lockscreenStyle)
        assertEquals(GlobalSearchAnchor.APPEARANCE_HEADER, progress.anchor)

        val controls = GLOBAL_SEARCH_ENTRIES.first {
            it.rowAnchor == SearchRowKeys.APPEARANCE_EMBED_SHOW_CONTROLS
        }
        assertEquals(1, controls.appearanceSection)
        assertEquals(LockscreenStyle.EMBED_MEDIA_CARD, controls.lockscreenStyle)

        val spectrumProgress = GLOBAL_SEARCH_ENTRIES.first {
            it.rowAnchor == SearchRowKeys.APPEARANCE_SPECTRUM_PROGRESS_BAR
        }
        assertEquals(GlobalSearchAnchor.APPEARANCE_SPECTRUM, spectrumProgress.anchor)
    }

    @Test
    fun forceProviderIsNotMarkedExperimental() {
        // 「强制歌词提供者」在设置页始终渲染,索引不能把它当实验模式专属条目,
        // 否则会出现「按钮在、却搜不到」的反向不一致。
        val forceEntry = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.setting_force_lyric_provider
        }
        assertFalse(forceEntry.requiresExperimental)

        val forceDoc = doc(
            title = "强制歌词提供者",
            keywords = "强制 歌词 提供者 force provider",
            requiresExperimental = false
        )
        assertTrue(
            filterGlobalSearchDocuments(
                listOf(forceDoc),
                "强制",
                experimentalEligible = false
            ).isNotEmpty()
        )
    }

    @Test
    fun experimentalEntriesAreHiddenWhenIneligible() {
        val experimentalDoc = doc(title = "实验模式", requiresExperimental = true)
        val eligible = filterGlobalSearchDocuments(
            listOf(experimentalDoc),
            "实验",
            experimentalEligible = true
        )
        assertTrue(eligible.any { it.requiresExperimental })
        val ineligible = filterGlobalSearchDocuments(
            listOf(experimentalDoc),
            "实验",
            experimentalEligible = false
        )
        assertTrue(ineligible.none { it.requiresExperimental })
    }

    @Test
    fun indexCoversAppearanceRowsAndAbout() {
        // 外观编辑器逐项:下拉项与开关都带行级锚点,选中后能滚到具体那一行。
        val fontEntry = GLOBAL_SEARCH_ENTRIES.first { it.titleRes == R.string.choice_font }
        assertEquals(
            GlobalSearchRowAnchors.appearanceChoiceKey(AodChoiceKind.FONT.name),
            fontEntry.rowAnchor
        )
        val spectrumEntry = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.setting_spectrum_enabled
        }
        assertEquals(SearchRowKeys.APPEARANCE_SPECTRUM_ENABLED, spectrumEntry.rowAnchor)
        // 关于页静态入口也能被其它页搜到。
        assertTrue(GLOBAL_SEARCH_ENTRIES.count { it.tab == SettingsTab.ABOUT } >= 5)
        // 子页面选项直接带 destination。
        assertTrue(
            GLOBAL_SEARCH_ENTRIES.any {
                it.destination == GlobalSearchDestination.AOD_BEHAVIOR
            }
        )
        // 玻璃/卡片材质新增项:材质下拉带行锚点,App 外观子页项带 destination。
        val cardMaterial = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.choice_card_material
        }
        assertEquals(
            GlobalSearchRowAnchors.appearanceChoiceKey(AodChoiceKind.CARD_MATERIAL.name),
            cardMaterial.rowAnchor
        )
        val glassMaterial = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.setting_glass_material
        }
        assertEquals(GlobalSearchDestination.APP_APPEARANCE, glassMaterial.destination)
        // 全量索引应覆盖 170 条上下,避免后续新增开关时又退回只索引分组标题。
        assertTrue(GLOBAL_SEARCH_ENTRIES.size >= 170)
    }

    @Test
    fun indexCoversAodLandscapeSongInfoSpectrumAndPluginEntries() {
        // 息屏横屏与旋转子页:新增项全部带 AOD_BEHAVIOR destination。
        val aodLandscapeTitles = listOf(
            R.string.setting_aod_padding_landscape_x,
            R.string.setting_aod_padding_landscape_y,
            R.string.setting_aod_landscape_hide_stock,
            R.string.setting_aod_landscape_fullscreen,
            R.string.setting_aod_landscape_fullscreen_safe_margin
        )
        for (titleRes in aodLandscapeTitles) {
            val entry = GLOBAL_SEARCH_ENTRIES.first { it.titleRes == titleRes }
            assertEquals(GlobalSearchDestination.AOD_BEHAVIOR, entry.destination)
        }
        // 歌曲信息字号/歌手行字号/内容编辑:原版锁屏专属,带精确行锚点。
        assertEquals(
            SearchRowKeys.APPEARANCE_METADATA_SIZE,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_song_info_size
            }.rowAnchor
        )
        assertEquals(
            SearchRowKeys.APPEARANCE_METADATA_ARTIST_SIZE,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_song_info_artist_size
            }.rowAnchor
        )
        assertEquals(
            SearchRowKeys.APPEARANCE_METADATA_PARTS,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_song_info_parts
            }.rowAnchor
        )
        // 频谱系统回放捕获开关。
        assertEquals(
            SearchRowKeys.APPEARANCE_SPECTRUM_CAPTURE,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_spectrum_capture
            }.rowAnchor
        )
        // 插件管理页固定开关:可直接打开插件管理子页。
        val pluginTitles = listOf(
            R.string.plugin_management_title,
            R.string.setting_plugin_processing_enabled,
            R.string.setting_plugin_result_cache,
            R.string.setting_plugin_auto_update
        )
        for (titleRes in pluginTitles) {
            assertEquals(
                GlobalSearchDestination.PLUGIN_MANAGEMENT,
                GLOBAL_SEARCH_ENTRIES.first { it.titleRes == titleRes }.destination
            )
        }
        // 关于页「本次更新」入口也可被搜索并定位。
        assertEquals(
            SearchRowKeys.ABOUT_WHATS_NEW,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.title_whats_new
            }.rowAnchor
        )
        // 锁屏外观尾部三组使用独立导航/搜索锚点，顶部节点导航可直达。
        assertEquals(
            GlobalSearchAnchor.APPEARANCE_HMC_FEATURES,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_surface_transition_animation
            }.anchor
        )
        assertEquals(
            GlobalSearchAnchor.APPEARANCE_LOCKSCREEN_WAKE,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_keep_lockscreen_awake
            }.anchor
        )
        assertEquals(
            GlobalSearchAnchor.APPEARANCE_LOCKSCREEN_MATERIAL,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_hyperlight_sync
            }.anchor
        )
    }

    @Test
    fun indexCoversAdaptiveLyricMultiLineAndLockscreenPages() {
        // 主歌词自适应大小:开关与字号范围行级锚点,通用(不强制切换锁屏样式)。
        val autoSize = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.setting_lyric_auto_size
        }
        assertEquals(SearchRowKeys.APPEARANCE_LYRIC_AUTO_SIZE, autoSize.rowAnchor)
        assertEquals(GlobalSearchAnchor.APPEARANCE_TEXT_STYLE, autoSize.anchor)
        assertEquals(
            SearchRowKeys.APPEARANCE_LYRIC_AUTO_SIZE_MIN,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_lyric_auto_size_min
            }.rowAnchor
        )
        assertEquals(
            SearchRowKeys.APPEARANCE_LYRIC_AUTO_SIZE_MAX,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_lyric_auto_size_max
            }.rowAnchor
        )
        // 多行栈页专属条目:锁屏第二页 + 堆叠布局锚点 + 行级锚点。
        val activeY = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.setting_multi_line_active_y
        }
        assertEquals(1, activeY.appearanceSection)
        assertEquals(true, activeY.lockscreenMultiLine)
        assertEquals(GlobalSearchAnchor.APPEARANCE_MULTI_LINE_LAYOUT, activeY.anchor)
        assertEquals(SearchRowKeys.APPEARANCE_MULTI_LINE_ACTIVE_Y, activeY.rowAnchor)
        assertTrue(GlobalSearchAnchor.isAppearanceAnchor(GlobalSearchAnchor.APPEARANCE_MULTI_LINE_LAYOUT))
        // 原版锁屏专属条目:命中时切回原版页,避免在多行页找不到卡片/歌曲信息分组。
        val card = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.setting_show_lyric_card
        }
        assertEquals(false, card.lockscreenMultiLine)
        val songInfo = GLOBAL_SEARCH_ENTRIES.first {
            it.titleRes == R.string.setting_show_song_info
        }
        assertEquals(false, songInfo.lockscreenMultiLine)
        // 辅助文字大小与锁屏增强开关补齐索引。
        assertEquals(
            SearchRowKeys.APPEARANCE_SECONDARY_TEXT_SIZE,
            GLOBAL_SEARCH_ENTRIES.first {
                it.titleRes == R.string.setting_secondary_text_size
            }.rowAnchor
        )
        assertEquals(
            SearchRowKeys.APPEARANCE_CLOCK_COLLAPSE,
            GLOBAL_SEARCH_ENTRIES.first { it.titleRes == R.string.setting_clock_collapse }.rowAnchor
        )
        // 锁屏样式三个并列选项(原版 / 多行 / 内嵌媒体卡)可被搜索命中并切换对应样式。
        val styleEntries = GLOBAL_SEARCH_ENTRIES.filter {
            it.rowAnchor == SearchRowKeys.APPEARANCE_LYRIC_STYLE
        }
        assertEquals(3, styleEntries.size)
        assertTrue(styleEntries.any { it.lockscreenMultiLine == false })
        assertTrue(styleEntries.any { it.lockscreenMultiLine == true })
        assertTrue(
            styleEntries.any { it.lockscreenStyle == LockscreenStyle.EMBED_MEDIA_CARD }
        )
        assertTrue(styleEntries.any { it.lockscreenStyle == LockscreenStyle.ORIGINAL })
        assertTrue(styleEntries.any { it.lockscreenStyle == LockscreenStyle.MULTI_LINE })
    }

    @Test
    fun appearanceAnchorsAreClassifiedExplicitly() {
        assertTrue(GlobalSearchAnchor.isAppearanceAnchor(GlobalSearchAnchor.APPEARANCE_COLORS))
        assertFalse(GlobalSearchAnchor.isAppearanceAnchor(GlobalSearchAnchor.STATUS_SOURCE))
        assertFalse(GlobalSearchAnchor.isAppearanceAnchor(null))
    }

    @Test
    fun blankQueryReturnsNothing() {
        assertTrue(filterGlobalSearchDocuments(listOf(sourceDoc), "  ").isEmpty())
        assertTrue(globalSearchCompletionsFromTitles(listOf("歌词来源"), "").isEmpty())
        assertFalse(globalSearchCompletionsFromTitles(listOf("歌词来源"), "歌词").isEmpty())
    }
}
