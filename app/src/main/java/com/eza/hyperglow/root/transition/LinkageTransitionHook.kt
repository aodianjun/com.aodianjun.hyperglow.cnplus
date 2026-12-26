package com.eza.hyperglow.root.transition

import android.os.SystemClock
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import com.eza.hyperglow.root.loaderTag
import com.eza.hyperglow.root.symbols.SymbolRequest
import com.eza.hyperglow.root.symbols.SymbolResolver
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.WeakHashMap

internal object LinkageTransitionHook {
    private const val FEATURE_ID = "linkage"
    private val directionDebouncer = LinkageDirectionDebouncer()
    private val hookedClassLoaders = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (!hasTargetClass(classLoader)) return
        if (!hookedClassLoaders.add(classLoader)) return
        installWakeSignalHook(module, classLoader)
        installSleepSignalHook(module, classLoader)
        val primary = SymbolResolver.resolveMethod(
            classLoader,
            FEATURE_ID,
            SymbolRequest.method(
                CONTROLLER_CLASS,
                "linkageViewAnim\$default",
                CONTROLLER_CLASS,
                "boolean",
                "java.lang.String",
                "int"
            )
        )
        if (primary != null) {
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, primary, PrimaryHooker)
            }.onSuccess {
                HookLogger.w(TAG, "Primary linkage direction hook installed loader=${loaderTag(classLoader)}")
            }.onFailure {
                HookLogger.w(TAG, "Primary linkage direction hook failed", it)
            }
        } else {
            HookLogger.w(
                TAG,
                "Primary linkage seam unresolved $CONTROLLER_CLASS#linkageViewAnim\$default " +
                    "loader=${loaderTag(classLoader)}"
            )
        }
        val fallback = SymbolResolver.resolveMethodInOrder(
            classLoader,
            FEATURE_ID,
            DO_ANIMATION_TO_AOD_CANDIDATES
        )
        if (fallback == null) {
            HookLogger.w(
                TAG,
                "Fallback linkage seam unresolved $ANIMATION_HELPER_CLASS#doAnimationToAod " +
                    "loader=${loaderTag(classLoader)}"
            )
            return
        }
        runCatching {
            HookRegistry.hook(module, FEATURE_ID, fallback, FallbackHooker)
        }.onSuccess {
            HookLogger.w(TAG, "Fallback linkage direction hook installed loader=${loaderTag(classLoader)}")
        }.onFailure {
            HookLogger.w(TAG, "Fallback linkage direction hook failed", it)
        }
        // HyperAlive-proven seam on HyperOS 4: ClockBaseAnimation.doAnimationToAod is the real
        // per-transition entry (KeyguardPanelViewController.linkageViewAnim / AnimationHelper are
        // not reached on this build). Signature: (toAod, hasNotification, fromKeyguard, needAnim, ...).
        val clockBase = SymbolResolver.resolveClass(
            classLoader,
            FEATURE_ID,
            CLOCK_BASE_ANIMATION_CLASS
        ) ?: return
        val clockMethods = clockBase.declaredMethods.filter { method ->
            method.name == "doAnimationToAod" &&
                method.parameterCount >= 4 &&
                method.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                method.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                method.parameterTypes[3] == Boolean::class.javaPrimitiveType
        }
        for (method in clockMethods) {
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, ClockBaseHooker)
            }.onSuccess {
                HookLogger.w(
                    TAG,
                    "ClockBase linkage direction hook installed params=${method.parameterCount} " +
                        "loader=${loaderTag(classLoader)}"
                )
            }.onFailure {
                HookLogger.w(TAG, "ClockBase linkage direction hook failed", it)
            }
        }
    }

    /**
     * DisplayManager reports state ON only after the stock wake animation has already started
     * (~200ms after the power/key wake edge); AOD is hidden by then and the lyric blanked until
     * the fallback ran. KeyguardViewMediator.onStartedWakingUp fires with the actual wake edge,
     * so feed the same display-state ON edge into the coordinator early.
     */
    private fun installWakeSignalHook(module: XposedModule, classLoader: ClassLoader) {
        // Earliest in-process seam: KeyguardService$2.onStartedWakingUp(IZ) is the binder
        // callback invoked ~2ms after the power key. It fires well before the DisplayManager
        // state change and ~60ms before the panel's WakefulnessLifecycle observer.
        val serviceCallback = runCatching {
            Class.forName(KEYGUARD_SERVICE_WAKE_CLASS, false, classLoader)
        }.getOrNull()
        if (serviceCallback != null) {
            for (method in serviceCallback.declaredMethods) {
                if (method.name != "onStartedWakingUp") continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, WakeSignalHooker)
                }.onSuccess {
                    HookLogger.w(
                        TAG,
                        "Keyguard service wake hook installed params=${method.parameterCount} " +
                            "loader=${loaderTag(classLoader)}"
                    )
                    return
                }.onFailure {
                    HookLogger.w(TAG, "Keyguard service wake hook failed", it)
                }
            }
        }
        val observer = runCatching {
            Class.forName(WAKE_OBSERVER_CLASS, false, classLoader)
        }.getOrNull()
        if (observer != null) {
            for (method in observer.declaredMethods) {
                if (method.name != "onStartedWakingUp") continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, WakeSignalHooker)
                }.onSuccess {
                    HookLogger.w(
                        TAG,
                        "Keyguard wake signal hook installed method=${method.name} " +
                            "params=${method.parameterCount} loader=${loaderTag(classLoader)}"
                    )
                }.onFailure {
                    HookLogger.w(TAG, "Keyguard wake signal hook failed", it)
                }
                return
            }
        }
        // Fallback for builds where the observer lives on KeyguardViewMediator itself.
        val mediator = runCatching {
            Class.forName(KEYGUARD_VIEW_MEDIATOR_CLASS, false, classLoader)
        }.getOrNull() ?: return
        for (method in mediator.declaredMethods) {
            if (method.name != "onStartedWakingUp") continue
            runCatching {
                HookRegistry.hook(module, FEATURE_ID, method, WakeSignalHooker)
            }.onSuccess {
                HookLogger.w(
                    TAG,
                    "Keyguard mediator wake hook installed params=${method.parameterCount} " +
                        "loader=${loaderTag(classLoader)}"
                )
            }.onFailure {
                HookLogger.w(TAG, "Keyguard mediator wake hook failed", it)
            }
            return
        }
    }

    /**
     * Hook the sleep edge so the source active line can be lifted into the high-layer overlay
     * while the native black mask is still fading in over the lock screen. Without this the
     * line only entered the overlay after the display reached AOD, leaving a visible gap where
     * the mask covered the lock-screen lyric.
     */
    private fun installSleepSignalHook(module: XposedModule, classLoader: ClassLoader) {
        var installed = 0
        for (className in listOf(
            WAKE_OBSERVER_CLASS,
            KEYGUARD_SERVICE_WAKE_CLASS,
            KEYGUARD_VIEW_MEDIATOR_CLASS
        )) {
            val clazz = runCatching { Class.forName(className, false, classLoader) }.getOrNull()
                ?: continue
            for (method in clazz.declaredMethods) {
                if (method.name != "onStartedGoingToSleep") continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, SleepSignalHooker)
                }.onSuccess {
                    installed++
                    HookLogger.w(
                        TAG,
                        "Keyguard sleep signal hook installed class=$className " +
                            "params=${method.parameterCount} loader=${loaderTag(classLoader)}"
                    )
                }.onFailure {
                    HookLogger.w(TAG, "Keyguard sleep signal hook failed class=$className", it)
                }
            }
        }
        if (installed == 0) {
            HookLogger.w(TAG, "Keyguard sleep signal hook unresolved")
        }
    }

    private fun hasTargetClass(classLoader: ClassLoader): Boolean =
        runCatching { Class.forName(CONTROLLER_CLASS, false, classLoader) }.isSuccess ||
            runCatching { Class.forName(ANIMATION_HELPER_CLASS, false, classLoader) }.isSuccess ||
            runCatching { Class.forName(CLOCK_BASE_ANIMATION_CLASS, false, classLoader) }.isSuccess

    private object WakeSignalHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            HookLogger.w(
                TAG,
                "Keyguard wake signal onStartedWakingUp args=${chain.args.size}"
            )
            LinkageTransitionCoordinator.onWakeSignal()
            return chain.proceed()
        }
    }

    private object SleepSignalHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            HookLogger.w(
                TAG,
                "Keyguard sleep signal onStartedGoingToSleep args=${chain.args.size}"
            )
            LinkageTransitionCoordinator.onSleepSignal()
            return chain.proceed()
        }
    }

    private object ClockBaseHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val toAod = chain.args.getOrNull(0) as? Boolean
            val fromKeyguard = chain.args.getOrNull(2) as? Boolean
            val needAnim = chain.args.getOrNull(3) as? Boolean
            if (toAod != null && fromKeyguard == true && needAnim == true) {
                HookLogger.w(
                    TAG,
                    "ClockBase linkage invoked toAod=$toAod args=${chain.args.size}"
                )
                dispatchDirection(!toAod)
            }
            return chain.proceed()
        }
    }

    private object PrimaryHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val toLockscreen = chain.args.getOrNull(1) as? Boolean
            HookLogger.w(
                TAG,
                "Primary linkage invoked args=${chain.args.size} toLockscreen=$toLockscreen"
            )
            dispatchDirection(toLockscreen)
            return chain.proceed()
        }
    }

    private object FallbackHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val toAod = chain.args.firstOrNull() as? Boolean
            val toLockscreen = toAod?.not()
            HookLogger.w(
                TAG,
                "Fallback linkage invoked args=${chain.args.size} toAod=$toAod " +
                    "toLockscreen=$toLockscreen"
            )
            dispatchDirection(toLockscreen)
            return chain.proceed()
        }
    }

    /**
     * Called from [SystemUiClockMorphHook] too: both hooks target `AnimationHelper.doAnimationToAod`,
     * and the second module hook on the same method replaces the first callback on some builds, so
     * the surviving clock-morph hook forwards the direction through the same debouncer.
     */
    fun onAnimationHelperCall(toAod: Boolean) {
        dispatchDirection(!toAod)
    }

    private fun dispatchDirection(toLockscreen: Boolean?) {
        if (toLockscreen != null &&
            directionDebouncer.accept(toLockscreen, SystemClock.elapsedRealtime())
        ) {
            LinkageTransitionCoordinator.onLinkage(toLockscreen)
        }
    }

    /**
     * Ordered exact candidates for the fallback arm, each verified on a known build: HyperOS 4 /
     * Android 17 declares the five-argument form, earlier builds the three-argument form. Argument 0
     * is `toAod` in both, which is what [FallbackHooker] reads.
     */
    private val DO_ANIMATION_TO_AOD_CANDIDATES = listOf(
        SymbolRequest.method(
            ANIMATION_HELPER_CLASS, "doAnimationToAod",
            "boolean", "boolean", "boolean", "boolean", ANIMATION_TRACKER_CLASS
        ),
        SymbolRequest.method(
            ANIMATION_HELPER_CLASS, "doAnimationToAod",
            "boolean", "boolean", "boolean"
        )
    )
    private const val CONTROLLER_CLASS = "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val ANIMATION_HELPER_CLASS = "com.android.keyguard.clock.animation.AnimationHelper"
    private const val CLOCK_BASE_ANIMATION_CLASS =
        "com.android.keyguard.clock.animation.ClockBaseAnimation"
    private const val ANIMATION_TRACKER_CLASS = "com.android.keyguard.clock.animation.AnimationTracker"
    private const val KEYGUARD_VIEW_MEDIATOR_CLASS =
        "com.android.systemui.keyguard.KeyguardViewMediator"
    private const val WAKE_OBSERVER_CLASS =
        "com.android.keyguard.panel.KeyguardPanelViewController\$wakeObserver\$1"
    private const val KEYGUARD_SERVICE_WAKE_CLASS =
        "com.android.systemui.keyguard.KeyguardService\$2"
    private const val TAG = "LinkageTransitionHook"
}
