package com.eza.hyperglow.root.lockscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RectF
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.RoundedRectBlurRegion
import android.view.View
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.utils.PlatformVersion
import kotlin.math.roundToInt

/**
 * Background blur for the multi-line lyric stack, using the API 37 blur-region surface.
 *
 * A [SurfaceView] is the only view with its own layer behind the window, so its surface sits
 * between the lock-screen wallpaper and SystemUI's content. `setBlurRegions` makes the
 * compositor blur whatever is behind that surface inside the given rounded rectangles; the
 * window's own content (clock, media card, lyrics) is composited above and stays sharp.
 *
 * IMPORTANT: visibility must only be changed from [setMode] (outside the SurfaceHolder
 * callbacks). Flipping visibility inside `surfaceCreated`/`surfaceChanged` re-enters
 * `SurfaceView.updateSurface`, which fires `surfaceChanged` again: one AOD/screen-off
 * transition used to spin in that loop and deadlock the UI thread in `lockCanvas` (ANR).
 */
internal class LyricBlurSurfaceView(context: Context) : SurfaceView(context) {

    private val density = resources.displayMetrics.density
    private var mode = MODE_OFF
    /** API 37 模糊半径比例(50..200%,默认 100)。 */
    private var blurScalePercent = 100
    private var lineRegions: List<RectF> = emptyList()
    private var lastKey = ""
    private var failed = false
    /** 当前已提交给合成的模糊层(用于把自动压暗画进 surface buffer)。 */
    private var currentLayers: List<BlurLayer> = emptyList()
    /** 材质自动压暗系数(0..1),来自壁纸亮度曲线;0 = 关闭。 */
    private var autoDimAlpha = 0f
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var dimRedrawPosted = false

