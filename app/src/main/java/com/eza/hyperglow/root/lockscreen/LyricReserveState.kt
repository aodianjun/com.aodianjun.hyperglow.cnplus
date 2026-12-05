package com.eza.hyperglow.root.lockscreen

import android.view.View
import android.view.ViewGroup
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.Collections

/**
 * 锁屏歌词占位状态。控制器只发布“媒体卡之后的子视图需要下移多少像素”;
 * 真正的位移由 [NotificationStackScrollLayout.onLayout] hook 在系统布局完成后做,
 * 不改子视图类型、不写 translationY,避免 MIUI 在下一帧把它重置掉。
 *
 * 这里只做“让位”偏移，不再钉媒体卡的绝对位置：锁屏与通知栏共用这一个栈，任何额外的
 * 绝对位移都会在通知栏打开时把共享布局带歪，或者和 MIUI 自己的 translationY 叠加。
 * 卡片落在哪里由 MIUI 的 keyguard 状态机（NUMBER/STACK/LIST）决定，模块只通过
 * StackFold 去驱动状态，不改坐标。
 */
internal object LyricReserveState {
    private const val TAG = "LyricReserve"
    private const val FEATURE_ID = "lockscreen-lyric-reserve"

    @Volatile
    private var module: XposedModule? = null

    /** 媒体卡相对原厂位置的上移量（下方歌词模式），0 表示不动。 */
    @Volatile
    private var headerOffsetPx = 0

    /** 媒体卡之后的子视图需要下移的量（下方歌词模式）。 */
    @Volatile
    private var childOffsetPx = 0

    private var stackRef: WeakReference<ViewGroup>? = null
    private var headerRef: WeakReference<View>? = null
    private val hookedMethods = Collections.synchronizedSet(mutableSetOf<String>())

    fun bindModule(module: XposedModule) {
        this.module = module
    }

    /**
     * 媒体卡与歌词的占位位移。header 与 header 之后的子视图分开给量：
     * - 上方模式：两者都 0（媒体卡保持原厂位置）；
     * - 下方模式：媒体卡上移让出空间，通知按歌词实际高度单独下移；
     * - 旧布局：两者都 0，直接 clear。
     */
    fun update(
        stack: ViewGroup?,
        header: View?,
        headerOffsetPx: Int,
        childOffsetPx: Int
    ) {
        if (stack == null || header == null || (headerOffsetPx == 0 && childOffsetPx == 0)) {
            clear()
            return
        }
        val changed = this.headerOffsetPx != headerOffsetPx ||
            this.childOffsetPx != childOffsetPx ||
            this.stackRef?.get() !== stack ||
            this.headerRef?.get() !== header
        // 新栈还没有被 apply 过,旧栈的 applied 位移不能带过去测量。
        if (this.stackRef?.get() !== stack) {
            appliedHeaderOffsetPx = 0
            appliedChildOffsetPx = 0
        }
        this.headerOffsetPx = headerOffsetPx
        this.childOffsetPx = childOffsetPx
        this.stackRef = WeakReference(stack)
        this.headerRef = WeakReference(header)
        install(stack.javaClass)
        if (changed) stack.requestLayout()
    }

    fun clear() {
        val stack = stackRef?.get()
        val changed = headerOffsetPx != 0 || childOffsetPx != 0
        headerOffsetPx = 0
        childOffsetPx = 0
        // applied* 不在这里清零:requestLayout 之后、下一轮 onLayout 之前,视图上仍带着
        // 上次的位移。提前清零会让几何测量把「移位后的位置」当原厂位置,媒体卡被误判为
        // 已让出空间,布局在两种状态间每帧来回,卡就闪。onLayout 会真实复位并由
        // LayoutHooker 把 applied* 写成 0;只有栈已脱离时才直接清。
        if (changed && stack != null) stack.requestLayout()
        else if (stack == null) {
            appliedHeaderOffsetPx = 0
            appliedChildOffsetPx = 0
        }
        // 栈还在时保留弱引用:clear() 可能在下一轮 onLayout 前被反复调用,提前丢掉引用
        // 会让后续 clear() 误判为「栈已脱离」而清零 applied,振荡就又回来了。
        if (stack == null) {
            stackRef = null
            headerRef = null
        }
    }

    private fun install(stackClass: Class<*>) {
        val module = module ?: return
        var type: Class<*>? = stackClass
        while (type != null && type != ViewGroup::class.java) {
            for (method in type.declaredMethods) {
                if (method.name != "onLayout" || method.parameterTypes.size != 5) continue
                val key = "${type.name}#onLayout"
                if (!hookedMethods.add(key)) continue
                runCatching {
                    HookRegistry.hook(module, FEATURE_ID, method, LayoutHooker)
                    HookLogger.i(TAG, "onLayout hook installed ${type.name}")
                }.onFailure {
                    HookLogger.w(TAG, "onLayout hook failed ${type.name}", it)
                }
            }
            type = type.superclass
        }
    }

    private fun apply(stack: ViewGroup): Boolean {
        val headerOffset = headerOffsetPx
        val childOffset = childOffsetPx
        if (headerOffset == 0 && childOffset == 0) return true
        val header = headerRef?.get() ?: return false
        if (header.parent !== stack) return false
        val headerIndex = stack.indexOfChild(header)
        if (headerIndex < 0) return false
        if (headerOffset != 0) header.offsetTopAndBottom(headerOffset)
        for (index in headerIndex + 1 until stack.childCount) {
            val child = stack.getChildAt(index)
            if (child.visibility == View.GONE) continue
            if (childOffset != 0) child.offsetTopAndBottom(childOffset)
        }
        return true
    }

    /**
     * 实际已经落在媒体卡上的位移。读取锁屏几何时必须扣掉它，否则把「上次偏移后的位置」
     * 当成原厂位置会在下一帧重复叠加。onLayout 期间先清零(子视图会被重新摆回原厂位置),
     * apply 成功后再写成当前值。
     */
    @Volatile
    private var appliedHeaderOffsetPx = 0

    /** 已落在媒体卡之后子视图上的位移;通知几何测量同样要扣掉。 */
    @Volatile
    private var appliedChildOffsetPx = 0

    fun currentHeaderOffsetPx(): Int = appliedHeaderOffsetPx

    fun currentChildOffsetPx(): Int = appliedChildOffsetPx

    private object LayoutHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            appliedHeaderOffsetPx = 0
            appliedChildOffsetPx = 0
            val result = chain.proceed()
            val stack = chain.thisObject as? ViewGroup
            if (stack != null) {
                val applied = apply(stack)
                appliedHeaderOffsetPx = if (applied) headerOffsetPx else 0
                appliedChildOffsetPx = if (applied) childOffsetPx else 0
            }
            return result
        }
    }
}
