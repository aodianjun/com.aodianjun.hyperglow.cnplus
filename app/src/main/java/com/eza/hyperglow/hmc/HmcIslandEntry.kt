package com.eza.hyperglow.hmc

import android.content.Context
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.utils.PlatformVersion
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.WeakHashMap

/**
 * Brings the ported HyperMusicCover island runtime up inside SystemUI: the hook ledger gets the
 * module, Main gets the app context, and the island's own installers hook the shortcut row and
 * the notification pipeline. HMC does this from its SystemUIApplication hook; here the module's
 * HookEntry calls it once per class loader.
 */
internal object HmcIslandEntry {
    private const val TAG = "HmcIslandEntry"

    private val installed = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )

    fun install(module: XposedModule, classLoader: ClassLoader, appContext: Context?) {
        // Upstream HyperMusicCover explicitly supports HyperOS 4 only ("HyperOS 3 及其他 ROM
        // 未适配"): its notification-stack / full-AOD / shortcut shapes are OS4-only. Keep OS3
        // on HyperGlow's own lockscreen path instead of installing half-working OS4 hooks.
        if (!PlatformVersion.isHyperOs4OrNewer) {
            HookLogger.w(TAG, "HMC island runtime skipped: requires HyperOS 4")
            return
        }
        HmcXp.module = module
        if (appContext != null) HmcMain.sAppCtx = appContext
        if (!installed.add(classLoader)) return
        runCatching {
            LockIslands.install(classLoader)
            HookLogger.w(TAG, "LockIslands installed")
        }.onFailure { HookLogger.w(TAG, "LockIslands install failed", it) }
        runCatching {
            MiniPlayerRuntime.install(classLoader)
            HookLogger.w(TAG, "MiniPlayerRuntime installed")
        }.onFailure { HookLogger.w(TAG, "MiniPlayerRuntime install failed", it) }
        // HMC's switch is off until its settings app turns it on; this port has no settings
        // screen, so the island backend holds the config to the module's defaults itself:
        // the capsule on and resting as the pill, the ordinary notifications in the island
        // (MiniPlayerConfig.withModuleDefaults).
        // The package callback runs before SystemUI's Application exists, so a null context is
        // expected here: the switch then lands on the first shortcut row (MiniPlayerRuntime).
        runCatching { MiniPlayerRuntime.enableForModule(appContext) }
            .onFailure { HookLogger.w(TAG, "mini player defaults failed", it) }
        HookLogger.w(TAG, "mini player defaults context=${appContext != null}")
        if (appContext == null) {
            // The Application is created after this callback: give Main its real context as
            // soon as it exists, so notification icons are read with it (not a null context).
            // OS3 uses SystemUIApplication; OS4 / Android 17 names it SystemUIApplicationImpl
            // (same dual-class list as SystemUiLifecycleHook). Try both without version guess.
            for (className in APPLICATION_CLASS_CANDIDATES) {
                runCatching {
                    val cls = HmcXp.findClass(className, classLoader)
                    HmcXp.hookAll("sysui.hmc.app_context", cls, "onCreate") { chain ->
                        val result = chain.proceed()
                        val application = chain.thisObject as? Context
                        if (application != null && HmcMain.sAppCtx == null) {
                            HmcMain.sAppCtx = application
                            LockIslands.appContextAvailable()
                            MiniPlayerRuntime.enableForModule(application)
                            HookLogger.w(TAG, "app context ${application.packageName} onCreate")
                        }
                        result
                    }
                    HookLogger.w(TAG, "app context hook installed class=$className")
                }.onFailure { HookLogger.w(TAG, "app context hook unavailable class=$className", it) }
            }
        }
    }

    /** Application classes seen on OS3 and OS4 (see SystemUiLifecycleHook). */
    private val APPLICATION_CLASS_CANDIDATES = listOf(
        "com.android.systemui.SystemUIApplication",
        "com.android.systemui.application.impl.SystemUIApplicationImpl"
    )
}
