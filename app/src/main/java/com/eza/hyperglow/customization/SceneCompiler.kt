package com.eza.hyperglow.customization

import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

object SceneCompiler {
    val json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    fun compile(document: CustomizationDocument): CompiledCustomization {
        val source = if (document.version == CURRENT_CUSTOMIZATION_VERSION) {
            document
        } else {
            safeDefaultDocument()
        }
        val baseLockscreenSource = (source.profiles[SURFACE_LOCKSCREEN] ?: safeLockscreenProfile())
            .withDocumentDefaults(source)
        val multiLockscreenRaw = (source.profiles[SURFACE_LOCKSCREEN_MULTI]
            ?: baseLockscreenSource).withDocumentDefaults(source)
        val embedLockscreenRaw = (source.profiles[SURFACE_LOCKSCREEN_EMBED]
            ?: baseLockscreenSource).withDocumentDefaults(source)
        // Original / multi-line / embedded-in-media-card lyrics keep independent appearance
        // profiles in the document. The compiled lockscreen profile is the active mode only;
        // shared HMC / capsule behavior lives on the base lockscreen profile.
        val sharedLockscreenBehavior: SurfaceProfile.() -> SurfaceProfile = {
            copy(
                enabled = baseLockscreenSource.enabled,
                clockCollapse = baseLockscreenSource.clockCollapse,
                musicIsland = baseLockscreenSource.musicIsland,
                surfaceTransitionAnimation = baseLockscreenSource.surfaceTransitionAnimation,
                stackedCapsule = baseLockscreenSource.stackedCapsule,
                islandGestures = baseLockscreenSource.islandGestures,
                mediaCardTitleTap = baseLockscreenSource.mediaCardTitleTap,
                islandProgressGlow = baseLockscreenSource.islandProgressGlow,
                islandGlowCoverColor = baseLockscreenSource.islandGlowCoverColor,
                islandProgressGradient = baseLockscreenSource.islandProgressGradient,
                islandProgressColor = baseLockscreenSource.islandProgressColor,
                islandProgressStyle = baseLockscreenSource.islandProgressStyle
            )
        }
        val lockscreenSource = when {
            baseLockscreenSource.multiLineLyrics -> multiLockscreenRaw.copy(
                enabled = baseLockscreenSource.enabled,
                multiLineLyrics = baseLockscreenSource.multiLineLyrics,
                embedInMediaCard = baseLockscreenSource.embedInMediaCard,
                clockCollapse = baseLockscreenSource.clockCollapse,
                musicIsland = baseLockscreenSource.musicIsland,
                surfaceTransitionAnimation = baseLockscreenSource.surfaceTransitionAnimation,
                stackedCapsule = baseLockscreenSource.stackedCapsule,
                islandGestures = baseLockscreenSource.islandGestures,
                mediaCardTitleTap = baseLockscreenSource.mediaCardTitleTap,
                islandProgressGlow = baseLockscreenSource.islandProgressGlow,
                islandGlowCoverColor = baseLockscreenSource.islandGlowCoverColor,
                islandProgressGradient = baseLockscreenSource.islandProgressGradient,
                islandProgressColor = baseLockscreenSource.islandProgressColor,
                islandProgressStyle = baseLockscreenSource.islandProgressStyle
            )
            baseLockscreenSource.embedInMediaCard -> embedLockscreenRaw.copy(
                enabled = baseLockscreenSource.enabled,
                multiLineLyrics = false,
                embedInMediaCard = true
            ).sharedLockscreenBehavior()
            else -> baseLockscreenSource
        }
        val aodSource = (source.profiles[SURFACE_AOD] ?: safeAodProfile())
            .withDocumentDefaults(source)
        val linkedBase = aodSource.takeIf { source.linkSurfaces }
        val lockscreen = compileProfile(
            SURFACE_LOCKSCREEN,
            linkedBase?.copy(
                enabled = lockscreenSource.enabled,
                collisionPolicy = lockscreenSource.collisionPolicy,
                widgets = lockscreenSource.widgets,
                metadataVisible = lockscreenSource.metadataVisible,
                artworkVisible = lockscreenSource.artworkVisible,
                artworkShape = lockscreenSource.artworkShape,
                artworkSpin = lockscreenSource.artworkSpin,
                artworkSpinWhenPaused = lockscreenSource.artworkSpinWhenPaused,
                artworkAdaptiveScale = lockscreenSource.artworkAdaptiveScale,
                artworkSizeDp = lockscreenSource.artworkSizeDp,
                backgroundStyle = lockscreenSource.backgroundStyle,
                cardAlpha = lockscreenSource.cardAlpha,
                cardColor = lockscreenSource.cardColor,
                cardMaterial = lockscreenSource.cardMaterial,
                cardHdrHighlight = lockscreenSource.cardHdrHighlight,
                cardMaterialAlpha = lockscreenSource.cardMaterialAlpha,
                cardMaterialTuning = lockscreenSource.cardMaterialTuning,
                // 锁屏专属行为开关不随 linkSurfaces 继承息屏值:外观可以联动,这几个开关
                // 是锁屏自己的,必须来自锁屏 profile。
                multiLineLyrics = lockscreenSource.multiLineLyrics,
                embedInMediaCard = lockscreenSource.embedInMediaCard,
                embedShowProgressBar = lockscreenSource.embedShowProgressBar,
                embedShowControls = lockscreenSource.embedShowControls,
                multiLineHistoryLines = lockscreenSource.multiLineHistoryLines,
                multiLineNextLines = lockscreenSource.multiLineNextLines,
                multiLineBlur = lockscreenSource.multiLineBlur,
                multiLineLineSpacing = lockscreenSource.multiLineLineSpacing,
                multiLineActiveYPercent = lockscreenSource.multiLineActiveYPercent,
                multiLineDistanceBlur = lockscreenSource.multiLineDistanceBlur,
                multiLineBlurScalePercent = lockscreenSource.multiLineBlurScalePercent,
                multiLineDistanceBlurStartLine = lockscreenSource.multiLineDistanceBlurStartLine,
                multiLineDarkenPercent = lockscreenSource.multiLineDarkenPercent,
                multiLineTextSizePercent = lockscreenSource.multiLineTextSizePercent,
                multiLineActiveTextSizePercent = lockscreenSource.multiLineActiveTextSizePercent,
                multiLineInactiveTextSizePercent =
                    lockscreenSource.multiLineInactiveTextSizePercent,
                multiLineTextShadow = lockscreenSource.multiLineTextShadow,
                lyricTextShadow = lockscreenSource.lyricTextShadow,
                lyricTextShadowOpacityPercent = lockscreenSource.lyricTextShadowOpacityPercent,
                lyricTextShadowBlurPercent = lockscreenSource.lyricTextShadowBlurPercent,
                lyricTextShadowOffsetXPercent = lockscreenSource.lyricTextShadowOffsetXPercent,
                lyricTextShadowOffsetYPercent = lockscreenSource.lyricTextShadowOffsetYPercent,
                lyricActiveSungOpacityPercent = lockscreenSource.lyricActiveSungOpacityPercent,
                lyricActiveUnsungOpacityPercent = lockscreenSource.lyricActiveUnsungOpacityPercent,
                lyricUnsungOpacityPercent = lockscreenSource.lyricUnsungOpacityPercent,
                lyricSungOpacityPercent = lockscreenSource.lyricSungOpacityPercent,
                lyricGlassFont = lockscreenSource.lyricGlassFont,
                clockCollapse = lockscreenSource.clockCollapse,
                musicIsland = lockscreenSource.musicIsland,
                surfaceTransitionAnimation = lockscreenSource.surfaceTransitionAnimation,
                stackedCapsule = lockscreenSource.stackedCapsule,
                islandGestures = lockscreenSource.islandGestures,
                mediaCardTitleTap = lockscreenSource.mediaCardTitleTap,
                islandProgressGlow = lockscreenSource.islandProgressGlow,
                islandGlowCoverColor = lockscreenSource.islandGlowCoverColor,
                islandProgressGradient = lockscreenSource.islandProgressGradient,
                islandProgressColor = lockscreenSource.islandProgressColor,
                islandProgressStyle = lockscreenSource.islandProgressStyle
            ) ?: lockscreenSource
        )
        val alignedAodSource = if (aodSource.aodAlignLockscreenLayout) {
            aodSource.copy(
                anchor = lockscreen.anchor,
                widthFraction = lockscreen.widthFraction,
                maxHeightFraction = lockscreen.maxHeightFraction,
                verticalBias = lockscreen.verticalBias
            )
        } else {
            aodSource
        }
        val aod = compileProfile(SURFACE_AOD, alignedAodSource)
        val base = CompiledCustomization(
            version = CURRENT_CUSTOMIZATION_VERSION,
            revision = 0L,
            hash = "",
            sourceId = normalizeId(source.id),
            linkSurfaces = source.linkSurfaces,
            metadataParts = normalizeMetadataParts(source.metadataParts),
            metadataSeparators = normalizeMetadataSeparators(
                source.metadataSeparators,
                source.metadataParts
            ),
            hideAlbumWhenSameAsTitle = source.hideAlbumWhenSameAsTitle,
            duetMarkers = source.duetMarkers,
            lyricTimeOffsetMs = LyricTimeOffset.normalize(source.lyricTimeOffsetMs),
            profiles = linkedMapOf(SURFACE_LOCKSCREEN to lockscreen, SURFACE_AOD to aod)
        )
        return finalizeCompiled(base) ?: compileSafeDefault()
    }

