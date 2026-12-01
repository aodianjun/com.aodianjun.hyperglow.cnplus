package com.eza.hyperglow.root.lockscreen

import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import com.eza.hyperglow.root.symbols.SymbolResolver
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

/**
 * The lock screen's torch/camera shortcut views, captured from `MiuiShortcutController`.
 *
 * `findViewById` from the keyguard host does not see them on this build - the shortcut row lives
 * in another view layer, so the island's own lookup returned null and the pill fell back to the
 * bottom centre, over both buttons. The controller exposes the two views through
 * `onSystemUIAction$1(bundle, "getShortcutView")`; HMC's MiniPlayerRuntime resolves them the
 * same way. Their root also tells us which view group the pill should live in.
 */
internal object ShortcutRowHook {

    private const val TAG = "ShortcutRow"
    private const val FEATURE_ID = "shortcut-row"
    private const val CLS_CONTROLLER = "com.android.keyguard.shortcut.MiuiShortcutController"

    @Volatile private var leftRef: WeakReference<View>? = null
    @Volatile private var rightRef: WeakReference<View>? = null
    @Volatile private var logged = false
    private val pressedButtons =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<View, Boolean>())

    private object PressListener : View.OnTouchListener {
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    view.animate().scaleX(0.92f).scaleY(0.92f)
                        .setDuration(PRESS_MS).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(RELEASE_MS)
                        .setInterpolator(android.view.animation.OvershootInterpolator(1.6f))
                        .start()
                }
            }
            // Not consumed: the shortcut's own click must still fire.
            return false
        }
    }

    private const val PRESS_MS = 90L
    private const val RELEASE_MS = 160L

    fun views(): Pair<View, View>? {
        val left = leftRef?.get() ?: return null
        val right = rightRef?.get() ?: return null
        return left to right
    }

    /** The window root the shortcut row lives in; the island belongs in this same layer. */
    fun rootView(): ViewGroup? = views()?.first?.rootView as? ViewGroup

    fun install(module: XposedModule, classLoader: ClassLoader) {
        val cls = SymbolResolver.resolveClass(classLoader, FEATURE_ID, CLS_CONTROLLER)
        if (cls == null) {
            HookLogger.w(TAG, "shortcut controller unresolved: $CLS_CONTROLLER")
            return
        }
        var hooked = 0
        for (method in cls.declaredMethods) {
            if (method.name != "addShortcutViews") continue
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, CaptureHooker)
                hooked++
            }.onFailure { HookLogger.w(TAG, "addShortcutViews hook failed", it) }
        }
        HookLogger.w(TAG, "shortcut row hooks installed=$hooked")
    }

    private object CaptureHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            runCatching { capture(chain.thisObject) }
            return result
        }
    }

    private fun capture(controller: Any?) {
        if (controller == null) return
        val method = controller.javaClass.methods.firstOrNull {
            it.name.startsWith("onSystemUIAction") && it.parameterCount == 2
        } ?: return
        fun get(left: Boolean): View? = runCatching {
            method.invoke(
                controller,
                Bundle().apply { putBoolean("isLeftShortcutView", left) },
                "getShortcutView"
            ) as? View
        }.getOrNull()
        val left = get(true) ?: return
        val right = get(false) ?: return
        leftRef = WeakReference(left)
        rightRef = WeakReference(right)
        // HMC's shortcut discs flatten under the finger and swell back. The listener returns
        // false, so the OEM's own click still runs; only the scale is ours.
        for (button in arrayOf(left, right)) {
            if (pressedButtons.put(button, true) == null) {
                button.setOnTouchListener(PressListener)
            }
        }
        if (!logged) {
            logged = true
            val root = left.rootView
            fun where(v: View): String {
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                return "${v.width}x${v.height}@${loc[0]},${loc[1]}"
            }
            HookLogger.w(
                TAG,
                "captured left=${left.javaClass.simpleName} right=${right.javaClass.simpleName} " +
                    "root=${root?.javaClass?.name} host=${(root as? ViewGroup)?.childCount} " +
                    "bounds left=${where(left)} right=${where(right)}"
            )
        }
    }
}
