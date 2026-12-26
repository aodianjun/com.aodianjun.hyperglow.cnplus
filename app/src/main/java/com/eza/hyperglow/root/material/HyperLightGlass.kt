package com.eza.hyperglow.root.material

import android.content.Context
import android.database.ContentObserver
import android.graphics.Outline
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.View
import android.view.ViewOutlineProvider
import com.eza.hyperglow.root.HookLogger
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * HyperLight SFG API (v1): HyperLight 对外提供的跨进程只读柔光玻璃接口。
 *
 * HyperLight (com.kiminonawa.HyperLight) 是独立 LSPosed 模块,通过 hook View.setMiGlass 把系统
 * 视图的 42 槽 MiGlass 参数改写成它的统一柔光预设;同时以 ContentProvider
 * `com.kiminonawa.HyperLight.provider.softglass` 公开当前参数,并附官方客户端
 * `HyperLightSoftGlassClient` 供第三方模块把自己的视图接入同一套材质(HyperIsland 已接入)。
 *
 * 这里按它的协议文档(SFG API v1)自己实现了一份 Kotlin 客户端,没有复制它的源文件:
 * - 只读快照:ContentProvider.call("get_snapshot") + ContentObserver 刷新内存快照,热路径零 IPC;
 * - 参数算法与文档 §4 逐位一致(基参对齐 → 42 槽偏移 → 场景背景亮度 → Tint),纯函数可测;
 * - 下发前给 View 打 `0x484C5347` 标记(HyperLight 的 hook 见到标记会早退,不再二次改写),
 *   再按文档 §4 第 4 步的完整前置序列调用 HyperOS View 扩展方法(反射,缺方法时静默降级);
 * - 任何一步不可用(未装 HyperLight、柔光玻璃未开、系统 Bionics 未激活、方法缺失)都返回 false,
 *   调用方保留本地材质回退。
 */
internal const val HYPERLIGHT_GLASS_PARAMS = 42
internal const val HYPERLIGHT_DEFAULT_SLOT_MASK = 0x0000001FFFFFC4FFL
internal const val HYPERLIGHT_VIEW_TAG = 0x484C5347 // ASCII "HLSG"
internal const val HYPERLIGHT_API_VERSION = 1

internal enum class HyperLightScene {
    DEFAULT, NOTIFICATION, LOCKSCREEN, AOD, PIN_KEY, HEADS_UP, VOLUME, APP_VAULT, SIDEBAR,
    SIDEBAR_VIDEO, SIDEBAR_GAME, RAW_GLOBAL
}

internal enum class HyperLightTint { NONE, NOTIFICATION, CONTROL_CENTER_OFF }

internal data class HyperLightTintSpec(
    val enabled: Boolean = false,
    val color: Int = 0xFFFFFFFF.toInt(),
    val strength: Float = 0f,
) {
    val active: Boolean get() = enabled && strength > 0f
}

internal data class HyperLightSnapshot(
    val available: Boolean = false,
    val apiVersion: Int = 1,
    val revision: Long = 0L,
    val hlVersionCode: Int = 0,
    val softGlassEnabled: Boolean = false,
    val liquidGlassEnabled: Boolean = false,
    val forceUnderTheme: Boolean = false,
    val unifyEnabled: Boolean = false,
    val currentPresetId: String = "",
    val materialActive: Boolean = false,
    val slotMask: Long = HYPERLIGHT_DEFAULT_SLOT_MASK,
    val slotOffsets: FloatArray = FloatArray(HYPERLIGHT_GLASS_PARAMS),
    val unifiedBaseParams: FloatArray = hyperLightDefaultBase(),
    val glassBlurPercent: Int = 100,
    val backgroundBlurPercent: Int = 100,
    val shadeBlendBionicsColor: Int = 0xFF0D8000.toInt(),
    val bgBrightnessDefault: Float = 0f,
    val bgBrightnessLockscreen: Float = 0f,
    val bgBrightnessAod: Float = 0f,
    val bgBrightnessPinKey: Float = 0f,
    val bgBrightnessHeadsUp: Float = 0f,
    val bgBrightnessVolume: Float = 0f,
    val bgBrightnessAppVault: Float = 0f,
    val bgBrightnessSidebar: Float = 0f,
    val bgBrightnessSidebarVideo: Float = 0f,
    val bgBrightnessSidebarGame: Float = -0.5f,
    val sceneAutoEnabled: Boolean = false,
    val sceneAutoDarken: Float = 0.3f,
    val offsetLockscreen: Float = 0.48f,
    val offsetHeadsUp: Float = 0.2f,
    val offsetVolume: Float = 0.3f,
    val offsetSidePanel: Float = 0.6f,
    val offsetPinKeyFallback: Float = 1.0f,
    val notificationTint: HyperLightTintSpec = HyperLightTintSpec(),
    val controlCenterOffTint: HyperLightTintSpec = HyperLightTintSpec(),
)

