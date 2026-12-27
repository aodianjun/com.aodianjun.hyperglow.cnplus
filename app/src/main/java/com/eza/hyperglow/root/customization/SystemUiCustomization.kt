package com.eza.hyperglow.root.customization

import android.os.Bundle
import com.eza.hyperglow.customization.CompiledCustomization
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.CustomFontContract
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.WidgetSpec
import com.eza.hyperglow.customization.normalizeArtworkShape
import com.eza.hyperglow.customization.normalizeArtworkSizeDp
import com.eza.hyperglow.customization.normalizeCardAlpha
import com.eza.hyperglow.customization.normalizeCardColor
import com.eza.hyperglow.customization.normalizeCardMaterial
import com.eza.hyperglow.customization.normalizeCardMaterialAlpha
import com.eza.hyperglow.customization.normalizeLineTransition
import com.eza.hyperglow.customization.normalizeLineTransitionSpeed
import com.eza.hyperglow.customization.normalizeLyricLineLimit
import com.eza.hyperglow.customization.normalizeMetadataLayout
import com.eza.hyperglow.customization.normalizeMetadataParts
import com.eza.hyperglow.customization.normalizeMetadataSeparators
import com.eza.hyperglow.customization.normalizeSecondaryTextSizePercent
import com.eza.hyperglow.customization.normalizeSongInfoArtistSizePercent
import com.eza.hyperglow.customization.normalizeSpectrum
import com.eza.hyperglow.customization.normalizeWordEffectSpec
import com.eza.hyperglow.aod.normalizePauseLingerMs
import com.eza.hyperglow.root.projection.LyricSurfaceKind
import com.eza.hyperglow.root.surface.SurfacePolicyResolver
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement

internal enum class WidgetRendererId {
    LYRICS,
    METADATA,
    MEDIA_PROGRESS,
    SPECTRUM,
    ARTWORK_ACCENT,
    STATUS_TEXT,
    SPACER,
    DIVIDER
}

internal object WidgetRendererRegistry {
    fun renderer(type: String): WidgetRendererId? = when (type) {
        "lyrics" -> WidgetRendererId.LYRICS
        "metadata" -> WidgetRendererId.METADATA
        "media_progress" -> WidgetRendererId.MEDIA_PROGRESS
        "spectrum" -> WidgetRendererId.SPECTRUM
        else -> null
    }
}