    init {
        setWillNotDraw(true)
        // No drawn content: the surface is a transparent pane whose only visible contribution
        // is the compositor's blur of the layers underneath it.
        holder.setFormat(PixelFormat.TRANSLUCENT)
        isClickable = false
        isLongClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                // Never touch visibility here: setVisibility re-enters SurfaceView.updateSurface
                // and can fire surfaceChanged again (infinite loop / UI-thread ANR).
                lastKey = ""
                applyRegions()
                requestDimRedraw()
            }

            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                lastKey = ""
                applyRegions()
                requestDimRedraw()
            }

            override fun surfaceDestroyed(h: SurfaceHolder) = Unit
        })
    }

    /** [mode] is one of "off"/"fullscreen"/"lyrics" (profile `multiLineBlur`). */
    fun setMode(mode: String) {
        if (this.mode == mode) return
        this.mode = mode
        lastKey = ""
        if (mode == MODE_OFF || !PlatformVersion.isHyperOs4OrNewer) {
            hideSurface()
            return
        }
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        applyRegions()
    }

    /** 背景虚化半径比例(50..200%,默认 100);只重算模糊区域,不改 visibility。 */
    fun setBlurScalePercent(percent: Int) {
        val next = percent.coerceIn(50, 200)
        if (next == blurScalePercent) return
        blurScalePercent = next
        lastKey = ""
        if (mode != MODE_OFF) applyRegions()
    }

    /** Line-hugging regions in this view's coordinates; consumed in [MODE_LYRICS]. */
    fun setLineRegions(regions: List<RectF>) {
        lineRegions = regions
        if (mode == MODE_LYRICS) applyRegions()
    }

    /**
     * 材质自动压暗系数(0..1):在模糊层上再叠一层按壁纸亮度曲线算出的黑色遮罩。
     * 画进 surface buffer(surface 位于窗口内容之后),所以只压暗背景与壁纸,不影响时钟/歌词。
     */
    fun setAutoDimAlpha(alpha: Float) {
        val next = alpha.coerceIn(0f, 1f)
        if (kotlin.math.abs(next - autoDimAlpha) < 0.004f) return
        autoDimAlpha = next
        HookLogger.w("LyricBlurSurfaceView", "auto dim alpha=$next")
        requestDimRedraw()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastKey = ""
        applyRegions()
        requestDimRedraw()
    }

    /** 只更新模糊区域,绝不在这里改 visibility(见类注释)。 */
    private fun applyRegions() {
        // 与 NativeBlurSurface 同源:OS4.0.2 的 SystemUI 进程里 SDK_INT 不一定报 37,
        // 用 SDK_INT>=37 会把整条实时模糊静默跳过,必须以 PlatformVersion 判定代际。
        if (failed || !PlatformVersion.isHyperOs4OrNewer || mode == MODE_OFF) return
        if (width <= 0 || height <= 0) return
        if (!holder.surface.isValid) return
        val base = when (mode) {
            MODE_FULLSCREEN -> listOf(
                BlurLayer(RectF(0f, 0f, width.toFloat(), height.toFloat()), FULLSCREEN_ALPHA)
            )
            // 歌词档:每行叠八层同心羽化,alpha 逐层加深,边界过渡柔和。
            MODE_LYRICS -> lineRegions.flatMap(::featherLayers)
            else -> emptyList()
        }
        val layers = base.filter { it.bounds.width() > 1f && it.bounds.height() > 1f }
        if (layers.isEmpty()) {
            if (lastKey != "empty") {
                lastKey = "empty"
                currentLayers = emptyList()
                runCatching { setBlurRegions(emptyList()) }
                requestDimRedraw()
            }
            return
        }
        val radiusDp = if (mode == MODE_FULLSCREEN) FULLSCREEN_BLUR_DP else LYRICS_BLUR_DP
        val radiusPx = radiusDp * density * blurScalePercent / 100f
        val corner = CORNER_RADIUS_DP * density
        val key = buildString {
            append(mode).append('|').append(radiusPx.roundToInt())
                .append('|').append(blurScalePercent)
            layers.forEach { layer ->
                val r = layer.bounds
                append('|').append(layer.alpha).append(',')
                    .append(r.left.roundToInt()).append(',')
                    .append(r.top.roundToInt()).append(',')
                    .append(r.right.roundToInt()).append(',')
                    .append(r.bottom.roundToInt())
            }
        }
        if (key == lastKey) return
        lastKey = key
        currentLayers = layers
        // API-37-only classes live in their own method: on older platforms the verifier never
        // has to resolve them, because this method is only called under the SDK guard above.
        val applied = runCatching { setRegionsApi37(layers, corner, radiusPx) }
        if (applied.isFailure) {
            // A vendor SurfaceControl rejecting blur regions must not keep a blur pane on
            // screen (a translucent SurfaceView with no buffer can flash black).
            failed = true
            lastKey = ""
            hideSurface()
            HookLogger.w(
                "LyricBlurSurfaceView",
                "setBlurRegions failed (mode=$mode, layers=${layers.size})",
                applied.exceptionOrNull()
            )
            return
        }
        requestDimRedraw()
    }

    private fun featherLayers(base: RectF): List<BlurLayer> {
        // 8 层同心羽化:从外扩 28dp 到本体,alpha 从 0.06 逐层加到 0.21。
        // 累计不透明度按 1-Π(1-a_i) 平滑爬升到中心约 0.64,边缘每层只差 0.06~0.10。
        val out = ArrayList<BlurLayer>(FEATHER_OFFSETS_DP.size)
        for (index in FEATHER_OFFSETS_DP.indices) {
            val inset = FEATHER_OFFSETS_DP[index] * density
            val rect = RectF(base)
            if (inset > 0f) rect.inset(-inset, -inset)
            out += BlurLayer(rect, FEATHER_ALPHAS[index])
        }
        return out
    }

    private fun setRegionsApi37(layers: List<BlurLayer>, corner: Float, radiusPx: Float) {
        val specs = layers.map { layer ->
            // Constructor order is (bounds, cornerRadii, alpha, blurRadius) — the reverse
            // of the field order. Verified on-device via SurfaceFlinger: passing radius in
            // slot 3 showed up as `alpha=112.5, radius=1` and produced a 1px "blur".
            RoundedRectBlurRegion(
                RectF(layer.bounds),
                floatArrayOf(
                    corner, corner, corner, corner,
                    corner, corner, corner, corner
                ),
                layer.alpha,
                radiusPx
            )
        }
        setBlurRegions(specs)
    }

    private data class BlurLayer(val bounds: RectF, val alpha: Float)

    private fun hideSurface() {
        if (lastKey.isNotEmpty() || currentLayers.isNotEmpty()) {
            lastKey = ""
            currentLayers = emptyList()
            if (holder.surface.isValid) {
                runCatching { setBlurRegions(emptyList()) }
            }
        }
        if (visibility != View.GONE) visibility = View.GONE
    }

    /** 延后到消息队列里重画 buffer,避免在 SurfaceHolder 回调内同步 lockCanvas 阻塞。 */
    private fun requestDimRedraw() {
        if (dimRedrawPosted || !isAttachedToWindow) return
        dimRedrawPosted = true
        post {
            dimRedrawPosted = false
            redrawBuffer()
        }
    }

    private fun redrawBuffer() {
        if (!isAttachedToWindow || visibility != View.VISIBLE) return
        if (!holder.surface.isValid) return
        runCatching {
            holder.lockCanvas()?.let { canvas ->
                drawBuffer(canvas)
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    private fun drawBuffer(canvas: Canvas) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val alpha = autoDimAlpha
        if (alpha <= 0.001f) return
        val corner = CORNER_RADIUS_DP * density
        currentLayers.forEach { layer ->
            val a = (alpha * layer.alpha * 255f).roundToInt().coerceIn(0, 255)
            if (a <= 0) return@forEach
            dimPaint.color = Color.BLACK
            dimPaint.alpha = a
            canvas.drawRoundRect(layer.bounds, corner, corner, dimPaint)
        }
    }

    private companion object {
        const val MODE_OFF = "off"
        const val MODE_FULLSCREEN = "fullscreen"
        const val MODE_LYRICS = "lyrics"
        const val FULLSCREEN_BLUR_DP = 40f
        const val LYRICS_BLUR_DP = 24f
        const val CORNER_RADIUS_DP = 18f
        const val FULLSCREEN_ALPHA = 1f
        /** 歌词档八层羽化:偏移(dp,从外到内)/逐层 alpha(与偏移一一对应)。 */
        val FEATHER_OFFSETS_DP = floatArrayOf(28f, 24f, 20f, 16f, 12f, 8f, 4f, 0f)
        val FEATHER_ALPHAS =
            floatArrayOf(0.06f, 0.07f, 0.08f, 0.10f, 0.12f, 0.14f, 0.17f, 0.21f)
    }
}
