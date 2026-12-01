package com.eza.hyperglow.root.lockscreen

import android.view.View
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule

/**
 * HMC's `DateStatus.dropZen`, copied as-is: the lock screen's "勿扰 | N 个通知" line is
 * `NotificationNumStateView`, which lays `zenView` and `dividingLine` end to end by measured
 * width. After the OEM measures, both are measured to nothing and the line's own measured width
 * is narrowed by what they took, so the count closes up and stays centred and the 勿扰 mark at
 * the bottom disappears while the island row stands for it.
 */
internal object LockscreenDndHook {

    private const val TAG = "DndMark"
    private const val FEATURE_ID = "lock-dnd"
    private const val CLS = "com.miui.systemui.notification.view.NotificationNumStateView"

    /** The island row is up: the mark goes. */
    @Volatile var hideMark = false
    @Volatile private var loggedDrop = false

    fun install(module: XposedModule, classLoader: ClassLoader) {
        val cls = runCatching { Class.forName(CLS, false, classLoader) }.getOrNull()
        if (cls == null) {
            HookLogger.w(TAG, "num state view unresolved: $CLS")
            return
        }
        var hooked = 0
        for (method in cls.declaredMethods) {
            if (method.name != "onMeasure" || method.parameterCount != 2) continue
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, MeasureHooker())
                hooked++
            }.onFailure { HookLogger.w(TAG, "onMeasure hook failed", it) }
        }
        HookLogger.w(TAG, "num state hooked ($hooked onMeasure overloads)")
    }

    private class MeasureHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            if (!hideMark) return result
            runCatching {
                val view = chain.thisObject as View
                val hSpec = (chain.args.getOrNull(1) as? Number)?.toInt() ?: 0
                dropZen(view, hSpec)
            }.onFailure { HookLogger.w(TAG, "drop zen failed", it) }
            return result
        }
    }

    private fun dropZen(v: View, hSpec: Int) {
        val zen = readField(v, "zenView") as? View ?: return
        val divider = readField(v, "dividingLine") as? View ?: return
        val gone = zen.measuredWidth + divider.measuredWidth
        if (gone <= 0) return
        val zero = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.EXACTLY)
        zen.measure(zero, hSpec)
        divider.measure(zero, hSpec)
        setMeasured(v, maxOf(0, v.measuredWidth - gone), v.measuredHeight)
        if (!loggedDrop) {
            loggedDrop = true
            HookLogger.w(TAG, "zen dropped gone=$gone width=${v.measuredWidth}")
        }
    }

    private fun readField(owner: Any, name: String): Any? = runCatching {
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
    }.getOrNull()

    private fun setMeasured(view: View, width: Int, height: Int) {
        val method = View::class.java.getDeclaredMethod(
            "setMeasuredDimension",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        method.isAccessible = true
        method.invoke(view, width, height)
    }
}
