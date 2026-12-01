package com.eza.hyperglow.root.lockscreen

import android.view.View
import android.view.ViewGroup
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * HMC's `NumState.goTo`: the keyguard stack's folded "N 个通知" state is a scroll position, so
 * leaving it for the list is scrolling the stack there. Copying that is what makes a pulled-up
 * notification island show the OEM rows - merely setting their visibility leaves them clipped
 * at the folded position (2026-11-25).
 *
 * Symbols (HyperOS 4, as HMC's NumState uses them):
 *   NotificationStackScrollLayout.mController -> mNsslControllerInjector ->
 *   numStateTouchHelper.notifContainerViewModel.get()
 *   model.getOnUpdateChildSampleStackInfo(), notifStackStateToEvent, getKeyguardStackStatusInfo,
 *   switchStackStatus, positionWithoutMinScrollRange
 *   model.notifContainerRefactor.get().getOverScroller, stack.setOwnScrollY
 */
internal object StackFold {

    private const val TAG = "StackFold"
    private const val FEATURE_ID = "lockscreen-stack-fold"
    private const val NUMBER = "NUMBER"
    private const val LIST = "LIST"
    private const val STACK = "STACK"

    /** The stably-settled default state, in memory only; never written to Settings.System. */
    @Volatile
    private var folding = false

    /** Whether [forcedDefault] holds the OEM's default-state flow; restore only then. */
    @Volatile
    private var forcedDefault = false

    @Volatile
    private var module: XposedModule? = null

    private var modelRef: WeakReference<Any>? = null
    private var modelStackRef: WeakReference<ViewGroup>? = null
    private val handsUpHooked = Collections.synchronizedSet(mutableSetOf<String>())

    // Keyed by (class, field name): a class-only key answered every later lookup with the
    // first field ever read (settingsRepository where notifContainerRefactor was asked for),
    // so goTo() never found getOverScroller and the pile never folded (2026-11-29).
    private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Field?>()
    private val methodCache = ConcurrentHashMap<Class<*>, List<Method>>()

    fun bindModule(module: XposedModule) {
        this.module = module
    }

    fun foldToNumber(stack: ViewGroup?): Boolean = goTo(stack, NUMBER)


    /** The list has its own scroll to go to; false when it would land on the number state. */
    fun canOpenList(stack: ViewGroup?): Boolean {
        stack ?: return false
        val model = model(stack) ?: return false
        val listY = scrollFor(model, LIST) ?: return false
        val numberY = scrollFor(model, NUMBER) ?: return true
        return listY != numberY
    }

    fun openList(stack: ViewGroup?): Boolean = goTo(stack, LIST)

    // ---------------------------------------------------------------- the stack's own state
    //
    // HyperMusicCover's NumState.folding (ref NumState.kt): the keyguard stack's resting state
    // is MiuiKeyguardNotificationSettingsRepository.defaultState, and the state is where the
    // stack is scrolled to. Holding the default at NUMBER in memory - the setting itself is
    // never written - makes SystemUI fold the ordinary rows itself: they stop taking layout
    // room (focusNotifsHeight drops to the folded pile), the NumberStateStrategy then puts the
    // media card at the bottom (HMC measures 1700..2257 on this screen) and every wake finds
    // the island instead of the rows. Alpha-hiding the rows while the stack still laid them out
    // was the "card sits at the top / jumps to the top" behaviour (2026-11-29).

    /** The stack's current folded/open state (NUMBER/STACK/LIST), null when unread. */
    fun stateOf(stack: ViewGroup?): String? {
        val model = stack?.let { model(it) } ?: return null
        return (stateValue(model, "getCurrentsStackState") as? Enum<*>)?.name
    }

    /** The stack is moving between states on its own; never fold under it. */
    fun busy(stack: ViewGroup?): Boolean {
        val model = stack?.let { model(it) } ?: return true
        return runCatching {
            val animating = stateValue(model, "isNumStateAnimating") == true
            val dragged = runCatching {
                val holder = field(model, "isBeingDraggedOrAnimating") ?: return@runCatching false
                val flow = field(holder, "flow") ?: holder
                call(flow, "getValue") == true
            }.getOrDefault(false)
            animating || dragged
        }.getOrDefault(true)
    }

    /**
     * Hold the OEM default state at [name] in memory while the island stands for the rows.
     * [name] null gives the setting's own value back. Returns whether the flow was written.
     */
    fun setDefaultState(name: String?, stack: ViewGroup?): Boolean {
        val model = stack?.let { model(it) } ?: return false
        val flow = defaultFlow(model) ?: return false
        installHandsUpHook(model)
        if (name == null) {
            if (!forcedDefault) return true
            forcedDefault = false
            val context = stack.context
            val setting = runCatching {
                android.provider.Settings.System.getInt(
                    context.contentResolver, "default_keyguard_notif_state", 2
                )
            }.getOrDefault(2)
            val restore = when (setting) {
                3 -> NUMBER
                1 -> LIST
                else -> STACK
            }
            val ok = writeDefault(flow, model, restore, "restore")
            HookLogger.w(TAG, "default restored to setting's $restore ok=$ok")
            return ok
        }
        val ok = writeDefault(flow, model, name, "default")
        if (ok) forcedDefault = true
        return ok
    }

    /** Keep a hands-up settle from landing in the pile (STACK) while the island is folding. */
    private fun installHandsUpHook(model: Any) {
        val module = module ?: return
        val method = model.javaClass.methods.firstOrNull {
            it.name == "switchStackStatus" && it.parameterCount == 1 &&
                it.returnType == Float::class.javaPrimitiveType
        } ?: return
        val key = method.declaringClass.name + "#switchStackStatus"
        if (!handsUpHooked.add(key)) return
        runCatching {
            HookRegistry.hook(module, FEATURE_ID, method, HandsUpHooker)
            HookLogger.w(TAG, "hands-up hook installed on ${method.declaringClass.name}")
        }.onFailure { HookLogger.w(TAG, "hands-up hook failed", it) }
    }

    private fun defaultFlow(model: Any): Any? {
        val repo = field(model, "settingsRepository") ?: return null
        val state = field(repo, "defaultState") ?: return null
        // ReadonlyStateFlow: the mutable state behind it is $$delegate_0 (HMC's path).
        return field(state, "\$\$delegate_0") ?: state
    }

    private fun writeDefault(flow: Any, model: Any, name: String, why: String): Boolean {
        val current = (stateValue(flow, "getValue") as? Enum<*>)?.name
        if (current == name) return true
        val now = stateValue(model, "getCurrentsStackState") as? Enum<*> ?: return false
        val target = runCatching {
            java.lang.Enum.valueOf(now.javaClass as Class<out Enum<*>>, name)
        }.getOrNull() ?: return false
        // setValue is a Kotlin property setter: void, so Method.invoke returns null on
        // success. Success is "found and did not throw", not "returned non-null" (2026-11-29).
        val setter = flow.javaClass.methods.firstOrNull {
            it.name == "setValue" && it.parameterCount == 1
        } ?: return false
        return runCatching {
            setter.isAccessible = true
            setter.invoke(flow, target)
            true
        }.getOrElse { error ->
            HookLogger.w(TAG, "$why $name failed", error)
            false
        }.also { ok ->
            if (ok) HookLogger.w(TAG, "default -> $name (in memory, was $current)")
        }
    }

    private object HandsUpHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val result = chain.proceed()
            val target = result as? Float ?: return result
            if (!folding) return result
            val info = chain.args.firstOrNull() ?: return result
            // Only a settle that would go to the pile: the number state is the island's form.
            if ((field(info, "stackShowEvent") as? Enum<*>)?.name != "HANDS_UP") return result
            if (field(info, "isNumberState") == true) return result
            val count = (field(info, "normalNotifCount") as? Number)?.toInt() ?: return result
            if (count <= 0) return result
            val model = chain.thisObject ?: return result
            val factory = field(field(model, "\$\$delegate_0") ?: return result, "strategyFactory")
                ?: return result
            val strategy = call(field(factory, "numberStrategy") ?: return result, "get")
                ?: return result
            return (call(strategy, "calculateTargetYPosition", info) as? Number)?.toFloat()
                ?: result
        }
    }

    /** The controller's folding switch: [on] only while the island stands for the rows. */
    fun setFolding(on: Boolean, stack: ViewGroup?) {
        if (on == folding) return
        folding = on
        HookLogger.w(TAG, "folding=$on state=${stateOf(stack)}")
    }

    private fun goTo(stack: ViewGroup?, state: String): Boolean {
        stack ?: return false
        return runCatching {
            val model = model(stack) ?: return false
            val y = scrollFor(model, state) ?: return false
            // A field on the model holding a Lazy (HMC: Xp.getObjectField(model, ...)).
            val ref = field(model, "notifContainerRefactor")
                ?: return failBool("no notifContainerRefactor on ${model.javaClass.name}")
            val refactor = call(ref, "get") ?: ref
            val scroller = call(refactor, "getOverScroller")
                ?: return failBool("no getOverScroller on ${refactor.javaClass.name}")
            runCatching { call(scroller, "abortAnimation") }
            call(stack, "setOwnScrollY", y)
            HookLogger.w(TAG, "goTo $state y=$y")
            true
        }.getOrElse { error ->
            HookLogger.w(TAG, "goTo $state failed", error)
            false
        }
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
        HookLogger.w(TAG, why)
        return null
    }

    /**
     * The model's state getters return a StateFlow/LiveData; HMC unwraps it with `getValue`
     * before reading the enum. Reading the getter's return value directly found no enum
     * (2026-11-25: "no getCurrentsStackState").
     */
    private fun stateValue(owner: Any, getter: String): Any? =
        call(owner, getter)?.let { call(it, "getValue") ?: it }

    private fun scrollFor(model: Any, state: String): Int? {
        val info = stateValue(model, "getOnUpdateChildSampleStackInfo")
            ?: return failInt("no sample info on ${model.javaClass.name}")
        val now = stateValue(model, "getCurrentsStackState") as? Enum<*>
            ?: return failInt("no getCurrentsStackState on ${model.javaClass.name}")
        return runCatching {
            val target = java.lang.Enum.valueOf(now.javaClass as Class<out Enum<*>>, state)
            val event = call(model, "notifStackStateToEvent", target)
                ?: return failInt("no notifStackStateToEvent on ${model.javaClass.name}")
            val status = call(model, "getKeyguardStackStatusInfo", info, event)
                ?: return failInt("no getKeyguardStackStatusInfo")
            val top = (call(model, "switchStackStatus", status) as? Number)?.toFloat()
                ?: return failInt("no switchStackStatus")
            val focus = (field(info, "focusNotifsHeight") as? Number)?.toFloat()
                ?: return failInt("no focusNotifsHeight on ${info.javaClass.name}")
            val bound = (call(model, "positionWithoutMinScrollRange", focus) as? Number)?.toFloat()
                ?: return failInt("no positionWithoutMinScrollRange")
            (bound - top).toInt()
        }.getOrElse { error ->
            HookLogger.w(TAG, "scrollFor $state failed", error)
            null
        }
    }

    private fun failInt(why: String): Int? {
        HookLogger.w(TAG, why)
        return null
    }

    private fun failBool(why: String): Boolean {
        HookLogger.w(TAG, why)
        return false
    }

    private fun field(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        while (type != null && type != Any::class.java) {
            val found = fieldCache.getOrPut(type to name) {
                runCatching {
                    type.getDeclaredField(name).apply { isAccessible = true }
                }.getOrNull()
            }
            if (found != null) return runCatching { found.get(owner) }.getOrNull()
            type = type.superclass
        }
        return null
    }

    private fun call(owner: Any, name: String, vararg args: Any?): Any? {
        val methods = methodCache.getOrPut(owner.javaClass) { owner.javaClass.methods.toList() }
        val method = methods.firstOrNull {
            it.name == name && it.parameterCount == args.size
        } ?: return null
        runCatching { method.isAccessible = true }
        return runCatching { method.invoke(owner, *args) }.getOrElse { null }
    }
}
