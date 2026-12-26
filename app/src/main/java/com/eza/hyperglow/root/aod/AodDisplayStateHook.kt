package com.eza.hyperglow.root.aod

import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import com.eza.hyperglow.root.symbols.SymbolRequest
import com.eza.hyperglow.root.symbols.SymbolResolver
import com.eza.hyperglow.root.transition.LinkageTransitionCoordinator
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.WeakHashMap

internal object AodDisplayStateHook {
    private val hookedClassLoaders = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )
    private const val FEATURE_ID = "aod-display"

    @Volatile
    private var installed = false

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (!hookedClassLoaders.add(classLoader)) return
        val method = SymbolResolver.resolveMethod(
            classLoader,
            FEATURE_ID,
            SymbolRequest.method(DOZE_SERVICE_CLASS, "setDozeScreenState", "int")
        )
        if (method != null) {
            HookRegistry.hook(module, FEATURE_ID, method, DisplayStateHooker)
        }
        val screenState = SymbolResolver.resolveClass(
            classLoader,
            FEATURE_ID,
            DOZE_SCREEN_STATE_CLASS
        )
        val screenStateHook = screenState?.declaredMethods?.firstOrNull {
            it.name == "applyScreenState" &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (screenStateHook != null) {
            HookRegistry.hook(module, FEATURE_ID, screenStateHook, ScreenStateHooker)
        }
        if (method != null || screenStateHook != null) {
            installed = true
            HookLogger.w(
                TAG,
                "AOD doze-state hooks installed service=${method != null} " +
                    "screenState=${screenStateHook != null}"
            )
        }
    }

    fun isInstalled(): Boolean = installed

    private object DisplayStateHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val state = (chain.args.firstOrNull() as? Number)?.toInt()
            val result = chain.proceed()
            if (state != null) {
                LinkageTransitionCoordinator.onAodDisplayState(state)
            }
            return result
        }
    }

    private object ScreenStateHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val state = (chain.args.firstOrNull() as? Number)?.toInt()
            val result = chain.proceed()
            if (state == DISPLAY_STATE_ON) {
                AodEarlyDozeReset.onDozeKeepOn(chain.thisObject)
            }
            return result
        }
    }

    private const val DISPLAY_STATE_ON = 2
    private const val DOZE_SERVICE_CLASS = "com.miui.aod.doze.DozeService"
    private const val DOZE_SCREEN_STATE_CLASS = "com.miui.aod.doze.DozeScreenState"
    private const val TAG = "AodDisplayStateHook"
}