internal object SystemUiCustomizationValidator {
    fun validate(configuration: CompiledCustomization): CompiledCustomization? {
        if (configuration.version != com.eza.hyperglow.customization.CURRENT_CUSTOMIZATION_VERSION) {
            return null
        }
        val safe = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
        val rawAod = configuration.profiles[SceneCompiler.SURFACE_AOD]
            ?: safe.profiles.getValue(SceneCompiler.SURFACE_AOD)
        val rawLockscreen = configuration.profiles[SceneCompiler.SURFACE_LOCKSCREEN]
            ?: safe.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val linkedLockscreen = if (configuration.linkSurfaces) {
            rawAod.copy(
                surface = SceneCompiler.SURFACE_LOCKSCREEN,
                enabled = rawLockscreen.enabled,
                collisionPolicy = rawLockscreen.collisionPolicy,
                widgets = rawLockscreen.widgets,
                metadataVisible = rawLockscreen.metadataVisible,
                artworkVisible = rawLockscreen.artworkVisible,
                artworkShape = rawLockscreen.artworkShape,
                artworkSpin = rawLockscreen.artworkSpin,
                artworkSpinWhenPaused = rawLockscreen.artworkSpinWhenPaused,
                artworkAdaptiveScale = rawLockscreen.artworkAdaptiveScale,
                artworkSizeDp = rawLockscreen.artworkSizeDp,
                backgroundStyle = rawLockscreen.backgroundStyle,
                cardAlpha = rawLockscreen.cardAlpha,
                cardColor = rawLockscreen.cardColor,
                cardMaterial = rawLockscreen.cardMaterial,
                cardHdrHighlight = rawLockscreen.cardHdrHighlight,
                cardMaterialAlpha = rawLockscreen.cardMaterialAlpha,
                cardMaterialTuning = rawLockscreen.cardMaterialTuning,
                // 锁屏专属行为开关不随 linkSurfaces 继承息屏值;与 SceneCompiler 同源。
                multiLineLyrics = rawLockscreen.multiLineLyrics,
                embedInMediaCard = rawLockscreen.embedInMediaCard,
                embedShowProgressBar = rawLockscreen.embedShowProgressBar,
                embedShowControls = rawLockscreen.embedShowControls,
                multiLineHistoryLines = rawLockscreen.multiLineHistoryLines,
                multiLineNextLines = rawLockscreen.multiLineNextLines,
                multiLineBlur = rawLockscreen.multiLineBlur,
                multiLineLineSpacing = rawLockscreen.multiLineLineSpacing,
                multiLineActiveYPercent = rawLockscreen.multiLineActiveYPercent,
                multiLineDistanceBlur = rawLockscreen.multiLineDistanceBlur,
                multiLineBlurScalePercent = rawLockscreen.multiLineBlurScalePercent,
                multiLineDistanceBlurStartLine = rawLockscreen.multiLineDistanceBlurStartLine,
                multiLineDarkenPercent = rawLockscreen.multiLineDarkenPercent,
                multiLineTextSizePercent = rawLockscreen.multiLineTextSizePercent,
                multiLineActiveTextSizePercent = rawLockscreen.multiLineActiveTextSizePercent,
                multiLineInactiveTextSizePercent = rawLockscreen.multiLineInactiveTextSizePercent,
                multiLineTextShadow = rawLockscreen.multiLineTextShadow,
                lyricTextShadow = rawLockscreen.lyricTextShadow,
                lyricTextShadowOpacityPercent = rawLockscreen.lyricTextShadowOpacityPercent,
                lyricTextShadowBlurPercent = rawLockscreen.lyricTextShadowBlurPercent,
                lyricTextShadowOffsetXPercent = rawLockscreen.lyricTextShadowOffsetXPercent,
                lyricTextShadowOffsetYPercent = rawLockscreen.lyricTextShadowOffsetYPercent,
                lyricActiveSungOpacityPercent = rawLockscreen.lyricActiveSungOpacityPercent,
                lyricActiveUnsungOpacityPercent = rawLockscreen.lyricActiveUnsungOpacityPercent,
                lyricUnsungOpacityPercent = rawLockscreen.lyricUnsungOpacityPercent,
                lyricSungOpacityPercent = rawLockscreen.lyricSungOpacityPercent,
                lyricGlassFont = rawLockscreen.lyricGlassFont,
                clockCollapse = rawLockscreen.clockCollapse,
                musicIsland = rawLockscreen.musicIsland,
                surfaceTransitionAnimation = rawLockscreen.surfaceTransitionAnimation,
                stackedCapsule = rawLockscreen.stackedCapsule,
                islandGestures = rawLockscreen.islandGestures,
                mediaCardTitleTap = rawLockscreen.mediaCardTitleTap,
                islandProgressGlow = rawLockscreen.islandProgressGlow,
                islandGlowCoverColor = rawLockscreen.islandGlowCoverColor,
                islandProgressGradient = rawLockscreen.islandProgressGradient,
                islandProgressColor = rawLockscreen.islandProgressColor,
                islandProgressStyle = rawLockscreen.islandProgressStyle,
                metadataParts = rawAod.metadataParts,
                metadataSeparators = rawAod.metadataSeparators,
                duetMarkers = rawAod.duetMarkers,
                // 长间奏倒计时圆点:与 linkSurfaces 的其它歌词呈现项同批继承息屏值
                // (开关只决定「本面画不画圆点」,不牵动快照内容)。
                interludeCountdown = rawAod.interludeCountdown,
                // 无歌词/纯音乐歌词行为:同为歌词呈现项,linkSurfaces 下继承息屏值。
                noLyricsBehavior = rawAod.noLyricsBehavior,
                // 纯音乐识别开关/显示文本:同为歌词呈现项,linkSurfaces 下继承息屏值。
                pureMusicDisplay = rawAod.pureMusicDisplay,
                pureMusicText = rawAod.pureMusicText,
                // 尾奏超时行为/延迟:同为歌词呈现项,linkSurfaces 下继承息屏值。
                tailTimeoutBehavior = rawAod.tailTimeoutBehavior,
                tailTimeoutDelaySeconds = rawAod.tailTimeoutDelaySeconds
            )
        } else {
            rawLockscreen
        }
        val alignedAod = if (rawAod.aodAlignLockscreenLayout) {
            rawAod.copy(
                anchor = linkedLockscreen.anchor,
                widthFraction = linkedLockscreen.widthFraction,
                maxHeightFraction = linkedLockscreen.maxHeightFraction,
                verticalBias = linkedLockscreen.verticalBias
            )
        } else {
            rawAod
        }
        val profiles = linkedMapOf(
            SceneCompiler.SURFACE_LOCKSCREEN to validateProfile(
                SceneCompiler.SURFACE_LOCKSCREEN,
                linkedLockscreen
            ),
            SceneCompiler.SURFACE_AOD to validateProfile(SceneCompiler.SURFACE_AOD, alignedAod)
        )
        return SceneCompiler.finalizeCompiled(
            configuration.copy(
                version = com.eza.hyperglow.customization.CURRENT_CUSTOMIZATION_VERSION,
                revision = 0L,
                hash = "",
                sourceId = normalizeIdentifier(configuration.sourceId),
                pauseLingerMs = normalizePauseLingerMs(configuration.pauseLingerMs),
                metadataParts = normalizeMetadataParts(configuration.metadataParts),
                metadataSeparators = normalizeMetadataSeparators(
                    configuration.metadataSeparators,
                    configuration.metadataParts
                ),
                profiles = profiles
            )
        )
    }

