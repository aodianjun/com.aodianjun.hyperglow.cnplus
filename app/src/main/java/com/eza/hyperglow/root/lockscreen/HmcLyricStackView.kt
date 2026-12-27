package com.eza.hyperglow.root.lockscreen

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.view.Choreographer
import android.view.View
import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.LYRIC_ACTIVE_SUNG_OPACITY_DEFAULT
import com.eza.hyperglow.customization.LYRIC_ACTIVE_UNSUNG_OPACITY_DEFAULT
import com.eza.hyperglow.customization.LYRIC_SUNG_OPACITY_DEFAULT
import com.eza.hyperglow.customization.LYRIC_UNSUNG_OPACITY_DEFAULT
import com.eza.hyperglow.customization.MULTI_LINE_HISTORY_LINES_DEFAULT
import com.eza.hyperglow.customization.MULTI_LINE_NEXT_LINES_DEFAULT
import com.eza.hyperglow.customization.MULTI_LINE_ACTIVE_Y_PERCENT_DEFAULT
import com.eza.hyperglow.customization.normalizeMultiLineActiveYPercent
import com.eza.hyperglow.customization.normalizeMultiLineBlurScalePercent
import com.eza.hyperglow.customization.normalizeMultiLineDistanceBlurStartLine
import com.eza.hyperglow.customization.normalizeMultiLineHistoryLines
import com.eza.hyperglow.customization.normalizeMultiLineNextLines
import com.eza.hyperglow.customization.normalizeMultiLineTextSizePercent
import com.eza.hyperglow.customization.auxShowsReading
import com.eza.hyperglow.customization.auxShowsTranslation
import com.eza.hyperglow.customization.effectiveLyricTextShadow
import com.eza.hyperglow.aod.SpectrumFrame
import com.eza.hyperglow.root.aod.AodCanvasSpectrum
import com.eza.hyperglow.root.aod.LyricSpectrumRenderer
import com.eza.hyperglow.root.aod.LyricTextEffects
import com.eza.hyperglow.root.aod.lyricTextShadowStyle
import com.eza.hyperglow.root.aod.AodCanvasVerticalAlignment
import com.eza.hyperglow.root.aod.AodLyricCanvasView
import com.eza.hyperglow.root.aod.LyricGlyphBox
import com.eza.hyperglow.root.aod.duetLineCarried
import com.eza.hyperglow.root.aod.AodResolvedPalette
import com.eza.hyperglow.root.aod.LyricTypefaceResolver
import com.eza.hyperglow.root.aod.baseTextSizeSp
import com.eza.hyperglow.root.aod.resolveAlignmentMode
import com.eza.hyperglow.root.aod.textSizeModeMultiplier
import com.eza.hyperglow.root.aod.resolveAodPalette
import com.eza.hyperglow.root.aod.toAodCanvasContent
import com.eza.hyperglow.root.aod.toAodCanvasSpectrum
import com.eza.hyperglow.root.projection.LyricDuetLine
import com.eza.hyperglow.root.projection.LyricSnapshot
import com.eza.hyperglow.root.projection.LyricSurfaceKind
import com.eza.hyperglow.root.transition.TransitionSnapshotRenderable
import com.eza.hyperglow.producer.duetCompareKey
import com.eza.hyperglow.producer.sameDuetLyricText
import com.eza.hyperglow.producer.stripDuetMarker
import com.eza.hyperglow.root.projection.LyricWord
import com.eza.hyperglow.root.spectrum.SystemUiSpectrumCapture
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * AMLL-style multi-line lock-screen lyrics: previous lines above, the active line at the
 * anchor, upcoming lines below, all sliding through one spring. How many lines are kept on
 * each side is user-configurable (multiLineHistoryLines / multiLineNextLines).
 *
 * This is the look HyperMusicCover's `LyricView` has, drawn against HyperGlow's existing
 * `LyricSnapshot` instead of that module's `LockLyrics`. The projection wire only carries the
 * active line plus a short look-ahead, so previous lines are kept here as history and the
 * look-ahead becomes the unsung rows below. The first lines of a track start with an empty
 * history; no local lyric database is needed.
 *
 * The active line is filled left-to-right by position; the others are dim and slightly
 * smaller. Translation/romanisation come from the profile's auxiliary mode. HDR, background
 * vocals and the duet companion line are not drawn here (the canvas renderer still owns
 * those on the AOD side).
 */
internal class HmcLyricStackView(context: Context) : View(context), TransitionSnapshotRenderable {

    private data class StackLine(
        val text: String,
        val translated: String,
        val romanized: String,
        val startMs: Long,
        val endMs: Long,
        val alignedRight: Boolean,
        val words: List<LyricWord>,
    )

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
    private val history = ArrayDeque<StackLine>()
    private var active: StackLine? = null
    /** 未唱行(可多条,最多 [nextLimit]);第 1 条与单行画布的 nextLine 同源。 */
    private var nextLines: List<StackLine> = emptyList()
    private var historyLimit = MULTI_LINE_HISTORY_LINES_DEFAULT
    private var nextLimit = MULTI_LINE_NEXT_LINES_DEFAULT
    /**
     * 背景虚化(API 37)用行包围盒:相对共享父容器(锁屏 surface)的坐标。
     * 只在行几何变化时回调,避免每帧重建 SurfaceControl blur regions。
     */
    var onBlurLineBounds: ((List<RectF>) -> Unit)? = null
    private var lastBlurBoundsKey = ""

    private var profile: CompiledSurfaceProfile? = null
    private var palette: AodResolvedPalette = resolveAodPalette(emptyMap())
    private var coverArtworkKey = ""
    private var coverPalette: AodResolvedPalette? = null
    private var baseSp = 24f
    private var showTranslation = true
    private var showRoma = false

    private var trackGeneration = 0L
    private var positionMs = 0L
    private var sampledAtElapsedMs = 0L
    private var speed = 0f
    private var playing = false
    private var spectrumPlaybackActive = false

    private val spectrumRenderer = LyricSpectrumRenderer(density)
    private val spectrumDemandKey = "hmc-stack-spectrum-${System.identityHashCode(this)}"
    private var spectrumDemandActive = false

    private var scrollOffset = 0f
    private var framePosted = false

    // --- 并发歌词(对唱)在栈内与上方历史行合并呈现 ---
    // 并发时主行(B,较晚开始)成为 active,同伴行(A,仍在唱)被推进 history。旧实现同时让
    // active 画布把 A 作为 duet 行再画一遍 → A 在历史与并发行重复,且历史槽位仍是暗的。
    // 这里把已在 history 里的同伴行按在唱样式绘制,并让画布不再重复画并发行;A 不在历史
    // (history=0 或首帧中途加入)时仍由画布并发行渲染,保持原有单行卡片观感。
    private var companionHistoryIndex = -1
    private var companionStartMs = 0L
    private var companionEndMs = 0L
    private var canvasDuetEnabled = true

    /**
     * The active line is rendered by the real canvas instead of the stack's simplified text
     * painter: font/size/weight, brightness, alignment, overflow, per-word progress, word
     * effects, auxiliary text (size/auto/bright/karaoke), duet lines and the interlude
     * countdown all come from the same code path as the single-line card. The stack keeps
     * ownership of line layout, history and scrolling.
     *
     * Lazy: a lockscreen in original-lyrics mode never draws the stack, so it must not pay
     * for a second canvas (paints + caches) or its layout work while the screen dozes.
     */
    private var activeCanvasView: AodLyricCanvasView? = null
    private val activeCanvas: AodLyricCanvasView
        get() = activeCanvasView ?: AodLyricCanvasView(
            context,
            surfaceKind = LyricSurfaceKind.LOCKSCREEN
        ).apply {
            setVerticalAlignment(AodCanvasVerticalAlignment.TOP)
        }.also { activeCanvasView = it }
    private var activeLineKey = ""
    private var activeCanvasHeight = 0f
    private var activeCanvasTop = 0f
    private var activeCanvasWidth = 0
    /** 主行中心相对内容块上沿的偏移:有并发/对唱行时内容块变高,主行仍锚在槽位中心。 */
    private var activeCanvasOriginalCenter = 0f

