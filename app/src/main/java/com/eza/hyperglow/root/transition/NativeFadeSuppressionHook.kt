package com.eza.hyperglow.root.transition

import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import com.eza.hyperglow.root.loaderTag
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Native black-layer hooks for lock/AOD transitions.
 *
 * HyperOS runs a wallpaper black animation and a screen-fade shader before starting the
 * AOD dream. On static wallpapers they keep AODView attachment ~0.6-1.7s after sleep while
 * HyperAlive (which suppresses both) brings AOD up in ~0.1-0.2s. Suppress these native
 * layers only during our own lockscreen->AOD lyric sleep window; the travelling-line
 * overlay and AOD target fade carry the visual transition instead.
 */
internal object NativeFadeSuppressionHook {
    private const val FEATURE_ID = "native-fade-suppression"
    private const val CONTROLLER_CLASS = "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val SHADER_CONTROLLER_CLASS =
        "com.android.keyguard.screenfade.DisplayStateShaderController"
    private val hookedClassLoaders = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (!hookedClassLoaders.add(classLoader)) return
        val controller = loadClass(classLoader, CONTROLLER_CLASS)
        if (controller != null) {
            for (method in controller.declaredMethods) {
                if (method.name != "doWallpaperBlackAnim") continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, SuppressHooker(
                        owner = CONTROLLER_CLASS,
                        name = method.name,
                        booleanResult = method.returnType == Boolean::class.javaPrimitiveType
                    ))
                }.onSuccess {
                    HookLogger.w(
                        TAG,
                        "Native wallpaper black anim hook installed loader=${loaderTag(classLoader)}"
                    )
                }.onFailure {
                    HookLogger.w(TAG, "Native wallpaper black anim hook failed", it)
                }
            }
        }
        val shaderAnimation = loadClass(classLoader, SHADER_ANIMATION_CLASS)
        if (shaderAnimation != null) {
            for (method in shaderAnimation.declaredMethods) {
                if (method.name != "setShaderAnimation") continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, ShaderAnimationHooker)
                }.onSuccess {
                    HookLogger.w(TAG, "Shader animation timing hook installed")
                }.onFailure {
                    HookLogger.w(TAG, "Shader animation timing hook failed", it)
                }
            }
        }
        val shader = loadClass(classLoader, SHADER_CONTROLLER_CLASS) ?: return
        for (ctor in shader.declaredConstructors) {
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, ctor, ScreenFadeControllerCtorHooker)
            }.onSuccess {
                HookLogger.w(TAG, "Screen fade controller ctor hook installed")
            }.onFailure {
                HookLogger.w(TAG, "Screen fade controller ctor hook failed", it)
            }
        }
        for (method in shader.declaredMethods) {
            val suppressValue: Boolean? = when (method.name) {
                "showScreenFadeSurface" -> false
                "setScreenFadeToSf" -> null
                else -> continue
            }
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, SuppressHooker(
                    owner = SHADER_CONTROLLER_CLASS,
                    name = method.name,
                    booleanResult = suppressValue == false
                ))
            }.onSuccess {
                HookLogger.w(
                    TAG,
                    "Native screen fade hook installed name=${method.name} " +
                        "loader=${loaderTag(classLoader)}"
                )
            }.onFailure {
                HookLogger.w(TAG, "Native screen fade hook failed name=${method.name}", it)
            }
        }
        val fadeRun = loadClass(classLoader, SHADER_FADE_RUN_CLASS)
        if (fadeRun != null) {
            for (method in fadeRun.declaredMethods) {
                if (method.name != "run" || method.parameterCount != 0) continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, ScreenFadeAnimationRunHooker)
                }.onSuccess {
                    HookLogger.w(TAG, "Screen fade animation run hook installed")
                }.onFailure {
                    HookLogger.w(TAG, "Screen fade animation run hook failed", it)
                }
            }
        } else {
            HookLogger.w(TAG, "Screen fade animation run seam unresolved $SHADER_FADE_RUN_CLASS")
        }
    }

    internal fun shouldSuppressWallpaperBlackAnim(): Boolean =
        LinkageTransitionCoordinator.isAodSleepStartPending()

    internal fun shouldSuppressScreenFade(): Boolean =
        LinkageTransitionCoordinator.isAodSleepStartPending() ||
            LinkageTransitionCoordinator.isAodWakeTransitionActive()

    private fun loadClass(classLoader: ClassLoader, name: String): Class<*>? =
        runCatching { Class.forName(name, false, classLoader) }.getOrNull()

    private fun readField(obj: Any, name: String): Any? {
        var type: Class<*>? = obj.javaClass
        while (type != null && type != Any::class.java) {
            val field = runCatching { type!!.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field.get(obj)
            }
            type = type.superclass
        }
        return null
    }

    /**
     * The visible screen-fade layer is suppressed during our AOD transitions, but the
     * DisplayStateShaderController still runs its SpringAnimation (~385ms on sleep) before
     * notifying DisplayManagerServiceImpl `screen off animator end` and keeps driving the
     * shader/blur during wake-up. Jump the spring to its end immediately for our own sleep or
     * wake handoff so it neither delays the AOD pipeline nor loads SystemUI/SurfaceFlinger
     * during the reverse transition.
     */
    private object ScreenFadeAnimationRunHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            runCatching {
                val self = chain.thisObject ?: return result
                val wakeup = readField(self, "\$wakeup") as? Boolean
                val suppress = when (wakeup) {
                    true -> LinkageTransitionCoordinator.isAodWakeTransitionActive()
                    false -> LinkageTransitionCoordinator.isAodSleepStartPending()
                    null -> false
                }
                if (!suppress) return result
                val controller = readField(self, "this\$0") ?: return result
                val animator = readField(controller, "mScreenFadeAnimator") ?: return result
                val spring = readField(animator, "mSpringAnimation") ?: return result
                val skip = spring.javaClass.methods.firstOrNull {
                    it.name == "skipToEnd" && it.parameterCount == 0
                } ?: run {
                    HookLogger.w(TAG, "Screen fade spring skipToEnd missing")
                    return result
                }
                skip.invoke(spring)
                HookLogger.i(
                    TAG,
                    "Screen-fade spring skipped to end during AOD " +
                        if (wakeup == true) "wake" else "sleep"
                )
            }.onFailure {
                HookLogger.w(TAG, "Screen-fade spring skip failed", it)
            }
            return result
        }
    }

    private class SuppressHooker(
        private val owner: String,
        private val name: String,
        private val booleanResult: Boolean
    ) : Hooker {
        override fun intercept(chain: Chain): Any? {
            if (name == "showScreenFadeSurface") {
                runCatching { ScreenFadeLayerCapture.watch(chain.thisObject) }
            }
            if (name == "doWallpaperBlackAnim" && shouldSuppressWallpaperBlackAnim()) {
                HookLogger.iThrottled(
                    key = "native-wallpaper-black-suppressed:$owner#$name",
                    windowMs = 1_000L,
                    area = TAG,
                    message = { "Native wallpaper black anim suppressed $owner#$name" }
                )
                return if (booleanResult) false else null
            }
            if ((name == "showScreenFadeSurface" || name == "setScreenFadeToSf") &&
                shouldSuppressScreenFade()
            ) {
                HookLogger.iThrottled(
                    key = "native-screenfade-suppressed:$owner#$name",
                    windowMs = 1_000L,
                    area = TAG,
                    message = { "Native screen-fade suppressed during AOD transition $owner#$name" }
                )
                return if (booleanResult) false else null
            }
            return chain.proceed()
        }
    }

    /**
     * Wake-up screen-fade animation passes stiffness ~172f; lowering it stretches the black
     * mask fade-out into the lock screen without touching the faster screen-off branch.
     */
    private object ScreenFadeControllerCtorHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            runCatching {
                ScreenFadeLayerCapture.watch(chain.thisObject)
            }
            return result
        }
    }

    private object ShaderAnimationHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val args = chain.args
            val stiffness = (args.getOrNull(5) as? Number)?.toFloat()
            if (stiffness != null && abs(stiffness - 172f) < 10f && args.size >= 6) {
                val adjusted = args.toTypedArray()
                adjusted[5] = WAKE_FADE_STIFFNESS
                return chain.proceed(adjusted)
            }
            return chain.proceed()
        }
    }

    private const val SHADER_ANIMATION_CLASS =
        "com.miui.keyguard.screenfade.ShaderAnimation"
    private const val SHADER_FADE_RUN_CLASS =
        "com.android.keyguard.screenfade.DisplayStateShaderController\$updateScreenFadeState\$1\$1"
    private const val WAKE_FADE_STIFFNESS = 80f
    private const val TAG = "NativeFadeSuppression"
}