    private fun validateProfile(
        surface: String,
        profile: CompiledSurfaceProfile
    ): CompiledSurfaceProfile {
        val aod = surface == SceneCompiler.SURFACE_AOD
        val policy = SurfacePolicyResolver.resolve(
            if (aod) LyricSurfaceKind.AOD else LyricSurfaceKind.LOCKSCREEN
        )
        val maxWidgets = policy.maxWidgets
        val spectrum = normalizeSpectrum(profile.spectrum)
        val widgets = profile.widgets.asSequence()
            .filter { WidgetRendererRegistry.renderer(it.type) != null }
            .filter { !aod || it.type != "media_progress" }
            .take(maxWidgets)
            .map { it.copy(style = normalizeIdentifier(it.style)) }
            .toMutableList()
        if (widgets.none { it.type == "lyrics" }) {
            if (widgets.size >= maxWidgets) widgets.removeLast()
            widgets.add(0, WidgetSpec("lyrics"))
        }
        if (spectrum.enabled) {
            if (widgets.none { it.type == "spectrum" }) {
                if (widgets.size >= maxWidgets) widgets.removeLast()
                widgets += WidgetSpec("spectrum", optional = true)
            }
        } else {
            widgets.removeAll { it.type == "spectrum" }
        }
        return profile.copy(
            surface = surface,
            anchor = profile.anchor.takeIf { it in ANCHORS } ?: "below_stock_clock",
            aodAlignLockscreenLayout = profile.aodAlignLockscreenLayout,
            widthFraction = profile.widthFraction.coerceIn(0.4f, 1f),
            maxHeightFraction = profile.maxHeightFraction.coerceIn(
                0.15f,
                policy.maximumHeightFraction
            ),
            verticalBias = profile.verticalBias.coerceIn(0f, 1f),
            collisionPolicy = profile.collisionPolicy.takeIf { it in COLLISION_POLICIES }
                ?: "avoid",
            widgets = widgets,
            spectrum = spectrum,
            transition = profile.transition.copy(
                id = profile.transition.id.takeIf { it in TRANSITIONS } ?: "continuity",
                durationMs = profile.transition.durationMs.coerceIn(
                    policy.minimumAnimationDurationMs,
                    policy.maximumAnimationDurationMs
                ),
                easing = profile.transition.easing.takeIf { it in EASINGS }
                    ?: "fast_out_slow_in"
            ),
            alignment = profile.alignment.takeIf { it in ALIGNMENTS } ?: "auto",
            secondaryMode = com.eza.hyperglow.customization.normalizeAuxMode(profile.secondaryMode),
            // 与 SceneCompiler.compileProfile 同源归一:两处不一致会让 validate 改写字段、
            // wire 的 hash 校验拒收整份配置(实机表现为设置页正常、实机毫无变化)。
            secondaryTextSizePercent = normalizeSecondaryTextSizePercent(
                profile.secondaryTextSizePercent
            ),
            lyricAutoSize = profile.lyricAutoSize,
            lyricAutoSizeMinPercent = com.eza.hyperglow.customization
                .normalizeLyricAutoSizeMinPercent(profile.lyricAutoSizeMinPercent),
            lyricAutoSizeMaxPercent = com.eza.hyperglow.customization
                .normalizeLyricAutoSizeMaxPercent(profile.lyricAutoSizeMaxPercent),
            lyricTextShadow = profile.lyricTextShadow,
            lyricTextShadowOpacityPercent = com.eza.hyperglow.customization
                .normalizeLyricTextShadowOpacityPercent(profile.lyricTextShadowOpacityPercent),
            lyricTextShadowBlurPercent = com.eza.hyperglow.customization
                .normalizeLyricTextShadowBlurPercent(profile.lyricTextShadowBlurPercent),
            lyricTextShadowOffsetXPercent = com.eza.hyperglow.customization
                .normalizeLyricTextShadowOffsetXPercent(profile.lyricTextShadowOffsetXPercent),
            lyricTextShadowOffsetYPercent = com.eza.hyperglow.customization
                .normalizeLyricTextShadowOffsetYPercent(profile.lyricTextShadowOffsetYPercent),
            lyricActiveSungOpacityPercent = com.eza.hyperglow.customization
                .normalizeLyricLineOpacityPercent(profile.lyricActiveSungOpacityPercent),
            lyricActiveUnsungOpacityPercent = com.eza.hyperglow.customization
                .normalizeLyricLineOpacityPercent(profile.lyricActiveUnsungOpacityPercent),
            lyricUnsungOpacityPercent = com.eza.hyperglow.customization
                .normalizeLyricLineOpacityPercent(profile.lyricUnsungOpacityPercent),
            lyricSungOpacityPercent = com.eza.hyperglow.customization
                .normalizeLyricLineOpacityPercent(profile.lyricSungOpacityPercent),
            lyricGlassFont = profile.lyricGlassFont,
            islandProgressGlow = profile.islandProgressGlow,
            islandGlowCoverColor = profile.islandGlowCoverColor,
            islandProgressGradient = profile.islandProgressGradient,
            islandProgressColor = com.eza.hyperglow.customization.normalizeIslandProgressColor(
                profile.islandProgressColor
            ),
            islandProgressStyle = com.eza.hyperglow.customization.normalizeIslandProgressStyle(
                profile.islandProgressStyle
            ),
            lyricLineLimit = normalizeLyricLineLimit(profile.lyricLineLimit),
            metadataVisible = profile.metadataVisible && widgets.any { it.type == "metadata" },
            metadataAnchor = if (profile.metadataAnchor == "bottom") "bottom" else "top",
            metadataSizePercent = profile.metadataSizePercent.coerceIn(50, 200),
            // 与 SceneCompiler.compileProfile 同源归一(未知值回落 stacked);两处不一致
            // 会让 validate 改写字段、wire 的 hash 校验拒收整份配置。
            metadataLayout = normalizeMetadataLayout(profile.metadataLayout),
            // 与 SceneCompiler.compileProfile 同源归一(越界回落默认而非钳制);两处不一致
            // 会让 validate 改写字段、wire 的 hash 校验拒收整份配置。
            metadataArtistSizePercent = normalizeSongInfoArtistSizePercent(
                profile.metadataArtistSizePercent
            ),
            metadataAlignment = profile.metadataAlignment.takeIf { it in ALIGNMENTS } ?: "auto",
            nextLineAlignment = profile.nextLineAlignment.takeIf { it in ALIGNMENTS } ?: "auto",
            artworkVisible = profile.artworkVisible,
            artworkShape = normalizeArtworkShape(profile.artworkShape),
            artworkSpin = profile.artworkSpin,
            artworkAdaptiveScale = profile.artworkAdaptiveScale,
            artworkSizeDp = normalizeArtworkSizeDp(profile.artworkSizeDp),
            weight = profile.weight.takeIf { it in WEIGHTS } ?: "Medium",
            textSize = profile.textSize.takeIf { it in TEXT_SIZES } ?: "normal",
            textSizeCustom = profile.textSizeCustom.coerceIn(50, 200),
            // 与 SceneCompiler.compileProfile 同源归一:仅锁屏原版样式生效,多行栈优先。
            embedInMediaCard = !aod && !profile.multiLineLyrics && profile.embedInMediaCard,
            embedShowProgressBar = profile.embedShowProgressBar,
            embedShowControls = profile.embedShowControls,
            fontFamily = profile.fontFamily.takeIf {
                it in FONT_FAMILIES || CustomFontContract.isCustomFontFamily(it)
            } ?: "spotify",
            animation = when {
                // 与 SceneCompiler.compile 同表同兜底:息屏与锁屏共用同一画布词表
                // (历史档曾把息屏非 Minimal 一律压回 Gradient;新档入词表后按成员放行)。
                profile.animation in ANIMATIONS -> profile.animation
                else -> "Gradient"
            },
            // 与 SceneCompiler.compileProfile 同源归一:两处不一致会让 validate 改写字段、
            // 配置 hash 校验拒收整份配置。
            wordEffect = normalizeWordEffectSpec(profile.wordEffect),
            glow = if (profile.glow == "On") "On" else "Off",
            lineSyncFillMode = normalizeLineSyncFillMode(profile.lineSyncFillMode),
            overflow = if (profile.overflow == "Clip") "Clip" else "Wrap",
            lineTransition = normalizeLineTransition(profile.lineTransition),
            lineTransitionSpeed = normalizeLineTransitionSpeed(profile.lineTransitionSpeed),
            // 与 SceneCompiler.compileProfile 同源归一(未知值回落 keep);两处不一致会让
            // validate 改写字段、wire 的 hash 校验拒收整份配置。
            noLyricsBehavior = com.eza.hyperglow.customization.normalizeNoLyricsBehavior(
                profile.noLyricsBehavior
            ),
            // 与 SceneCompiler.compileProfile 同源归一(去首尾空白、截断;空 = 默认文案,
            // 渲染层回落 PURE_MUSIC_TEXT_DEFAULT)。开关为纯布尔透传。
            pureMusicDisplay = profile.pureMusicDisplay,
            pureMusicText = com.eza.hyperglow.customization.normalizePureMusicText(
                profile.pureMusicText
            ),
            // 与 SceneCompiler.compileProfile 同源归一(非法行为回落 keep、延迟钳 0-30)。
            tailTimeoutBehavior = com.eza.hyperglow.customization.normalizeTailTimeoutBehavior(
                profile.tailTimeoutBehavior
            ),
            tailTimeoutDelaySeconds =
                com.eza.hyperglow.customization.normalizeTailTimeoutDelaySeconds(
                    profile.tailTimeoutDelaySeconds
                ),
            backgroundStyle = if (!aod && profile.backgroundStyle == "card") "card" else "none",
            cardAlpha = normalizeCardAlpha(profile.cardAlpha),
            cardColor = normalizeCardColor(profile.cardColor),
            cardMaterial = normalizeCardMaterial(profile.cardMaterial),
            cardHdrHighlight = profile.cardHdrHighlight,
            cardMaterialAlpha = normalizeCardMaterialAlpha(profile.cardMaterialAlpha),
            cardMaterialTuning = com.eza.hyperglow.customization.normalizeCardMaterialTuning(
                profile.cardMaterialTuning
            ),
            palette = profile.palette.asSequence()
                .filter { it.key in SEMANTIC_COLORS && SceneCompiler.isAllowedPaletteValue(it.value) }
                .take(SEMANTIC_COLORS.size)
                .associate { it.key to it.value }
        )
    }