    // 并发同伴行(仍在唱、已在上方历史槽位)也用完整画布渲染:同一套折行/字号/逐字扫光,
    // 不再走 drawLine 的单行压缩(textScaleX)——长句并发时会被横向压扁变形。
    private var companionCanvasView: AodLyricCanvasView? = null
    private val companionCanvas: AodLyricCanvasView
        get() = companionCanvasView ?: AodLyricCanvasView(
            context,
            surfaceKind = LyricSurfaceKind.LOCKSCREEN
        ).apply {
            setVerticalAlignment(AodCanvasVerticalAlignment.TOP)
        }.also { companionCanvasView = it }
    private var companionContentKey = ""
    private var companionCanvasActive = false
    private var companionCanvasWidth = 0
    private var companionCanvasHeight = 0f
    private var companionCanvasTop = 0f
    private var companionCanvasOriginalCenter = 0f
    /** 非当前行也用画布同一套字体/字重解析,避免当前行自定义字体、其余行 sans-serif。 */
    private var typefaceKey = ""
    private var typefaceCache: Typeface? = null
    /**
     * 多行栈只在真正绘制时把快照喂给当前行画布。原先在 setSnapshot 里直接重建画布
     * 布局:息屏时锁屏宿主已经不可见,这批 StaticLayout/单词效果工作仍然每帧执行,
     * 和 AOD 画布抢主线程,表现为息屏歌词断断续续。
     */
    private var pendingActiveSnapshot: LyricSnapshot? = null
    private var pendingActiveProfile: CompiledSurfaceProfile? = null

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.LEFT
    }
    private val auxPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.LEFT
    }
    private val glowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.LEFT
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            framePosted = false
            if (!isAttachedToWindow) return
            scrollOffset *= SCROLL_DECAY
            if (abs(scrollOffset) < 0.5f) scrollOffset = 0f
            invalidate()
            if (playing || scrollOffset != 0f || spectrumRenderer.needsFrames()) scheduleFrame()
        }
    }

    init {
        isClickable = false
        isLongClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    /** Called from the lock-screen controller on the main thread. */
    fun setSnapshot(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        this.profile = profile
        palette = resolveAodPalette(profile.palette)
        baseSp = baseSpFor(profile)
        if (profile.palette.isEmpty()) {
            if (snapshot.artworkKey != coverArtworkKey) {
                coverArtworkKey = snapshot.artworkKey
                coverPalette = paletteFromArtwork(snapshot.artworkJpeg)
            }
            coverPalette?.let { palette = it }
        }
        showTranslation = auxShowsTranslation(profile.secondaryMode)
        showRoma = auxShowsReading(profile.secondaryMode)
        historyLimit = normalizeMultiLineHistoryLines(profile.multiLineHistoryLines)
        nextLimit = normalizeMultiLineNextLines(profile.multiLineNextLines)
        while (history.size > historyLimit) history.removeFirst()

        if (snapshot.trackGeneration != trackGeneration) {
            trackGeneration = snapshot.trackGeneration
            history.clear()
            active = null
            nextLines = emptyList()
            companionHistoryIndex = -1
            companionStartMs = 0L
            companionEndMs = 0L
            canvasDuetEnabled = true
            scrollOffset = 0f
        }

        positionMs = snapshot.positionMs
        sampledAtElapsedMs = snapshot.sampledAtElapsedMs
        speed = snapshot.speed
        playing = snapshot.playbackActive && speed > 0f
        spectrumPlaybackActive = snapshot.playbackActive

        if (snapshot.original.isBlank()) {
            active = null
            nextLines = emptyList()
            companionHistoryIndex = -1
            canvasDuetEnabled = true
            pendingActiveSnapshot = null
            pendingActiveProfile = null
            spectrumRenderer.setConfig(AodCanvasSpectrum(), palette, false)
            updateSpectrumDemand()
            invalidate()
            return
        }

        val incoming = StackLine(
            text = snapshot.original,
            translated = snapshot.translated,
            romanized = snapshot.romanized,
            startMs = snapshot.lineStartMs,
            endMs = snapshot.lineEndMs,
            alignedRight = snapshot.alignedRight,
            words = snapshot.words,
        )
        val current = active
        if (current == null) {
            active = incoming
        } else if (current.startMs != incoming.startMs || current.text != incoming.text) {
            val oldIndex = history.size
            if (incoming.startMs + SEEK_BACK_TOLERANCE_MS < current.startMs) {
                // A backward seek: the history above the new line is from another part of the
                // song, and carrying it would show wrong lines until it scrolls out.
                history.clear()
            } else if (historyLimit > 0) {
                history.addLast(current)
                // Offset is computed before trimming: the oldest line falls outside the drawn
                // window anyway, and using the pre-trim index keeps the slide continuous on
                // every line change once history is full.
                val newIndex = history.size
                scrollOffset += (newIndex - oldIndex) * pitchHeight(activeCanvasHeight)
                while (history.size > historyLimit) history.removeFirst()
            }
            active = incoming
        } else {
            // Same line: refresh its timing/words (translation can arrive late).
            active = incoming
        }
        // 并发(对唱)候选先解析:它既要从"未唱行"里排除(避免重复),也可能已经作为上一句
        // 在 history 中 —— 此时由栈自身按在唱样式点亮,画布不再重复绘制并发行。
        val duet = snapshot.duetLine
        val duetCarried = duet != null && duetLineCarried(
            profile.duetConcurrent,
            duet.harmony,
            profile.secondaryMode
        )
        val duetText = duet?.let { stackTextKey(it.text) } ?: ""
        nextLines = if (nextLimit <= 0) {
            emptyList()
        } else {
            // 优先用歌词源的多行前瞻;只提供单行前瞻的源回落到 nextLine。
            val rawTexts = snapshot.upcomingLines.ifEmpty {
                listOfNotNull(snapshot.nextLine.takeIf { it.isNotBlank() })
            }
            rawTexts.asSequence()
                .filter { it.isNotBlank() }
                .filter { text -> !duetCarried || duetText.isEmpty() || stackTextKey(text) != duetText }
                .take(nextLimit)
                .mapIndexed { index, text ->
                    StackLine(
                        text = text,
                        // 辅助文字只画在当前行上;未唱行的译文/音标等它成为当前行时由快照携带。
                        translated = if (index == 0) snapshot.nextLineTranslated else "",
                        romanized = if (index == 0) snapshot.nextLineRomanized else "",
                        startMs = 0L,
                        endMs = 0L,
                        alignedRight = false,
                        words = emptyList(),
                    )
                }
                .toList()
        }
        updateCompanionState(duet, duetCarried, duetText)
        pendingActiveSnapshot = snapshot
        pendingActiveProfile = profile
        invalidate()
        scheduleFrame()
    }

    private fun stackTextKey(text: String): String {
        val stripped = if (profile?.duetMarkers != false) stripDuetMarker(text) else text
        return duetCompareKey(stripped).ifEmpty { stripped.trim() }
    }

    private fun resetCompanion(canvasDuet: Boolean) {
        companionHistoryIndex = -1
        companionStartMs = 0L
        companionEndMs = 0L
        canvasDuetEnabled = canvasDuet
    }

    /**
     * 判断当前快照携带的并发行是否是 history 里的上一句(并发段主行换行后)。
     * 命中时由历史行参与在唱绘制([companionHistoryIndex]),画布关闭 duet 防重复;
     * 和声行(role=BG / secondary 伴唱)本身是主行下的辅助车道,继续交给画布。
     */
    private fun updateCompanionState(
        duet: LyricDuetLine?,
        carried: Boolean,
        duetText: String
    ) {
        if (!carried || duet == null || duetText.isEmpty()) {
            resetCompanion(canvasDuet = true)
            return
        }
        if (duet.harmony) {
            resetCompanion(canvasDuet = true)
            return
        }
        // 与当前主行同文(含标点差异/行首标记剥离后相同):绝不作为第二行再画一遍。
        val activeText = active?.text.orEmpty()
        if (activeText.isNotEmpty() && sameDuetLyricText(duet.text, activeText)) {
            resetCompanion(canvasDuet = false)
            return
        }
        val rows = history.toList()
        var match = -1
        var bestScore = Int.MAX_VALUE
        var bestDelta = Long.MAX_VALUE
        for (i in rows.indices) {
            val row = rows[i]
            val delta = abs(row.startMs - duet.lineStartMs)
            val windowMatch = delta <= COMPANION_WINDOW_MATCH_TOLERANCE_MS &&
                abs(row.endMs - duet.lineEndMs) <= COMPANION_WINDOW_MATCH_TOLERANCE_MS
            val textMatch = delta <= COMPANION_WINDOW_MATCH_TOLERANCE_MS &&
                stackTextKey(row.text) == duetText
            if (!windowMatch && !textMatch) continue
            val score = when {
                textMatch && windowMatch -> 0
                windowMatch -> 1
                else -> 2
            }
            if (score < bestScore || (score == bestScore && delta < bestDelta)) {
                bestScore = score
                bestDelta = delta
                match = i
            }
        }
        companionHistoryIndex = match
        companionStartMs = duet.lineStartMs
        companionEndMs = duet.lineEndMs
        canvasDuetEnabled = match < 0
    }

    private fun companionSingingAt(companionIndex: Int, index: Int, position: Long): Boolean =
        companionIndex >= 0 && index == companionIndex &&
            position >= companionStartMs && position < companionEndMs

    /** Stops the frame loop; the next setSnapshot() starts it again. */
    fun stop() {
        playing = false
        spectrumPlaybackActive = false
        pendingActiveSnapshot = null
        pendingActiveProfile = null
        activeCanvasView?.stop()
        companionCanvasView?.stop()
        updateSpectrumDemand()
        if (framePosted) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            framePosted = false
        }
    }

    /**
     * Feed the active line to the shared canvas renderer. The stack changes lines by
     * scrolling its own slot list, so the canvas's own cross-line transition is suppressed
     * on a line change (otherwise the same change animates twice).
     */
    private fun updateActiveCanvas(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        val lineKey = "${snapshot.lineStartMs}:${snapshot.original}"
        if (lineKey != activeLineKey) {
            activeLineKey = lineKey
            activeCanvas.stop()
        }
        // 中央去重兜底:无论来自 HMC/插件/歌词源,x-bg 回声音或重复行与主行同文时都不
        // 交给画布当并在/和声行——避免屏上出现两句一样的文字。
        val snapshotForCanvas = if (snapshot.duetLine != null &&
            sameDuetLyricText(snapshot.duetLine.text, snapshot.original)
        ) {
            snapshot.copy(duetLine = null)
        } else {
            snapshot
        }
        val fullContent = snapshotForCanvas.toAodCanvasContent(profile, duet = canvasDuetEnabled)
        spectrumRenderer.setConfig(
            // 多行栈没有歌词框,始终按歌词下方条带绘制频谱(Y 偏移等其余参数沿用)。
            profile.spectrum.toAodCanvasSpectrum().copy(background = false),
            palette,
            snapshot.playbackActive
        )
        spectrumPlaybackActive = snapshot.playbackActive
        updateSpectrumDemand()
        val content = fullContent.copy(
            metadataVisible = false,
            artworkVisible = false,
            spectrum = AodCanvasSpectrum(),
            nextLine = "",
            nextLineRomanized = "",
            nextLineTranslated = "",
            secondaryNextLine = false,
            nextLineAux = false,
            showNextLine = false,
            textScaleMultiplier = activeTextScale()
        )
        activeCanvas.setContent(content)
        activeCanvas.setPlaybackActive(snapshot.playbackActive)
        activeCanvasHeight = 0f
        updateCompanionCanvas(snapshotForCanvas, profile)
    }

    /**
     * 并发同伴行交给独立画布:复用完整画布排版与逐字渲染(自动折行/不横向压缩),并保留
     * 它自己的翻译等辅助行。仅在同伴行已在 history 槽位(主行换行后的并发段)时启用;
     * 其余场景(首帧/画布内并发行)仍由主画布 duet 或 drawLine 承担。
     */
    private fun updateCompanionCanvas(snapshot: LyricSnapshot, profile: CompiledSurfaceProfile) {
        val duet = snapshot.duetLine
        val usable = companionHistoryIndex >= 0 && duet != null && !duet.harmony &&
            duetLineCarried(profile.duetConcurrent, duet.harmony, profile.secondaryMode)
        if (!usable) {
            if (companionCanvasActive) {
                companionCanvasActive = false
                companionCanvasHeight = 0f
                companionContentKey = ""
                companionCanvasView?.stop()
            }
            return
        }
        val key = "${duet.text}|${duet.lineStartMs}|${duet.lineEndMs}|${duet.words.size}|" +
            "${duet.romanized}|${duet.translated}"
        if (key != companionContentKey) {
            companionContentKey = key
            companionCanvas.stop()
        }
        val companionSnapshot = snapshot.copy(
            original = duet.text,
            romanized = duet.romanized,
            translated = duet.translated,
            alignedRight = duet.alignedRight,
            alignedRightMarkers = duet.alignedRightMarkers,
            words = duet.words,
            ruby = emptyList(),
            layoutGroups = emptyList(),
            translationWords = emptyList(),
            nextLine = "",
            nextLineRomanized = "",
            nextLineTranslated = "",
            upcomingLines = emptyList(),
            lineStartMs = duet.lineStartMs,
            lineEndMs = duet.lineEndMs,
            duetLine = null,
            interludeStartMs = 0L,
            interludeEndMs = 0L,
            largeMetadata = false,
            pureMusic = false,
            noLyrics = false,
            tailEligible = false,
            metadata = "",
            title = "",
            artist = "",
            album = "",
            artworkJpeg = ByteArray(0),
            artworkKey = ""
        )
        val companionContent = companionSnapshot.toAodCanvasContent(profile, duet = false).copy(
            metadataVisible = false,
            artworkVisible = false,
            spectrum = AodCanvasSpectrum(),
            nextLine = "",
            nextLineRomanized = "",
            nextLineTranslated = "",
            secondaryNextLine = false,
            nextLineAux = false,
            showNextLine = false,
            textScaleMultiplier = activeTextScale()
        )
        companionCanvas.setContent(companionContent)
        companionCanvas.setPlaybackActive(snapshot.playbackActive)
        companionCanvasActive = true
        companionCanvasHeight = 0f
    }

    /**
     * Lay the canvas out for [width] and read back the content block it will draw.
     *
     * The view height is the **whole stack band**, not the measured content height: the canvas
     * clips every draw path to its view (`frameClipBounds`) and its line-transition layer is a
     * `saveLayerAlpha(0, 0, ow, oh)` — with a content-sized view those clips end right below the
     * line box, so any downward offset (BetterLyrics sink, transition slide, glow) slices the
     * glyph bottoms ("字下半部分被裁了", 2026-12-10). The content is top-anchored and the stack
     * centers it via [activeCanvasHeight]/[activeCanvasTop], so a tall view costs nothing but
     * gives every animated frame room to draw.
     *
     * Also handles custom fonts whose descender exceeds the row box: the content bounds are read
     * back after layout and used as the slot height, so the line stays centered regardless of
     * which font resolved.
     */
    private fun layoutActiveCanvas(width: Int) {
        if (width <= 0 || height <= 0) return
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val slot = height.coerceAtLeast(1)
        activeCanvas.measure(
            widthSpec,
            View.MeasureSpec.makeMeasureSpec(slot, View.MeasureSpec.EXACTLY)
        )
        activeCanvas.layout(0, 0, width, slot)
        val contentHeight = activeCanvas.contentBoundsHeightPx()
        if (contentHeight <= 0f) {
            activeCanvasHeight = 0f
            activeCanvasWidth = width
            return
        }
        activeCanvasHeight = contentHeight
        activeCanvasTop = activeCanvas.contentBoundsTopPx()
        activeCanvasOriginalCenter = activeCanvas.originalRowCenterOffsetPx()
            .takeIf { it.isFinite() } ?: (contentHeight / 2f)
        activeCanvasWidth = width
    }

    private fun layoutCompanionCanvas(width: Int) {
        if (!companionCanvasActive || width <= 0 || height <= 0) return
        val view = companionCanvas
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val slot = height.coerceAtLeast(1)
        view.measure(
            widthSpec,
            View.MeasureSpec.makeMeasureSpec(slot, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, slot)
        val contentHeight = view.contentBoundsHeightPx()
        if (contentHeight <= 0f) {
            companionCanvasHeight = 0f
            companionCanvasWidth = width
            return
        }
        companionCanvasHeight = contentHeight
        companionCanvasTop = view.contentBoundsTopPx()
        companionCanvasOriginalCenter = view.originalRowCenterOffsetPx()
            .takeIf { it.isFinite() } ?: (contentHeight / 2f)
        companionCanvasWidth = width
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateSpectrumDemand()
    }

    override fun onDetachedFromWindow() {
        SystemUiSpectrumCapture.clear(spectrumDemandKey)
        spectrumDemandActive = false
        stop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateSpectrumDemand()
        if (isVisible) scheduleFrame()
    }

    /** 消费一帧频谱；条带/背景层都通过同一渲染器绘制。 */
    fun setSpectrum(frame: SpectrumFrame) {
        spectrumRenderer.setFrame(frame)
        invalidate()
        if (spectrumRenderer.needsFrames()) scheduleFrame()
    }

    fun clearSpectrum() {
        spectrumRenderer.clear()
        invalidate()
    }

    /**
     * 当前在唱主行的视觉包围盒(本栈 view 本地坐标)。与 onDraw 的槽位/画布平移同源:
     * 确保待应用快照落到活动画布、按当前宽度布局后,把主行画布块放到锚点中心。
     * AOD↔锁屏过渡用它确定目标行位置;未渲染过的隐藏栈也能现场算出几何。
     */
    fun activeLineCount(): Int {
        if (activeLineBoundsInView() == null) return 0
        return activeCanvas.activeLineCount()
    }

    /** Per-character cells of the active row, mapped into this stack view's local coordinates. */
    fun activeLineGlyphsInView(): List<LyricGlyphBox>? {
        if (activeLineBoundsInView() == null) return null
        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        if (contentWidth != activeCanvasWidth || activeCanvasHeight <= 0f) {
            layoutActiveCanvas(contentWidth)
        }
        if (activeCanvasHeight <= 0f) return null
        val spectrumContentHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val spectrumStripHeight = if (spectrumRenderer.isEnabled() &&
            !spectrumRenderer.isBackground()
        ) {
            spectrumRenderer.stripHeight(spectrumContentHeight.toFloat())
        } else {
            0f
        }
        val lyricBandHeight = (spectrumContentHeight - spectrumStripHeight).coerceAtLeast(1f)
        val anchorPercent = normalizeMultiLineActiveYPercent(
            profile?.multiLineActiveYPercent ?: MULTI_LINE_ACTIVE_Y_PERCENT_DEFAULT
        )
        val anchor = paddingTop + lyricBandHeight * (anchorPercent / 100f)
        val centerY = anchor + scrollOffset
        val local = activeCanvas.activeLineGlyphsInView() ?: return null
        val tx = paddingLeft.toFloat()
        val ty = centerY - activeCanvasTop - activeCanvasOriginalCenter
        return local.map { glyph ->
            LyricGlyphBox(
                glyph.char,
                RectF(
                    glyph.rect.left + tx,
                    glyph.rect.top + ty,
                    glyph.rect.right + tx,
                    glyph.rect.bottom + ty
                )
            )
        }
    }

    /** Scroll slide of a line change must finish before sampling the settled active row. */
    fun isActiveLineSettled(): Boolean = scrollOffset == 0f

    /**
     * Jump a pending line-change slide to its settled slot. The destination surface is hidden
     * while the shared AOD handoff owns the screen, and the old hidden scroll offset otherwise
     * kept the transition waiting ~300ms after wake (line disappeared until the slide finished).
     */
    fun settleForHandoff() {
        if (scrollOffset == 0f) return
        scrollOffset = 0f
        invalidate()
    }

    fun activeLineBoundsInView(): RectF? {
        val pendingSnapshot = pendingActiveSnapshot
        val pendingProfile = pendingActiveProfile
        if (pendingSnapshot != null && pendingProfile != null) {
            pendingActiveSnapshot = null
            pendingActiveProfile = null
            updateActiveCanvas(pendingSnapshot, pendingProfile)
        }
        if (active == null || width <= 0 || height <= 0) return null
        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        if (contentWidth != activeCanvasWidth || activeCanvasHeight <= 0f) {
            layoutActiveCanvas(contentWidth)
        }
        if (activeCanvasHeight <= 0f) return null
        val spectrumContentHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val spectrumStripHeight = if (spectrumRenderer.isEnabled() &&
            !spectrumRenderer.isBackground()
        ) {
            spectrumRenderer.stripHeight(spectrumContentHeight.toFloat())
        } else {
            0f
        }
        val lyricBandHeight = (spectrumContentHeight - spectrumStripHeight).coerceAtLeast(1f)
        val anchorPercent = normalizeMultiLineActiveYPercent(
            profile?.multiLineActiveYPercent ?: MULTI_LINE_ACTIVE_Y_PERCENT_DEFAULT
        )
        val anchor = paddingTop + lyricBandHeight * (anchorPercent / 100f)
        val centerY = anchor + scrollOffset
        val local = activeCanvas.activeLineBoundsInView() ?: return null
        val tx = paddingLeft.toFloat()
        val ty = centerY - activeCanvasTop - activeCanvasOriginalCenter
        return RectF(
            local.left + tx,
            local.top + ty,
            local.right + tx,
            local.bottom + ty
        )
    }

    private fun updateSpectrumDemand() {
        val want = spectrumRenderer.wantsLoopback() &&
            spectrumPlaybackActive &&
            isAttachedToWindow &&
            visibility == View.VISIBLE &&
            !isAodActiveForRender()
        if (want == spectrumDemandActive) return
        spectrumDemandActive = want
        if (want) {
            SystemUiSpectrumCapture.setDemand(spectrumDemandKey, true, context) { frame ->
                setSpectrum(frame)
            }
        } else {
            SystemUiSpectrumCapture.clear(spectrumDemandKey)
        }
    }

    private fun scheduleFrame() {
        if (framePosted || !isAttachedToWindow) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    /** 息屏 AOD 由 AOD 画布接管;若 doze 标志偶发未清而屏幕已亮,不应让锁屏栈永久不画。 */
    private fun isAodActiveForRender(): Boolean =
        com.eza.hyperglow.hmc.MiniPlayerScene.aodActive && powerManager?.isInteractive == false

    private var snapshotDrawActive = false

    override fun drawForTransitionSnapshot(canvas: Canvas) {
        val previous = snapshotDrawActive
        snapshotDrawActive = true
        try {
            draw(canvas)
        } finally {
            snapshotDrawActive = previous
        }
    }

    override fun onDraw(canvas: Canvas) {
        // 息屏由 AOD 画布接管:锁屏宿主即使还挂着也不能在这里重建当前行画布,否则
        // StaticLayout/单词效果会和 AOD 绘制抢主线程,息屏歌词表现为断断续续。
        // 过渡快照例外:doze/wake 竞态下必须强制渲染当前主行,否则目标快照为空白。
        if (!snapshotDrawActive && isAodActiveForRender()) {
            updateSpectrumDemand()
            return
        }
        updateSpectrumDemand()
        val current = active ?: return
        val rawRows = ArrayList<StackLine>(history.size + 1 + nextLines.size)
        rawRows.addAll(history)
        val rawActiveIndex = rawRows.size
        rawRows.add(current)
        rawRows.addAll(nextLines)
        if (rawRows.isEmpty()) return
        val rawCompanionIndex = if (companionHistoryIndex in rawRows.indices) {
            companionHistoryIndex
        } else {
            -1
        }
        val rawKeys = rawRows.map { stackTextKey(it.text) }
        val keepMask = distinctStackRowMask(rawKeys, rawActiveIndex, rawCompanionIndex)
        val rows = ArrayList<StackLine>(rawRows.size)
        val oldToNew = IntArray(rawRows.size) { -1 }
        for (i in rawRows.indices) {
            if (!keepMask[i]) continue
            oldToNew[i] = rows.size
            rows.add(rawRows[i])
        }
        val activeIndex = oldToNew[rawActiveIndex].coerceAtLeast(0)
        val companionIndex = if (rawCompanionIndex >= 0) oldToNew[rawCompanionIndex] else -1

        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val pendingSnapshot = pendingActiveSnapshot
        val pendingProfile = pendingActiveProfile
        if (pendingSnapshot != null && pendingProfile != null) {
            pendingActiveSnapshot = null
            pendingActiveProfile = null
            updateActiveCanvas(pendingSnapshot, pendingProfile)
        }
        if (contentWidth != activeCanvasWidth || activeCanvasHeight <= 0f) {
            layoutActiveCanvas(contentWidth)
        }
        if (companionCanvasActive &&
            (contentWidth != companionCanvasWidth || companionCanvasHeight <= 0f)
        ) {
            layoutCompanionCanvas(contentWidth)
        }
        val spectrumContentHeight = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val spectrumStripHeight = if (spectrumRenderer.isEnabled() &&
            !spectrumRenderer.isBackground()
        ) {
            spectrumRenderer.stripHeight(spectrumContentHeight.toFloat())
        } else {
            0f
        }
        val lyricBandHeight = (spectrumContentHeight - spectrumStripHeight).coerceAtLeast(1f)
        val anchorPercent = normalizeMultiLineActiveYPercent(
            profile?.multiLineActiveYPercent ?: MULTI_LINE_ACTIVE_Y_PERCENT_DEFAULT
        )
        val anchor = paddingTop + lyricBandHeight * (anchorPercent / 100f)
        val now = SystemClock.elapsedRealtime()
        val position = currentPosition(now)
        val blurBounds = if (!snapshotDrawActive && onBlurLineBounds != null) {
            ArrayList<RectF>(rows.size)
        } else {
            null
        }

        // 逐行几何摆放(不再让所有行统一吃「活动画布高度」当节距):活动画布的 aux/并发行
        // 会把整块撑高,旧公式以主行中心按整块高度加行距,导致上方历史/并发同伴被推得
        // 很远、下方下一行又贴得很近(并发双行距离与其它行不一致)。这里以活动主行中心
        // 为锚,活动块（含辅助行/画布内并发行）上下沿各留统一行距,逐行堆叠;行高按该行
        // 自己的字号计算,并发同伴(仍在唱→活动字号)与普通历史/未唱行取得一致间距。
        val rowGap = (SLOT_GAP_DP * density + lineSpacingPx()).let {
            // 负行距允许收紧,但不能超过单行高度的 60%(否则整行叠在一起不可读)。
            max(it, -baseRowHeight() * 0.6f)
        }
        val singingFlags = BooleanArray(rows.size) { index ->
            index == activeIndex || companionSingingAt(companionIndex, index, position)
        }
        val rowHeights = FloatArray(rows.size) { index ->
            rowHeightFor(rows[index], singingFlags[index])
        }
        val activeTop: Float
        val activeBottom: Float
        if (activeCanvasHeight > 0f) {
            activeTop = anchor - activeCanvasOriginalCenter
            activeBottom = activeTop + activeCanvasHeight
        } else {
            val h = rowHeights[activeIndex]
            activeTop = anchor - h / 2f
            activeBottom = anchor + h / 2f
        }
        val rowTopExtents = FloatArray(rows.size)
        val rowBottomExtents = FloatArray(rows.size)
        for (index in rows.indices) {
            if (index == activeIndex) continue
            if (index == companionIndex && companionCanvasActive &&
                companionCanvasHeight > 0f
            ) {
                // 同伴画布块:主行中心锚在槽位中心,块上下沿按实测 main-center 偏移。
                rowTopExtents[index] = companionCanvasOriginalCenter
                rowBottomExtents[index] = companionCanvasHeight - companionCanvasOriginalCenter
            } else {
                val half = rowHeights[index] / 2f
                rowTopExtents[index] = half
                rowBottomExtents[index] = half
            }
        }
        val centers = stackRowCentersWithExtents(
            anchor = anchor,
            activeTop = activeTop,
            activeBottom = activeBottom,
            activeIndex = activeIndex,
            rowTopExtents = rowTopExtents,
            rowBottomExtents = rowBottomExtents,
            rowGap = rowGap
        )
        val slot = pitchHeight(activeCanvasHeight)
        val cullPadding = max(
            max(slot, rowHeights.maxOrNull() ?: 0f),
            max(activeCanvasHeight, companionCanvasHeight)
        )

        val spectrumLeft = paddingLeft.toFloat()
        val spectrumTop = paddingTop.toFloat()
        val spectrumRight = (width - paddingRight).toFloat()
        val spectrumBottom = (height - paddingBottom).toFloat()
        if (!snapshotDrawActive && spectrumRenderer.isEnabled() && spectrumRenderer.isBackground()) {
            spectrumRenderer.draw(
                canvas,
                spectrumLeft,
                spectrumTop,
                spectrumRight,
                spectrumBottom
            )
        }
        val cullBottom = paddingTop + lyricBandHeight
        for (index in rows.indices) {
            if (snapshotDrawActive && index != activeIndex) continue
            val line = rows[index]
            val isCanvasActive = index == activeIndex
            val isCompanionCanvas = index == companionIndex && companionCanvasActive &&
                companionCanvasHeight > 0f
            // 并发同伴已在上方历史槽位:自己的窗口还在唱时同样点亮/推进,与主行两行同唱。
            val singing = singingFlags[index]
            val distance = if (singing) 0 else abs(index - activeIndex)
            val centerY = centers[index] + scrollOffset
            if (centerY < paddingTop - cullPadding || centerY > cullBottom + cullPadding) continue
            val scale = if (singing) 1f else 1f - min(distance, 3) * INACTIVE_SCALE_STEP
            // 行数由设置决定:超出第 3 行的最远历史/未唱行保持一个可读的亮度下限,
            // 而不是按距离线性衰减到 0(否则调到 4-5 行时远端行直接消失)。
            val alpha = if (singing) {
                1f
            } else {
                (1f - distance * INACTIVE_ALPHA_STEP).coerceIn(MIN_LINE_ALPHA, 1f)
            }
            val blockCenter = when {
                isCanvasActive && activeCanvasHeight > 0f -> activeCanvasOriginalCenter
                isCompanionCanvas -> companionCanvasOriginalCenter
                else -> null
            }
            val blockHeight = when {
                isCanvasActive && activeCanvasHeight > 0f -> activeCanvasHeight
                isCompanionCanvas -> companionCanvasHeight
                else -> null
            }
            blurBounds?.let {
                addBlurBounds(line, centerY, singing, scale, blockCenter, blockHeight, it)
            }
            if (isCanvasActive && activeCanvasHeight > 0f) {
                drawActiveCanvas(canvas, centerY)
            } else if (isCompanionCanvas) {
                drawCompanionCanvas(canvas, centerY)
            } else {
                drawLine(
                    canvas, line, centerY, scale, alpha, singing, position, distance,
                    isHistory = index < activeIndex,
                    // 活动行在画布不可用兜底时才画辅助文字;普通历史/未唱行不画 aux。
                    showAux = isCanvasActive
                )
            }
        }
        if (!snapshotDrawActive && spectrumRenderer.isEnabled() && !spectrumRenderer.isBackground()) {
            spectrumRenderer.draw(
                canvas,
                spectrumLeft,
                spectrumTop,
                spectrumRight,
                spectrumBottom
            )
        }
        if (blurBounds != null) reportBlurBounds(blurBounds)
    }

    /**
     * 单行虚化区域(相对锁屏 surface):当前行用画布内容框整宽,其余行按文字实际宽度
     * 收紧,上下各留一点呼吸边。与 onDraw 的槽位/基线公式同源,避免模糊带与文字错位。
     */
    private fun addBlurBounds(
        line: StackLine,
        centerY: Float,
        singing: Boolean,
        scale: Float,
        blockOriginalCenter: Float?,
        blockHeight: Float?,
        out: MutableList<RectF>
    ) {
        val padX = BLUR_PAD_X_DP * density
        val padY = BLUR_PAD_Y_DP * density
        if (blockOriginalCenter != null && blockHeight != null && blockHeight > 0f) {
            // 覆盖主行 + 并发行的整块内容(主行中心锚在 centerY)。
            out += RectF(
                left + paddingLeft - padX,
                top + centerY - blockOriginalCenter - padY,
                left + width - paddingRight + padX,
                top + centerY + (blockHeight - blockOriginalCenter) + padY
            )
            return
        }
        val baseSize = lineTextSizePx(line, scale, isActive = singing)
        textPaint.textSize = baseSize
        textPaint.textScaleX = 1f
        textPaint.typeface = typefaceFor()
        val maxWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val measured = textPaint.measureText(line.text)
        if (measured > maxWidth) textPaint.textScaleX = maxWidth / measured
        val textWidth = textPaint.measureText(line.text)
        val textLeft = lineLeft(line, textWidth)
        val fm = textPaint.fontMetrics
        val baseline = centerY + baseSize * 0.35f
        out += RectF(
            left + textLeft - padX,
            top + baseline + fm.ascent - padY,
            left + textLeft + textWidth + padX,
            top + baseline + fm.descent + padY
        )
    }

    private fun reportBlurBounds(bounds: List<RectF>) {
        val callback = onBlurLineBounds ?: return
        val key = buildString {
            bounds.forEach { r ->
                append(r.left.roundToInt()).append(',')
                    .append(r.top.roundToInt()).append(',')
                    .append(r.right.roundToInt()).append(',')
                    .append(r.bottom.roundToInt()).append(';')
            }
        }
        if (key == lastBlurBoundsKey) return
        lastBlurBoundsKey = key
        callback(bounds)
    }

    /** Draw the active line through the shared canvas renderer (all effects included). */
    private fun drawActiveCanvas(canvas: Canvas, centerY: Float) {
        val contentHeight = activeCanvasHeight
        if (contentHeight <= 0f) return
        canvas.save()
        // 以主行中心对齐 centerY:没有并发行时等同于内容块居中;有并发行时主行不动,
        // 并发行向下占用"主行与下一行之间"的间隙。
        canvas.translate(
            paddingLeft.toFloat(),
            centerY - activeCanvasTop - activeCanvasOriginalCenter
        )
        activeCanvas.draw(canvas)
        canvas.restore()
    }

    /** Draw the still-singing concurrent companion through a full canvas (wrap + karaoke). */
    private fun drawCompanionCanvas(canvas: Canvas, centerY: Float) {
        if (companionCanvasHeight <= 0f) return
        canvas.save()
        canvas.translate(
            paddingLeft.toFloat(),
            centerY - companionCanvasTop - companionCanvasOriginalCenter
        )
        companionCanvas.draw(canvas)
        canvas.restore()
    }

    private fun drawLine(
        canvas: Canvas,
        line: StackLine,
        centerY: Float,
        scale: Float,
        alpha: Float,
        isActive: Boolean,
        position: Long,
        distance: Int,
        isHistory: Boolean,
        showAux: Boolean,
    ) {
        val baseSize = lineTextSizePx(line, scale, isActive)
        textPaint.textSize = baseSize
        textPaint.textScaleX = 1f
        textPaint.typeface = typefaceFor()
        // 远处歌词虚化:非当前行按距离递增模糊半径(景深);当前行保持锐利。
        // 从第 multiLineDistanceBlurStartLine 行开始虚化,强度再乘虚化比例。
        val blurStart = normalizeMultiLineDistanceBlurStartLine(
            profile?.multiLineDistanceBlurStartLine ?: 1
        )
        val blurScale = normalizeMultiLineBlurScalePercent(
            profile?.multiLineBlurScalePercent ?: 100
        ) / 100f
        val distanceBlurRadius = if (!isActive && profile?.multiLineDistanceBlur == true &&
            distance >= blurStart
        ) {
            min(distance - blurStart + 1, DISTANCE_BLUR_MAX_STEPS) *
                DISTANCE_BLUR_STEP_DP * density * blurScale
        } else {
            0f
        }
        textPaint.maskFilter = if (distanceBlurRadius > 0.01f) {
            BlurMaskFilter(distanceBlurRadius, BlurMaskFilter.Blur.NORMAL)
        } else {
            null
        }
        // 柔光投影单独画一遍(不再用 setShadowLayer,避免与玻璃/发光 shader 冲突)。
        textPaint.setShadowLayer(0f, 0f, 0f, 0)
        val textShadowEnabled = profile?.effectiveLyricTextShadow ?: false
        val textShadowStyle = profile?.lyricTextShadowStyle()
            ?: LyricTextEffects.TextShadowStyle()
        val glassFontEnabled = profile?.lyricGlassFont == true

        val maxWidth = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val measured = textPaint.measureText(line.text)
        if (measured > maxWidth) textPaint.textScaleX = maxWidth / measured
        val textWidth = textPaint.measureText(line.text)
        val left = lineLeft(line, textWidth)
        val baseline = centerY + baseSize * 0.35f

        if (glassFontEnabled) {
            LyricTextEffects.drawGlassHalo(canvas, textPaint, palette.glow) {
                canvas.drawText(line.text, left, baseline, textPaint)
            }
        }
        if (textShadowEnabled) {
            LyricTextEffects.drawShadow(canvas, textPaint, textShadowStyle) {
                canvas.drawText(line.text, left, baseline, textPaint)
            }
        }

        // The active line starts as a readable dim sung colour, then the sweep lights it; the
        // surrounding lines stay well behind it so the stack reads as one focus line.
        val activeSungOpacity = (profile?.lyricActiveSungOpacityPercent
            ?: LYRIC_ACTIVE_SUNG_OPACITY_DEFAULT) / 100f
        val activeUnsungOpacity = (profile?.lyricActiveUnsungOpacityPercent
            ?: LYRIC_ACTIVE_UNSUNG_OPACITY_DEFAULT) / 100f
        val unsungLineOpacity = (profile?.lyricUnsungOpacityPercent
            ?: LYRIC_UNSUNG_OPACITY_DEFAULT) / 100f
        val sungLineOpacity = (profile?.lyricSungOpacityPercent
            ?: LYRIC_SUNG_OPACITY_DEFAULT) / 100f
        val sungOpacity = activeSungOpacity
        val lineOpacity = when {
            isActive -> activeUnsungOpacity
            isHistory -> sungLineOpacity
            else -> unsungLineOpacity
        }
        val baseColor = if (isActive) palette.sungText else palette.nextLineText
        textPaint.color = withAlpha(baseColor, alpha * lineOpacity)
        textPaint.shader = null
        LyricTextEffects.applyGlassFill(textPaint, baseline, glassFontEnabled)
        canvas.drawText(line.text, left, baseline, textPaint)

        if (isActive) {
            val progress = lineProgress(line, position)
            if (progress > 0f) {
                if (profile?.glow == "On") {
                    glowPaint.textSize = baseSize
                    glowPaint.textScaleX = textPaint.textScaleX
                    glowPaint.typeface = textPaint.typeface
                    glowPaint.color = withAlpha(palette.glow, alpha * GLOW_ALPHA * sungOpacity)
                    glowPaint.setShadowLayer(GLOW_RADIUS_DP * density, 0f, 0f, palette.glow)
                    canvas.drawText(line.text, left, baseline, glowPaint)
                    glowPaint.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                }
                val wordTimed = line.words.isNotEmpty() &&
                    line.words.all { it.sourceStart >= 0 && it.sourceEnd > it.sourceStart }
                if (wordTimed) {
                    drawWordFill(
                        canvas, line, left, baseline, baseSize, alpha, position, sungOpacity
                    )
                } else {
                    val clipRight = left + textWidth * progress
                    canvas.save()
                    val fm = textPaint.fontMetrics
                    canvas.clipRect(
                        left - 2f,
                        baseline + fm.ascent - 2f,
                        clipRight,
                        baseline + fm.descent + 2f
                    )
                    textPaint.color = withAlpha(palette.sungText, alpha * sungOpacity)
                    textPaint.shader = null
                    LyricTextEffects.applyGlassFill(textPaint, baseline, glassFontEnabled)
                    canvas.drawText(line.text, left, baseline, textPaint)
                    canvas.restore()
                }
            }
        }

        if (showAux) drawAux(canvas, line, left, baseline, baseSize, alpha, isActive)
        textPaint.maskFilter = null
        LyricTextEffects.resetTextStyle(textPaint)
    }

    /**
     * Per-word fill for word-timed sources. The line is drawn whole under a clip per word so
     * kerning and punctuation stay where the text layout put them; the clip is the word's
     * character range scaled by its own progress.
     */
    private fun drawWordFill(
        canvas: Canvas,
        line: StackLine,
        left: Float,
        baseline: Float,
        baseSize: Float,
        alpha: Float,
        position: Long,
        sungOpacity: Float,
    ) {
        val text = line.text
        val scaleX = textPaint.textScaleX
        textPaint.color = withAlpha(palette.sungText, alpha * sungOpacity)
        val glassFontEnabled = profile?.lyricGlassFont == true
        for (word in line.words) {
            val start = word.sourceStart.coerceIn(0, text.length)
            val end = word.sourceEnd.coerceIn(start, text.length)
            if (end <= start) continue
            val progress = if (word.endMs <= word.startMs) {
                if (position >= word.startMs) 1f else 0f
            } else {
                ((position - word.startMs).toFloat() / (word.endMs - word.startMs))
                    .coerceIn(0f, 1f)
            }
            if (progress <= 0f) continue
            val wordLeft = left + textPaint.measureText(text.substring(0, start)) * scaleX
            val wordRight = left + textPaint.measureText(text.substring(0, end)) * scaleX
            val clipRight = wordLeft + (wordRight - wordLeft) * progress
            canvas.save()
            val fm = textPaint.fontMetrics
            canvas.clipRect(
                wordLeft - 1f,
                baseline + fm.ascent - 2f,
                clipRight,
                baseline + fm.descent + 2f
            )
            textPaint.shader = null
            LyricTextEffects.applyGlassFill(textPaint, baseline, glassFontEnabled)
            canvas.drawText(text, left, baseline, textPaint)
            canvas.restore()
        }
    }

    private fun drawAux(
        canvas: Canvas,
        line: StackLine,
        left: Float,
        baseline: Float,
        baseSize: Float,
        alpha: Float,
        isActive: Boolean,
    ) {
        if (!isActive) return
        val auxSize = baseSize * AUX_FRACTION
        auxPaint.textSize = auxSize
        auxPaint.typeface = typefaceFor()
        auxPaint.textScaleX = 1f
        auxPaint.setShadowLayer(0f, 0f, 0f, 0)
        val auxShadow = profile?.effectiveLyricTextShadow ?: false
        val auxShadowStyle = profile?.lyricTextShadowStyle()
            ?: LyricTextEffects.TextShadowStyle()
        val auxGlass = profile?.lyricGlassFont == true
        var y = baseline + auxSize * 1.15f
        val auxAlpha = alpha * if (isActive) 0.9f else 0.6f
        if (showRoma && line.romanized.isNotBlank()) {
            auxPaint.color = withAlpha(palette.secondaryText, auxAlpha)
            val w = auxPaint.measureText(line.romanized)
            val x = lineLeft(line, w)
            LyricTextEffects.resetTextStyle(auxPaint)
            auxPaint.shader = null
            if (auxGlass) {
                LyricTextEffects.drawGlassHalo(canvas, auxPaint, palette.glow) {
                    canvas.drawText(line.romanized, x, y, auxPaint)
                }
            }
            if (auxShadow) {
                LyricTextEffects.drawShadow(canvas, auxPaint, auxShadowStyle) {
                    canvas.drawText(line.romanized, x, y, auxPaint)
                }
            }
            LyricTextEffects.applyGlassFill(auxPaint, y, auxGlass)
            canvas.drawText(line.romanized, x, y, auxPaint)
            y += auxSize * 1.1f
        }
        if (showTranslation && line.translated.isNotBlank()) {
            auxPaint.color = withAlpha(palette.secondaryText, auxAlpha)
            val w = auxPaint.measureText(line.translated)
            val x = lineLeft(line, w)
            LyricTextEffects.resetTextStyle(auxPaint)
            auxPaint.shader = null
            if (auxGlass) {
                LyricTextEffects.drawGlassHalo(canvas, auxPaint, palette.glow) {
                    canvas.drawText(line.translated, x, y, auxPaint)
                }
            }
            if (auxShadow) {
                LyricTextEffects.drawShadow(canvas, auxPaint, auxShadowStyle) {
                    canvas.drawText(line.translated, x, y, auxPaint)
                }
            }
            LyricTextEffects.applyGlassFill(auxPaint, y, auxGlass)
            canvas.drawText(line.translated, x, y, auxPaint)
        }
        LyricTextEffects.resetTextStyle(auxPaint)
    }

    /**
     * The cover looked at the way HyperMusicCover's LyricPalette looks at it: one hue from the
     * artwork, low chroma, a light tone for the sung line and a dimmer one for the rest.
     */
    private fun paletteFromArtwork(bytes: ByteArray): AodResolvedPalette? {
        if (bytes.isEmpty()) return null
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = 4 }
            )
        }.getOrNull() ?: return null
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        val stepX = (bitmap.width / 12).coerceAtLeast(1)
        val stepY = (bitmap.height / 12).coerceAtLeast(1)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val c = bitmap.getPixel(x, y)
                if ((c ushr 24) > 16) {
                    r += (c ushr 16) and 0xFF
                    g += (c ushr 8) and 0xFF
                    b += c and 0xFF
                    n++
                }
                x += stepX
            }
            y += stepY
        }
        if (n == 0) return null
        val hsv = FloatArray(3)
        Color.colorToHSV(Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt()), hsv)
        hsv[1] = (hsv[1] * 0.45f).coerceIn(0.12f, 0.42f)
        fun tone(value: Float): Int {
            val v = hsv.copyOf().also { it[2] = value }
            return Color.HSVToColor(v)
        }
        val lit = tone(0.90f)
        val dim = tone(0.72f)
        return AodResolvedPalette(
            secondaryText = tone(0.82f),
            metadataText = tone(0.74f),
            nextLineText = tone(0.74f),
            sungText = lit,
            unsungText = dim,
            glow = lit,
            accent = lit,
        )
    }

    private fun lineProgress(line: StackLine, position: Long): Float {
        if (line.endMs <= line.startMs) return if (position >= line.startMs) 1f else 0f
        return ((position - line.startMs).toFloat() / (line.endMs - line.startMs))
            .coerceIn(0f, 1f)
    }

    private fun currentPosition(now: Long): Long {
        if (!playing || speed <= 0f || sampledAtElapsedMs <= 0L) return positionMs
        return positionMs + ((now - sampledAtElapsedMs) * speed).toLong()
    }

    private fun baseRowHeight(): Float =
        baseSp * scaledDensity * ROW_HEIGHT_FACTOR * inactiveTextScale()

    private fun rowHeightFor(line: StackLine, singing: Boolean): Float =
        lineTextSizePx(line, 1f, singing) * ROW_HEIGHT_FACTOR

    private fun baseSlotHeight(): Float {
        // 非当前行不画辅助行(翻译/音标只跟当前行画布);以前每行都预留两份辅助行高,
        // 即使歌里没有译文也会留下两行空白,行距显得很大。当前行的画布高已经包含
        // 自己的辅助行,由 max(baseSlotHeight, activeCanvasHeight) 兜住。
        return baseRowHeight() + SLOT_GAP_DP * density
    }

    /** 多行字号比例:整体比例同时作用于在唱行与已唱/未唱行;各自再乘自己的比例。 */
    private fun overallTextScale(): Float =
        normalizeMultiLineTextSizePercent(profile?.multiLineTextSizePercent ?: 100) / 100f

    private fun activeTextScale(): Float = overallTextScale() *
        normalizeMultiLineTextSizePercent(profile?.multiLineActiveTextSizePercent ?: 100) / 100f

    private fun inactiveTextScale(): Float = overallTextScale() *
        normalizeMultiLineTextSizePercent(profile?.multiLineInactiveTextSizePercent ?: 100) / 100f

    private fun lineSpacingPx(): Float = (profile?.multiLineLineSpacing ?: 0) * density

    /**
     * 行与行的实际节距:槽位高(或当前行画布高)再加上用户设置的行间距。
     * 负行距收紧时给一个下限(基础节距的 45%),避免行与行叠在一起。
     */
    private fun pitchHeight(activeHeight: Float): Float {
        val base = max(baseSlotHeight(), activeHeight).coerceAtLeast(1f)
        return (base + lineSpacingPx()).coerceAtLeast(base * 0.45f)
    }

    /**
     * 与画布 applyContentStyle 完全同源的字号公式:baseTextSizeSp 按每行文本长度取档,
     * 再乘 textSize 档位倍率,最后走 scaledDensity。旧实现用固定的 24/32sp,非当前行
     * 比当前行大一圈、还要横向压缩,看起来就是"被拉伸了"。
     */
    private fun baseSpFor(profile: CompiledSurfaceProfile): Float =
        baseTextSizeSp("") * textSizeModeMultiplier(profile.textSize, profile.textSizeCustom)

    private fun lineTextSizePx(line: StackLine, scale: Float, isActive: Boolean): Float {
        val p = profile
        val mode = p?.textSize ?: "normal"
        val custom = p?.textSizeCustom ?: 100
        val sizeScale = if (isActive) activeTextScale() else inactiveTextScale()
        return baseTextSizeSp(line.text) * textSizeModeMultiplier(mode, custom) *
            scaledDensity * scale * sizeScale
    }

    /** 非当前行与当前行画布共用同一套对齐解析(start/center/end;auto 跟随对唱分侧)。 */
    private fun lineAlignmentMode(line: StackLine): String = resolveAlignmentMode(
        profile?.alignment ?: "auto",
        line.alignedRight && (profile?.duetAlignment ?: false)
    )

    private fun lineLeft(line: StackLine, textWidth: Float): Float =
        when (lineAlignmentMode(line)) {
            "center" -> (width - textWidth) / 2f
            "end" -> width - paddingRight - textWidth
            else -> paddingLeft.toFloat()
        }

    /**
     * 字体解析与画布完全同源(自定义字体 provider / noto-sc / 内置字重)。非当前行以前
     * 硬编码 sans-serif,和当前行的自定义字体不一致;现在所有行共用同一 Typeface。
     */
    private fun typefaceFor(): Typeface {
        val p = profile
        val family = p?.fontFamily ?: "noto"
        val weight = p?.weight ?: "Medium"
        val key = "$family|$weight"
        if (key != typefaceKey) {
            typefaceKey = key
            typefaceCache = runCatching {
                // 多行歌词都是大字,「跟随系统」按 HyperOS 的大字档取系统字重。
                LyricTypefaceResolver.resolve(
                    context,
                    family,
                    weight,
                    cacheContext = context,
                    textSizeSp = 24f
                )
            }.getOrDefault(Typeface.DEFAULT)
        }
        return typefaceCache ?: Typeface.DEFAULT
    }

    private fun withAlpha(color: Int, factor: Float): Int {
        val a = ((color ushr 24) and 0xFF) * factor.coerceIn(0f, 1f)
        return (a.toInt().coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
    }

    private companion object {
        const val AUX_FRACTION = 0.55f
        const val SLOT_GAP_DP = 8f
        const val ROW_HEIGHT_FACTOR = 1.35f
        const val INACTIVE_SCALE_STEP = 0.03f
        const val INACTIVE_ALPHA_STEP = 0.20f
        const val MIN_LINE_ALPHA = 0.30f
        const val BLUR_PAD_X_DP = 6f
        const val BLUR_PAD_Y_DP = 4f
        const val DISTANCE_BLUR_STEP_DP = 1.4f
        const val DISTANCE_BLUR_MAX_STEPS = 4
        const val UNSUNG_ALPHA = 0.55f
        const val INACTIVE_TEXT_ALPHA = 0.36f
        const val GLOW_ALPHA = 0.55f
        const val GLOW_RADIUS_DP = 7f
        const val SHADOW_RADIUS_DP = 6f
        const val SHADOW_DY_DP = 1.5f
        const val SCROLL_DECAY = 0.72f
        const val SEEK_BACK_TOLERANCE_MS = 1_000L
        /** 并发行窗口与历史行起点匹配容差(同一行表/插件微调后的时间窗对齐)。 */
        const val COMPANION_WINDOW_MATCH_TOLERANCE_MS = 250L
    }
}

