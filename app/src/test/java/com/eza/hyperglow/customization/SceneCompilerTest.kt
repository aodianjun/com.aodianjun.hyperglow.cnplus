package com.eza.hyperglow.customization

import com.eza.hyperglow.aod.AodRenderConfig
import com.eza.hyperglow.root.customization.SystemUiCustomizationValidator
import com.eza.hyperglow.root.customization.WidgetRendererRegistry
import com.eza.hyperglow.root.surface.PlacementEngine
import com.eza.hyperglow.root.surface.PlacementEnvironment
import com.eza.hyperglow.root.surface.PlacementRect
import com.eza.hyperglow.root.surface.WidgetMeasurement
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneCompilerTest {
    @Test
    fun safeDefaultsUseLyricsOnlySpotifyMainLineSweep() {
        val compiled = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        val lockscreen = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val aod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertFalse(lockscreen.enabled)
        assertTrue(aod.enabled)
        listOf(lockscreen, aod).forEach { profile ->
            assertEquals(listOf("lyrics"), profile.widgets.map { it.type })
            assertFalse(profile.metadataVisible)
            assertEquals("spotify", profile.fontFamily)
            assertEquals("Left to right (main only)", profile.lineSyncFillMode)
        }
    }

    @Test
    fun lyricTextEffectsCompileAndResolveLegacyShadow() {
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_LOCKSCREEN] =
            profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).copy(
                multiLineLyrics = true,
                multiLineTextShadow = true,
                lyricTextShadow = null,
                lyricTextShadowOpacityPercent = 999,
                lyricTextShadowBlurPercent = -5,
                lyricTextShadowOffsetXPercent = 500,
                lyricTextShadowOffsetYPercent = -999,
                lyricActiveUnsungOpacityPercent = 999,
                lyricUnsungOpacityPercent = -50,
                lyricSungOpacityPercent = 150,
                lyricGlassFont = true
            )
        profiles[SceneCompiler.SURFACE_AOD] =
            profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
                lyricGlassFont = false
            )
        val compiled = SceneCompiler.compile(document.copy(profiles = profiles))
        val lock = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val aod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(lock.lyricGlassFont)
        assertTrue(lock.effectiveLyricTextShadow)
        assertEquals(LYRIC_TEXT_SHADOW_OPACITY_MAX, lock.lyricTextShadowOpacityPercent)
        assertEquals(LYRIC_TEXT_SHADOW_BLUR_MIN, lock.lyricTextShadowBlurPercent)
        assertEquals(LYRIC_TEXT_SHADOW_OFFSET_X_MAX, lock.lyricTextShadowOffsetXPercent)
        assertEquals(LYRIC_TEXT_SHADOW_OFFSET_Y_MIN, lock.lyricTextShadowOffsetYPercent)
        assertEquals(LYRIC_LINE_OPACITY_MAX, lock.lyricActiveUnsungOpacityPercent)
        assertEquals(LYRIC_LINE_OPACITY_MIN, lock.lyricUnsungOpacityPercent)
        assertEquals(LYRIC_LINE_OPACITY_MAX, lock.lyricSungOpacityPercent)
        assertFalse(aod.lyricGlassFont)
        assertFalse(aod.effectiveLyricTextShadow)

        profiles[SceneCompiler.SURFACE_LOCKSCREEN] =
            profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).copy(
                lyricTextShadow = false
            )
        val off = SceneCompiler.compile(document.copy(profiles = profiles))
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertFalse(off.effectiveLyricTextShadow)
    }

    @Test
    fun spectrumSpecIsNormalizedAndWidgetFollowsToggle() {
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(
                enabled = true,
                style = "unknown",
                barCount = 999,
                heightPercent = 999,
                sensitivity = 1,
                color = "nope"
            )
        )
        val compiled = SceneCompiler.compile(document.copy(profiles = profiles))
        val profile = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertTrue(profile.widgets.any { it.type == "spectrum" })
        assertEquals("bars", profile.spectrum.style)
        assertEquals(MAX_SPECTRUM_BARS, profile.spectrum.barCount)
        assertEquals(200, profile.spectrum.heightPercent)
        assertEquals(50, profile.spectrum.sensitivity)
        assertEquals("accent", profile.spectrum.color)

        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(enabled = false)
        )
        val disabled = SceneCompiler.compile(document.copy(profiles = profiles))
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertFalse(disabled.widgets.any { it.type == "spectrum" })
    }

    @Test
    fun canonicalizeKeepsSpectrumSpec() {
        // 回归:canonicalizeDocument 用 CompiledSurfaceProfile.toSurfaceProfile() 逐字段重建
        // SurfaceProfile;漏掉新字段会让设置页开关保存后立刻弹回 false。
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(
                enabled = true,
                style = "mirror",
                barCount = 16,
                heightPercent = 120,
                sensitivity = 130,
                color = "gradient",
                progressBar = true
            )
        )
        val canonical = CustomizationRepository.canonicalizeDocument(
            document.copy(profiles = profiles)
        )
        assertNotNull(canonical)
        val profile = canonical!!.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(profile.spectrum.enabled)
        assertEquals("mirror", profile.spectrum.style)
        assertEquals(16, profile.spectrum.barCount)
        assertEquals(120, profile.spectrum.heightPercent)
        assertEquals(130, profile.spectrum.sensitivity)
        assertEquals("gradient", profile.spectrum.color)
        assertTrue(profile.spectrum.progressBar)
        assertTrue(profile.widgets.any { it.type == "spectrum" })
    }

    @Test
    fun spectrumCompiledConfigSurvivesSystemUiValidationHash() {
        // 模拟 app 编译 → JSON → SystemUI 解码/校验的 hash 往返。任何一处漏字段都会让
        // SystemUI 拒绝整份配置,现场表现就是自定义歌词样式全部回到默认。
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(
                enabled = true,
                style = "line",
                barCount = 20,
                heightPercent = 140,
                sensitivity = 120,
                color = "primary",
                progressBar = true
            )
        )
        val compiled = SceneCompiler.compile(document.copy(profiles = profiles))
        val decoded = SceneCompiler.json.decodeFromString<CompiledCustomization>(
            SceneCompiler.json.encodeToString(compiled)
        )
        val validated = SystemUiCustomizationValidator.validate(decoded)
        assertNotNull(validated)
        assertEquals(compiled.hash, validated!!.hash)
        assertEquals(compiled.revision, validated.revision)
        val profile = validated.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(profile.spectrum.enabled)
        assertEquals("line", profile.spectrum.style)
        assertEquals(20, profile.spectrum.barCount)
        assertTrue(profile.spectrum.progressBar)
        assertTrue(profile.widgets.any { it.type == "spectrum" })
    }

    @Test
    fun disabledSpectrumIsOmittedFromCompiledJson() {
        // 关闭频谱时编译配置不携带 spectrum 字段：旧 SystemUI（没有这个字段）解码后
        // 重新序列化仍能得到同一 hash，不会把整份自定义样式配置拒掉。
        val json = SceneCompiler.json.encodeToString(
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        )
        assertFalse(json.contains("\"spectrum\""))
    }

    @Test
    fun defaultSpectrumProgressBarIsOmittedAndEnabledOneIsEncoded() {
        // progressBar 默认 false 用 @EncodeDefault(NEVER)：未开启进度条的频谱配置 JSON
        // 与新增字段前一致；开启时才落盘，随 app→JSON→SystemUI 校验往返保真。
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(enabled = true, style = "mirror")
        )
        val offJson = SceneCompiler.json.encodeToString(
            SceneCompiler.compile(document.copy(profiles = profiles))
        )
        assertFalse(offJson.contains("\"progressBar\""))

        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(enabled = true, style = "mirror", progressBar = true)
        )
        val compiled = SceneCompiler.compile(document.copy(profiles = profiles))
        val onJson = SceneCompiler.json.encodeToString(compiled)
        assertTrue(onJson.contains("\"progressBar\":true"))
        val validated = SystemUiCustomizationValidator.validate(
            SceneCompiler.json.decodeFromString<CompiledCustomization>(onJson)
        )
        assertNotNull(validated)
        assertEquals(compiled.hash, validated!!.hash)
        assertTrue(
            validated.profiles.getValue(SceneCompiler.SURFACE_AOD).spectrum.progressBar
        )
    }

    @Test
    fun spectrumDefaultsToRhythmAndKeepsMirrorStyle() {
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(enabled = true, style = "mirror")
        )
        val profile = SceneCompiler.compile(document.copy(profiles = profiles))
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("mirror", profile.spectrum.style)
        assertEquals("rhythm", profile.spectrum.source)
        assertTrue(profile.spectrum.background)
        assertEquals(40, profile.spectrum.opacity)
    }

    @Test
    fun loopbackSpectrumSourceSurvivesCompile() {
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(enabled = true, source = "loopback")
        )
        val compiled = SceneCompiler.compile(document.copy(profiles = profiles))
        val profile = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("loopback", profile.spectrum.source)
        val json = SceneCompiler.json.encodeToString(compiled)
        assertTrue(json.contains("\"source\":\"loopback\""))
    }

    @Test
    fun unknownSpectrumSourceFallsBackToRhythm() {
        val document = SceneCompiler.safeDefaultDocument()
        val profiles = document.profiles.toMutableMap()
        profiles[SceneCompiler.SURFACE_AOD] = profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            spectrum = SpectrumSpec(enabled = true, source = "bogus")
        )
        val profile = SceneCompiler.compile(document.copy(profiles = profiles))
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("rhythm", profile.spectrum.source)
    }

    @Test
    fun legacyPreferencesMigrateWithoutEnablingLockscreen() {
        val document = CustomizationRepository.documentFromLegacy(
            AodRenderConfig(
                lockscreenEnabled = false,
                alignment = "end",
                secondaryMode = "Both",
                metadataVisible = "hide",
                metadataSizePercent = 135,
                weight = "Bold",
                fontFamily = "spotify"
            )
        )
        val lockscreen = document.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val aod = document.profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertFalse(lockscreen.enabled)
        assertTrue(aod.enabled)
        assertEquals("end", aod.alignment)
        assertEquals("Both", aod.secondaryMode)
        assertFalse(aod.metadataVisible)
        assertEquals(135, aod.metadataSizePercent)
        assertEquals("Bold", aod.weight)
        assertEquals("spotify", aod.fontFamily)
    }

    @Test
    fun unknownWidgetsDropAndMissingLyricsFallsBackSafely() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        widgets = listOf(WidgetSpec("unknown"), WidgetSpec("artwork_accent"))
                    )
                )
            )
        )

        assertEquals(
            listOf("lyrics"),
            compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).widgets.map { it.type }
        )
    }

    @Test
    fun aodPolicyClampsComponentsHeightAndTransition() {
        val widgets = listOf(
            WidgetSpec("metadata"),
            WidgetSpec("status_text"),
            WidgetSpec("spacer"),
            WidgetSpec("divider"),
            WidgetSpec("lyrics"),
            WidgetSpec("media_progress")
        )
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        maxHeightFraction = 0.9f,
                        widgets = widgets,
                        transition = TransitionPreset(durationMs = 5_000)
                    )
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertEquals(0.9f, compiled.maxHeightFraction)
        assertTrue(compiled.widgets.size <= SceneCompiler.MAX_AOD_WIDGETS)
        assertFalse(compiled.widgets.any { it.type == "media_progress" })
        assertEquals(600, compiled.transition.durationMs)
    }

    @Test
    fun aodHeightFollowsProfileAndCanAlignToLockscreen() {
        val document = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    maxHeightFraction = 0.5f,
                    widthFraction = 0.88f,
                    verticalBias = 0.7f
                ),
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    anchor = "screen_center",
                    widthFraction = 0.7f,
                    maxHeightFraction = 0.6f,
                    verticalBias = 0.4f
                )
            )
        )
        val compiled = SceneCompiler.compile(document)
        assertEquals(
            0.5f,
            compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).maxHeightFraction
        )
        val alignedDocument = document.copy(
            profiles = document.profiles + (
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    maxHeightFraction = 0.5f,
                    widthFraction = 0.88f,
                    verticalBias = 0.7f,
                    aodAlignLockscreenLayout = true
                )
            )
        )
        val alignedCompiled = SceneCompiler.compile(alignedDocument)
        val validated = com.eza.hyperglow.root.customization.SystemUiCustomizationValidator
            .validate(alignedCompiled)
        assertEquals(alignedCompiled.hash, validated?.hash)
        val aligned = alignedCompiled.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("screen_center", aligned.anchor)
        assertEquals(0.7f, aligned.widthFraction)
        assertEquals(0.6f, aligned.maxHeightFraction)
        assertEquals(0.4f, aligned.verticalBias)
    }

    @Test
    fun songInfoLayoutSurvivesCompilationAndDefaultsWhenUnset() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(metadataLayout = "single"),
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile()
                )
            )
        )
        assertEquals(
            "single",
            compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).metadataLayout
        )
        assertEquals(
            METADATA_LAYOUT_STACKED,
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).metadataLayout
        )
    }

    @Test
    fun unknownSongInfoLayoutFallsBackToStacked() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(metadataLayout = "bogus"),
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(metadataLayout = "")
                )
            )
        )
        assertEquals(
            METADATA_LAYOUT_STACKED,
            compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).metadataLayout
        )
        assertEquals(
            METADATA_LAYOUT_STACKED,
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).metadataLayout
        )
    }

    @Test
    fun songInfoArtistSizeSurvivesCompilationAndDefaultsWhenUnset() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(metadataArtistSizePercent = 55),
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile()
                )
            )
        )
        val aod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)
        val lockscreen = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)

        assertEquals(55, aod.metadataArtistSizePercent)
        assertEquals(DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT, lockscreen.metadataArtistSizePercent)
    }

    @Test
    fun outOfRangeSongInfoArtistSizeFallsBackToDefault() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(metadataArtistSizePercent = 0),
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(metadataArtistSizePercent = 400)
                )
            )
        )

        assertEquals(
            DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT,
            compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).metadataArtistSizePercent
        )
        assertEquals(
            DEFAULT_SONG_INFO_ARTIST_SIZE_PERCENT,
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).metadataArtistSizePercent
        )
    }

    @Test
    fun metadataSizeClampsAndFuriganaPreferenceSurvivesValidation() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        metadataSizePercent = 900,
                        rubyVisible = false
                    )
                )
            )
        )
        val validated = SystemUiCustomizationValidator.validate(compiled)!!
            .profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertEquals(200, validated.metadataSizePercent)
        assertFalse(validated.rubyVisible)
    }

    @Test
    fun lyricLineLimitAndSecondaryBrightnessCompileWithSafeFallback() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        lyricLineLimit = 0,
                        secondaryTextBright = false
                    )
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertEquals(0, compiled.lyricLineLimit)
        assertFalse(compiled.secondaryTextBright)
        assertEquals(
            DEFAULT_LYRIC_LINE_LIMIT,
            SceneCompiler.compile(
                CustomizationDocument(
                    profiles = mapOf(
                        SceneCompiler.SURFACE_AOD to SurfaceProfile(lyricLineLimit = 99)
                    )
                )
            ).profiles.getValue(SceneCompiler.SURFACE_AOD).lyricLineLimit
        )
    }

    @Test
    fun betterLyricsAnimationCompilesValidatesOnBothSurfacesAndFallsBackForUnknown() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(animation = "BetterLyrics"),
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        enabled = true,
                        animation = "BetterLyrics"
                    )
                )
            )
        )

        // 新档在息屏与锁屏两表面原样通过编译与 SystemUI 二次校验(共用同一画布词表)。
        val validated = SystemUiCustomizationValidator.validate(compiled)!!
        listOf(SceneCompiler.SURFACE_AOD, SceneCompiler.SURFACE_LOCKSCREEN).forEach { surface ->
            assertEquals("BetterLyrics", validated.profiles.getValue(surface).animation)
        }

        // 词表外值保持历史兜底:回落 Gradient(经 SystemUI 校验仍成立)。
        val unknown = compiled.copy(
            profiles = compiled.profiles + (
                SceneCompiler.SURFACE_AOD to compiled.profiles
                    .getValue(SceneCompiler.SURFACE_AOD)
                    .copy(animation = "Spotlight word")
                )
        )
        assertEquals(
            "Gradient",
            SystemUiCustomizationValidator.validate(unknown)!!.profiles
                .getValue(SceneCompiler.SURFACE_AOD).animation
        )
    }

    @Test
    fun lineLevelSweepDirectionIsCompiledAndValidated() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        lineSyncFillMode = "Left to right (main only)"
                    )
                )
            )
        )
        val validated = SystemUiCustomizationValidator.validate(compiled)!!

        assertEquals(
            "Left to right (main only)",
            validated.profiles.getValue(SceneCompiler.SURFACE_AOD).lineSyncFillMode
        )
        assertEquals(
            "Left to right (whole block)",
            SystemUiCustomizationValidator.validate(
                compiled.copy(
                    profiles = compiled.profiles + (
                        SceneCompiler.SURFACE_AOD to compiled.profiles
                            .getValue(SceneCompiler.SURFACE_AOD)
                            .copy(lineSyncFillMode = "Left to right (whole block)")
                        )
                )
            )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineSyncFillMode
        )
        assertEquals(
            "Left to right (main only)",
            SystemUiCustomizationValidator.validate(
                compiled.copy(
                    profiles = compiled.profiles + (
                        SceneCompiler.SURFACE_AOD to compiled.profiles
                            .getValue(SceneCompiler.SURFACE_AOD)
                            .copy(lineSyncFillMode = "Left to right")
                        )
                )
            )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineSyncFillMode
        )
        assertEquals(
            "None",
            SystemUiCustomizationValidator.validate(
                compiled.copy(
                    profiles = compiled.profiles + (
                        SceneCompiler.SURFACE_AOD to compiled.profiles
                            .getValue(SceneCompiler.SURFACE_AOD)
                            .copy(lineSyncFillMode = "None")
                        )
                )
            )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineSyncFillMode
        )
        assertEquals(
            "Left to right (main only)",
            SystemUiCustomizationValidator.validate(
                compiled.copy(
                    profiles = compiled.profiles + (
                        SceneCompiler.SURFACE_AOD to compiled.profiles
                            .getValue(SceneCompiler.SURFACE_AOD)
                            .copy(lineSyncFillMode = "Diagonal")
                        )
                )
            )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineSyncFillMode
        )
    }

    @Test
    fun lineTransitionCompilesAndValidatesWithAutoFallback() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(lineTransition = "Slide left")
                )
            )
        )
        val validated = SystemUiCustomizationValidator.validate(compiled)!!

        assertEquals(
            "Slide left",
            validated.profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransition
        )
        // "Auto"(跟随源)自身保留
        assertEquals(
            LINE_TRANSITION_AUTO,
            SystemUiCustomizationValidator.validate(
                compiled.copy(
                    profiles = compiled.profiles + (
                        SceneCompiler.SURFACE_AOD to compiled.profiles
                            .getValue(SceneCompiler.SURFACE_AOD)
                            .copy(lineTransition = LINE_TRANSITION_AUTO)
                        )
                )
            )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransition
        )
        // 未知值兜底 "Auto",与 normalizeLineTransition 一致(不引入非法词进 SystemUI)
        assertEquals(
            LINE_TRANSITION_AUTO,
            SystemUiCustomizationValidator.validate(
                compiled.copy(
                    profiles = compiled.profiles + (
                        SceneCompiler.SURFACE_AOD to compiled.profiles
                            .getValue(SceneCompiler.SURFACE_AOD)
                            .copy(lineTransition = "Diagonal")
                        )
                )
            )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransition
        )
        // 词表内可选项逐一原样通过(历史档 + HyperLyric 预设 id;"Slide left" 上面已验)
        for (mode in LINE_TRANSITION_MODES.filter { it != LINE_TRANSITION_AUTO && it != "Slide left" }) {
            assertEquals(
                mode,
                SystemUiCustomizationValidator.validate(
                    compiled.copy(
                        profiles = compiled.profiles + (
                            SceneCompiler.SURFACE_AOD to compiled.profiles
                                .getValue(SceneCompiler.SURFACE_AOD)
                                .copy(lineTransition = mode)
                            )
                    )
                )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransition
            )
        }
        // #95 短名档归一到同配方预设 id(compile 与 validate 同规则,wire 不触发重写拒收)
        for ((alias, canonicalId) in mapOf(
            "Fade left" to "fade_out_left_fade_in_right",
            "Landing" to "fade_out_left_landing",
            "Slide swap" to "slide_out_left_slide_in_right"
        )) {
            assertEquals(
                canonicalId,
                SystemUiCustomizationValidator.validate(
                    compiled.copy(
                        profiles = compiled.profiles + (
                            SceneCompiler.SURFACE_AOD to compiled.profiles
                                .getValue(SceneCompiler.SURFACE_AOD)
                                .copy(lineTransition = alias)
                            )
                    )
                )!!.profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransition
            )
        }
        // canonicalize 往返同样必须保住字段(compile -> toSurfaceProfile 逐字段重建)。
        val canonical = CustomizationRepository.canonicalizeDocument(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(lineTransition = "Slide left")
                )
            )
        )!!
        assertEquals(
            "Slide left",
            canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransition
        )
    }

    @Test
    fun lineTransitionSpeedCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 换行动画速率必须穿过 compile、SystemUI 二次校验与仓库 canonicalize 往返
        // (compile -> toSurfaceProfile 逐字段重建):任一环节漏字段都会让设置保存后
        // 弹回 Normal(逐字段重建映射的经典回归面)。
        val document = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(lineTransitionSpeed = "Fast")
            )
        )
        val compiled = SceneCompiler.compile(document).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("Fast", compiled.lineTransitionSpeed)

        val validated = SystemUiCustomizationValidator.validate(SceneCompiler.compile(document))!!
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("Fast", validated.lineTransitionSpeed)

        val canonical = CustomizationRepository.canonicalizeDocument(document)!!
        assertEquals("Fast", canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransitionSpeed)
        // 默认文档保持 Normal:不改变既有用户的速率。
        assertEquals(
            LINE_TRANSITION_SPEED_NORMAL,
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
                .profiles.getValue(SceneCompiler.SURFACE_AOD).lineTransitionSpeed
        )
        // 非法值兜底 Normal,与 normalizeLineTransitionSpeed 一致(不引入非法词进 SystemUI)。
        val dirty = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(lineTransitionSpeed = "warp")
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals(LINE_TRANSITION_SPEED_NORMAL, dirty.lineTransitionSpeed)
    }

    @Test
    fun schemaRejectsOversizeAndExecutableReferencesButIgnoresUnknownFields() {
        assertNull(SceneCompiler.decodeDocument("x".repeat(SceneCompiler.MAX_CONFIG_BYTES + 1)))
        assertNull(SceneCompiler.decodeDocument("""{"version":1,"name":"file:///tmp/x"}"""))
        assertNull(
            SceneCompiler.decodeDocument(
                """{"version":1,"name":"https\u003a//example.invalid/profile"}"""
            )
        )
        assertNull(SceneCompiler.decodeDocument("""{"version":1,"className":"Injected"}"""))
        assertNotNull(
            SceneCompiler.decodeDocument(
                """{"version":1,"id":"safe","unknown":{"nested":true}}"""
            )
        )
    }

    @Test
    fun revisionHashIsStableAndChangesWithProfile() {
        val first = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        val same = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        val changed = SceneCompiler.compile(
            SceneCompiler.safeDefaultDocument().copy(linkSurfaces = true)
        )

        assertEquals(first.hash, same.hash)
        assertEquals(first.revision, same.revision)
        assertNotEquals(first.hash, changed.hash)
    }

    @Test
    fun linkedCompilerDerivesOneStyleButPreservesEnableFlags() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                linkSurfaces = true,
                profiles = mapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        enabled = false,
                        alignment = "start"
                    ),
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        enabled = true,
                        alignment = "end"
                    )
                )
            )
        )

        assertEquals(
            "end",
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).alignment
        )
        assertFalse(compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).enabled)
        assertTrue(compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).enabled)
        assertEquals(
            "card",
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).backgroundStyle
        )
        assertEquals("none", compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).backgroundStyle)
    }

    @Test
    fun linkedStylingStillPreservesSurfaceSpecificMetadataVisibility() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                linkSurfaces = true,
                profiles = mapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        metadataVisible = false,
                        widgets = listOf(WidgetSpec("lyrics"))
                    ),
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        metadataVisible = true,
                        widgets = listOf(WidgetSpec("lyrics"), WidgetSpec("metadata", optional = true))
                    )
                )
            )
        )

        assertFalse(compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).metadataVisible)
        assertTrue(compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).metadataVisible)
    }

    @Test
    fun systemUiValidationPreservesLockscreenOnlyCardAndSafeCollisionPolicy() {
        val compiled = SceneCompiler.compile(
            SceneCompiler.safeDefaultDocument().copy(
                linkSurfaces = true,
                profiles = SceneCompiler.safeDefaultDocument().profiles +
                    (SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        collisionPolicy = "avoid",
                        backgroundStyle = "card"
                    ))
            )
        )
        val validated = SystemUiCustomizationValidator.validate(compiled)!!
        val lockscreen = validated.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val aod = validated.profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertEquals("avoid", lockscreen.collisionPolicy)
        assertEquals("card", lockscreen.backgroundStyle)
        assertEquals("none", aod.backgroundStyle)
    }

    @Test
    fun systemUiValidatorReappliesRegistryAndAodLimits() {
        val compiled = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        val aod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            widgets = listOf(WidgetSpec("unknown"), WidgetSpec("artwork_accent")),
            maxHeightFraction = 1f
        )
        val validated = SystemUiCustomizationValidator.validate(
            compiled.copy(profiles = compiled.profiles + (SceneCompiler.SURFACE_AOD to aod))
        )!!.profiles.getValue(SceneCompiler.SURFACE_AOD)

        assertEquals(listOf("lyrics"), validated.widgets.map { it.type })
        assertEquals(0.9f, validated.maxHeightFraction)
        assertNotNull(WidgetRendererRegistry.renderer("lyrics"))
        assertNull(WidgetRendererRegistry.renderer("arbitrary_class"))
    }

    @Test
    fun linkedLockScreenCardAppearanceIsNotOverriddenByAod() {
        // linkSurfaces=true 时锁屏卡片背景应保留锁屏自己的颜色/透明度,
        // 而不是被 AOD 的 cardAlpha/cardColor 覆盖(回归:调整锁屏卡片无效)。
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                linkSurfaces = true,
                profiles = mapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        backgroundStyle = "card",
                        cardAlpha = 30,
                        cardColor = "accent",
                        cardMaterial = "liquid_glass",
                        cardHdrHighlight = true,
                        cardMaterialAlpha = 55,
                        cardMaterialTuning = CardMaterialTuning(
                            edgeThickness = 30,
                            refraction = 25,
                            reflectionStrength = 80,
                            darker = 40,
                            lightDirection = 123,
                            dispersion = 60,
                            blendColor = "#112233",
                            blendOpacity = 40,
                            softLight = 5f,
                            backgroundSaturation = -10f
                        )
                    ),
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        backgroundStyle = "none",
                        cardAlpha = 90,
                        cardColor = "black"
                    )
                )
            )
        )
        val lockscreen = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals("card", lockscreen.backgroundStyle)
        assertEquals(30, lockscreen.cardAlpha)
        assertEquals("accent", lockscreen.cardColor)
        assertEquals("liquid_glass", lockscreen.cardMaterial)
        assertTrue(lockscreen.cardHdrHighlight)
        assertEquals(55, lockscreen.cardMaterialAlpha)
        assertEquals(30, lockscreen.cardMaterialTuning.edgeThickness)
        assertEquals(123, lockscreen.cardMaterialTuning.lightDirection)
        assertEquals("#112233", lockscreen.cardMaterialTuning.blendColor)
        assertEquals(40, lockscreen.cardMaterialTuning.blendOpacity)

        // 运行时验证器在 linkSurfaces=true 时同样必须保留锁屏卡片的颜色/透明度,
        // 而不是回退到 AOD 取值(回归:锁屏卡片颜色/透明度调整无效)。
        val validated = SystemUiCustomizationValidator.validate(compiled)!!
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals("card", validated.backgroundStyle)
        assertEquals(30, validated.cardAlpha)
        assertEquals("accent", validated.cardColor)
        assertEquals("liquid_glass", validated.cardMaterial)
        assertTrue(validated.cardHdrHighlight)
        assertEquals(55, validated.cardMaterialAlpha)
        assertEquals(lockscreen.cardMaterialTuning, validated.cardMaterialTuning)
    }

    @Test
    fun cardAlphaAndColorAreClampedAndFallenBackOnCompile() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        backgroundStyle = "card",
                        cardAlpha = 999,
                        cardColor = "neon_pink"
                    )
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)

        assertEquals(100, compiled.cardAlpha)
        assertEquals(DEFAULT_CARD_COLOR, compiled.cardColor)
        assertEquals(
            0,
            SceneCompiler.compile(
                CustomizationDocument(
                    profiles = mapOf(
                        SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                            backgroundStyle = "card",
                            cardAlpha = -20
                        )
                    )
                )
            ).profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).cardAlpha
        )
    }

    @Test
    fun cardMaterialFallsBackToSolidAndSurvivesValidation() {
        val bundle = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        backgroundStyle = "card",
                        cardMaterial = "neon_liquid",
                        cardHdrHighlight = true,
                        cardMaterialAlpha = 150
                    )
                )
            )
        )
        val compiled = bundle.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals(DEFAULT_CARD_MATERIAL, compiled.cardMaterial)
        assertTrue(compiled.cardHdrHighlight)
        assertEquals(100, compiled.cardMaterialAlpha)

        val validated = SystemUiCustomizationValidator.validate(bundle)!!
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals(DEFAULT_CARD_MATERIAL, validated.cardMaterial)
        assertTrue(validated.cardHdrHighlight)
        assertEquals(100, validated.cardMaterialAlpha)
    }

    @Test
    fun cardMaterialTuningIsClampedAndInvalidColorFallsBack() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        backgroundStyle = "card",
                        cardMaterial = "soft_glass",
                        cardMaterialTuning = CardMaterialTuning(
                            edgeThickness = 999,
                            refraction = -5,
                            reflectionStrength = 999,
                            darker = -1,
                            lightDirection = -10,
                            dispersion = 999,
                            blendColor = "not-a-color",
                            blendOpacity = 999,
                            softLight = 99f,
                            saturation = -99f,
                            transparency = 99f,
                            softEdgeThickness = 999f,
                            directionalLightIntensity = -99f,
                            backgroundBrightness = 999f
                        )
                    )
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).cardMaterialTuning

        assertEquals(40, compiled.edgeThickness)
        assertEquals(0, compiled.refraction)
        assertEquals(100, compiled.reflectionStrength)
        assertEquals(0, compiled.darker)
        assertEquals(350, compiled.lightDirection)
        assertEquals(100, compiled.dispersion)
        assertEquals("#FFFFFF", compiled.blendColor)
        assertEquals(100, compiled.blendOpacity)
        assertEquals(50f, compiled.softLight, 0.001f)
        assertEquals(-50f, compiled.saturation, 0.001f)
        assertEquals(50f, compiled.transparency, 0.001f)
        assertEquals(50f, compiled.softEdgeThickness, 0.001f)
        assertEquals(-50f, compiled.directionalLightIntensity, 0.001f)
        assertEquals(50f, compiled.backgroundBrightness, 0.001f)
    }

    @Test
    fun defaultCardMaterialTuningStaysOutOfSerializedConfig() {
        val json = kotlinx.serialization.json.Json {
            encodeDefaults = true
            explicitNulls = false
        }.encodeToString(
            SurfaceProfile.serializer(),
            SurfaceProfile(backgroundStyle = "card", cardMaterial = "liquid_glass")
        )
        assertFalse(json.contains("cardMaterialTuning"))
    }

    @Test
    fun nonDefaultCardMaterialTuningSurvivesDocumentRoundTrip() {
        val tuning = CardMaterialTuning(
            edgeThickness = 33,
            refraction = 27,
            reflectionStrength = 88,
            lightDirection = 123,
            blendColor = "#123456",
            blendOpacity = 70,
            softLight = 9f
        )
        val document = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    backgroundStyle = "card",
                    cardMaterial = "liquid_glass",
                    cardMaterialTuning = tuning
                )
            )
        )
        val raw = SceneCompiler.json.encodeToString(
            CustomizationDocument.serializer(),
            document
        )
        val decoded = SceneCompiler.decodeDocument(raw)!!
        assertEquals(
            33,
            decoded.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
                .cardMaterialTuning.edgeThickness
        )
        val compiled = SceneCompiler.compile(decoded)
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals(33, compiled.cardMaterialTuning.edgeThickness)
        assertEquals(70, compiled.cardMaterialTuning.blendOpacity)
        assertEquals("#123456", compiled.cardMaterialTuning.blendColor)

        val canonical = CustomizationRepository.canonicalizeDocument(document)!!
        assertEquals(
            33,
            canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
                .cardMaterialTuning.edgeThickness
        )
    }

    @Test
    fun cardAlphaAndColorSurviveSystemUiValidationForEachPresetToken() {
        CARD_COLOR_VALUES.forEach { token ->
            val compiled = SceneCompiler.compile(
                CustomizationDocument(
                    profiles = mapOf(
                        SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                            backgroundStyle = "card",
                            cardAlpha = 42,
                            cardColor = token
                        )
                    )
                )
            )
            val validated = SystemUiCustomizationValidator.validate(compiled)!!
                .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)

            assertEquals(token, validated.cardColor)
            assertEquals(42, validated.cardAlpha)
            assertEquals("card", validated.backgroundStyle)
        }
    }

    @Test
    fun cardAlphaAndColorSurviveCanonicalizeRoundTrip() {
        // 仓库保存/加载会对文档做 canonicalize 往返(compile -> toSurfaceProfile)。
        // 回归:锁屏卡片颜色/透明度经往返后必须保留,否则滑条拖动会立刻弹回默认。
        val document = CustomizationDocument(
            linkSurfaces = true,
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    backgroundStyle = "none",
                    cardAlpha = 90,
                    cardColor = "black"
                ),
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    backgroundStyle = "card",
                    cardAlpha = 30,
                    cardColor = "accent"
                )
            )
        )
        val canonical = CustomizationRepository.canonicalizeDocument(document)!!
        val lockscreen = canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals("card", lockscreen.backgroundStyle)
        assertEquals(30, lockscreen.cardAlpha)
        assertEquals("accent", lockscreen.cardColor)
    }

    @Test
    fun secondaryNextLineCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 辅助文字显示第二行歌词开关必须穿过 compile、SystemUI 二次校验与仓库
        // canonicalize 往返(compile -> toSurfaceProfile):任一环节漏字段都会让开关
        // 保存后弹回关闭(逐字段重建映射的经典回归面)。
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(secondaryNextLine = true)
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(compiled.secondaryNextLine)

        val validated = SystemUiCustomizationValidator.validate(
            SceneCompiler.compile(
                CustomizationDocument(
                    profiles = mapOf(
                        SceneCompiler.SURFACE_AOD to SurfaceProfile(secondaryNextLine = true)
                    )
                )
            )
        )!!.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(validated.secondaryNextLine)

        val canonical = CustomizationRepository.canonicalizeDocument(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(secondaryNextLine = true)
                )
            )
        )!!
        assertTrue(canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).secondaryNextLine)
        // 默认文档保持关闭:不改变既有用户的呈现。
        assertFalse(
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
                .profiles.getValue(SceneCompiler.SURFACE_AOD).secondaryNextLine
        )
    }

    @Test
    fun nextLineAuxCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 「显示第二行辅助文字」开关必须穿过 compile、SystemUI 二次校验与仓库 canonicalize
        // 往返(compile -> toSurfaceProfile):任一环节漏字段都会让开关保存后弹回关闭。
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(nextLineAux = true)
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(compiled.nextLineAux)

        val validated = SystemUiCustomizationValidator.validate(
            SceneCompiler.compile(
                CustomizationDocument(
                    profiles = mapOf(
                        SceneCompiler.SURFACE_AOD to SurfaceProfile(nextLineAux = true)
                    )
                )
            )
        )!!.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertTrue(validated.nextLineAux)

        val canonical = CustomizationRepository.canonicalizeDocument(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(nextLineAux = true)
                )
            )
        )!!
        assertTrue(canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).nextLineAux)
        // 默认文档保持关闭:不改变既有用户的呈现。
        assertFalse(
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
                .profiles.getValue(SceneCompiler.SURFACE_AOD).nextLineAux
        )
    }

    @Test
    fun secondaryWordKaraokeCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 辅助文字逐字效果开关必须穿过 compile、SystemUI 二次校验与仓库 canonicalize 往返
        // (compile -> toSurfaceProfile):任一环节漏字段都会让开关保存后弹回关闭;并且
        // 它是 per-surface 的——只开一面时另一面必须保持关闭(与 secondaryNextLine 同回归面)。
        val document = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(secondaryWordKaraoke = true)
            )
        )
        val compiled = SceneCompiler.compile(document)
        assertTrue(compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).secondaryWordKaraoke)
        assertFalse(compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).secondaryWordKaraoke)

        val validated = SystemUiCustomizationValidator.validate(SceneCompiler.compile(document))!!
        assertTrue(validated.profiles.getValue(SceneCompiler.SURFACE_AOD).secondaryWordKaraoke)

        val canonical = CustomizationRepository.canonicalizeDocument(document)!!
        assertTrue(canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).secondaryWordKaraoke)
        assertFalse(canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).secondaryWordKaraoke)
        // 默认文档保持关闭:不改变既有用户的辅助文字呈现。
        assertFalse(
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
                .profiles.getValue(SceneCompiler.SURFACE_AOD).secondaryWordKaraoke
        )
    }

    @Test
    fun rowAlignmentsCompileValidateAndSurviveCanonicalizeRoundTrip() {
        // 歌曲信息/第二行歌词独立对齐必须穿过 compile、SystemUI 二次校验与仓库
        // canonicalize 往返(compile -> toSurfaceProfile):任一环节漏字段都会让设置
        // 保存后弹回 auto(逐字段重建映射的经典回归面)。
        val document = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    metadataAlignment = "center",
                    nextLineAlignment = "end"
                )
            )
        )
        val compiled = SceneCompiler.compile(document).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("center", compiled.metadataAlignment)
        assertEquals("end", compiled.nextLineAlignment)

        val validated = SystemUiCustomizationValidator.validate(SceneCompiler.compile(document))!!
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("center", validated.metadataAlignment)
        assertEquals("end", validated.nextLineAlignment)

        val canonical = CustomizationRepository.canonicalizeDocument(document)!!
        assertEquals("center", canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).metadataAlignment)
        assertEquals("end", canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).nextLineAlignment)
        // 默认文档保持 auto:不改变既有用户的呈现。
        val safe = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("auto", safe.metadataAlignment)
        assertEquals("auto", safe.nextLineAlignment)
        // 非法值回落 auto(与主对齐 ALIGNMENTS 白名单同规则)。
        val dirty = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        metadataAlignment = "bogus",
                        nextLineAlignment = "diagonal"
                    )
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("auto", dirty.metadataAlignment)
        assertEquals("auto", dirty.nextLineAlignment)
    }

    @Test
    fun duetAlignmentCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 对唱分侧开关必须穿过 compile、SystemUI 二次校验与仓库 canonicalize 往返
        // (compile -> toSurfaceProfile):关闭状态是「与默认不同」的值,漏字段会被
        // 逐字段重建映射静默弹回默认(开启),这正是 secondaryNextLine 的经典回归面。
        val off = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(duetAlignment = false)
            )
        )
        assertFalse(SceneCompiler.compile(off).profiles.getValue(SceneCompiler.SURFACE_AOD).duetAlignment)
        assertFalse(
            SystemUiCustomizationValidator.validate(SceneCompiler.compile(off))!!
                .profiles.getValue(SceneCompiler.SURFACE_AOD).duetAlignment
        )
        assertFalse(
            CustomizationRepository.canonicalizeDocument(off)!!
                .profiles.getValue(SceneCompiler.SURFACE_AOD).duetAlignment
        )
        // 默认文档保持开启:对唱分侧是既有 alignedRight 渲染语义的默认延续。
        assertTrue(
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
                .profiles.getValue(SceneCompiler.SURFACE_AOD).duetAlignment
        )
    }

    @Test
    fun duetMarkersCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 「识别对唱标记」是文档级全局开关:关闭状态是「与默认不同」的值,必须穿过
        // compile、SystemUI 二次校验与仓库 canonicalize 逐字段重建往返,漏字段会被
        // 静默弹回默认(开启)。
        val off = CustomizationDocument(duetMarkers = false)
        assertFalse(SceneCompiler.compile(off).duetMarkers)
        assertFalse(SystemUiCustomizationValidator.validate(SceneCompiler.compile(off))!!.duetMarkers)
        assertFalse(CustomizationRepository.canonicalizeDocument(off)!!.duetMarkers)
        // 默认文档保持开启(标记识别即对唱特性在真实内容上的输入形态)。
        assertTrue(SceneCompiler.compile(SceneCompiler.safeDefaultDocument()).duetMarkers)
    }

    @Test
    fun lyricTimeOffsetCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 「歌词时间偏移」是文档级全局数值:非零值必须穿过 compile、SystemUI 二次校验与
        // 仓库 canonicalize 逐字段重建往返,漏字段会被静默弹回默认(0)。
        val custom = CustomizationDocument(lyricTimeOffsetMs = 250)
        assertEquals(250, SceneCompiler.compile(custom).lyricTimeOffsetMs)
        assertEquals(
            250,
            SystemUiCustomizationValidator.validate(SceneCompiler.compile(custom))!!.lyricTimeOffsetMs
        )
        assertEquals(250, CustomizationRepository.canonicalizeDocument(custom)!!.lyricTimeOffsetMs)
        // fail-closed 归一:越界钳制到 ±5s、按 50ms 档四舍五入;默认文档恒为 0。
        assertEquals(
            LyricTimeOffset.MAX_OFFSET_MS,
            SceneCompiler.compile(CustomizationDocument(lyricTimeOffsetMs = 9_999)).lyricTimeOffsetMs
        )
        assertEquals(
            100,
            SceneCompiler.compile(CustomizationDocument(lyricTimeOffsetMs = 77)).lyricTimeOffsetMs
        )
        assertEquals(
            0,
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument()).lyricTimeOffsetMs
        )
    }

    @Test
    fun systemUiValidatorResetsInvalidCardColorToDefault() {
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                        backgroundStyle = "card",
                        cardColor = "black"
                    )
                )
            )
        )
        val tampered = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
            .copy(cardColor = "injected_color")
        val validated = SystemUiCustomizationValidator.validate(
            compiled.copy(
                profiles = compiled.profiles + (SceneCompiler.SURFACE_LOCKSCREEN to tampered)
            )
        )!!.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)

        assertEquals(DEFAULT_CARD_COLOR, validated.cardColor)
    }

    @Test
    fun systemUiValidatorRejectsVersionAndChangesCanonicalDigestAfterTampering() {
        val compiled = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        assertNull(SystemUiCustomizationValidator.validate(compiled.copy(version = 99)))

        val tamperedAod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD).copy(
            anchor = "screen_center",
            palette = mapOf("sungText" to "dimmed")
        )
        val validated = SystemUiCustomizationValidator.validate(
            compiled.copy(profiles = compiled.profiles + (SceneCompiler.SURFACE_AOD to tamperedAod))
        )!!

        assertEquals(
            "screen_center",
            validated.profiles.getValue(SceneCompiler.SURFACE_AOD).anchor
        )
        assertEquals(
            "dimmed",
            validated.profiles.getValue(SceneCompiler.SURFACE_AOD).palette["sungText"]
        )
        assertNotEquals(compiled.hash, validated.hash)
    }

    @Test
    fun repositoryRejectsFutureVersionAndRecoversPreviousDocument() {
        assertNull(
            CustomizationRepository.canonicalizeDocument(
                SceneCompiler.safeDefaultDocument().copy(version = CURRENT_CUSTOMIZATION_VERSION + 1)
            )
        )
        val previous = SceneCompiler.safeDefaultDocument().copy(name = "Previous")
        val previousRaw = SceneCompiler.json.encodeToString(previous)
        val recovered = CustomizationRepository.recoverDocument(
            currentRaw = "{broken",
            previousRaw = previousRaw,
            legacy = AodRenderConfig()
        )

        assertEquals("Previous", recovered.name)
    }

    @Test
    fun placementHidesOptionalWidgetsBeforePrimaryLyric() {
        val profile = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
            .copy(enabled = true, maxHeightFraction = 1f)
        val lyric = WidgetSpec("lyrics")
        val metadata = WidgetSpec("metadata", optional = true)
        val resolved = PlacementEngine.resolve(
            profile,
            PlacementEnvironment(
                safeCanvas = PlacementRect(0f, 0f, 1000f, 500f),
                stockClockBottom = 100f,
                bottomReserveTop = 300f
            ),
            listOf(WidgetMeasurement(lyric, 160f), WidgetMeasurement(metadata, 80f)),
            minimumLyricHeight = 100f
        )

        assertNotNull(resolved.contentRect)
        assertEquals(listOf("lyrics"), resolved.visibleWidgets.map { it.type })
        assertEquals(listOf("metadata"), resolved.hiddenWidgets.map { it.type })
    }

    @Test
    fun placementShrinksPrimaryLyricToMinimumAfterOptionalWidgetsHide() {
        val profile = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
            .copy(enabled = true, maxHeightFraction = 1f)
        val resolved = PlacementEngine.resolve(
            profile,
            PlacementEnvironment(
                safeCanvas = PlacementRect(0f, 0f, 1_000f, 500f),
                stockClockBottom = 100f,
                bottomReserveTop = 250f
            ),
            listOf(
                WidgetMeasurement(WidgetSpec("lyrics"), 240f),
                WidgetMeasurement(WidgetSpec("metadata", optional = true), 60f)
            ),
            minimumLyricHeight = 100f
        )

        assertEquals(150f, resolved.contentRect?.height)
        assertEquals(listOf("lyrics"), resolved.visibleWidgets.map { it.type })
    }

    @Test
    fun metadataPartsAndSeparatorCompileThroughAndNormalize() {
        val document = SceneCompiler.safeDefaultDocument().copy(
            metadataParts = "album,title,bogus",
            metadataSeparators = "dot"
        )
        val compiled = SceneCompiler.compile(document)
        // 顺序保留(album→title),两个部分一个槽位。
        assertEquals("album,title", compiled.metadataParts)
        assertEquals("dot", compiled.metadataSeparators)

        val invalid = SceneCompiler.compile(
            document.copy(metadataParts = "bogus", metadataSeparators = "unknown")
        )
        assertEquals(METADATA_PARTS_DEFAULT, invalid.metadataParts)
        assertEquals(METADATA_SEPARATOR_NEWLINE, invalid.metadataSeparators)

        // SystemUI 侧校验同样收敛新字段,防止越界配置经 wire 落地。
        val validated = SystemUiCustomizationValidator.validate(compiled)
        assertNotNull(validated)
        assertEquals("album,title", validated?.metadataParts)
        assertEquals("dot", validated?.metadataSeparators)
    }

    @Test
    fun metadataSeparatorsResizeToGapCountThroughCompile() {
        val document = SceneCompiler.safeDefaultDocument().copy(
            metadataParts = "artist,title,album",
            metadataSeparators = "dot"
        )
        val compiled = SceneCompiler.compile(document)
        assertEquals("artist,title,album", compiled.metadataParts)
        // 三个部分两个槽位:缺项补默认换行。
        assertEquals("dot,newline", compiled.metadataSeparators)
        assertEquals("dot,newline", CustomizationRepository.canonicalizeDocument(document)!!.metadataSeparators)
    }

    @Test
    fun contentSettingsArePerSurfaceAcrossCompileValidateAndCanonicalize() {
        // 「歌曲信息内容」与「识别对唱标记」per-surface:息屏显式设置、锁屏未设置时继承文档级,
        // 编译后两面各自解析、互不联动,并穿过 SystemUI 校验与仓库 canonicalize 往返。
        val document = SceneCompiler.safeDefaultDocument().copy(
            metadataParts = "title,artist",
            metadataSeparators = "dot",
            duetMarkers = true,
            hideAlbumWhenSameAsTitle = true,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    metadataParts = "album,title",
                    metadataSeparators = "newline",
                    duetMarkers = false,
                    hideAlbumWhenSameAsTitle = false
                )
            )
        )
        val compiled = SceneCompiler.compile(document)
        val lockscreen = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val aod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)

        // 息屏按本面设置;锁屏未显式设置时继承文档级默认值。
        assertEquals("album,title", aod.metadataParts)
        assertEquals("newline", aod.metadataSeparators)
        assertFalse(aod.duetMarkers)
        assertFalse(aod.hideAlbumWhenSameAsTitle)
        assertEquals("title,artist", lockscreen.metadataParts)
        assertEquals("dot", lockscreen.metadataSeparators)
        assertTrue(lockscreen.duetMarkers)
        assertTrue(lockscreen.hideAlbumWhenSameAsTitle)

        // 校验器与编译同源归一(不改写),否则 wire 的 validate_rewrote_fields 会拒收。
        assertEquals(compiled, SystemUiCustomizationValidator.validate(compiled))

        // canonicalize 往返后按面独立性保持(锁屏继承值落为显式值,但两面仍各不相同)。
        val canonical = CustomizationRepository.canonicalizeDocument(document)!!
        val canonicalAod = canonical.profiles.getValue(SceneCompiler.SURFACE_AOD)
        val canonicalLockscreen = canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals("album,title", canonicalAod.metadataParts)
        assertEquals(false, canonicalAod.duetMarkers)
        assertEquals(false, canonicalAod.hideAlbumWhenSameAsTitle)
        assertEquals("title,artist", canonicalLockscreen.metadataParts)
        assertEquals(true, canonicalLockscreen.duetMarkers)
        assertEquals(true, canonicalLockscreen.hideAlbumWhenSameAsTitle)
    }

    @Test
    fun legacySingleSeparatorSeedsEveryGapOnce() {
        // 旧文档只带单一分隔符:迁移时按当时槽位重复展开,并清空载体(只播种一次)。
        val legacy = SceneCompiler.safeDefaultDocument().copy(
            metadataParts = "title,artist,album",
            metadataSeparator = "dot"
        )
        val migrated = CustomizationRepository.migrateDocument(legacy)!!
        assertEquals("dot,dot", migrated.metadataSeparators)
        assertNull(migrated.metadataSeparator)

        // 已迁移文档二次迁移不变(载体已清空),用户后续逐槽选择不被覆盖。
        val diverged = migrated.copy(metadataSeparators = "dot,newline")
        val reloaded = CustomizationRepository.migrateDocument(diverged)!!
        assertEquals("dot,newline", reloaded.metadataSeparators)
    }

    @Test
    fun artworkSettingsArePerSurfaceAcrossCompileValidateAndCanonicalize() {
        val document = SceneCompiler.safeDefaultDocument().copy(
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    artworkVisible = true,
                    artworkShape = ARTWORK_SHAPE_CIRCLE,
                    artworkSpin = true,
                    artworkSpinWhenPaused = true,
                    artworkAdaptiveScale = false,
                    artworkSizeDp = 48
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(artworkVisible = false)
            )
        )
        val compiled = SceneCompiler.compile(document)
        val lockscreen = compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val aod = compiled.profiles.getValue(SceneCompiler.SURFACE_AOD)

        // per-surface:锁屏开(圆形旋转)、息屏关,互不联动。
        assertEquals(true, lockscreen.artworkVisible)
        assertEquals(ARTWORK_SHAPE_CIRCLE, lockscreen.artworkShape)
        assertEquals(true, lockscreen.artworkSpin)
        assertEquals(true, lockscreen.artworkSpinWhenPaused)
        assertEquals(false, lockscreen.artworkAdaptiveScale)
        assertEquals(48, lockscreen.artworkSizeDp)
        assertEquals(false, aod.artworkVisible)
        assertEquals(false, aod.artworkSpinWhenPaused)
        assertEquals(ARTWORK_SHAPE_SQUARE, aod.artworkShape)
        assertEquals(false, aod.artworkSpin)
        assertEquals(true, aod.artworkAdaptiveScale)
        assertEquals(ARTWORK_SIZE_DEFAULT_DP, aod.artworkSizeDp)

        // 校验器与编译同源归一(不改写),否则 wire 的 validate_rewrote_fields 会拒收。
        assertEquals(compiled, SystemUiCustomizationValidator.validate(compiled))

        // 回写文档(defaults→canonical)后两面仍各自独立,文档级迁移载体保持清空。
        val canonical = CustomizationRepository.canonicalizeDocument(document)!!
        assertEquals(
            true,
            canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).artworkVisible
        )
        assertEquals(
            true,
            canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).artworkSpinWhenPaused
        )
        assertEquals(
            false,
            canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).artworkAdaptiveScale
        )
        assertEquals(
            48,
            canonical.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).artworkSizeDp
        )
        assertEquals(
            false,
            canonical.profiles.getValue(SceneCompiler.SURFACE_AOD).artworkVisible
        )
        assertNull(canonical.artworkVisible)
        assertNull(canonical.artworkShape)
        assertNull(canonical.artworkSpin)
    }

    @Test
    fun legacyDocumentLevelArtworkSeedsBothSurfacesOnce() {
        // 旧版(文档级)三项全局设置:首次读取播种到两个曲面,载体清空后不再播种。
        val legacy = SceneCompiler.safeDefaultDocument().copy(
            artworkVisible = true,
            artworkShape = ARTWORK_SHAPE_CIRCLE,
            artworkSpin = true
        )
        val migrated = CustomizationRepository.migrateDocument(legacy)!!
        listOf(SceneCompiler.SURFACE_LOCKSCREEN, SceneCompiler.SURFACE_AOD).forEach { surface ->
            val profile = migrated.profiles.getValue(surface)
            assertEquals(true, profile.artworkVisible)
            assertEquals(ARTWORK_SHAPE_CIRCLE, profile.artworkShape)
            assertEquals(true, profile.artworkSpin)
        }
        assertNull(migrated.artworkVisible)
        assertNull(migrated.artworkShape)
        assertNull(migrated.artworkSpin)

        // 已播种文档(载体为空)二次迁移原样通过,不覆盖用户后续的 per-surface 选择。
        val diverged = migrated.copy(
            profiles = migrated.profiles + (
                SceneCompiler.SURFACE_AOD to migrated.profiles
                    .getValue(SceneCompiler.SURFACE_AOD)
                    .copy(artworkVisible = false)
                )
        )
        val reloaded = CustomizationRepository.migrateDocument(diverged)!!
        assertEquals(
            false,
            reloaded.profiles.getValue(SceneCompiler.SURFACE_AOD).artworkVisible
        )
        assertEquals(
            true,
            reloaded.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).artworkVisible
        )
    }

    @Test
    fun duetConcurrentCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 对唱并发行开关必须穿过 compile、SystemUI 二次校验与仓库 canonicalize 往返:
        // 关闭状态是「与默认不同」的值,漏字段会被逐字段重建映射静默弹回默认(开启),
        // 这正是 secondaryNextLine/duetAlignment 的经典回归面。
        val off = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(duetConcurrent = false)
            )
        )
        assertFalse(
            SceneCompiler.compile(off).profiles.getValue(SceneCompiler.SURFACE_AOD).duetConcurrent
        )
        assertFalse(
            SystemUiCustomizationValidator.validate(SceneCompiler.compile(off))!!
                .profiles.getValue(SceneCompiler.SURFACE_AOD).duetConcurrent
        )
        assertFalse(
            CustomizationRepository.canonicalizeDocument(off)!!
                .profiles.getValue(SceneCompiler.SURFACE_AOD).duetConcurrent
        )
        // 默认文档保持开启(上游 duetEnabled 同值)。
        assertTrue(
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
                .profiles.getValue(SceneCompiler.SURFACE_AOD).duetConcurrent
        )
    }

    @Test
    fun interludeCountdownCompilesValidatesAndSurvivesCanonicalizeRoundTrip() {
        // 长间奏倒计时圆点开关必须穿过 compile、SystemUI 二次校验与仓库 canonicalize 往返:
        // 关闭状态是「与默认不同」的值,漏字段会被逐字段重建映射静默弹回默认(开启)。
        val off = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(interludeCountdown = false)
            )
        )
        assertFalse(
            SceneCompiler.compile(off).profiles.getValue(SceneCompiler.SURFACE_AOD)
                .interludeCountdown
        )
        assertFalse(
            SystemUiCustomizationValidator.validate(SceneCompiler.compile(off))!!
                .profiles.getValue(SceneCompiler.SURFACE_AOD).interludeCountdown
        )
        assertFalse(
            CustomizationRepository.canonicalizeDocument(off)!!
                .profiles.getValue(SceneCompiler.SURFACE_AOD).interludeCountdown
        )
        // 默认开启(参考 HyperLyric 默认档即倒计时)。
        assertTrue(
            SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
                .profiles.getValue(SceneCompiler.SURFACE_AOD).interludeCountdown
        )
    }

    @Test
    fun interludeCountdownStaysPerSurfaceWhenOnlyOneSurfaceTurnsItOff() {
        // per-surface:只关息屏时锁屏必须保持开启(改一面不联动另一面)。
        val offAod = SceneCompiler.compile(
            CustomizationDocument(
                linkSurfaces = false,
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(interludeCountdown = false)
                )
            )
        )
        assertFalse(offAod.profiles.getValue(SceneCompiler.SURFACE_AOD).interludeCountdown)
        assertTrue(
            offAod.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).interludeCountdown
        )
        val validated = SystemUiCustomizationValidator.validate(offAod)!!
        assertFalse(validated.profiles.getValue(SceneCompiler.SURFACE_AOD).interludeCountdown)
        assertTrue(
            validated.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).interludeCountdown
        )
        // linkSurfaces=true 时锁屏继承息屏值(与 linkSurfaces 的其它歌词呈现项同批)。
        val linked = SystemUiCustomizationValidator.validate(
            SceneCompiler.compile(
                CustomizationDocument(
                    linkSurfaces = true,
                    profiles = mapOf(
                        SceneCompiler.SURFACE_AOD to SurfaceProfile(interludeCountdown = false)
                    )
                )
            )
        )!!
        assertFalse(linked.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).interludeCountdown)
    }

    @Test
    fun tailTimeoutCompilesNormalizesAndSurvivesCanonicalizeRoundTrip() {
        // 尾奏超时行为/延迟必须穿过 compile、SystemUI 二次校验与仓库 canonicalize 往返:
        // 非默认值漏字段会被逐字段重建映射静默弹回默认(KEEP / 3 秒)。
        val configured = CustomizationDocument(
            profiles = mapOf(
                SceneCompiler.SURFACE_AOD to SurfaceProfile(
                    tailTimeoutBehavior = "music_info",
                    tailTimeoutDelaySeconds = 12
                )
            )
        )
        val compiled = SceneCompiler.compile(configured)
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("music_info", compiled.tailTimeoutBehavior)
        assertEquals(12, compiled.tailTimeoutDelaySeconds)

        val validated = SystemUiCustomizationValidator.validate(
            SceneCompiler.compile(configured)
        )!!.profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("music_info", validated.tailTimeoutBehavior)
        assertEquals(12, validated.tailTimeoutDelaySeconds)

        val canonical = CustomizationRepository.canonicalizeDocument(configured)!!
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("music_info", canonical.tailTimeoutBehavior)
        assertEquals(12, canonical.tailTimeoutDelaySeconds)

        // 默认值:keep / 3 秒。
        val defaults = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
            .profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("keep", defaults.tailTimeoutBehavior)
        assertEquals(3, defaults.tailTimeoutDelaySeconds)
    }

    @Test
    fun tailTimeoutNormalizesIllegalBehaviorAndClampsDelay() {
        // 非法行为回落 keep;延迟钳到 0-30。
        val compiled = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        tailTimeoutBehavior = "bogus",
                        tailTimeoutDelaySeconds = 99
                    )
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals("keep", compiled.tailTimeoutBehavior)
        assertEquals(30, compiled.tailTimeoutDelaySeconds)

        val negative = SceneCompiler.compile(
            CustomizationDocument(
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        tailTimeoutDelaySeconds = -4
                    )
                )
            )
        ).profiles.getValue(SceneCompiler.SURFACE_AOD)
        assertEquals(0, negative.tailTimeoutDelaySeconds)
    }

    @Test
    fun tailTimeoutStaysPerSurfaceAndFollowsLinkSurfaces() {
        val offAod = SceneCompiler.compile(
            CustomizationDocument(
                linkSurfaces = false,
                profiles = mapOf(
                    SceneCompiler.SURFACE_AOD to SurfaceProfile(
                        tailTimeoutBehavior = "restore_default",
                        tailTimeoutDelaySeconds = 9
                    )
                )
            )
        )
        assertEquals(
            "restore_default",
            offAod.profiles.getValue(SceneCompiler.SURFACE_AOD).tailTimeoutBehavior
        )
        assertEquals(
            "keep",
            offAod.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).tailTimeoutBehavior
        )
        assertEquals(
            3,
            offAod.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).tailTimeoutDelaySeconds
        )

        val linked = SystemUiCustomizationValidator.validate(
            SceneCompiler.compile(
                CustomizationDocument(
                    linkSurfaces = true,
                    profiles = mapOf(
                        SceneCompiler.SURFACE_AOD to SurfaceProfile(
                            tailTimeoutBehavior = "restore_default",
                            tailTimeoutDelaySeconds = 9
                        )
                    )
                )
            )
        )!!
        assertEquals(
            "restore_default",
            linked.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).tailTimeoutBehavior
        )
        assertEquals(
            9,
            linked.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).tailTimeoutDelaySeconds
        )
    }

    @Test
    fun emptyPaletteValueIsRejectedWithoutCrashing() {
        assertFalse(SceneCompiler.isAllowedPaletteValue(""))

        val document = SceneCompiler.safeDefaultDocument()
        val tampered = document.copy(
            profiles = document.profiles.mapValues { (_, profile) ->
                profile.copy(palette = mapOf("accent" to ""))
            }
        )
        val compiled = SceneCompiler.compile(tampered)
        assertTrue(compiled.profiles.values.all { it.palette.isEmpty() })
    }

}