    private fun normalizeIdentifier(value: String): String = value
        .lowercase()
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        .take(64)
        .ifBlank { "default" }

    private val SEMANTIC_COLORS = setOf(
        "secondaryText",
        "metadataText",
        "nextLineText",
        "sungText",
        "unsungText",
        "glow",
        "accent"
    )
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
    // (见 com.eza.hyperglow.customization.normalizeAuxMode,与编译侧同一份)。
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
}

internal object CompiledCustomizationBundleCodec {
    internal data class WirePayload(
        val protocol: Int,
        val userId: Int,
        val revision: Long,
        val hash: String,
        val json: String,
        /**
         * App-side experimental-mode toggle, forwarded so the hook side can let
         * [com.eza.hyperglow.root.capability.XiaomiCapabilityResolver] derive
         * surface capabilities from symbol probes on EXPERIMENTAL_ELIGIBLE profiles.
         * Defaults to false for older producers (backwards compatible).
         */
        val experimentalMode: Boolean = false
    )

    fun toBundle(
        configuration: CompiledCustomization,
        userId: Int = 0,
        experimentalMode: Boolean = false
    ): Bundle = toBundle(toWirePayload(configuration, userId, experimentalMode))

    fun toWirePayload(
        configuration: CompiledCustomization,
        userId: Int = 0,
        experimentalMode: Boolean = false
    ): WirePayload = WirePayload(
        protocol = PROTOCOL_VERSION,
        userId = userId.coerceAtLeast(0),
        revision = configuration.revision,
        hash = configuration.hash,
        json = SceneCompiler.json.encodeToString(configuration),
        experimentalMode = experimentalMode
    )

