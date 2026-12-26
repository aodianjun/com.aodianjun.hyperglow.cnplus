package com.eza.hyperglow.root.transition

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceControl
import com.eza.hyperglow.root.HookLogger
import java.lang.ref.WeakReference

/**
 * Captures the root-display SurfaceControl container owned by the native screen-fade
 * controller. Our own line SurfaceControl can then be reparented under that container at a
 * higher layer than the fade layer, without touching any WindowManager-managed window (so
 * input, fingerprint and unlock lifecycle stay completely untouched).
 */
internal object ScreenFadeLayerCapture {
    private const val TAG = "ScreenFadeLayerCapture"
    private var controllerRef: WeakReference<Any>? = null
    @Volatile
    private var container: SurfaceControl? = null
    private val handler = Handler(Looper.getMainLooper())

    fun watch(controller: Any?) {
        if (controller == null) return
        if (container != null && controllerRef?.get() === controller) return
        controllerRef = WeakReference(controller)
        tryCapture(controller, 0)
    }

    private fun tryCapture(controller: Any, attempt: Int) {
        val captured = runCatching {
            controller.javaClass.getDeclaredField("overlayContainer")
                .apply { isAccessible = true }
                .get(controller) as? SurfaceControl
        }.getOrNull()
        if (captured != null) {
            if (container !== captured) {
                container = captured
                HookLogger.i(TAG, "Screen fade container captured")
            }
            return
        }
        if (attempt >= MAX_ATTEMPTS) return
        handler.postDelayed({
            if (controllerRef?.get() === controller) {
                tryCapture(controller, attempt + 1)
            }
        }, RETRY_MS)
    }

    fun container(): SurfaceControl? = container

    private const val MAX_ATTEMPTS = 80
    private const val RETRY_MS = 100L
}

/**
 * Transparent, non-WMS SurfaceControl displayed above the native screen-fade mask in the
 * same root-display container. Rendering is software Canvas into a buffer sized to the line
 * union; it has no input token and no WindowManager state, so it can never interfere with
 * keyguard unlock or fingerprint.
 */
internal class HighLayerLineSurface(
    private val left: Int,
    private val top: Int,
    private val width: Int,
    private val height: Int,
    private val name: String
) {
    private var control: SurfaceControl? = null
    private var surface: Surface? = null
    private var hardwareCanvasUnavailable = false
    private var loggedHardwareCanvas = false
    private val lockRect = Rect()

    fun start(): Boolean {
        val container = ScreenFadeLayerCapture.container() ?: return false
        if (width <= 0 || height <= 0) return false
        val sc = buildSurfaceControl(width, height, name) ?: run {
            logFailureOnce("create failed width=$width height=$height")
            return false
        }
        val s = Surface(sc)
        val shown = runCatching {
            SurfaceControl.Transaction()
                .reparent(sc, container)
                .setLayer(sc, OVERLAY_LAYER)
                .setPosition(sc, left.toFloat(), top.toFloat())
                .setVisibility(sc, true)
                .apply()
            true
        }.getOrElse {
            logFailureOnce("reparent failed", it)
            false
        }
        if (!shown) {
            runCatching { s.release() }
            runCatching { sc.release() }
            return false
        }
        control = sc
        surface = s
        logSuccessOnce()
        return true
    }

    fun draw(block: (Canvas) -> Unit) {
        val s = surface ?: return
        val canvas = runCatching {
            if (!hardwareCanvasUnavailable) {
                val hardware = s.lockHardwareCanvas()
                if (hardware != null) {
                    if (!loggedHardwareCanvas) {
                        loggedHardwareCanvas = true
                        HookLogger.i(TAG, "High-layer line surface using hardware canvas")
                    }
                    return@runCatching hardware
                }
                hardwareCanvasUnavailable = true
            }
            lockRect.set(0, 0, width, height)
            s.lockCanvas(lockRect)
        }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val save = canvas.save()
            canvas.translate(-left.toFloat(), -top.toFloat())
            block(canvas)
            canvas.restoreToCount(save)
        } finally {
            runCatching { s.unlockCanvasAndPost(canvas) }
        }
    }

    fun release() {
        val s = surface
        surface = null
        s?.let { runCatching { it.release() } }
        val sc = control
        control = null
        sc?.let {
            runCatching {
                SurfaceControl.Transaction()
                    .setVisibility(it, false)
                    .apply()
            }
            runCatching { it.release() }
        }
    }

    private fun buildSurfaceControl(w: Int, h: Int, surfaceName: String): SurfaceControl? {
        runCatching {
            val builder = SurfaceControl.Builder()
            builder.setName(surfaceName)
            builder.setBufferSize(w, h)
            builder.setFormat(PixelFormat.TRANSLUCENT)
            builder.setOpaque(false)
            return builder.build()
        }
        // Fallback to the hidden SurfaceSession builder if the public no-arg builder is rejected.
        return runCatching {
            val sessionClass = Class.forName("android.view.SurfaceSession")
            val session = sessionClass.getDeclaredConstructor()
                .apply { isAccessible = true }
                .newInstance()
            val ctor = SurfaceControl.Builder::class.java
                .getDeclaredConstructor(sessionClass)
                .apply { isAccessible = true }
            val builder = ctor.newInstance(session) as SurfaceControl.Builder
            builder.setName(surfaceName)
            builder.setBufferSize(w, h)
            builder.setFormat(PixelFormat.TRANSLUCENT)
            builder.setOpaque(false)
            builder.build()
        }.getOrNull()
    }

    private fun logFailureOnce(message: String, error: Throwable? = null) {
        val key = "high-layer-failure:$name"
        HookLogger.iThrottled(key, 3_000L, TAG) {
            "High-layer line surface $message" + (error?.let { " err=$it" } ?: "")
        }
    }

    private companion object {
        private const val TAG = "HighLayerLineSurface"
        private const val OVERLAY_LAYER = 0x40000002
        private val loggedSuccess = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun logSuccessOnce() {
            if (loggedSuccess.compareAndSet(false, true)) {
                HookLogger.i(TAG, "High-layer line surface active above native mask")
            }
        }
    }
}
