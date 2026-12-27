package com.eza.hyperglow.customization

import android.content.Context
import com.eza.hyperglow.aod.AodRenderConfig
import com.eza.hyperglow.aod.AodRenderPreferences
import kotlinx.serialization.encodeToString

object CustomizationRepository {
    /** SharedPreferences name holding the customization document. */
    const val PREFS = "surface_customization"
    /** SharedPreferences key holding the serialized [CustomizationDocument]. */
    const val KEY_DOCUMENT = "document_json"
    private const val KEY_PREVIOUS_DOCUMENT = "previous_document_json"
    private const val KEY_MIGRATION_VERSION = "migration_version"

    // Projection ticks run at 10 Hz while a song is playing. Keep the compiled scene in memory
    // and only decode/canonicalize when the persisted inputs change; parsing and compiling the
    // JSON document on every tick otherwise burns CPU and allocates a full profile graph.
    private var compiledCacheInitialized = false
    private var cachedCurrentRaw: String? = null
    private var cachedPreviousRaw: String? = null
    private var cachedLegacyConfig: AodRenderConfig? = null
    private var cachedCompiled: CompiledCustomization? = null

    /**
     * 文档保存/导入/重置成功后的回调(生产者侧派生缓存刷新,见 LyricProducers.onCustomizationChanged)。
     * 只读挂点:由生产者侧注册,避免 customization → producer 的包依赖。
     */
    @Volatile
    var onChange: (() -> Unit)? = null