/**
 * 多行栈逐行中心点位(纯函数,单测可覆盖):活动主行中心恒在 [anchor];活动块
 * ([activeTop], [activeBottom], 含辅助行/画布内并发行)上下沿各留 [rowGap],
 * 其余行按自己的 [rowHeights] 依次向上/向下堆叠。并发同伴在上方历史槽位时与主行
 * 保持与其他行一致的行距,不再受活动画布高度(aux/并发行)污染。
 */
internal fun stackRowCenters(
    anchor: Float,
    activeTop: Float,
    activeBottom: Float,
    activeIndex: Int,
    rowHeights: FloatArray,
    rowGap: Float
): FloatArray {
    val half = FloatArray(rowHeights.size) { rowHeights[it] / 2f }
    return stackRowCentersWithExtents(
        anchor, activeTop, activeBottom, activeIndex, half, half, rowGap
    )
}

/**
 * 同 [stackRowCenters],但每行允许上下不对称的视觉外延(如并发同伴画布:主行中心上方
 * 到块顶 与 下方到块底 不等)。上方行以 bottomExtent 贴住上一行块的 top 减行距,
 * 下方行以 topExtent 贴住上一行块的 bottom 加行距。
 */
internal fun stackRowCentersWithExtents(
    anchor: Float,
    activeTop: Float,
    activeBottom: Float,
    activeIndex: Int,
    rowTopExtents: FloatArray,
    rowBottomExtents: FloatArray,
    rowGap: Float
): FloatArray {
    val centers = FloatArray(rowTopExtents.size)
    if (activeIndex !in centers.indices) return centers
    centers[activeIndex] = anchor
    var cursor = activeTop
    for (i in activeIndex - 1 downTo 0) {
        centers[i] = cursor - rowGap - rowBottomExtents[i]
        cursor = centers[i] - rowTopExtents[i]
    }
    cursor = activeBottom
    for (i in activeIndex + 1 until centers.size) {
        centers[i] = cursor + rowGap + rowTopExtents[i]
        cursor = centers[i] + rowBottomExtents[i]
    }
    return centers
}

/**
 * 多行栈可见行去重(纯函数,单测可覆盖):按规范化文本键去掉同时在屏的重复行,优先保留
 * 当前行、并发同伴行、最近的未唱行、最新的历史行。典型形状:《乐鸣东方》上一句与当前句
 * 同为「乐鸣东方」(TTML 连续同名合唱行)或 x-bg 同文回声——同屏两行同文看起来像重复和声。
 */
internal fun distinctStackRowMask(
    keys: List<String>,
    activeIndex: Int,
    companionIndex: Int
): BooleanArray {
    val keep = BooleanArray(keys.size)
    if (activeIndex !in keys.indices) return keep
    val seen = HashSet<String>()
    fun keepRow(index: Int) {
        if (index !in keys.indices) return
        val key = keys[index]
        if (key.isNotEmpty() && !seen.add(key)) return
        keep[index] = true
    }
    keepRow(activeIndex)
    if (companionIndex in keys.indices) keepRow(companionIndex)
    for (i in activeIndex + 1 until keys.size) keepRow(i)
    for (i in activeIndex - 1 downTo 0) {
        if (i == companionIndex) continue
        keepRow(i)
    }
    return keep
}