/**
 * 只有 API 版本与我们实现的 v1 一致才接管:版本不认识时宁可退回本地材质,
 * 也不拿可能改过语义的字段去猜参数。
 */
internal fun hyperLightSnapshotSupported(s: HyperLightSnapshot): Boolean =
    s.available && s.apiVersion == HYPERLIGHT_API_VERSION && s.softGlassEnabled

/**
 * 总闸:用户在 App 里打开「材质跟随 HyperLight」(默认关闭)且 HyperLight 侧条件满足时才接管;
 * 任一不满足都回退本地材质。开关随 [com.eza.hyperglow.customization.CompiledCustomization] 下发。
 */
internal fun hyperLightGateReady(syncEnabled: Boolean, s: HyperLightSnapshot): Boolean =
    syncEnabled && hyperLightSnapshotSupported(s)

/** 42 槽统一基参的兜底值(与 HyperLight 客户端里 defaultUnifiedBase 一致)。 */
internal fun hyperLightDefaultBase(): FloatArray = floatArrayOf(
    0.67f, 0.16f, 0.09f, 0.0f, 0.24f, 1.4f, -0.02f, 0.30f, 0.6f, 1.0f,
    0.03f, 1.0f, 1.0f, 1.0f, 0.10f, 0.2f, 0.3f, 1.0f, 1.0f, 72.0f,
    3.8f, 80.0f, 800.0f, 1.2f, 1.0f, -0.4f, 0.6f, -0.8f, 1.4f, 0.7f,
    0.8f, 1.15f, 4.0f, 2.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f,
    0.0f, 0.0f,
)

internal fun hyperLightApplyParam(original: Float, slider: Float): Float =
    if (original == 0f) slider else original * (1f + slider / 10f)

internal fun hyperLightMix(from: Float, to: Float, amount: Float): Float =
    from + (to - from) * amount

internal fun hyperLightScaleGlassBlur(radius: Int, percent: Int): Int =
    if (percent == 0) 0 else max(1, (radius * percent / 100f).roundToInt())

internal fun hyperLightScaleBackgroundBlur(radius: Int, percent: Int): Int =
    (radius * (percent / 100f)).toInt()

/**
 * SFG API 文档 §4 的四步算法:基参对齐 → 42 槽偏移 → 场景背景亮度 → Tint。
 * 传 `followUnifyBase = true` 时,只要 HyperLight 开了「统一全局柔光玻璃」就用它的统一基参。
 */
internal fun hyperLightTuneParams(
    snapshot: HyperLightSnapshot,
    original: FloatArray?,
    scene: HyperLightScene,
    tint: HyperLightTint,
    dozeAmount: Float,
    isLightBackground: Boolean,
    followUnifyBase: Boolean = true,
    out: FloatArray = FloatArray(HYPERLIGHT_GLASS_PARAMS),
): FloatArray {
    val base = if (original == null || original.size < HYPERLIGHT_GLASS_PARAMS ||
        (followUnifyBase && snapshot.unifyEnabled)
    ) snapshot.unifiedBaseParams else original
    System.arraycopy(base, 0, out, 0, HYPERLIGHT_GLASS_PARAMS)
    if (!snapshot.available) return out

    if (snapshot.materialActive) {
        val mask = snapshot.slotMask
        val offsets = snapshot.slotOffsets
        for (i in 0 until HYPERLIGHT_GLASS_PARAMS) {
            if (((mask ushr i) and 1L) != 0L) out[i] = hyperLightApplyParam(base[i], offsets[i])
        }
    }
    hyperLightApplySceneBrightness(out, base, snapshot, scene, dozeAmount.coerceIn(0f, 1f), isLightBackground)
    hyperLightApplyTint(out, snapshot, tint)
    return out
}