    @Synchronized
    fun loadDocument(context: Context): CustomizationDocument {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_DOCUMENT, null)
        val current = stored?.let(::decodeCurrentDocument)
        if (current != null) {
            if (prefs.getInt(KEY_MIGRATION_VERSION, 0) != CURRENT_CUSTOMIZATION_VERSION) {
                prefs.edit()
                    .putString(KEY_DOCUMENT, SceneCompiler.json.encodeToString(current))
                    .putInt(KEY_MIGRATION_VERSION, CURRENT_CUSTOMIZATION_VERSION)
                    .commit()
            }
            return current
        }
        val previousRaw = prefs.getString(KEY_PREVIOUS_DOCUMENT, null)
        val previous = previousRaw?.let(::decodeCurrentDocument)
        if (previous != null) {
            prefs.edit()
                .putString(KEY_DOCUMENT, SceneCompiler.json.encodeToString(previous))
                .putInt(KEY_MIGRATION_VERSION, CURRENT_CUSTOMIZATION_VERSION)
                .commit()
            return previous
        }
        val migrated = canonicalizeDocument(documentFromLegacy(AodRenderPreferences.read(context)))
            ?: SceneCompiler.safeDefaultDocument()
        val encoded = SceneCompiler.json.encodeToString(migrated)
        val saved = prefs.edit()
            .putString(KEY_DOCUMENT, encoded)
            .putInt(KEY_MIGRATION_VERSION, CURRENT_CUSTOMIZATION_VERSION)
            .commit()
        return if (saved) migrated else SceneCompiler.safeDefaultDocument()
    }

    @Synchronized
    fun loadCompiled(context: Context): CompiledCustomization {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val currentRaw = prefs.getString(KEY_DOCUMENT, null)
        val previousRaw = prefs.getString(KEY_PREVIOUS_DOCUMENT, null)
        // Legacy values matter only while no canonical document exists. AodRenderPreferences is
        // itself cached, so this comparison is inexpensive and still notices first-run edits.
        val legacy = if (currentRaw == null && previousRaw == null) {
            AodRenderPreferences.read(context)
        } else {
            null
        }
        if (compiledCacheInitialized &&
            currentRaw == cachedCurrentRaw &&
            previousRaw == cachedPreviousRaw &&
            legacy == cachedLegacyConfig
        ) {
            return requireNotNull(cachedCompiled)
        }
        val compiled = SceneCompiler.compile(loadDocument(context))
        compiledCacheInitialized = true
        cachedCurrentRaw = prefs.getString(KEY_DOCUMENT, null)
        cachedPreviousRaw = prefs.getString(KEY_PREVIOUS_DOCUMENT, null)
        cachedLegacyConfig = legacy
        cachedCompiled = compiled
        return compiled
    }

    /**
     * 保存文档。持久化在 repository 监视器内完成([saveDocumentLocked]),回调 [onChange]
     * 必须在**最外层锁之外**执行:回调链(LyricProducers.onCustomizationChanged →
     * Lyricon 对唱快照 → loadCompiled)会去取文件 facade 类监视器,而 SDK 回调线程
     * (LyriconSdkCallbacks → refreshDuetAlignment 持 facade 类锁 → loadCompiled)反向要
     * repository 锁 —— 持锁回调即构成反向锁序死锁(2026-10 审查 2.1)。
     */
    fun saveDocument(context: Context, document: CustomizationDocument): Boolean {
        val saved = saveDocumentLocked(context, document)
        if (saved) notifyChange()
        return saved
    }

    /** 写入核心(持 repository 监视器);回调由公开入口在锁外补发,见 [saveDocument]。 */
    @Synchronized
    private fun saveDocumentLocked(context: Context, document: CustomizationDocument): Boolean {
        val normalized = canonicalizeDocument(document) ?: return false
        val encoded = SceneCompiler.json.encodeToString(normalized)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getString(KEY_DOCUMENT, null)?.takeIf {
            decodeCurrentDocument(it) != null
        }
        val editor = prefs.edit()
            .putString(KEY_DOCUMENT, encoded)
            .putInt(KEY_MIGRATION_VERSION, CURRENT_CUSTOMIZATION_VERSION)
        if (previous != null) editor.putString(KEY_PREVIOUS_DOCUMENT, previous)
        return editor.commit()
    }

    /** 同 [saveDocument]:解析与持久化持锁,回调锁外。 */
    fun importDocument(context: Context, raw: String): Boolean {
        val saved = importDocumentLocked(context, raw)
        if (saved) notifyChange()
        return saved
    }

    @Synchronized
    private fun importDocumentLocked(context: Context, raw: String): Boolean {
        val document = SceneCompiler.decodeDocument(raw) ?: return false
        return saveDocumentLocked(context, document)
    }

    @Synchronized
    fun exportDocument(context: Context): String =
        SceneCompiler.json.encodeToString(loadDocument(context))

    /** 同 [saveDocument]:持久化持锁,回调锁外。 */
    fun reset(context: Context): Boolean {
        val saved = resetLocked(context)
        if (saved) notifyChange()
        return saved
    }

    @Synchronized
    private fun resetLocked(context: Context): Boolean =
        saveDocumentLocked(context, SceneCompiler.safeDefaultDocument())

    /** 锁外补发回调,保持既有语义:仍包 runCatching,失败保存不触发(由调用方判定)。 */
    private fun notifyChange() {
        runCatching { onChange?.invoke() }
    }

    internal fun documentFromLegacy(config: AodRenderConfig): CustomizationDocument {
        val common = SurfaceProfile(
            enabled = true,
            anchor = "below_stock_clock",
            widthFraction = 0.88f,
            maxHeightFraction = 0.42f,
            widgets = buildList {
                add(WidgetSpec("lyrics"))
                if (config.metadataVisible != "hide") add(WidgetSpec("metadata", optional = true))
            },
            alignment = config.alignment,
            secondaryMode = config.secondaryMode,
            metadataVisible = config.metadataVisible != "hide",
            metadataAnchor = config.metadataAnchor,
            metadataSizePercent = config.metadataSizePercent,
            weight = config.weight,
            textSize = config.textSize,
            textSizeCustom = config.textSizeCustom,
            fontFamily = config.fontFamily,
            animation = config.animation,
            glow = config.glow,
            overflow = config.overflowMode,
            adaptiveSectioning = config.adaptiveSectioning
        )
        return CustomizationDocument(
            id = "migrated_aod_render",
            name = "Migrated AOD layout",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to common.copy(
                    enabled = config.lockscreenEnabled,
                    maxHeightFraction = 0.46f
                ),
                SceneCompiler.SURFACE_AOD to common.copy(
                    enabled = config.aodEnabled,
                    maxHeightFraction = 0.30f,
                    aodClockFollow = config.aodClockFollow
                )
            )
        )
    }

    internal fun migrateDocument(document: CustomizationDocument): CustomizationDocument? {
        if (document.version < 0 || document.version > CURRENT_CUSTOMIZATION_VERSION) return null
        var migrated = document
        while (migrated.version < CURRENT_CUSTOMIZATION_VERSION) {
            migrated = when (migrated.version) {
                0 -> migrated.copy(version = 1)
                else -> return null
            }
        }
        return seedMetadataLegacyCarrier(seedArtworkLegacyCarriers(migrated))
    }

    /**
     * 旧版单一分隔符迁移为逐槽分隔符序列:旧值对当时所有槽位生效,故按槽位重复展开;
     * 载体清空后回写文档不再携带,保证只播种一次。新文档载体为 null,原样返回。
     */
    private fun seedMetadataLegacyCarrier(document: CustomizationDocument): CustomizationDocument {
        val legacy = document.metadataSeparator ?: return document
        val gaps = metadataGapCount(document.metadataParts)
        val token = normalizeMetadataSeparator(legacy)
        return document.copy(
            metadataSeparators = List(gaps) { token }.joinToString(","),
            metadataSeparator = null
        )
    }

    /**
     * 歌曲图片三项从文档级下沉到 per-surface(锁屏/息屏各自独立)的一次性播种:
     * 旧文档里文档级载体非空时,把旧值复制进两个曲面 profile,并清空载体
     * (回写文档时不再携带,保证只播种一次)。新文档载体为 null,原样返回。
     */
    private fun seedArtworkLegacyCarriers(document: CustomizationDocument): CustomizationDocument {
        val legacyVisible = document.artworkVisible
        val legacyShape = document.artworkShape
        val legacySpin = document.artworkSpin
        if (legacyVisible == null && legacyShape == null && legacySpin == null) return document
        return document.copy(
            artworkVisible = null,
            artworkShape = null,
            artworkSpin = null,
            profiles = document.profiles.mapValues { (_, profile) ->
                profile.copy(
                    artworkVisible = legacyVisible ?: profile.artworkVisible,
                    artworkShape = legacyShape ?: profile.artworkShape,
                    artworkSpin = legacySpin ?: profile.artworkSpin
                )
            }
        )
    }

    internal fun canonicalizeDocument(document: CustomizationDocument): CustomizationDocument? {
        val migrated = migrateDocument(document) ?: return null
        val baseRaw = migrated.profiles[SceneCompiler.SURFACE_LOCKSCREEN]
            ?: SceneCompiler.safeLockscreenProfile()
        val multiRaw = migrated.profiles[SceneCompiler.SURFACE_LOCKSCREEN_MULTI] ?: baseRaw
        val embedRaw = migrated.profiles[SceneCompiler.SURFACE_LOCKSCREEN_EMBED] ?: baseRaw
        val aodRaw = migrated.profiles[SceneCompiler.SURFACE_AOD]
            ?: SceneCompiler.safeAodProfile()
        val seeded = migrated.copy(
            profiles = migrated.profiles + (
                SceneCompiler.SURFACE_LOCKSCREEN_MULTI to multiRaw
            ) + (
                SceneCompiler.SURFACE_LOCKSCREEN_EMBED to embedRaw
            )
        )
        val compiled = SceneCompiler.compile(seeded)
        if (compiled.hash.isBlank()) return null
        val multiMode = seeded.profiles[SceneCompiler.SURFACE_LOCKSCREEN]?.multiLineLyrics == true
        val embedMode = !multiMode &&
            seeded.profiles[SceneCompiler.SURFACE_LOCKSCREEN]?.embedInMediaCard == true
        val canonicalLockscreen = if (multiMode || embedMode) {
            SceneCompiler.canonicalizeSurfaceProfile(
                seeded,
                SceneCompiler.SURFACE_LOCKSCREEN,
                baseRaw
            )
        } else {
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).toSurfaceProfile()
        }
        val canonicalMulti = if (multiMode) {
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).toSurfaceProfile()
        } else {
            SceneCompiler.canonicalizeSurfaceProfile(
                seeded,
                SceneCompiler.SURFACE_LOCKSCREEN_MULTI,
                multiRaw
            )
        }
        val canonicalEmbed = if (embedMode) {
            compiled.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN).toSurfaceProfile()
        } else {
            SceneCompiler.canonicalizeSurfaceProfile(
                seeded,
                SceneCompiler.SURFACE_LOCKSCREEN_EMBED,
                embedRaw
            )
        }
        return CustomizationDocument(
            version = CURRENT_CUSTOMIZATION_VERSION,
            id = compiled.sourceId,
            name = migrated.name.trim().take(100).ifBlank { "Customization" },
            linkSurfaces = compiled.linkSurfaces,
            metadataParts = compiled.metadataParts,
            metadataSeparators = compiled.metadataSeparators,
            hideAlbumWhenSameAsTitle = compiled.hideAlbumWhenSameAsTitle,
            duetMarkers = compiled.duetMarkers,
            lyricTimeOffsetMs = compiled.lyricTimeOffsetMs,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to canonicalLockscreen,
                SceneCompiler.SURFACE_LOCKSCREEN_MULTI to canonicalMulti,
                SceneCompiler.SURFACE_LOCKSCREEN_EMBED to canonicalEmbed,
                SceneCompiler.SURFACE_AOD to SceneCompiler.canonicalizeSurfaceProfile(
                    seeded,
                    SceneCompiler.SURFACE_AOD,
                    aodRaw
                )
            )
        )
    }

    internal fun recoverDocument(
        currentRaw: String?,
        previousRaw: String?,
        legacy: AodRenderConfig
    ): CustomizationDocument =
        currentRaw?.let(::decodeCurrentDocument)
            ?: previousRaw?.let(::decodeCurrentDocument)
            ?: canonicalizeDocument(documentFromLegacy(legacy))
            ?: SceneCompiler.safeDefaultDocument()

    private fun decodeCurrentDocument(raw: String): CustomizationDocument? =
        SceneCompiler.decodeDocument(raw)?.let(::canonicalizeDocument)

    internal fun CompiledSurfaceProfile.toSurfaceProfile(): SurfaceProfile = SurfaceProfile(
        enabled = enabled,
        anchor = anchor,
        aodAlignLockscreenLayout = aodAlignLockscreenLayout,
        widthFraction = widthFraction,
        maxHeightFraction = maxHeightFraction,
        verticalBias = verticalBias,
        collisionPolicy = collisionPolicy,
        widgets = widgets,
        transition = transition,
        alignment = alignment,
        secondaryMode = secondaryMode,
        secondaryTextBright = secondaryTextBright,
        secondaryWordKaraoke = secondaryWordKaraoke,
        secondaryTextSizePercent = secondaryTextSizePercent,
        secondaryAutoSize = secondaryAutoSize,
        lyricAutoSize = lyricAutoSize,
        lyricAutoSizeMinPercent = lyricAutoSizeMinPercent,
        lyricAutoSizeMaxPercent = lyricAutoSizeMaxPercent,
        lyricLineLimit = lyricLineLimit,
        showNextLine = showNextLine,
        secondaryNextLine = secondaryNextLine,
        nextLineAux = nextLineAux,
        metadataVisible = metadataVisible,
        metadataAnchor = metadataAnchor,
        metadataSizePercent = metadataSizePercent,
        metadataLayout = metadataLayout,
        metadataArtistSizePercent = metadataArtistSizePercent,
        metadataAlignment = metadataAlignment,
        nextLineAlignment = nextLineAlignment,
        artworkVisible = artworkVisible,
        artworkShape = artworkShape,
        artworkSpin = artworkSpin,
        artworkSpinWhenPaused = artworkSpinWhenPaused,
        artworkAdaptiveScale = artworkAdaptiveScale,
        artworkSizeDp = artworkSizeDp,
        duetAlignment = duetAlignment,
        duetConcurrent = duetConcurrent,
        interludeCountdown = interludeCountdown,
        noLyricsBehavior = noLyricsBehavior,
        pureMusicDisplay = pureMusicDisplay,
        pureMusicText = pureMusicText,
        tailTimeoutBehavior = tailTimeoutBehavior,
        tailTimeoutDelaySeconds = tailTimeoutDelaySeconds,
        // per-surface 内容项:携带本面已解析值,canonicalize 往返不丢失按面独立性。
        metadataParts = metadataParts,
        metadataSeparators = metadataSeparators,
        hideAlbumWhenSameAsTitle = hideAlbumWhenSameAsTitle,
        duetMarkers = duetMarkers,
        rubyVisible = rubyVisible,
        weight = weight,
        textSize = textSize,
        textSizeCustom = textSizeCustom,
        fontFamily = fontFamily,
        animation = animation,
        // HMC 锁屏专属开关:canonicalize 逐字段重建时必须带上,否则保存一次就被清回默认,
        // 设置页会表现为“开关拨了又弹回、实机无变化”。
        multiLineLyrics = multiLineLyrics,
        embedInMediaCard = embedInMediaCard,
        embedShowProgressBar = embedShowProgressBar,
        embedShowControls = embedShowControls,
        multiLineHistoryLines = multiLineHistoryLines,
        multiLineNextLines = multiLineNextLines,
        multiLineBlur = multiLineBlur,
        multiLineLineSpacing = multiLineLineSpacing,
        multiLineActiveYPercent = multiLineActiveYPercent,
        multiLineDistanceBlur = multiLineDistanceBlur,
        multiLineBlurScalePercent = multiLineBlurScalePercent,
        multiLineDistanceBlurStartLine = multiLineDistanceBlurStartLine,
        multiLineDarkenPercent = multiLineDarkenPercent,
        multiLineTextSizePercent = multiLineTextSizePercent,
        multiLineActiveTextSizePercent = multiLineActiveTextSizePercent,
        multiLineInactiveTextSizePercent = multiLineInactiveTextSizePercent,
        multiLineTextShadow = multiLineTextShadow,
        lyricTextShadow = lyricTextShadow,
        lyricTextShadowOpacityPercent = normalizeLyricTextShadowOpacityPercent(
            lyricTextShadowOpacityPercent
        ),
        lyricTextShadowBlurPercent = normalizeLyricTextShadowBlurPercent(
            lyricTextShadowBlurPercent
        ),
        lyricTextShadowOffsetXPercent = normalizeLyricTextShadowOffsetXPercent(
            lyricTextShadowOffsetXPercent
        ),
        lyricTextShadowOffsetYPercent = normalizeLyricTextShadowOffsetYPercent(
            lyricTextShadowOffsetYPercent
        ),
        lyricActiveSungOpacityPercent = normalizeLyricLineOpacityPercent(
            lyricActiveSungOpacityPercent
        ),
        lyricActiveUnsungOpacityPercent = normalizeLyricLineOpacityPercent(
            lyricActiveUnsungOpacityPercent
        ),
        lyricUnsungOpacityPercent = normalizeLyricLineOpacityPercent(
            lyricUnsungOpacityPercent
        ),
        lyricSungOpacityPercent = normalizeLyricLineOpacityPercent(
            lyricSungOpacityPercent
        ),
        lyricGlassFont = lyricGlassFont,
        clockCollapse = clockCollapse,
        musicIsland = musicIsland,
        surfaceTransitionAnimation = surfaceTransitionAnimation,
        stackedCapsule = stackedCapsule,
        islandGestures = islandGestures,
        mediaCardTitleTap = mediaCardTitleTap,
        islandProgressGlow = islandProgressGlow,
        islandGlowCoverColor = islandGlowCoverColor,
        islandProgressGradient = islandProgressGradient,
        islandProgressColor = normalizeIslandProgressColor(islandProgressColor),
        islandProgressStyle = islandProgressStyle,
        // 自定义单词效果:canonicalize 逐字段重建时必须带上,否则保存/加载/导出会静默丢失。
        wordEffect = wordEffect,
        glow = glow,
        lineSyncFillMode = lineSyncFillMode,
        overflow = overflow,
        lineTransition = lineTransition,
        lineTransitionSpeed = lineTransitionSpeed,
        adaptiveSectioning = adaptiveSectioning,
        palette = palette,
        backgroundStyle = backgroundStyle,
        cardAlpha = cardAlpha,
        cardColor = cardColor,
        // 卡片材质同样必须逐字段带上,否则存盘/导入会静默回落到纯色。
        cardMaterial = cardMaterial,
        cardHdrHighlight = cardHdrHighlight,
        cardMaterialAlpha = cardMaterialAlpha,
        cardMaterialTuning = cardMaterialTuning,
        // 频谱配置:canonicalize 逐字段重建时必须带上,否则保存/加载/导出会静默丢失,
        // 设置页开关会表现为“点开又弹回”。
        spectrum = spectrum
    )
}