    fun snapshotFromBundle(bundle: Bundle): WirePayload? {
        val payload = WirePayload(
            protocol = bundle.getInt(KEY_PROTOCOL, 0),
            userId = bundle.getInt(KEY_USER_ID, -1),
            revision = bundle.getLong(KEY_REVISION, -1L),
            hash = bundle.getString(KEY_HASH).orEmpty(),
            json = bundle.getString(KEY_JSON).orEmpty(),
            experimentalMode = bundle.getBoolean(KEY_EXPERIMENTAL_MODE, false)
        )
        return payload.takeIf(::isValidWirePayload)
    }

    fun fromBundle(bundle: Bundle, expectedUserId: Int? = null): CompiledCustomization? {
        val payload = snapshotFromBundle(bundle) ?: return null
        return fromWirePayload(payload, expectedUserId)
    }

    fun fromWirePayload(
        payload: WirePayload,
        expectedUserId: Int? = null,
        onReject: ((reason: String) -> Unit)? = null
    ): CompiledCustomization? {
        if (!isValidWirePayload(payload)) {
            onReject?.invoke(
                "envelope_invalid(protocol=${payload.protocol},userId=${payload.userId}," +
                    "revision=${payload.revision},hashLen=${payload.hash.length},jsonLen=${payload.json.length})"
            )
            return null
        }
        if (expectedUserId != null && payload.userId != expectedUserId) {
            onReject?.invoke("user_mismatch(payload=${payload.userId},expected=$expectedUserId)")
            return null
        }
        val decoded = runCatching {
            SceneCompiler.json.decodeFromString<CompiledCustomization>(payload.json)
        }.getOrElse {
            onReject?.invoke(
                "json_decode_failed(${it.javaClass.simpleName}:${it.message?.take(120)})"
            )
            return null
        }
        if (decoded.revision != payload.revision || decoded.hash != payload.hash) {
            onReject?.invoke(
                "envelope_body_mismatch(revision:${payload.revision}->${decoded.revision}," +
                    "hash:${payload.hash}->${decoded.hash})"
            )
            return null
        }
        val validated = SystemUiCustomizationValidator.validate(decoded) ?: run {
            onReject?.invoke("validate_rejected(version=${decoded.version})")
            return null
        }
        if (validated.revision != decoded.revision || validated.hash != decoded.hash) {
            onReject?.invoke(
                "validate_rewrote_fields(${summarizeValidationChanges(decoded, validated)})"
            )
            return null
        }
        return validated
    }

