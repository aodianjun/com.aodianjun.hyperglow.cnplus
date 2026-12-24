package com.eza.hyperglow.root.lockscreen

import android.view.ViewGroup
import com.eza.hyperglow.root.HookLogger
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Read-only view of the keyguard stack's folded state (NUMBER / STACK / LIST). The lyric block
 * asks it whether the notification list is out, and the island's stack gesture whether the list
 * is closed; that is all this side does with the stack.
 *
 * Nothing here writes it. Whether the rows are folded, and what stands for them when they are,
 * is the HyperMusicCover runtime's alone (LockIslands with NumState): it folds the stack only
 * while its own island shows the rows. The copy of that folding that used to live on this side
 * folded the rows whenever the capsule switch was on and a track was there, then hid the OEM's
 * count line - with nothing standing for the rows in the runtime's default mode.
 *
 * Symbols (HyperOS 4, as HMC's NumState uses them):
 *   NotificationStackScrollLayout.mController -> mNsslControllerInjector ->
 *   numStateTouchHelper.notifContainerViewModel.get() -> getCurrentsStackState
 */
internal object OemStackState {

    private const val TAG = "OemStackState"

    private var modelRef: WeakReference<Any>? = null
    private var modelStackRef: WeakReference<ViewGroup>? = null
    /** 符号链缺失只记一次：OS3 每帧 layoutCanvas 都会问 current()，不能每帧刷 WARN。 */
    @Volatile
    private var failureLogged = false

    // Keyed by (class, field name): a class-only key answered every later lookup with the
    // first field ever read, so the model was never found (2026-11-29).
    // Optional instead of Field?: ConcurrentHashMap forbids null values, and getOrPut on a
    // missing field used to call putIfAbsent(key, null) -> NPE on every OS3 frame where the
    // HyperOS-4-only symbol chain is absent (issue #276).
    private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Field>>()
    private val methodCache = ConcurrentHashMap<Class<*>, List<Method>>()

    /** The stack's current folded/open state, null when it cannot be read. */
    fun current(stack: ViewGroup?): String? {
        val model = stack?.let { model(it) } ?: return null
        return (stateValue(model, "getCurrentsStackState") as? Enum<*>)?.name
    }

    private fun model(stack: ViewGroup): Any? {
        modelRef?.get()?.let { cached ->
            if (modelStackRef?.get() === stack) return cached
        }
        val controller = field(stack, "mController")
            ?: return fail("no mController on ${stack.javaClass.name}")
        val injector = field(controller, "mNsslControllerInjector")
            ?: return fail("no mNsslControllerInjector on ${controller.javaClass.name}")
        val helper = field(injector, "numStateTouchHelper")
            ?: return fail("no numStateTouchHelper on ${injector.javaClass.name}")
        val ref = field(helper, "notifContainerViewModel")
            ?: return fail("no notifContainerViewModel on ${helper.javaClass.name}")
        val model = call(ref, "get") ?: ref
        if (modelRef?.get() !== model) {
            HookLogger.w(TAG, "model=${model.javaClass.name}")
            modelRef = WeakReference(model)
        }
        modelStackRef = WeakReference(stack)
        return model
    }

    private fun fail(why: String): Any? {
        if (!failureLogged) {
            failureLogged = true
            HookLogger.w(TAG, why)
        }
        return null
    }

    /**
     * The model's state getters return a StateFlow/LiveData; HMC unwraps it with `getValue`
     * before reading the enum. Reading the getter's return value directly found no enum
     * (2026-11-25: "no getCurrentsStackState").
     */
    private fun stateValue(owner: Any, getter: String): Any? =
        call(owner, getter)?.let { call(it, "getValue") ?: it }

    private fun field(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        while (type != null && type != Any::class.java) {
            val current = type
            val found = fieldCache.getOrPut(current to name) {
                Optional.ofNullable(
                    runCatching {
                        current.getDeclaredField(name).apply { isAccessible = true }
                    }.getOrNull()
                )
            }.orElse(null)
            if (found != null) return runCatching { found.get(owner) }.getOrNull()
            type = current.superclass
        }
        return null
    }

    private fun call(owner: Any, name: String, vararg args: Any?): Any? {
        val methods = methodCache.getOrPut(owner.javaClass) { owner.javaClass.methods.toList() }
        val method = methods.firstOrNull {
            it.name == name && it.parameterCount == args.size
        } ?: return null
        runCatching { method.isAccessible = true }
        return runCatching { method.invoke(owner, *args) }.getOrNull()
    }
}
