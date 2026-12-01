package com.eza.hyperglow.hmc

import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference

/**
 * Whether the notification centre is actually pulled down.
 *
 * The keyguard controller this module sees (`KeyguardPanelViewController`) is not the shade's
 * controller; its own expansion never changes. The shade's `NotificationPanelViewController`
 * answers `isPanelExpanded`, and the pill is a child of its window, so the controller is reached
 * through that window's `NotificationPanelView` (`mTouchHandler` is an inner class, `this$0` the
 * controller). Captured once from `setOnTouchListener`, with a tree lookup as the fallback for a
 * panel inflated before this generation's hooks landed.
 */
internal object HmcPanelState {
    private const val TAG = "MCShade"

    @Volatile private var controller: WeakReference<Any>? = null
    @Volatile private var settled = false
    @Volatile private var pendingRaw: Boolean? = null
    @Volatile private var pendingGeneration = 0
    @Volatile private var lastProbe = ""
    private var isPanelExpanded: java.lang.reflect.Method? = null
    private var isShadeFullyExpanded: java.lang.reflect.Method? = null

    fun install(classLoader: ClassLoader) {
        runCatching {
            val cls = HmcXp.findClass(
                "com.android.systemui.shade.NotificationPanelView", classLoader)
            HmcXp.hookAll("sysui.shade.panel_controller", cls, "setOnTouchListener") { chain ->
                val result = chain.proceed()
                (chain.args.firstOrNull())?.let { handler ->
                    capture(HmcXp.getObjectField(handler, "this\$0"), "setOnTouchListener")
                }
                result
            }
        }.onFailure { HmcXp.w("$TAG: panel controller hook unavailable: $it") }
        runCatching {
            val cls = HmcXp.findClass(
                "com.android.systemui.shade.NotificationPanelViewController", classLoader)
            HmcXp.hookAll("sysui.shade.panel_fraction", cls, "setExpandedFraction") { chain ->
                val result = chain.proceed()
                expanded()
                result
            }
            // The bar state flips when the centre opens, sometimes without another fraction
            // call; the panel's own state callback is the push for that edge.
            HmcXp.hookAll("sysui.shade.panel_state", cls, "onPanelStateChanged\$1") { chain ->
                val result = chain.proceed()
                expanded()
                result
            }
        }.onFailure { HmcXp.w("$TAG: panel fraction hook unavailable: $it") }
    }

    private fun capture(candidate: Any?, why: String) {
        if (candidate == null) return
        val current = controller?.get()
        if (current === candidate) return
        controller = WeakReference(candidate)
        HmcXp.log("$TAG: panel controller ${candidate.javaClass.name} via $why")
    }

    /** The live controller, through the pill's own window tree if the hook has not seen it. */
    private fun controller(): Any? {
        controller?.get()?.let { return it }
        val root = MiniPlayerRuntime.currentRootView() ?: return null
        val panel = findPanelView(root) ?: return null
        val handler = HmcXp.getObjectField(panel, "mTouchHandler")
        val outer = HmcXp.getObjectField(handler, "this\$0")
        capture(outer, "view tree")
        return outer
    }

    private fun findPanelView(view: View?): View? {
        if (view == null) return null
        if (view.javaClass.name == "com.android.systemui.shade.NotificationPanelView") return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findPanelView(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    fun expanded(): Boolean {
        val current = controller() ?: return settled
        val fraction = (HmcXp.getObjectField(current, "mExpandedFraction") as? Number)?.toFloat()
        val barState = (HmcXp.getObjectField(current, "mBarState") as? Number)?.toInt()
        val panel = callFlag(current, "isPanelExpanded") { isPanelExpanded = it }
        val fully = callFlag(current, "isShadeFullyExpanded") { isShadeFullyExpanded = it }
        val probe = "fraction=$fraction panel=$panel fully=$fully bar=$barState"
        if (probe != lastProbe) {
            lastProbe = probe
            HmcXp.log("$TAG: probe $probe")
        }
        // The panel is "expanded" on the lock screen itself (it *is* the lock screen): both
        // isPanelExpanded and the fraction are true there. The bar state is the separator:
        // KEYGUARD (1) is the lock screen at rest; SHADE_LOCKED (2) the centre over it; SHADE
        // (0) the centre on the home screen. The wakepath passes through 0/2 for a frame, so
        // the edge must hold for a moment before the pill goes: a debounce, or every wake hid
        // the capsule.
        val raw = when {
            barState != null -> barState != 1
            else -> fully == true
        }
        if (raw == settled) {
            pendingRaw = null
            return settled
        }
        if (pendingRaw != raw) {
            pendingRaw = raw
            val generation = ++pendingGeneration
            HmcGen.postDelayed({
                if (generation == pendingGeneration && pendingRaw == raw && settled != raw) {
                    pendingRaw = null
                    settled = raw
                    HmcXp.log("$TAG: panelExpanded=$raw (settled)")
                    MiniPlayerRuntime.refresh()
                }
            }, PANEL_SETTLE_MS)
        }
        return settled
    }

    private const val PANEL_SETTLE_MS = 320L

    private fun callFlag(
        owner: Any,
        name: String,
        keep: (java.lang.reflect.Method) -> Unit,
    ): Boolean? {
        val method = runCatching {
            owner.javaClass.getDeclaredMethod(name).apply { isAccessible = true }
        }.getOrNull() ?: return null
        keep(method)
        return runCatching { method.invoke(owner) as? Boolean }.getOrNull()
    }
}