private fun hyperLightApplySceneBrightness(
    out: FloatArray,
    base: FloatArray,
    s: HyperLightSnapshot,
    scene: HyperLightScene,
    dozeAmount: Float,
    isLightBackground: Boolean,
) {
    when (scene) {
        HyperLightScene.RAW_GLOBAL -> Unit
        HyperLightScene.DEFAULT, HyperLightScene.NOTIFICATION -> {
            out[34] = hyperLightApplyParam(base[34], s.bgBrightnessDefault)
            if (s.sceneAutoEnabled && isLightBackground) out[34] -= s.sceneAutoDarken
        }
        HyperLightScene.LOCKSCREEN -> {
            val b = when {
                dozeAmount <= 0f -> s.bgBrightnessLockscreen
                dozeAmount >= 1f -> s.bgBrightnessAod
                else -> hyperLightMix(s.bgBrightnessLockscreen, s.bgBrightnessAod, dozeAmount)
            }
            out[34] = b + if (s.unifyEnabled) s.offsetLockscreen else 0f
        }
        HyperLightScene.AOD -> {
            out[34] = s.bgBrightnessAod + if (s.unifyEnabled) s.offsetLockscreen else 0f
        }
        HyperLightScene.PIN_KEY -> {
            out[34] = if (s.bgBrightnessPinKey == 0f) {
                out[34] + s.offsetPinKeyFallback
            } else {
                s.bgBrightnessPinKey + if (s.unifyEnabled) s.offsetLockscreen else 0f
            }
        }
        HyperLightScene.HEADS_UP -> out[34] = s.bgBrightnessHeadsUp + s.offsetHeadsUp
        HyperLightScene.VOLUME -> {
            out[34] = s.bgBrightnessVolume + s.offsetVolume
            if (s.sceneAutoEnabled && isLightBackground) out[34] -= s.sceneAutoDarken
        }
        HyperLightScene.APP_VAULT -> {
            out[34] = s.bgBrightnessAppVault + if (s.unifyEnabled) s.offsetSidePanel else 0f
        }
        HyperLightScene.SIDEBAR -> {
            out[34] = s.bgBrightnessSidebar + if (s.unifyEnabled) s.offsetSidePanel else 0f
        }
        HyperLightScene.SIDEBAR_VIDEO -> {
            out[34] = s.bgBrightnessSidebarVideo + if (s.unifyEnabled) s.offsetSidePanel else 0f
        }
        HyperLightScene.SIDEBAR_GAME -> {
            out[34] = s.bgBrightnessSidebarGame + if (s.unifyEnabled) s.offsetSidePanel else 0f
        }
    }
}

private fun hyperLightApplyTint(out: FloatArray, s: HyperLightSnapshot, tint: HyperLightTint) {
    val spec = when (tint) {
        HyperLightTint.NOTIFICATION -> s.notificationTint
        HyperLightTint.CONTROL_CENTER_OFF -> s.controlCenterOffTint
        HyperLightTint.NONE -> return
    }
    if (!spec.active) return
    val k = spec.strength
    out[11] = hyperLightMix(out[11], ((spec.color ushr 16) and 0xFF) / 255f, k)
    out[12] = hyperLightMix(out[12], ((spec.color ushr 8) and 0xFF) / 255f, k)
    out[13] = hyperLightMix(out[13], (spec.color and 0xFF) / 255f, k)
    out[16] = hyperLightMix(out[16], 1f, k)
    out[15] = hyperLightMix(out[15], 0f, k)
}

