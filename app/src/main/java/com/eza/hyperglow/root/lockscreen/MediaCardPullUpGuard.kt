package com.eza.hyperglow.root.lockscreen

import android.app.KeyguardManager
import android.content.Context
import android.view.MotionEvent
import android.view.View
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.HookRegistry
import com.eza.hyperglow.root.symbols.SymbolResolver
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.util.Collections
import java.util.WeakHashMap

/**
 * 锁屏上拉拦截:内嵌媒体卡(歌词/纯音乐占位/压暗层)所在卡片区域内起手的拖动不再交给
 * [NSS_CLASS] 滚动,避免「在媒体卡上一拉就把隐藏的通知卡带出来」。
 *
 * - 只在锁屏锁定态且拖动 DOWN 落在内嵌媒体卡可见区域时生效;
 * - 拦截阶段返回 false(不让通知栈接管后续 MOVE,子视图按钮点击照常);
 * - 触摸处理阶段吞掉事件返回 true(手势不滚动、也不漏给父级变成解锁上滑);
 * - 卡片之外的区域(通知列表/底部「N条通知」汇总)仍走系统原厂上拉逻辑。
 */
internal object MediaCardPullUpGuard {
    private const val TAG = "MediaCardPullUp"
    private const val FEATURE_ID = "media-card-pull-up"
    private const val NSS_CLASS =
        "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout"

    private val blocked = Collections.synchronizedMap(WeakHashMap<View, Boolean>())
    private val hookedLoaders = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    )
    private var loggedBlockAt = 0L

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (!hookedLoaders.add(classLoader)) return
        val nssClass = SymbolResolver.resolveClass(classLoader, FEATURE_ID, NSS_CLASS)
        if (nssClass == null) {
            HookLogger.w(TAG, "pull-up guard seam unresolved: NSS class missing")
            return
        }
        var hooked = 0
        for (method in nssClass.declaredMethods) {
            if (method.parameterTypes.size != 1 || method.parameterTypes[0] != MotionEvent::class.java) continue
            when (method.name) {
                "onInterceptTouchEvent" -> hook(module, method, InterceptHooker).also { hooked++ }
                "onTouchEvent" -> hook(module, method, TouchHooker).also { hooked++ }
            }
        }
        if (hooked >= 2) {
            HookLogger.i(TAG, "pull-up guard installed on $NSS_CLASS loader=${classLoader.javaClass.name}")
        } else {
            HookLogger.w(TAG, "pull-up guard partial hooks=$hooked")
        }
    }

    private fun hook(module: XposedModule, method: java.lang.reflect.Method, hooker: Hooker) {
        runCatching { HookRegistry.hook(module, FEATURE_ID, method, hooker) }
            .onFailure { HookLogger.w(TAG, "hook ${method.name} failed", it) }
    }

    /** DOWN 是否要拦住:锁屏锁定态 + 落点在内嵌媒体卡可见区域。 */
    private fun shouldBlock(nss: View, event: MotionEvent): Boolean {
        val x = event.rawX
        val y = event.rawY
        if (!MediaCardLyricEmbedController.isTouchOnEmbeddedCard(x, y)) return false
        val km = nss.context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            ?: return false
        val locked = runCatching { km.isKeyguardLocked }.getOrDefault(false)
        if (!locked) return false
        val now = System.currentTimeMillis()
        if (now - loggedBlockAt > 1000L) {
            loggedBlockAt = now
            HookLogger.i(TAG, "blocked pull-up from embedded media card at $x,$y")
        }
        return true
    }

    /**
     * 拦截阶段:被拦截的手势一律返回 false,不让通知栈的 TouchHandler/onInterceptTouchEventScroll
     * 接管拖动;子视图(播放按钮、标题点击)照常收到事件。
     */
    private object InterceptHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val nss = chain.thisObject as? View ?: return chain.proceed()
            val event = chain.args.firstOrNull() as? MotionEvent ?: return chain.proceed()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val block = shouldBlock(nss, event)
                    blocked[nss] = block
                    if (block) return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasBlocked = blocked.remove(nss) == true
                    if (wasBlocked) return false
                }
                else -> if (blocked[nss] == true) return false
            }
            return chain.proceed()
        }
    }

    /**
     * 触摸处理阶段:被拦截的手势直接吞掉(返回 true)不滚动通知栈;不调用原逻辑避免
     * onScrollTouch 里再做滚动/展开。手势结束(UP/CANCEL)后清掉标记。
     */
    private object TouchHooker : Hooker {
        override fun intercept(chain: Chain): Any? {
            val nss = chain.thisObject as? View ?: return chain.proceed()
            val event = chain.args.firstOrNull() as? MotionEvent ?: return chain.proceed()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (blocked[nss] != true) blocked[nss] = shouldBlock(nss, event)
                    if (blocked[nss] == true) return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasBlocked = blocked.remove(nss) == true
                    if (wasBlocked) return true
                }
                else -> if (blocked[nss] == true) return true
            }
            return chain.proceed()
        }
    }
}