    private fun summarizeValidationChanges(
        before: CompiledCustomization,
        after: CompiledCustomization
    ): String = runCatching {
        val changes = ArrayList<String>()
        collectJsonChanges(
            path = "",
            before = SceneCompiler.json.encodeToJsonElement(before),
            after = SceneCompiler.json.encodeToJsonElement(after),
            out = changes
        )
        changes.take(MAX_VALIDATION_DIFF_ENTRIES).joinToString(",")
    }.getOrElse { "diff_unavailable" }

    private fun collectJsonChanges(
        path: String,
        before: JsonElement,
        after: JsonElement,
        out: MutableList<String>
    ) {
        if (before == after || out.size >= MAX_VALIDATION_DIFF_ENTRIES) return
        if (before is JsonObject && after is JsonObject) {
            (before.keys + after.keys).forEach { key ->
                val beforeChild = before[key]
                val afterChild = after[key]
                when {
                    beforeChild == null -> out += "$path$key=<absent>->$afterChild"
                    afterChild == null -> out += "$path$key=$beforeChild-><absent>"
                    else -> collectJsonChanges("$path$key.", beforeChild, afterChild, out)
                }
            }
        } else if (before is JsonArray && after is JsonArray) {
            if (before.size != after.size) {
                out += "${path}size=${before.size}->${after.size}"
            } else {
                before.indices.forEach { index ->
                    collectJsonChanges("$path$index.", before[index], after[index], out)
                }
            }
        } else {
            out += "${path.removeSuffix(".")}=$before->$after"
        }
    }