/** 解析 `get_snapshot` 返回的 Bundle;字段名与默认值按 SFG API 文档 §3.3。 */
internal fun hyperLightSnapshotFromBundle(b: Bundle?): HyperLightSnapshot {
    if (b == null) return HyperLightSnapshot()
    val offsets = b.getFloatArray("slot_offsets")
        ?.takeIf { it.size >= HYPERLIGHT_GLASS_PARAMS } ?: FloatArray(HYPERLIGHT_GLASS_PARAMS)
    val base = b.getFloatArray("unified_base_params")
        ?.takeIf { it.size >= HYPERLIGHT_GLASS_PARAMS } ?: hyperLightDefaultBase()
    val scene = b.getBundle("scene_brightness") ?: Bundle.EMPTY
    fun tintOf(key: String): HyperLightTintSpec {
        val t = b.getBundle(key) ?: return HyperLightTintSpec()
        return HyperLightTintSpec(
            enabled = t.getBoolean("enabled", false),
            color = t.getInt("color", 0xFFFFFFFF.toInt()),
            strength = t.getFloat("strength", 0f),
        )
    }
    return HyperLightSnapshot(
        available = true,
        apiVersion = b.getInt("api_version", 1),
        revision = b.getLong("revision", 0L),
        hlVersionCode = b.getInt("hl_version_code", 0),
        softGlassEnabled = b.getBoolean("soft_glass_enabled", false),
        liquidGlassEnabled = b.getBoolean("liquid_glass_enabled", false),
        forceUnderTheme = b.getBoolean("force_under_theme", false),
        unifyEnabled = b.getBoolean("unify_enabled", false),
        currentPresetId = b.getString("current_preset_id", "").orEmpty(),
        materialActive = b.getBoolean("material_active", false),
        slotMask = b.getLong("slot_mask", HYPERLIGHT_DEFAULT_SLOT_MASK),
        slotOffsets = offsets,
        unifiedBaseParams = base,
        glassBlurPercent = b.getInt("glass_blur_percent", 100),
        backgroundBlurPercent = b.getInt("background_blur_percent", 100),
        shadeBlendBionicsColor = b.getInt("shade_blend_bionics_color", 0xFF0D8000.toInt()),
        bgBrightnessDefault = scene.getFloat("default", offsets[34]),
        bgBrightnessLockscreen = scene.getFloat("lockscreen", 0f),
        bgBrightnessAod = scene.getFloat("aod", 0f),
        bgBrightnessPinKey = scene.getFloat("pin_key", 0f),
        bgBrightnessHeadsUp = scene.getFloat("heads_up", 0f),
        bgBrightnessVolume = scene.getFloat("volume", 0f),
        bgBrightnessAppVault = scene.getFloat("app_vault", 0f),
        bgBrightnessSidebar = scene.getFloat("sidebar", 0f),
        bgBrightnessSidebarVideo = scene.getFloat("sidebar_video", 0f),
        bgBrightnessSidebarGame = scene.getFloat("sidebar_game", -0.5f),
        sceneAutoEnabled = scene.getBoolean("auto_enabled", false),
        sceneAutoDarken = scene.getFloat("auto_darken", 0.3f),
        offsetLockscreen = scene.getFloat("offset_lockscreen", 0.48f),
        offsetHeadsUp = scene.getFloat("offset_heads_up", 0.2f),
        offsetVolume = scene.getFloat("offset_volume", 0.3f),
        offsetSidePanel = scene.getFloat("offset_side_panel", 0.6f),
        offsetPinKeyFallback = scene.getFloat("offset_pin_key_fallback", 1.0f),
        notificationTint = tintOf("tint_notification"),
        controlCenterOffTint = tintOf("tint_cc_off"),
    )
}

internal object HyperLightGlass {
    private const val TAG = "HyperLightGlass"
    private const val AUTHORITY = "com.kiminonawa.HyperLight.provider.softglass"
    private const val CLIENT_PACKAGE = "com.aodianjun.hyperglow.cnplus"
    private const val CLIENT_NAME = "HyperGlow CN+"

    // Android 依赖延迟初始化:单元测试(JVM,无 Looper/无 Uri stub)下也能加载本对象。
    private val CALL_URI: Uri by lazy { Uri.parse("content://$AUTHORITY") }
    private val NOTIFY_URI: Uri by lazy { Uri.parse("content://$AUTHORITY/snapshot") }

    @Volatile private var appContext: Context? = null
    @Volatile private var started = false
    @Volatile private var snapshot = HyperLightSnapshot()
    @Volatile private var syncEnabled = false
    private var observer: ContentObserver? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val main: Handler? by lazy {
        runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    }
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    // ---- per-view state (weak keys: views come and go with the keyguard)

