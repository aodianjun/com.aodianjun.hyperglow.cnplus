package com.eza.hyperglow.aod

import com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_MAX
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AodStateWireCodecTest {
    @Test
    fun validSnapshotAndKeepAliveRoundTripWithoutAndroidBundle() {
        val snapshot = snapshotMessage(
            value = snapshotValue(
                original = "line",
                romanized = "romanized",
                translated = "translated",
                metadata = "track · artist",
                words = listOf(AodStateWireWord("li", "ri", 10L, 20L, true, 0, 2)),
                ruby = listOf(AodStateWireRuby(0, 2, "reading")),
                layoutGroups = listOf(AodStateWireLayoutGroup(0, 4, "phrase", true, 0.75))
            )
        )
        val snapshotEnvelope = AodStateWireCodec.encode(snapshot)

        assertEquals(snapshot, snapshotEnvelope?.let(AodStateWireCodec::decode))

        val keepAlive = AodStateWireMessage.KeepAlive(
            revision = 7L,
            userId = 10,
            updatedAtElapsedMs = 900L,
            keepAlive = true,
            wakeSignal = 44L,
            playbackActive = true
        )
        val keepAliveEnvelope = AodStateWireCodec.encode(keepAlive)
            ?.copy(body = byteArrayOf(1, 2, 3))

        assertEquals(keepAlive, keepAliveEnvelope?.let(AodStateWireCodec::decode))

        val paused = AodStateWireMessage.Hidden(
            revision = 8L,
            userId = 10,
            updatedAtElapsedMs = 901L,
            keepAlive = false,
            wakeSignal = 0L,
            pauseRetentionEligible = true
        )
        assertEquals(paused, AodStateWireCodec.encode(paused)?.let(AodStateWireCodec::decode))
    }

    @Test
    fun keepAliveExpiredSurvivesEnvelopeRoundTrip() {
        val snapshot = snapshotMessage().copy(keepAliveExpired = true)
        assertEquals(
            snapshot,
            AodStateWireCodec.encode(snapshot)?.let(AodStateWireCodec::decode)
        )

        val keepAlive = AodStateWireMessage.KeepAlive(
            revision = 9L,
            userId = 10,
            updatedAtElapsedMs = 902L,
            keepAlive = false,
            wakeSignal = 44L,
            playbackActive = true,
            keepAliveExpired = true
        )
        assertEquals(
            keepAlive,
            AodStateWireCodec.encode(keepAlive)?.let(AodStateWireCodec::decode)
        )
    }

    @Test
    fun exactCollectionLimitsRoundTripAndOverLimitsFailClosedBeforeMapping() {
        val exact = snapshotMessage(
            value = snapshotValue(
                original = "x".repeat(500),
                words = List(AodStateWireLimits.MAX_WORDS) { index ->
                    AodStateWireWord("w", "r", index.toLong(), index + 1L, false, index, index + 1)
                },
                ruby = List(AodStateWireLimits.MAX_RUBY) { index ->
                    AodStateWireRuby(index, index + 1, "r")
                },
                layoutGroups = List(AodStateWireLimits.MAX_LAYOUT_GROUPS) { index ->
                    val start = index % 499
                    AodStateWireLayoutGroup(start, start + 1, "word", true, 0.5)
                }
            )
        )
        val exactEnvelope = AodStateWireCodec.encode(exact)

        assertEquals(exact, exactEnvelope?.let(AodStateWireCodec::decode))
        assertNull(
            AodStateWireCodec.encode(
                exact.copy(value = exact.value.copy(words = exact.value.words + exact.value.words.first()))
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                exact.copy(value = exact.value.copy(ruby = exact.value.ruby + exact.value.ruby.first()))
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                exact.copy(
                    value = exact.value.copy(
                        layoutGroups = exact.value.layoutGroups + exact.value.layoutGroups.first()
                    )
                )
            )
        )

        val body = requireNotNull(exactEnvelope?.body)
        for ((offset, limit) in listOf(
            8 to AodStateWireLimits.MAX_WORDS,
            12 to AodStateWireLimits.MAX_RUBY,
            16 to AodStateWireLimits.MAX_LAYOUT_GROUPS
        )) {
            val malformed = body.copyOf()
            ByteBuffer.wrap(malformed).putInt(offset, limit + 1)
            assertNull(AodStateWireCodec.decode(exactEnvelope.copy(body = malformed)))
        }
    }

    @Test
    fun aggregateAsciiAndMultibyteOverflowFailClosed() {
        val asciiOverflow = snapshotMessage(
            value = snapshotValue(
                words = List(100) {
                    AodStateWireWord("x".repeat(500), "", 0L, 1L, false, -1, -1)
                }
            )
        )
        val multibyteOverflow = snapshotMessage(
            value = snapshotValue(
                words = List(34) {
                    AodStateWireWord("界".repeat(500), "", 0L, 1L, false, -1, -1)
                }
            )
        )

        assertNull(AodStateWireCodec.encode(asciiOverflow))
        assertNull(AodStateWireCodec.encode(multibyteOverflow))
    }

    /**
     * 聚合预算两端同口径:aodRotationMode 在编码体里按样式串写入、解码侧计入同一个
     * 聚合预算,校验侧漏计会让「编码通过、解码拒收」(差值 4~9 字节)的包在消费端静默
     * 丢失。这里钉住「解码侧口径正好 48KiB 通过、多 1 字节在编码侧就被拒」。
     */
    @Test
    fun rotationModeCountsTowardTheSameAggregateBudgetAsTheDecoder() {
        val cap = AodStateWireLimits.MAX_AGGREGATE_TEXT_UTF8_BYTES
        // snapshotValue 的固定文本:original/nextLine/metadata + 13 项样式。
        val fixedBytes = listOf(
            "line", "nextline", "track",
            "static_bottom", "Medium", "normal", "Main only", "Gradient", "Off", "Fluid",
            "Top to bottom", "Wrap", "Fade up", "noto", "auto", "top"
        ).sumOf(::aodUtf8Bytes)
        val rotationBytes = aodUtf8Bytes("landscape")

        val atCap = snapshotMessage(
            value = snapshotValue(words = fillWords(cap - fixedBytes - rotationBytes))
        )
        val envelope = requireNotNull(AodStateWireCodec.encode(atCap))

        assertEquals(atCap, AodStateWireCodec.decode(envelope))
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(words = fillWords(cap - fixedBytes - rotationBytes + 1))
                )
            )
        )
    }

    /** 以 500 字节词填满 [bytes]:整词 + 一个精确补齐词(单字段上限内)。 */
    private fun fillWords(bytes: Int): List<AodStateWireWord> {
        val full = bytes / AodStateWireLimits.MAX_LYRIC_CHARS
        val rest = bytes % AodStateWireLimits.MAX_LYRIC_CHARS
        return List(full) { AodStateWireWord("x".repeat(500), "", 0L, 1L, false, -1, -1) } +
            if (rest > 0) {
                listOf(AodStateWireWord("x".repeat(rest), "", 0L, 1L, false, -1, -1))
            } else {
                emptyList()
            }
    }

    @Test
    fun bodyCeilingTruncationUnknownVersionAndUnknownKindFailClosed() {
        val envelope = requireNotNull(AodStateWireCodec.encode(snapshotMessage()))
        val body = requireNotNull(envelope.body)

        assertNull(
            AodStateWireCodec.decode(
                envelope.copy(body = ByteArray(AodStateWireLimits.MAX_ENCODED_BODY_BYTES + 1))
            )
        )
        assertNull(AodStateWireCodec.decode(envelope.copy(body = body.copyOf(body.size - 1))))
        val unknownBodyVersion = body.copyOf()
        ByteBuffer.wrap(unknownBodyVersion).putInt(4, 99)
        assertNull(AodStateWireCodec.decode(envelope.copy(body = unknownBodyVersion)))
        assertNull(
            AodStateWireCodec.decode(
                envelope.copy(protocol = AodStateWireContract.PROTOCOL_VERSION + 1)
            )
        )
        assertNull(AodStateWireCodec.decode(envelope.copy(kind = 99)))
    }

    @Test
    fun malformedStringsNonfiniteValuesAndInvalidRangesFailClosed() {
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue(speed = Float.NaN))
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(
                        original = "line",
                        ruby = listOf(AodStateWireRuby(0, 9, "reading"))
                    )
                )
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(
                        weight = "x".repeat(AodStateWireLimits.MAX_STYLE_CHARS + 1)
                    )
                )
            )
        )

        val envelope = requireNotNull(AodStateWireCodec.encode(snapshotMessage()))
        val body = requireNotNull(envelope.body).copyOf()
        body[28] = 2
        assertNull(AodStateWireCodec.decode(envelope.copy(body = body)))
    }

    @Test
    fun unsupportedStylesAndUnboundedPlaybackValuesFailClosed() {
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue().copy(lineSyncFillMode = "Diagonal"))
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue().copy(transitionMode = "Slide"))
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue().copy(durationMs = 0L))
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue().copy(
                        durationMs = AodStateWireLimits.MAX_MEDIA_DURATION_MS + 1L
                    )
                )
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(speed = AodStateWireLimits.MAX_PLAYBACK_SPEED + 0.1f)
                )
            )
        )
    }

    @Test
    fun transitionVocabularyIsWhitelistedWithLegacyLowerCaseAliases() {
        for (mode in listOf("Fade up", "Crossfade", "Slide up", "Slide left", "Zoom", "None")) {
            assertEquals(mode, normalizeAodTransition(mode))
            // 词表内的值必须能通过 fail-closed 校验编码进 wire,并按原值回环
            val message = snapshotMessage(value = snapshotValue().copy(transitionMode = mode))
            assertNotNull(AodStateWireCodec.encode(message))
            assertEquals(message, AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode))
        }
        // 历史小写别名:Lyricon 曾以联动 preset id(continuity/crossfade/none)填 transition。
        // "none" 必须归一到真正关闭换行的 "None",不能再落到 "Fade up"(静默开启换行动画)。
        assertEquals("Fade up", normalizeAodTransition("continuity"))
        assertEquals("Crossfade", normalizeAodTransition("crossfade"))
        assertEquals("None", normalizeAodTransition("none"))
        // 未知值 fail-safe 兜底 "Fade up";与原值不等,编码侧仍 fail-closed 拒绝裸 "Slide"
        assertEquals("Fade up", normalizeAodTransition("Slide"))
        assertEquals("Fade up", normalizeAodTransition(""))
    }

    @Test
    fun malformedUtf16FailsClosedInsteadOfReplacingCharacters() {
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue(original = "line\uD83D"))
            )
        )
    }

    @Test
    fun senderAndReceiverUseSameLimitsContract() {
        val exactText = "x".repeat(AodStateWireLimits.MAX_LYRIC_CHARS)
        val exact = snapshotMessage(value = snapshotValue(original = exactText))
        val envelope = requireNotNull(AodStateWireCodec.encode(exact))

        assertEquals(exact, AodStateWireCodec.decode(envelope))
        assertTrue(requireNotNull(envelope.body).size <= AodStateWireLimits.MAX_ENCODED_BODY_BYTES)
        assertEquals(48 * 1024, AodStateWireLimits.MAX_AGGREGATE_TEXT_UTF8_BYTES)
        // 编码体上限 = 文本聚合预算 + 歌曲图片 JPEG 预算 + 结构开销(两账分计)。
        assertEquals(96 * 1024, AodStateWireLimits.MAX_ENCODED_BODY_BYTES)
        assertEquals(24 * 1024, AodStateWireLimits.MAX_ARTWORK_BYTES)
        assertEquals(
            com.eza.hyperglow.producer.MAX_ARTWORK_JPEG_BYTES,
            AodStateWireLimits.MAX_ARTWORK_BYTES
        )
    }

    @Test
    fun nextLineAuxTextRoundTripsAndUntrimmedFailsClosed() {
        // 下一行辅助文字(「显示第二行辅助文字」)随行文本过桥:内容相等是回环/去重判定的基石。
        val message = snapshotMessage(
            value = snapshotValue(
                nextLine = "nextline",
                nextLineRomanized = "next roma",
                nextLineTranslated = "next trans"
            )
        )
        assertEquals(message, AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode))
        // 首尾空白 fail-closed(与 nextLine 同口径,归一到投影侧)。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue(nextLineTranslated = " padded "))
            )
        )
    }

    @Test
    fun translationWordsRoundTripAndOverLimitFailsClosed() {
        // 插件逐字翻译词表(v8)随快照过桥:片段文本 + 时间窗必须原样回环——渲染侧按它驱动
        // 翻译辅助行的逐字点亮,任一侧丢字段都会让实机静默回落到行内几何合成。
        val message = snapshotMessage(
            value = snapshotValue(
                translated = "我爱你",
                translationWords = listOf(
                    AodStateWireWord("我", "", 0L, 300L, true, -1, -1),
                    AodStateWireWord(" 爱", "", 300L, 700L, true, -1, -1),
                    AodStateWireWord(" 你", "", 700L, 1_000L, true, -1, -1)
                )
            )
        )
        assertEquals(message, AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode))
        // 条数与主行词表共享上限:超限整包拒收(fail-closed,不静默截断)。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(
                        translationWords = List(AodStateWireLimits.MAX_WORDS + 1) {
                            AodStateWireWord("x", "", 0L, 1L, true, -1, -1)
                        }
                    )
                )
            )
        )
    }

    @Test
    fun artworkFrameRoundTripsWithContentEquality() {
        val jpegBytes = ByteArray(64) { it.toByte() }
        val message = snapshotMessage(
            value = snapshotValue(
                artworkJpeg = ArtworkJpeg(jpegBytes.copyOf()),
                artworkKey = "com.music.player|song|artist"
            )
        )
        val envelope = requireNotNull(AodStateWireCodec.encode(message))
        val decoded = AodStateWireCodec.decode(envelope)

        assertEquals(message, decoded)
        // 同帧不同实例必须相等(按内容比较):wire 快照整对象相等是回环/去重判定的基石。
        assertEquals(ArtworkJpeg(jpegBytes.copyOf()), ArtworkJpeg(jpegBytes.copyOf()))
        assertEquals(
            ArtworkJpeg(jpegBytes.copyOf()).hashCode(),
            ArtworkJpeg(jpegBytes.copyOf()).hashCode()
        )
        assertFalse(ArtworkJpeg(byteArrayOf(1, 2, 3)) == ArtworkJpeg(byteArrayOf(1, 2, 4)))
    }

    @Test
    fun oversizeHalfOrUntrimmedArtworkFailsClosed() {
        // 超限 JPEG:直接拒绝出包(有界渲染器契约)。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(
                        artworkJpeg = ArtworkJpeg(ByteArray(AodStateWireLimits.MAX_ARTWORK_BYTES + 1)),
                        artworkKey = "key"
                    )
                )
            )
        )
        // 半截帧:有图无键 / 有键无图,一律拒收。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue(artworkJpeg = ArtworkJpeg(byteArrayOf(1))))
            )
        )
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(value = snapshotValue(artworkKey = "key"))
            )
        )
        // 规范键必须 trim 后原样:带首尾空白拒收。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(
                        artworkJpeg = ArtworkJpeg(byteArrayOf(1)),
                        artworkKey = " key "
                    )
                )
            )
        )
        // 键超长拒收。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue(
                        artworkJpeg = ArtworkJpeg(byteArrayOf(1)),
                        artworkKey = "k".repeat(AodStateWireLimits.MAX_ARTWORK_KEY_CHARS + 1)
                    )
                )
            )
        )
    }

    @Test
    fun encodedEnvelopeOwnsBodyBytes() {
        val envelope = requireNotNull(AodStateWireCodec.encode(snapshotMessage()))
        val first = requireNotNull(envelope.body)
        val second = requireNotNull(requireNotNull(AodStateWireCodec.encode(snapshotMessage())).body)

        assertFalse(first === second)
        assertArrayEquals(first, second)
    }

    private fun snapshotMessage(
        value: AodStateWireSnapshot = snapshotValue()
    ) = AodStateWireMessage.Snapshot(
        revision = 7L,
        userId = 10,
        updatedAtElapsedMs = 800L,
        keepAlive = true,
        wakeSignal = 33L,
        playbackActive = true,
        value = value
    )

    @Test
    fun upcomingLinesRoundTripAndOverLimitFailsClosed() {
        val snapshot = snapshotMessage(
            value = snapshotValue(
                upcomingLines = List(MULTI_LINE_NEXT_LINES_MAX) { "line$it" }
            )
        )
        assertEquals(snapshot, AodStateWireCodec.encode(snapshot)?.let(AodStateWireCodec::decode))

        val overLimit = snapshotMessage(
            value = snapshotValue(
                upcomingLines = List(MULTI_LINE_NEXT_LINES_MAX + 1) { "line$it" }
            )
        )
        assertNull(AodStateWireCodec.encode(overLimit))
    }

    private fun snapshotValue(
        original: String = "line",
        romanized: String = "",
        translated: String = "",
        nextLine: String = "nextline",
        nextLineRomanized: String = "",
        upcomingLines: List<String> = emptyList(),
        nextLineTranslated: String = "",
        metadata: String = "track",
        speed: Float = 1f,
        words: List<AodStateWireWord> = emptyList(),
        translationWords: List<AodStateWireWord> = emptyList(),
        ruby: List<AodStateWireRuby> = emptyList(),
        layoutGroups: List<AodStateWireLayoutGroup> = emptyList(),
        weight: String = "Medium",
        artworkJpeg: ArtworkJpeg = ArtworkJpeg.EMPTY,
        artworkKey: String = ""
    ) = AodStateWireSnapshot(
        trackGeneration = 12L,
        aodEnabled = true,
        lockscreenEnabled = true,
        positionFollowingEnabled = true,
        burnInPattern = "static_bottom",
        burnInIntervalMs = 60_000L,
        suppressStockAodContent = true,
        aodRotateWithDevice = true,
        aodRotationMode = "landscape",
        aodRotationSettleMs = 2_000L,
        aodCanvasAnchorLandscape = 0.6f,
        aodLandscapeTextScale = 0.85f,
        aodLandscapeHideStock = false,
        aodLandscapeFullscreen = false,
        aodCanvasPaddingPortraitXPercent = 10f,
        aodCanvasPaddingPortraitYPercent = 12f,
        aodCanvasPaddingLandscapeXPercent = 14f,
        aodCanvasPaddingLandscapeYPercent = 16f,
        original = original,
        romanized = romanized,
        translated = translated,
        nextLine = nextLine,
        nextLineRomanized = nextLineRomanized,
        nextLineTranslated = nextLineTranslated,
        upcomingLines = upcomingLines,
        metadata = metadata,
        alignedRight = true,
        lineLevelSync = true,
        lineStartMs = 10L,
        lineEndMs = 20L,
        durationMs = 1_000L,
        positionMs = 100L,
        sampledAtElapsedMs = 700L,
        speed = speed,
        words = words,
        translationWords = translationWords,
        ruby = ruby,
        layoutGroups = layoutGroups,
        weight = weight,
        textSizeMode = "normal",
        textSizeCustom = 100,
        secondaryMode = "Main only",
        animationMode = "Gradient",
        glowMode = "Off",
        motionMode = "Fluid",
        lineSyncFillMode = "Top to bottom",
        overflowMode = "Wrap",
        transitionMode = "Fade up",
        fontFamily = "noto",
        alignmentMode = "auto",
        metadataVisible = true,
        metadataAnchor = "top",
        adaptiveSectioning = true,
        artworkJpeg = artworkJpeg,
        artworkKey = artworkKey
    )

    @Test
    fun duetLineRoundTripsThroughWireBody() {
        // harmony(v9)为纯布尔,随并发行区往返:和声身份必须活过 wire,渲染侧才走辅助行车道。
        val message = snapshotMessage(
            value = snapshotValue().copy(
                duetLine = AodStateWireDuetLine(
                    text = "second line",
                    romanized = "roma",
                    translated = "trans",
                    alignedRight = true,
                    harmony = true,
                    lineStartMs = 40L,
                    lineEndMs = 900L,
                    words = listOf(AodStateWireWord("sec", "", 40L, 900L, true, -1, -1))
                )
            )
        )
        assertEquals(message, AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode))
    }

    @Test
    fun harmonyLinesRoundTripThroughWireBody() {
        val message = snapshotMessage(
            value = snapshotValue().copy(
                harmonyLines = listOf(
                    AodStateWireDuetLine(
                        text = "echo 1",
                        harmony = true,
                        lineStartMs = 40L,
                        lineEndMs = 900L,
                        words = listOf(AodStateWireWord("echo", "", 40L, 500L, true, -1, -1))
                    ),
                    AodStateWireDuetLine(
                        text = "echo 2",
                        romanized = "ro",
                        translated = "tr",
                        alignedRight = true,
                        alignedRightMarkers = true,
                        harmony = true,
                        lineStartMs = 200L,
                        lineEndMs = 800L
                    )
                )
            )
        )
        val decoded = AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode)
        assertEquals(message, decoded)
        val lines = (decoded as AodStateWireMessage.Snapshot).value.harmonyLines
        assertEquals(listOf("echo 1", "echo 2"), lines.map { it.text })
        assertEquals(1, lines[0].words.size)
        assertTrue(lines.all { it.harmony })
    }

    @Test
    fun harmonyLinesCountAndWordBudgetAreBoundedOnWire() {
        val baseLine = AodStateWireDuetLine(
            text = "echo",
            harmony = true,
            lineStartMs = 0L,
            lineEndMs = 100L
        )
        // 超过 MAX_HARMONY_LINES(4):整包拒收。
        val tooMany = snapshotMessage(
            value = snapshotValue().copy(harmonyLines = List(5) { baseLine })
        )
        assertNull(AodStateWireCodec.encode(tooMany))

        // 与主行/d标共享 MAX_WORDS。
        val word = AodStateWireWord("w", "", 0L, 1L, false, -1, -1)
        val tooManyWords = snapshotMessage(
            value = snapshotValue().copy(
                words = List(100) { word },
                harmonyLines = listOf(baseLine.copy(words = List(29) { word }))
            )
        )
        assertNull(AodStateWireCodec.encode(tooManyWords))
    }

    @Test
    fun interludeWindowRoundTripsThroughWireBody() {
        // v10 间奏区:上一行 end .. 下一行 start 的原始空隙两端,0/0 = 无。
        val message = snapshotMessage(
            value = snapshotValue().copy(
                durationMs = 60_000L,
                interludeStartMs = 12_000L,
                interludeEndMs = 24_000L
            )
        )
        val decoded = AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode)
        assertEquals(message, decoded)
        assertEquals(12_000L, (decoded as AodStateWireMessage.Snapshot).value.interludeStartMs)
        assertEquals(24_000L, decoded.value.interludeEndMs)

        // 无长间奏:0/0 往返后仍是 0/0(渲染面据此判定"不画圆点")。
        val none = snapshotMessage(value = snapshotValue())
        val decodedNone = AodStateWireCodec.encode(none)?.let(AodStateWireCodec::decode)
        assertEquals(none, decodedNone)
        assertEquals(0L, (decodedNone as AodStateWireMessage.Snapshot).value.interludeStartMs)
        assertEquals(0L, decodedNone.value.interludeEndMs)
    }

    @Test
    fun noLyricsFlagRoundTripsThroughWireBody() {
        // v12:pureMusic 之后追加真无歌词标记;布尔值往返保持,旧字段一字不动。
        val message = snapshotMessage(value = snapshotValue().copy(noLyrics = true))
        val decoded = AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode)
        assertEquals(message, decoded)
        val value = (decoded as AodStateWireMessage.Snapshot).value
        assertTrue(value.noLyrics)
        assertFalse(value.pureMusic)
        assertEquals("line", value.original)
        assertEquals(12L, value.trackGeneration)

        // false 同样往返(旧端默认值;新增布尔不改变旧字段的线格式)。
        val none = snapshotMessage(value = snapshotValue().copy(noLyrics = false))
        val decodedNone = AodStateWireCodec.encode(none)?.let(AodStateWireCodec::decode)
        assertEquals(none, decodedNone)
        assertFalse((decodedNone as AodStateWireMessage.Snapshot).value.noLyrics)

        // 与 pureMusic 相邻:两者各自独立往返,不互相覆盖。
        val both = snapshotMessage(
            value = snapshotValue().copy(pureMusic = true, noLyrics = true)
        )
        val decodedBoth = AodStateWireCodec.encode(both)?.let(AodStateWireCodec::decode)
        assertEquals(both, decodedBoth)
        assertTrue((decodedBoth as AodStateWireMessage.Snapshot).value.pureMusic)
        assertTrue(decodedBoth.value.noLyrics)
    }

    @Test
    fun tailEligibleFlagRoundTripsThroughWireBody() {
        // v12 尾部:noLyrics 之后追加 tailEligible(纯布尔);true/false 都保持往返。
        val message = snapshotMessage(value = snapshotValue().copy(tailEligible = true))
        val decoded = AodStateWireCodec.encode(message)?.let(AodStateWireCodec::decode)
        assertEquals(message, decoded)
        val value = (decoded as AodStateWireMessage.Snapshot).value
        assertTrue(value.tailEligible)
        assertFalse(value.noLyrics)
        assertEquals("line", value.original)

        val none = snapshotMessage(value = snapshotValue().copy(tailEligible = false))
        val decodedNone = AodStateWireCodec.encode(none)?.let(AodStateWireCodec::decode)
        assertEquals(none, decodedNone)
        assertFalse((decodedNone as AodStateWireMessage.Snapshot).value.tailEligible)

        // 与 noLyrics/pureMusic 相邻但互不覆盖。
        val both = snapshotMessage(
            value = snapshotValue().copy(
                pureMusic = true,
                noLyrics = true,
                tailEligible = true
            )
        )
        val decodedBoth = AodStateWireCodec.encode(both)?.let(AodStateWireCodec::decode)
        assertEquals(both, decodedBoth)
        assertTrue((decodedBoth as AodStateWireMessage.Snapshot).value.tailEligible)
        assertTrue(decodedBoth.value.noLyrics)
        assertTrue(decodedBoth.value.pureMusic)
    }

    @Test
    fun interludeWindowFailsClosedOnDegenerateOrOutOfRangeWindow() {
        // 半截窗口(起点为 0 却有终点):不透明传递策略原语,半截一律整包拒收。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue().copy(
                        durationMs = 60_000L,
                        interludeStartMs = 0L,
                        interludeEndMs = 24_000L
                    )
                )
            )
        )
        // 终点早于起点。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue().copy(
                        durationMs = 60_000L,
                        interludeStartMs = 24_000L,
                        interludeEndMs = 12_000L
                    )
                )
            )
        )
        // 终点越过歌长(与 lineEndMs 同口径)。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue().copy(
                        durationMs = 60_000L,
                        interludeStartMs = 12_000L,
                        interludeEndMs = 90_000L
                    )
                )
            )
        )
        // 负起点。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue().copy(
                        durationMs = 60_000L,
                        interludeStartMs = -1L,
                        interludeEndMs = 24_000L
                    )
                )
            )
        )
    }

    @Test
    fun duetLineFailsClosedOnBlankTextOrWindowBeyondDuration() {
        // 空白文本:isValidSnapshot 拒收 → 编码直接出包失败(fail-closed)。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue().copy(
                        duetLine = AodStateWireDuetLine(
                            text = "   ",
                            lineStartMs = 0L,
                            lineEndMs = 10L,
                            words = emptyList()
                        )
                    )
                )
            )
        )
        // 行窗越过歌长(快照 duration=1000):拒收。
        assertNull(
            AodStateWireCodec.encode(
                snapshotMessage(
                    value = snapshotValue().copy(
                        duetLine = AodStateWireDuetLine(
                            text = "second",
                            lineStartMs = 0L,
                            lineEndMs = 2_000L,
                            words = emptyList()
                        )
                    )
                )
            )
        )
    }

    @Test
    fun everyRejectionGateNamesItselfAndAValidEnvelopeNamesNone() {
        // 报告 R1-… 曾连打六条一模一样的 "Rejected invalid state payload":真实原因是应用
        // 升级后 hook 进程尚未重启(会自愈),日志却分不出它与载荷损坏。
        val envelope = requireNotNull(AodStateWireCodec.encode(snapshotMessage()))
        val body = requireNotNull(envelope.body)
        val unknownBodyVersion = body.copyOf()
        ByteBuffer.wrap(unknownBodyVersion).putInt(4, 99)

        assertNull(AodStateWireCodec.decodeRejectReason(envelope))
        assertEquals(
            "protocol_mismatch",
            AodStateWireCodec.decodeRejectReason(
                envelope.copy(protocol = AodStateWireContract.PROTOCOL_VERSION + 1)
            )
        )
        assertEquals(
            "invalid_scalars",
            AodStateWireCodec.decodeRejectReason(envelope.copy(revision = -1L))
        )
        assertEquals(
            "unknown_kind",
            AodStateWireCodec.decodeRejectReason(envelope.copy(kind = 99))
        )
        assertEquals(
            "missing_body",
            AodStateWireCodec.decodeRejectReason(envelope.copy(body = null))
        )
        assertEquals(
            "undecodable_body",
            AodStateWireCodec.decodeRejectReason(envelope.copy(body = unknownBodyVersion))
        )
        assertEquals(
            "undecodable_body",
            AodStateWireCodec.decodeRejectReason(envelope.copy(body = body.copyOf(body.size - 1)))
        )
    }

    @Test
    fun aNonSnapshotKindRejectsOnlyOnItsOwnGate() {
        // 闸门有序:无 body 的 KeepAlive 不得被报成 missing_body。
        val envelope = requireNotNull(
            AodStateWireCodec.encode(
                AodStateWireMessage.KeepAlive(
                    revision = 1L,
                    userId = 0,
                    updatedAtElapsedMs = 1L,
                    keepAlive = true,
                    wakeSignal = 0L
                )
            )
        )
        assertNull(AodStateWireCodec.decodeRejectReason(envelope))
    }
}