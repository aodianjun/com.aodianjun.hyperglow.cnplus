package com.eza.hyperglow.root.lockscreen

import android.view.View
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule

/**
 * The OEM media card while the island's mini player stands in for it.
 *
 * This is HyperMusicCover's mechanism verbatim (island/MiniPlayerRuntime.install):
 * hook `MiuiMediaHeaderView.setVisibility` and rewrite the OEM's VISIBLE into INVISIBLE
 * while the pill is up. INVISIBLE - never GONE - keeps the card laid out, so the clock and
 * the stack keep the room the card had, and MIUI's re-shows are answered on every call.
 *
 * On OS4 `MiuiMediaNotificationControllerImpl.setVisibility` re-shows the header through
 * `setSuperVisibility(0)` directly, so that setter is hooked with the same rewrite.
 */
internal object MediaCardHideHook {

    private const val FEATURE_ID = "media-card-hide"
    private const val TAG = "MediaCardHide"
    private const val CLS =
        "com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaHeaderView"

    /** The pill is up / the card is folded: keep the header INVISIBLE (still laid out). */
    @Volatile var hidden = false

    fun install(module: XposedModule, classLoader: ClassLoader) {
        val cls = runCatching { Class.forName(CLS, false, classLoader) }.getOrNull()
        if (cls == null) {
            HookLogger.w(TAG, "media header unresolved: $CLS")
            return
        }
        var hooked = 0
        val setVisibility = runCatching {
            cls.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
        }.getOrNull()
        if (setVisibility != null) {
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, setVisibility, InvisibleHooker)
                hooked++
            }.onFailure { HookLogger.w(TAG, "setVisibility hook failed", it) }
        }
        val setSuperVisibility = runCatching {
            cls.getDeclaredMethod("setSuperVisibility", Int::class.javaPrimitiveType)
        }.getOrNull()
        if (setSuperVisibility != null) {
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, setSuperVisibility, InvisibleHooker)
                hooked++
            }.onFailure { HookLogger.w(TAG, "setSuperVisibility hook failed", it) }
        }
        HookLogger.w(TAG, "media header visibility hooks=$hooked")
    }

    private object InvisibleHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            if (!hidden) return chain.proceed()
            val arg = chain.args.firstOrNull() as? Int ?: return chain.proceed()
            if (arg != View.VISIBLE) return chain.proceed()
            return chain.proceed(arrayOf<Any>(View.INVISIBLE))
        }
    }
}