    private val applied = Collections.synchronizedMap(WeakHashMap<View, Long>())
    private val managed = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    )
    private val requests = Collections.synchronizedMap(WeakHashMap<View, Request>())
    private val layoutWatchers = Collections.synchronizedMap(WeakHashMap<View, View.OnLayoutChangeListener>())
    private val outlines = Collections.synchronizedMap(WeakHashMap<View, OutlineState>())
    private val reported = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    )

    private class Request(
        val scene: HyperLightScene,
        val tint: HyperLightTint,
        val dozeAmount: Float,
        val isLightBackground: Boolean,
        val smallBlurRadius: Int,
        val bigBlurRadius: Int,
        val backgroundBlurRadius: Int,
    )

    private class OutlineState(
        val provider: ViewOutlineProvider?,
        val clipToOutline: Boolean,
        val installed: ViewOutlineProvider?,
        val radius: Float,
    )

    private class ViewMethods(
        val setMiGlass: Method,
        val setMiGlassBlurRadius: Method,
        val setMiViewMaterialType: Method,
        val setMiGlassSdfMaxSize: Method,
        val setPassWindowBlurEnabled: Method,
        val setMiViewBlurMode: Method,
        val setMiBackgroundBlurMode: Method,
        val setMiBackgroundBlurRadius: Method,
    )

    @Volatile private var methodsResolved = false
    private var viewMethods: ViewMethods? = null
    private val bionicsMethod = arrayOfNulls<Method>(1)
    @Volatile private var bionicsResolved = false
    @Volatile private var bionicsChecked = false
    @Volatile private var bionicsActiveValue = true

    private fun framework(): ViewMethods? {
        if (!methodsResolved) synchronized(this) {
            if (!methodsResolved) {
                viewMethods = runCatching {
                    val v = View::class.java
                    ViewMethods(
                        v.getMethod("setMiGlass", FloatArray::class.java),
                        v.getMethod(
                            "setMiGlassBlurRadius",
                            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
                        ),
                        v.getMethod("setMiViewMaterialType", Int::class.javaPrimitiveType),
                        v.getMethod(
                            "setMiGlassSdfMaxSize",
                            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType
                        ),
                        v.getMethod("setPassWindowBlurEnabled", Boolean::class.javaPrimitiveType),
                        v.getMethod("setMiViewBlurMode", Int::class.javaPrimitiveType),
                        v.getMethod("setMiBackgroundBlurMode", Int::class.javaPrimitiveType),
                        v.getMethod("setMiBackgroundBlurRadius", Int::class.javaPrimitiveType),
                    )
                }.onFailure {
                    HookLogger.w(TAG, "HyperOS View material methods unavailable: $it")
                }.getOrNull()
                methodsResolved = true
            }
        }
        return viewMethods
    }

    /** 系统「Bionics / 高级材质」是否激活;类不在本进程 classloader 里时按可用处理。 */
    private fun bionicsActive(): Boolean {
        if (bionicsChecked) return bionicsActiveValue
        synchronized(this) {
            if (!bionicsChecked) {
                val ctx = appContext
                var value = true
                if (ctx != null) {
                    if (!bionicsResolved) {
                        bionicsMethod[0] = runCatching {
                            val cls = Class.forName("miui.systemui.util.MiBackgroundStyle", false, ctx.classLoader)
                            cls.getDeclaredMethod("isBionicsActive", Context::class.java).apply { isAccessible = true }
                        }.getOrNull()
                        bionicsResolved = true
                    }
                    val m = bionicsMethod[0]
                    if (m != null) {
                        value = runCatching { m.invoke(null, ctx) as? Boolean }.getOrNull() ?: true
                    }
                }
                bionicsActiveValue = value
                bionicsChecked = true
            }
        }
        return bionicsActiveValue
    }

    /** 开始读取 HyperLight 快照(同一进程只启动一次;可在任何拿到 Context 的地方懒调用)。 */
    @Synchronized
    fun start(context: Context?) {
        val app = context?.applicationContext ?: context ?: return
        appContext = app
        if (started) return
        started = true
        runCatching {
            val handler = main ?: return@runCatching
            val thread = HandlerThread("hyperlight-glass").apply { start() }
            worker = thread
            workerHandler = Handler(thread.looper)
            val obs = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    refreshAsync()
                }
            }
            observer = obs
            app.contentResolver.registerContentObserver(NOTIFY_URI, false, obs)
        }.onFailure { HookLogger.w(TAG, "HyperLight observer unavailable: $it") }
        refreshAsync()
    }

    fun snapshot(): HyperLightSnapshot = snapshot

    /** 当前是否有可用的 HyperLight 柔光玻璃(开关已开、已安装、API 版本匹配、柔光开启、系统 Bionics 激活、方法齐全)。 */
    fun isActive(): Boolean {
        val s = snapshot
        return hyperLightGateReady(syncEnabled, s) && framework() != null && bionicsActive()
    }

    /**
     * App 设置「材质跟随 HyperLight」总闸(默认关闭)。由配置下发调用;变化时通知已着装
     * 的调用方(卡片重绘、胶囊/岛重新着装),开关打开/关闭都即时生效。
     */
    fun setSyncEnabled(enabled: Boolean) {
        if (syncEnabled == enabled) return
        syncEnabled = enabled
        HookLogger.w(TAG, "HyperLight sync=$enabled")
        notifyListeners()
    }

    private fun notifyListeners() {
        val handler = main
        if (handler == null) {
            for (listener in listeners) runCatching { listener() }
        } else {
            handler.post { for (listener in listeners) runCatching { listener() } }
        }
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun refreshAsync() {
        val ctx = appContext ?: return
        val handler = workerHandler
        if (handler != null) {
            handler.post { refreshNow(ctx) }
        } else {
            Thread({ refreshNow(ctx) }, "hyperlight-glass-fetch").start()
        }
    }

    private fun refreshNow(ctx: Context) {
        val bundle = runCatching {
            val extras = Bundle().apply {
                putString("client_package", CLIENT_PACKAGE)
                putString("client_name", CLIENT_NAME)
                putString("client_process", "com.android.systemui")
            }
            ctx.contentResolver.call(CALL_URI, "get_snapshot", null, extras)
        }.getOrNull()
        val next = hyperLightSnapshotFromBundle(bundle)
        val prev = snapshot
        val changed = next.available != prev.available ||
            next.revision != prev.revision ||
            next.softGlassEnabled != prev.softGlassEnabled ||
            next.liquidGlassEnabled != prev.liquidGlassEnabled ||
            next.unifyEnabled != prev.unifyEnabled ||
            next.materialActive != prev.materialActive
        snapshot = next
        if (!changed) return
        // Re-probe the system's Bionics flag on each snapshot change (the user may have toggled
        // the system's advanced material between changes).
        bionicsChecked = false
        if (next.available) {
            HookLogger.w(
                TAG,
                "HyperLight snapshot rev=${next.revision} soft=${next.softGlassEnabled} " +
                    "liquid=${next.liquidGlassEnabled} unify=${next.unifyEnabled} " +
                    "hl=${next.hlVersionCode} sync=$syncEnabled"
            )
        }
        notifyListeners()
    }

    /**
     * 把自己的 View 交给系统 Bionics 柔光玻璃渲染。参数来自 HyperLight 快照(tune 之后),
     * 并按 SFG API 文档的前置序列下发。返回 false 时调用方必须保留自己的本地材质。
     */
    fun applyGlass(
        view: View,
        scene: HyperLightScene,
        tint: HyperLightTint,
        dozeAmount: Float = 0f,
        isLightBackground: Boolean = false,
        smallBlurRadius: Int = 36,
        bigBlurRadius: Int = 500,
        backgroundBlurRadius: Int = 100,
    ): Boolean {
        val vm = framework()
        val s = snapshot
        if (!isActive() || vm == null) return false
        val request = Request(
            scene, tint, dozeAmount.coerceIn(0f, 1f), isLightBackground,
            smallBlurRadius, bigBlurRadius, backgroundBlurRadius
        )
        requests[view] = request
        watchLayout(view)
        return applyRequest(view, vm, request)
    }

    private fun applyRequest(view: View, vm: ViewMethods, request: Request): Boolean {
        if (!isActive()) return false
        val s = snapshot
        val params = hyperLightTuneParams(
            snapshot = s,
            original = null,
            scene = request.scene,
            tint = request.tint,
            dozeAmount = request.dozeAmount,
            isLightBackground = request.isLightBackground,
            followUnifyBase = true,
        )
        val small = hyperLightScaleGlassBlur(request.smallBlurRadius.coerceAtLeast(0), s.glassBlurPercent)
        val big = hyperLightScaleGlassBlur(request.bigBlurRadius.coerceAtLeast(0), s.glassBlurPercent)
        val bg = hyperLightScaleBackgroundBlur(
            request.backgroundBlurRadius.coerceAtLeast(0), s.backgroundBlurPercent
        )
        val w = view.width
        val h = view.height
        val hash = hashOf(params, w, h, small, big, bg)
        if (applied[view] == hash && managed.contains(view)) return true
        runCatching { view.setTag(HYPERLIGHT_VIEW_TAG, true) }
        val ok = runCatching {
            vm.setPassWindowBlurEnabled.invoke(view, true)
            vm.setMiViewBlurMode.invoke(view, 1)
            vm.setMiBackgroundBlurMode.invoke(view, 1)
            vm.setMiBackgroundBlurRadius.invoke(view, bg)
            vm.setMiViewMaterialType.invoke(view, 1)
            if (w > 0 && h > 0) vm.setMiGlassSdfMaxSize.invoke(view, w.toFloat(), h.toFloat())
            vm.setMiGlassBlurRadius.invoke(view, small, big)
            vm.setMiGlass.invoke(view, params)
            true
        }.getOrElse { error ->
            val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
            if (reported.add(view)) HookLogger.w(TAG, "apply failed: $cause")
            false
        }
        if (!ok) {
            release(view)
            return false
        }
        applied[view] = hash
        managed.add(view)
        return true
    }

    private fun watchLayout(view: View) {
        if (layoutWatchers.containsKey(view)) return
        val watcher = View.OnLayoutChangeListener { v, l0, t0, r0, b0, l1, t1, r1, b1 ->
            if (r1 - l1 != r0 - l0 || b1 - t1 != b0 - t0) {
                val req = requests[v] ?: return@OnLayoutChangeListener
                val vm = framework() ?: return@OnLayoutChangeListener
                runCatching { applyRequest(v, vm, req) }
            }
        }
        layoutWatchers[view] = watcher
        view.addOnLayoutChangeListener(watcher)
    }

    /** 该 View 当前是否由 HyperLight 柔光玻璃接管(用于 AOD 等路径跳过本地材质操作)。 */
    fun owns(view: View?): Boolean = view != null && managed.contains(view)

    /** 给 View 装一个自定义圆角 outline(玻璃的 SDF 用它);原 outline 在 [release] 时恢复。 */
    fun useRoundedOutline(view: View, radiusPx: Float) {
        val current = outlines[view]
        if (current?.installed != null && current.radius == radiusPx) return
        val base = current ?: OutlineState(view.outlineProvider, view.clipToOutline, null, 0f)
        val provider = object : ViewOutlineProvider() {
            override fun getOutline(target: View, outline: Outline) {
                outline.setRoundRect(0, 0, target.width, target.height, radiusPx)
            }
        }
        outlines[view] = OutlineState(base.provider, base.clipToOutline, provider, radiusPx)
        view.outlineProvider = provider
        view.clipToOutline = true
    }

    /** 撤销系统材质，恢复 outline；View 之后可回到本地材质路径。 */
    fun release(view: View?) {
        view ?: return
        applied.remove(view)
        managed.remove(view)
        requests.remove(view)
        layoutWatchers.remove(view)?.let { view.removeOnLayoutChangeListener(it) }
        runCatching { view.setTag(HYPERLIGHT_VIEW_TAG, null) }
        framework()?.let { vm -> runCatching { vm.setMiViewMaterialType.invoke(view, 0) } }
        val saved = outlines.remove(view)
        if (saved != null) {
            view.outlineProvider = saved.provider
            view.clipToOutline = saved.clipToOutline
        }
        view.invalidate()
    }

    private fun hashOf(
        params: FloatArray, w: Int, h: Int, small: Int, big: Int, bg: Int,
    ): Long {
        var hash = 1125899906842597L
        for (v in params) hash = 31L * hash + java.lang.Float.floatToIntBits(v)
        hash = 31L * hash + w
        hash = 31L * hash + h
        hash = 31L * hash + small
        hash = 31L * hash + big
        hash = 31L * hash + bg
        return hash
    }
}