    fun decodeDocument(raw: String): CustomizationDocument? {
        if (raw.toByteArray().size > MAX_CONFIG_BYTES) return null
        val element = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return null
        if (containsUnsafeSchemaElement(element)) return null
        return runCatching { json.decodeFromString<CustomizationDocument>(raw) }.getOrNull()
    }

    /**
     * [decodeDocument] 的 JsonElement 入口:导入端(ConfigBackupCodec)已把备份信封解析成
     * JsonElement,这里复用同一元素,省掉 toString → parseToJsonElement → decodeFromString 的
     * 重复解析(测量报告 2.4:子文档二次解析 ≈ +50–100% 子文档解析成本,仅导入时一次)。
     * 安全检查与 [decodeDocument] 完全一致:按紧凑序列化计的大小上限 + unsafe schema 拒绝。
     */
    internal fun decodeDocumentElement(element: JsonElement): CustomizationDocument? {
        if (element.toString().toByteArray().size > MAX_CONFIG_BYTES) return null
        if (containsUnsafeSchemaElement(element)) return null
        return runCatching {
            json.decodeFromJsonElement(CustomizationDocument.serializer(), element)
        }.getOrNull()
    }

    internal fun finalizeCompiled(configuration: CompiledCustomization): CompiledCustomization? {
        val orderedProfiles = linkedMapOf<String, CompiledSurfaceProfile>()
        configuration.profiles[SURFACE_LOCKSCREEN]?.let { orderedProfiles[SURFACE_LOCKSCREEN] = it }
        configuration.profiles[SURFACE_AOD]?.let { orderedProfiles[SURFACE_AOD] = it }
        val base = configuration.copy(
            version = CURRENT_CUSTOMIZATION_VERSION,
            revision = 0L,
            hash = "",
            profiles = orderedProfiles
        )
        val encoded = json.encodeToString(base)
        if (encoded.toByteArray().size > MAX_CONFIG_BYTES) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray())
        return base.copy(
            revision = ByteBuffer.wrap(digest).long and Long.MAX_VALUE,
            hash = digest.joinToString("") { "%02x".format(it) }
        )
    }

    fun safeDefaultDocument(): CustomizationDocument = CustomizationDocument(
        profiles = linkedMapOf(
            SURFACE_LOCKSCREEN to safeLockscreenProfile(),
            SURFACE_AOD to safeAodProfile()
        )
    )

    fun safeLockscreenProfile(): SurfaceProfile = SurfaceProfile(enabled = false)

    fun safeAodProfile(): SurfaceProfile = SurfaceProfile(
        enabled = true,
        maxHeightFraction = 0.30f,
        widgets = listOf(WidgetSpec("lyrics"))
    )

    private fun compileSafeDefault(): CompiledCustomization {
        val safe = safeDefaultDocument()
        val lockscreen = compileProfile(SURFACE_LOCKSCREEN, safe.profiles.getValue(SURFACE_LOCKSCREEN))
        val aod = compileProfile(SURFACE_AOD, safe.profiles.getValue(SURFACE_AOD))
        val base = CompiledCustomization(
            version = CURRENT_CUSTOMIZATION_VERSION,
            revision = 1L,
            hash = "safe",
            sourceId = safe.id,
            linkSurfaces = safe.linkSurfaces,
            metadataParts = normalizeMetadataParts(safe.metadataParts),
            metadataSeparators = normalizeMetadataSeparators(
                safe.metadataSeparators,
                safe.metadataParts
            ),
            hideAlbumWhenSameAsTitle = safe.hideAlbumWhenSameAsTitle,
            duetMarkers = safe.duetMarkers,
            lyricTimeOffsetMs = LyricTimeOffset.normalize(safe.lyricTimeOffsetMs),
            profiles = linkedMapOf(SURFACE_LOCKSCREEN to lockscreen, SURFACE_AOD to aod)
        )
        return finalizeCompiled(base) ?: error("Safe customization exceeds hard limit")
    }

    /** Canonicalizes one raw profile without switching the document's active mode. */
    internal fun canonicalizeSurfaceProfile(
        document: CustomizationDocument,
        surface: String,
        profile: SurfaceProfile
    ): SurfaceProfile {
        val compiled = compileProfile(surface, profile.withDocumentDefaults(document))
        return with(CustomizationRepository) { compiled.toSurfaceProfile() }
    }

    private fun compileProfile(surface: String, profile: SurfaceProfile): CompiledSurfaceProfile {
        val aod = surface == SURFACE_AOD
        // per-surface 歌曲信息内容:未显式设置(null)时由 withDocumentDefaults 预填文档级默认值;
        // 这里再兜一层归一化,兼容 compileSafeDefault 直接传入未预填的默认 profile。
        val parts = normalizeMetadataParts(profile.metadataParts)
        val spectrum = normalizeSpectrum(profile.spectrum)
        val supportedWidgets = profile.widgets.asSequence()
            .filter { it.visible }
            .filter { it.type in KNOWN_WIDGETS }
            .filter { !aod || it.type in AOD_WIDGETS }
            .take(if (aod) MAX_AOD_WIDGETS else MAX_WIDGETS)
            .map { it.copy(style = normalizeId(it.style)) }
            .toMutableList()
        if (supportedWidgets.none { it.type == "lyrics" }) {
            if (supportedWidgets.size >= if (aod) MAX_AOD_WIDGETS else MAX_WIDGETS) {
                supportedWidgets.removeLast()
            }
            supportedWidgets.add(0, WidgetSpec("lyrics"))
        }
        // spectrum 开关是唯一事实来源：打开时补齐 widget（placement 用它测量/隐藏），
        // 关闭时清掉遗留 widget，避免旧配置把频谱带回来。
        if (spectrum.enabled) {
            if (supportedWidgets.none { it.type == "spectrum" }) {
                if (supportedWidgets.size >= if (aod) MAX_AOD_WIDGETS else MAX_WIDGETS) {
                    supportedWidgets.removeLast()
                }
                supportedWidgets += WidgetSpec("spectrum", optional = true)
            }
        } else {
            supportedWidgets.removeAll { it.type == "spectrum" }
        }
        val palette = profile.palette.asSequence()
            .filter { it.key in SEMANTIC_COLORS && isAllowedPaletteValue(it.value) }
            .take(SEMANTIC_COLORS.size)
            .associate { it.key to it.value }
        return CompiledSurfaceProfile(
            surface = surface,
            enabled = profile.enabled,
            anchor = profile.anchor.takeIf { it in ANCHORS } ?: "below_stock_clock",
            aodAlignLockscreenLayout = profile.aodAlignLockscreenLayout,
            aodClockFollow = profile.aodClockFollow,
            widthFraction = profile.widthFraction.coerceIn(0.4f, 1f),
            maxHeightFraction = profile.maxHeightFraction.coerceIn(
                0.15f,
                if (aod) 0.9f else 0.8f
            ),
            verticalBias = profile.verticalBias.coerceIn(0f, 1f),
            collisionPolicy = profile.collisionPolicy.takeIf { it in COLLISION_POLICIES } ?: "avoid",
            widgets = supportedWidgets,
            transition = profile.transition.copy(
                id = profile.transition.id.takeIf { it in TRANSITIONS } ?: "continuity",
                durationMs = profile.transition.durationMs.coerceIn(150, 600),
                easing = profile.transition.easing.takeIf { it in EASINGS } ?: "fast_out_slow_in"
            ),
            alignment = profile.alignment.takeIf { it in ALIGNMENTS } ?: "auto",
            secondaryMode = normalizeAuxMode(profile.secondaryMode),
            secondaryTextBright = profile.secondaryTextBright,
            secondaryWordKaraoke = profile.secondaryWordKaraoke,
            secondaryTextSizePercent = normalizeSecondaryTextSizePercent(
                profile.secondaryTextSizePercent
            ),
            secondaryAutoSize = profile.secondaryAutoSize,
            lyricAutoSize = profile.lyricAutoSize,
            lyricAutoSizeMinPercent = normalizeLyricAutoSizeMinPercent(
                profile.lyricAutoSizeMinPercent
            ),
            lyricAutoSizeMaxPercent = normalizeLyricAutoSizeMaxPercent(
                profile.lyricAutoSizeMaxPercent
            ),
            lyricTextShadow = profile.lyricTextShadow,
            lyricTextShadowOpacityPercent = normalizeLyricTextShadowOpacityPercent(
                profile.lyricTextShadowOpacityPercent
            ),
            lyricTextShadowBlurPercent = normalizeLyricTextShadowBlurPercent(
                profile.lyricTextShadowBlurPercent
            ),
            lyricTextShadowOffsetXPercent = normalizeLyricTextShadowOffsetXPercent(
                profile.lyricTextShadowOffsetXPercent
            ),
            lyricTextShadowOffsetYPercent = normalizeLyricTextShadowOffsetYPercent(
                profile.lyricTextShadowOffsetYPercent
            ),
            lyricActiveSungOpacityPercent = normalizeLyricLineOpacityPercent(
                profile.lyricActiveSungOpacityPercent
            ),
            lyricActiveUnsungOpacityPercent = normalizeLyricLineOpacityPercent(
                profile.lyricActiveUnsungOpacityPercent
            ),
            lyricUnsungOpacityPercent = normalizeLyricLineOpacityPercent(
                profile.lyricUnsungOpacityPercent
            ),
            lyricSungOpacityPercent = normalizeLyricLineOpacityPercent(
                profile.lyricSungOpacityPercent
            ),
            lyricGlassFont = profile.lyricGlassFont,
            lyricLineLimit = normalizeLyricLineLimit(profile.lyricLineLimit),
            showNextLine = profile.showNextLine,
            secondaryNextLine = profile.secondaryNextLine,
            nextLineAux = profile.nextLineAux,
            metadataVisible = profile.metadataVisible &&
                supportedWidgets.any { it.type == "metadata" },
            metadataAnchor = if (profile.metadataAnchor == "bottom") "bottom" else "top",
            metadataSizePercent = profile.metadataSizePercent.coerceIn(50, 200),
            metadataLayout = normalizeMetadataLayout(profile.metadataLayout),
            metadataArtistSizePercent = normalizeSongInfoArtistSizePercent(
                profile.metadataArtistSizePercent
            ),
            metadataAlignment = profile.metadataAlignment.takeIf { it in ALIGNMENTS } ?: "auto",
            nextLineAlignment = profile.nextLineAlignment.takeIf { it in ALIGNMENTS } ?: "auto",
            artworkVisible = profile.artworkVisible,
            artworkShape = normalizeArtworkShape(profile.artworkShape),
            artworkSpin = profile.artworkSpin,
            artworkSpinWhenPaused = profile.artworkSpinWhenPaused,
            artworkAdaptiveScale = profile.artworkAdaptiveScale,
            artworkSizeDp = normalizeArtworkSizeDp(profile.artworkSizeDp),
            duetAlignment = profile.duetAlignment,
            duetConcurrent = profile.duetConcurrent,
            interludeCountdown = profile.interludeCountdown,
            noLyricsBehavior = normalizeNoLyricsBehavior(profile.noLyricsBehavior),
            pureMusicDisplay = profile.pureMusicDisplay,
            pureMusicText = normalizePureMusicText(profile.pureMusicText),
            tailTimeoutBehavior = normalizeTailTimeoutBehavior(profile.tailTimeoutBehavior),
            tailTimeoutDelaySeconds = normalizeTailTimeoutDelaySeconds(
                profile.tailTimeoutDelaySeconds
            ),
            rubyVisible = profile.rubyVisible,
            weight = profile.weight.takeIf { it in WEIGHTS } ?: "Medium",
            textSize = profile.textSize.takeIf { it in TEXT_SIZES } ?: "normal",
            textSizeCustom = profile.textSizeCustom.coerceIn(50, 200),
            fontFamily = profile.fontFamily.takeIf {
                it in FONT_FAMILIES || CustomFontContract.isCustomFontFamily(it)
            } ?: "spotify",
            animation = when {
                // 息屏与锁屏共用同一画布词表(历史档曾把息屏非 Minimal 一律压回 Gradient;
                // 对既有词表两分支逐值等价,新档入词表后按成员放行,词表外仍回落 Gradient)。
                profile.animation in ANIMATIONS -> profile.animation
                else -> "Gradient"
            },
            multiLineLyrics = profile.multiLineLyrics,
            // 仅锁屏原版样式消费:多行歌词栈优先,两者不叠加(与校验器同源)。
            embedInMediaCard = !aod && !profile.multiLineLyrics && profile.embedInMediaCard,
            embedShowProgressBar = profile.embedShowProgressBar,
            embedShowControls = profile.embedShowControls,
            multiLineHistoryLines = normalizeMultiLineHistoryLines(profile.multiLineHistoryLines),
            multiLineNextLines = normalizeMultiLineNextLines(profile.multiLineNextLines),
            multiLineBlur = normalizeMultiLineBlur(profile.multiLineBlur),
            multiLineLineSpacing = normalizeMultiLineLineSpacing(profile.multiLineLineSpacing),
            multiLineActiveYPercent = normalizeMultiLineActiveYPercent(
                profile.multiLineActiveYPercent
            ),
            multiLineDistanceBlur = profile.multiLineDistanceBlur,
            multiLineBlurScalePercent = normalizeMultiLineBlurScalePercent(
                profile.multiLineBlurScalePercent
            ),
            multiLineDistanceBlurStartLine = normalizeMultiLineDistanceBlurStartLine(
                profile.multiLineDistanceBlurStartLine
            ),
            multiLineDarkenPercent = normalizeMultiLineDarkenPercent(
                profile.multiLineDarkenPercent
            ),
            multiLineTextSizePercent = normalizeMultiLineTextSizePercent(
                profile.multiLineTextSizePercent
            ),
            multiLineActiveTextSizePercent = normalizeMultiLineTextSizePercent(
                profile.multiLineActiveTextSizePercent
            ),
            multiLineInactiveTextSizePercent = normalizeMultiLineTextSizePercent(
                profile.multiLineInactiveTextSizePercent
            ),
            multiLineTextShadow = profile.multiLineTextShadow,
            // 时钟收缩只在多行歌词栈启用时才有意义(2026-11-27).
            clockCollapse = profile.multiLineLyrics && (profile.clockCollapse ?: true),
            musicIsland = profile.musicIsland ?: profile.multiLineLyrics,
            surfaceTransitionAnimation = profile.surfaceTransitionAnimation,
            stackedCapsule = profile.stackedCapsule,
            islandGestures = profile.islandGestures ?: profile.multiLineLyrics,
            mediaCardTitleTap = profile.mediaCardTitleTap ?: profile.multiLineLyrics,
            islandProgressGlow = profile.islandProgressGlow,
            islandGlowCoverColor = profile.islandGlowCoverColor,
            islandProgressGradient = profile.islandProgressGradient,
            islandProgressColor = normalizeIslandProgressColor(profile.islandProgressColor),
            islandProgressStyle = normalizeIslandProgressStyle(profile.islandProgressStyle),
            // 自定义效果随配置 JSON 下发;非法规格静默丢弃并回落内置档,不阻断整份配置。
            wordEffect = normalizeWordEffectSpec(profile.wordEffect),
            glow = if (profile.glow == "On") "On" else "Off",
            lineSyncFillMode = normalizeLineSyncFillMode(profile.lineSyncFillMode),
            overflow = if (profile.overflow == "Clip") "Clip" else "Wrap",
            lineTransition = normalizeLineTransition(profile.lineTransition),
            lineTransitionSpeed = normalizeLineTransitionSpeed(profile.lineTransitionSpeed),
            adaptiveSectioning = profile.adaptiveSectioning,
            palette = palette,
            backgroundStyle = when {
                aod -> "none"
                profile.backgroundStyle == "none" -> "none"
                else -> "card"
            },
            cardAlpha = normalizeCardAlpha(profile.cardAlpha),
            cardColor = normalizeCardColor(profile.cardColor),
            cardMaterial = normalizeCardMaterial(profile.cardMaterial),
            cardHdrHighlight = profile.cardHdrHighlight,
            cardMaterialAlpha = normalizeCardMaterialAlpha(profile.cardMaterialAlpha),
            cardMaterialTuning = normalizeCardMaterialTuning(profile.cardMaterialTuning),
            metadataParts = parts,
            metadataSeparators = normalizeMetadataSeparators(profile.metadataSeparators, parts),
            hideAlbumWhenSameAsTitle = profile.hideAlbumWhenSameAsTitle == true,
            duetMarkers = profile.duetMarkers != false,
            spectrum = spectrum
        )
    }

    /**
     * 把 surface profile 里未显式设置(null)的 per-surface 内容项填成文档级默认值,
     * 使编译期只面对已解析的非空值(旧配置升级语义:未单独设置的曲面沿用文档级值)。
     */
    private fun SurfaceProfile.withDocumentDefaults(
        document: CustomizationDocument
    ): SurfaceProfile = copy(
        metadataParts = metadataParts ?: document.metadataParts,
        metadataSeparators = metadataSeparators ?: document.metadataSeparators,
        hideAlbumWhenSameAsTitle = hideAlbumWhenSameAsTitle ?: document.hideAlbumWhenSameAsTitle,
        duetMarkers = duetMarkers ?: document.duetMarkers
    )

    private fun normalizeId(value: String): String = value
        .lowercase()
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        .take(64)
        .ifBlank { "default" }

    private fun containsUnsafeSchemaElement(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.any { (key, value) ->
            val normalizedKey = key.lowercase()
            FORBIDDEN_SCHEMA_KEYS.any(normalizedKey::contains) ||
                containsUnsafeSchemaElement(value)
        }
        is JsonArray -> element.any(::containsUnsafeSchemaElement)
        is JsonPrimitive -> element.contentOrNull?.let(::containsUnsafeSchemaValue) == true
    }

    internal fun containsUnsafeSchemaValue(value: String): Boolean {
        val trimmed = value.trim()
        val lower = trimmed.lowercase()
        return value.indexOf('\u0000') >= 0 ||
            "://" in lower ||
            lower.startsWith("file:") ||
            lower.startsWith("content:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("/") ||
            "../" in lower ||
            "..\\" in lower ||
            "\\" in value ||
            COMMAND_PREFIXES.any { lower == it || lower.startsWith("$it ") }
    }

    const val MAX_CONFIG_BYTES = 64 * 1024
    const val TARGET_CONFIG_BYTES = 32 * 1024
    const val MAX_WIDGETS = 8
    const val MAX_AOD_WIDGETS = 4
    /** 息屏歌词块固定高度档位(此前高度设置的最小可选值)。 */
    const val AOD_FIXED_MAX_HEIGHT_FRACTION = 0.3f
    const val SURFACE_LOCKSCREEN = "lockscreen"
    const val SURFACE_LOCKSCREEN_MULTI = "lockscreen_multi"
    const val SURFACE_LOCKSCREEN_EMBED = "lockscreen_embed"
    const val SURFACE_AOD = "aod"

    val KNOWN_WIDGETS = setOf("lyrics", "metadata", "media_progress", "spectrum")
    private val AOD_WIDGETS = setOf("lyrics", "metadata", "spectrum")
    private val ANCHORS = setOf(
        "below_stock_clock",
        "screen_center",
        "screen_top_safe",
        "screen_bottom_safe",
        "custom_vertical_bias"
    )
    private val COLLISION_POLICIES = setOf(
        "avoid",
        "behind_system",
        "hide_optional",
        "hide_scene"
    )
    private val TRANSITIONS = setOf("continuity", "crossfade", "none")
    private val EASINGS = setOf("fast_out_slow_in", "linear", "ease_out")
    private val ALIGNMENTS = setOf("auto", "start", "center", "end")
    // 辅助文字模式不再是固定档位集合:历史四档 + 多选内容集合,校验即归一
    // (见 normalizeAuxMode;词表外的值回落「仅主歌词」)。
    private val WEIGHTS = setOf("Regular", "Medium", "Bold")
    private val TEXT_SIZES = setOf("small", "normal", "large", "xlarge", "custom")
    private val FONT_FAMILIES = setOf("noto", "spotify", "apple", "noto-sc", "system", "custom")
    private val ANIMATIONS = setOf("Minimal", "Gradient", "BetterLyrics")
    private fun normalizeLineSyncFillMode(value: String): String = when (value) {
        "None",
        "Top to bottom",
        "Left to right (whole block)" -> value
        else -> "Left to right (main only)"
    }
    private val SEMANTIC_COLORS = setOf(
        "secondaryText",
        "metadataText",
        "nextLineText",
        "sungText",
        "unsungText",
        "glow",
        "accent"
    )
    private val PALETTE_VALUES = setOf("default", "clock", "wallpaper", "white", "dimmed")

    /**
     * 调色板 token 是否允许通过编译白名单:预设名或合法 hex 色值("#RGB"/"#RRGGBB"/"#AARRGGBB")。
     * 字体颜色等自定义色以 hex token 存储,各编译/投影层共用本判定避免被预设白名单过滤掉。
     */
    fun isAllowedPaletteValue(value: String): Boolean =
        value in PALETTE_VALUES || isHexColorToken(value)

    private fun isHexColorToken(value: String): Boolean {
        if (value.isEmpty() || value[0] != '#' || value.length !in intArrayOf(4, 7, 9)) return false
        for (c in value.substring(1)) {
            if (Character.digit(c, 16) < 0) return false
        }
        return true
    }
    private val FORBIDDEN_SCHEMA_KEYS = setOf(
        "class",
        "resource",
        "method",
        "path",
        "url",
        "uri",
        "command",
        "shell",
        "script",
        "intent",
        "component"
    )
    private val COMMAND_PREFIXES = setOf(
        "sh",
        "bash",
        "zsh",
        "cmd",
        "su",
        "exec",
        "am",
        "pm",
        "rm",
        "curl",
        "wget",
        "adb"
    )
}