    internal fun isValidWirePayload(payload: WirePayload): Boolean {
        if (payload.protocol != PROTOCOL_VERSION) return false
        if (payload.userId < 0 || payload.revision < 0L) return false
        if (payload.hash.length != SHA_256_HEX_LENGTH ||
            payload.hash.any { it !in '0'..'9' && it !in 'a'..'f' }
        ) return false
        if (payload.json.isBlank() || payload.json.length > SceneCompiler.MAX_CONFIG_BYTES) {
            return false
        }
        return payload.json.toByteArray(Charsets.UTF_8).size <= SceneCompiler.MAX_CONFIG_BYTES
    }

    private fun toBundle(payload: WirePayload): Bundle = Bundle().apply {
        putInt(KEY_PROTOCOL, payload.protocol)
        putInt(KEY_USER_ID, payload.userId)
        putLong(KEY_REVISION, payload.revision)
        putString(KEY_HASH, payload.hash)
        putString(KEY_JSON, payload.json)
        putBoolean(KEY_EXPERIMENTAL_MODE, payload.experimentalMode)
    }

    private const val PROTOCOL_VERSION = 3
    private const val SHA_256_HEX_LENGTH = 64
    private const val MAX_VALIDATION_DIFF_ENTRIES = 24
    private const val KEY_PROTOCOL = "protocol"
    private const val KEY_USER_ID = "userId"
    private const val KEY_REVISION = "revision"
    private const val KEY_HASH = "hash"
    private const val KEY_JSON = "json"
    private const val KEY_EXPERIMENTAL_MODE = "experimentalMode"
}
