package com.eza.hyperglow.root.capability

import android.content.Context
import android.os.Build
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.symbols.SymbolRequest
import com.eza.hyperglow.root.symbols.SymbolResolver
import com.eza.hyperglow.root.utils.PlatformVersion
import java.util.Collections
import java.util.EnumSet
import java.util.WeakHashMap

internal enum class XiaomiCapability {
    AOD_SURFACE,
    AOD_POSITION_UPDATES,
    AOD_LIFETIME_GUARD,
    AOD_WAKE_BROKER,
    LOCKSCREEN_HOST,
    LOCKSCREEN_GEOMETRY,
    LINKAGE_DIRECTION,
    LINKAGE_GEOMETRY,
    RAISE_TO_AOD,
    LOCKSCREEN_EDITOR_GESTURE,
    FULL_AOD,
    VIDEO_DEPTH
}

internal enum class XiaomiSymbolProbe {
    AOD_SURFACE_LIFECYCLE,
    AOD_HOST_CONTAINER,
    AOD_POSITION_UPDATE,
    AOD_POSITION_TARGET,
    AOD_LIFETIME_POLICY,
    AOD_WAKE_SEAM,
    LOCKSCREEN_SECTION_LIFECYCLE,
    LOCKSCREEN_CONTROLLER,
    LOCKSCREEN_HOST_CONTAINER,
    LOCKSCREEN_CLOCK_GEOMETRY,
    LINKAGE_DIRECTION,
    LINKAGE_GEOMETRY,
    RAISE_TO_AOD,
    LOCKSCREEN_EDITOR_GESTURE,
    FULL_AOD,
    VIDEO_DEPTH
}

internal enum class XiaomiProfileState(val wireValue: String) {
    /** A usable surface resolved. How much works is the resolved capability count, not this state. */
    AVAILABLE("available"),

    /** No usable surface resolved, so nothing can run. */
    UNSUPPORTED_PROFILE("unsupported_profile"),

    /**
     * No longer produced by the hook. These described a build by how its SystemUI/AOD version pair
     * compared against the owner's device; the comparison was retired because it tracked nothing
     * the symbol probes do not establish directly (上游 6216fdc). Kept so reports persisted by an
     * older build, or sent by a hook process that has not restarted yet, still decode, and so the
     * app 端实验模式覆写(UNSUPPORTED/EXPERIMENTAL_ELIGIBLE + 用户开关 → EXPERIMENTAL_ACTIVE)
     * 继续生效。
     */
    VERIFIED_PROFILE("verified_profile"),
    VERIFIED_PROFILE_MISSING_SYMBOLS("verified_profile_missing_symbols"),
    EXPERIMENTAL_ELIGIBLE("experimental_eligible"),
    EXPERIMENTAL_ACTIVE("experimental_active");

    companion object {
        fun fromWireValue(value: String): XiaomiProfileState? = entries.firstOrNull {
            it.wireValue == value
        }
    }
}

internal data class XiaomiSymbolSnapshot(
    val aodSurface: Boolean = false,
    val aodHostContainer: Boolean = false,
    val aodPositionUpdates: Boolean = false,
    val aodPositionTarget: Boolean = false,
    val aodLifetimeGuard: Boolean = false,
    val aodWakeBroker: Boolean = false,
    val lockscreenHost: Boolean = false,
    val lockscreenController: Boolean = false,
    val lockscreenHostContainer: Boolean = false,
    val lockscreenGeometry: Boolean = false,
    val linkageDirection: Boolean = false,
    val linkageGeometry: Boolean = false,
    val raiseToAod: Boolean = false,
    val lockscreenEditorGesture: Boolean = false,
    val fullAod: Boolean = false,
    val videoDepth: Boolean = false
) {
    fun rawProbes(): Map<XiaomiSymbolProbe, Boolean> = linkedMapOf(
        XiaomiSymbolProbe.AOD_SURFACE_LIFECYCLE to aodSurface,
        XiaomiSymbolProbe.AOD_HOST_CONTAINER to aodHostContainer,
        XiaomiSymbolProbe.AOD_POSITION_UPDATE to aodPositionUpdates,
        XiaomiSymbolProbe.AOD_POSITION_TARGET to aodPositionTarget,
        XiaomiSymbolProbe.AOD_LIFETIME_POLICY to aodLifetimeGuard,
        XiaomiSymbolProbe.AOD_WAKE_SEAM to aodWakeBroker,
        XiaomiSymbolProbe.LOCKSCREEN_SECTION_LIFECYCLE to lockscreenHost,
        XiaomiSymbolProbe.LOCKSCREEN_CONTROLLER to lockscreenController,
        XiaomiSymbolProbe.LOCKSCREEN_HOST_CONTAINER to lockscreenHostContainer,
        XiaomiSymbolProbe.LOCKSCREEN_CLOCK_GEOMETRY to lockscreenGeometry,
        XiaomiSymbolProbe.LINKAGE_DIRECTION to linkageDirection,
        XiaomiSymbolProbe.LINKAGE_GEOMETRY to linkageGeometry,
        XiaomiSymbolProbe.RAISE_TO_AOD to raiseToAod,
        XiaomiSymbolProbe.LOCKSCREEN_EDITOR_GESTURE to lockscreenEditorGesture,
        XiaomiSymbolProbe.FULL_AOD to fullAod,
        XiaomiSymbolProbe.VIDEO_DEPTH to videoDepth
    )
}

internal fun resolveXiaomiCapabilities(
    symbols: XiaomiSymbolSnapshot
): Set<XiaomiCapability> {
    // Capabilities follow the resolved symbols alone. The verified runtime profile is a reported
    // fact, not a precondition: these symbols are identical across most builds, a version pair that
    // differs from the owner's device is weak evidence that anything relevant changed, and
    // attempting the hooks is the only way an unverified build ever produces capability evidence.
    // A hook that does break its host is recovered by LSPosed disabling the module, and every hook
    // site keeps its own guard, so the fail-closed unit is the individual symbol rather than the
    // build number.
    return EnumSet.noneOf(XiaomiCapability::class.java).apply {
        val aodSurfaceEligible = symbols.aodSurface && symbols.aodHostContainer
        val lockscreenHostEligible = symbols.lockscreenHost && symbols.lockscreenController &&
            symbols.lockscreenHostContainer
        val lockscreenGeometryEligible = lockscreenHostEligible && symbols.lockscreenGeometry
        if (aodSurfaceEligible) add(XiaomiCapability.AOD_SURFACE)
        if (aodSurfaceEligible && symbols.aodPositionUpdates) {
            add(XiaomiCapability.AOD_POSITION_UPDATES)
        }
        if (aodSurfaceEligible && symbols.aodLifetimeGuard) {
            add(XiaomiCapability.AOD_LIFETIME_GUARD)
        }
        if (symbols.aodWakeBroker) {
            add(XiaomiCapability.AOD_WAKE_BROKER)
        }
        if (lockscreenHostEligible) add(XiaomiCapability.LOCKSCREEN_HOST)
        if (lockscreenGeometryEligible) {
            add(XiaomiCapability.LOCKSCREEN_GEOMETRY)
        }
        if (lockscreenHostEligible && symbols.linkageDirection) {
            add(XiaomiCapability.LINKAGE_DIRECTION)
        }
        if (lockscreenGeometryEligible &&
            symbols.linkageDirection && symbols.linkageGeometry
        ) {
            add(XiaomiCapability.LINKAGE_GEOMETRY)
        }
        if (symbols.raiseToAod) add(XiaomiCapability.RAISE_TO_AOD)
        if (symbols.lockscreenEditorGesture) {
            add(XiaomiCapability.LOCKSCREEN_EDITOR_GESTURE)
        }
        if (aodSurfaceEligible && symbols.fullAod) {
            add(XiaomiCapability.FULL_AOD)
        }
        if (lockscreenHostEligible && symbols.videoDepth) {
            add(XiaomiCapability.VIDEO_DEPTH)
        }
    }
}

/**
 * Whether anything can run at all. A build with a usable surface is [XiaomiProfileState.AVAILABLE];
 * how much of it works is the resolved capability count, which the app reports as a ratio rather
 * than collapsing into a confidence label.
 */
internal fun resolveXiaomiProfileState(
    capabilities: Set<XiaomiCapability>
): XiaomiProfileState {
    val surfaceAvailable = XiaomiCapability.AOD_SURFACE in capabilities ||
        XiaomiCapability.LOCKSCREEN_GEOMETRY in capabilities
    return if (surfaceAvailable) {
        XiaomiProfileState.AVAILABLE
    } else {
        XiaomiProfileState.UNSUPPORTED_PROFILE
    }
}

/**
 * Which probes did not resolve, for the bootstrap log. A ratio says how much is missing but never
 * what, so a `probes=9/16` in a field report costs a round trip to answer a question the hook
 * process already knew the answer to.
 */
internal fun missingProbeNames(rawProbes: Map<XiaomiSymbolProbe, Boolean>): String =
    rawProbes.filterValues { !it }.keys
        .joinToString(",") { it.name }
        .ifEmpty { "none" }

internal data class XiaomiCapabilityReport(
    val protocolVersion: Int = 2,
    val reportedAtUtcMillis: Long = 0L,
    val systemUiVersion: String = "unknown",
    val aodVersion: String = "unknown",
    val symbols: XiaomiSymbolSnapshot = XiaomiSymbolSnapshot(),
    val verifiedRuntimeProfile: Boolean = false,
    val capabilities: Set<XiaomiCapability> = emptySet(),
    val profileState: XiaomiProfileState = XiaomiProfileState.UNSUPPORTED_PROFILE,
    val experimentalModeActive: Boolean = false,
    val rawProbes: Map<XiaomiSymbolProbe, Boolean> = symbols.rawProbes()
) {
    fun summary(): String = buildString {
        append("systemui=").append(systemUiVersion)
        append(" aod=").append(aodVersion)
        append(" state=").append(profileState.wireValue)
        append(" available=").append(capabilities.size)
            .append('/').append(XiaomiCapability.entries.size)
        append(" capabilities=")
        append(
            XiaomiCapability.entries.joinToString(",") { capability ->
                "${capability.name}:${if (capability in capabilities) 1 else 0}"
            }
        )
    }
}

internal object XiaomiCapabilityResolver {
    private const val TAG = "XiaomiCapabilities"
    /** 等 SystemUI 启动告一段落再开 DexKit 普查，避开首帧。 */
    private const val OS4_AOD_CENSUS_DELAY_MS = 3_000L
    /** 每类候选最多带回 40 个类名，日志可读且够定位宿主。 */
    private const val OS4_AOD_CENSUS_LIMIT = 40
    /** 最多普查 3 个 loader：默认 SystemUI、后到的 AOD/插件 APK 各一次。 */
    private const val OS4_AOD_CENSUS_MAX_LOADERS = 3
    private var defaultSymbols = XiaomiSymbolSnapshot()
    private var aodSymbols = XiaomiSymbolSnapshot()
    private var systemUiVersion = "unknown"
    private var aodVersion = "unknown"
    private var lastSummary = ""
    /**
     * App 端通过 WirePayload.experimentalMode 推送过来的实验模式开关。开启后,即便
     * verifiedRuntimeProfile=false,[snapshot] 也会按符号探测结果放开 capability,
     * 让 hook 端 surface/位置更新/保活等链路在 EXPERIMENTAL_ELIGIBLE profile 上能跑。
     */
    @Volatile
    private var experimentalMode: Boolean = false
    /**
     * AOD dex 是否已经在本进程里被观测到。SystemUI 启动时默认 loader 只能看到 4 个探针,
     * AOD 符号要等 AOD dex 加载后才出现;在那之前上报会把 4/16 的临时快照当成结算结果。
     */
    @Volatile
    private var aodLoaderObserved = false
    /** OS4 类名普查按 loader 限量执行;AOD 宿主可能落在后到的独立 APK loader 上。 */
    private val os4AodCensusedLoaders =
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    private var os4AodCensusCount = 0

    @Synchronized
    fun setExperimentalMode(enabled: Boolean) {
        if (experimentalMode == enabled) return
        experimentalMode = enabled
        HookLogger.i(TAG, "experimental_mode set to $enabled")
        logIfChanged()
    }

    @Synchronized
    fun observeDefaultLoader(classLoader: ClassLoader) {
        defaultSymbols = XiaomiSymbolSnapshot(
            lockscreenHost = hasMethod(
                classLoader,
                KEYGUARD_PANEL_SECTION,
                "bindData",
                "androidx.constraintlayout.widget.ConstraintLayout"
            ) && hasMethod(
                classLoader,
                KEYGUARD_PANEL_SECTION,
                "removeViews",
                "androidx.constraintlayout.widget.ConstraintLayout"
            ),
            lockscreenGeometry = hasField(
                classLoader,
                KEYGUARD_PANEL_CONTROLLER,
                "keyguardClockInjector",
                KEYGUARD_CLOCK_INJECTOR
            ) && (
                hasNoArgMethod(classLoader, KEYGUARD_CLOCK_INJECTOR, "getClockBottom") ||
                    hasNoArgMethod(classLoader, KEYGUARD_CLOCK_CONTAINER, "getClockBottom")
                ),
            lockscreenController = hasField(
                classLoader,
                KEYGUARD_PANEL_SECTION,
                "keyguardViewController",
                KEYGUARD_PANEL_CONTROLLER
            ) && hasClass(classLoader, KEYGUARD_PANEL_CONTROLLER),
            lockscreenHostContainer = hasField(
                classLoader,
                KEYGUARD_PANEL_CONTROLLER,
                "keyguardTranslationInfo",
                "android.view.ViewGroup"
            ),
            linkageDirection = hasMethod(
                classLoader,
                KEYGUARD_PANEL_CONTROLLER,
                "linkageViewAnim\$default",
                KEYGUARD_PANEL_CONTROLLER,
                "boolean",
                "java.lang.String",
                "int"
            ) || hasMethod(
                classLoader,
                ANIMATION_HELPER,
                "doAnimationToAod",
                "boolean",
                "boolean",
                "boolean"
            ) || hasMethod(
                classLoader,
                ANIMATION_HELPER,
                "doAnimationToAod",
                "boolean",
                "boolean",
                "boolean",
                "boolean",
                ANIMATION_TRACKER
            ),
            linkageGeometry = hasNoArgMethod(
                classLoader,
                KEYGUARD_CLOCK_CONTAINER,
                "getAodClockTranslation"
            ),
            raiseToAod = hasClass(classLoader, KEYGUARD_SENSOR_INJECTOR) && hasMethod(
                classLoader,
                POWER_MANAGER,
                "wakeUp",
                "long",
                "java.lang.String"
            ),
            lockscreenEditorGesture = hasMethod(
                classLoader,
                KEYGUARD_EDITOR_HELPER,
                "onTouchEvent",
                "android.view.MotionEvent"
            ) && hasNoArgMethod(classLoader, KEYGUARD_EDITOR_HELPER, "tryStartEditActivity") &&
                hasNoArgMethod(
                    classLoader,
                    LOCKSCREEN_MAGAZINE_CONTROLLER,
                    "handleSingleClickEvent"
                ),
            fullAod = hasClass(classLoader, FULL_AOD_MANAGER),
            videoDepth = hasClass(classLoader, VIDEO_DEPTH_SURFACE_HOLDER)
        )
        logIfChanged()
    }

    @Synchronized
    fun observeAodLoader(classLoader: ClassLoader) {
        // Exact AODView first, then HyperOS 4 structural fallback (shared with AodSurfaceHook)
        // so a relocated host still yields a usable capability snapshot instead of log-only
        // census + UNSUPPORTED_PROFILE.
        val hostClass = com.eza.hyperglow.root.aod.AodHostResolver.resolve(classLoader)
        if (hostClass == null) {
            scheduleOs4AodCensus(classLoader)
            return
        }
        aodLoaderObserved = true
        val hostExact = hostClass.name == AOD_VIEW
        aodSymbols = XiaomiSymbolSnapshot(
            aodSurface = if (hostExact) {
                hasNoArgMethod(classLoader, AOD_VIEW, "onAttachedToWindow") &&
                    hasNoArgMethod(classLoader, AOD_VIEW, "onDetachedFromWindow")
            } else {
                hasDeclaredNoArgMethod(hostClass, "onAttachedToWindow") &&
                    hasDeclaredNoArgMethod(hostClass, "onDetachedFromWindow")
            },
            aodHostContainer = if (hostExact) {
                hasField(classLoader, AOD_VIEW, "mTableModeContainer", "android.view.View")
            } else {
                hasFieldInHierarchy(hostClass, "mTableModeContainer", "android.view.View")
            },
            aodPositionUpdates = hasMethod(
                classLoader,
                AOD_POSITION_CONTROLLER,
                "updateTranslation",
                "boolean",
                "int",
                "float"
            ) && hasNoArgMethod(classLoader, AOD_DOZE_HOST, "updatePosition"),
            aodPositionTarget = hasField(
                classLoader,
                AOD_POSITION_CONTROLLER,
                "mTargetView",
                "android.view.View"
            ),
            aodLifetimeGuard = hasNoArgMethod(classLoader, AOD_LIFETIME_CONTROLLER, "smartHide") &&
                hasNoArgMethod(classLoader, AOD_LIFETIME_CONTROLLER, "hideDoze"),
            aodWakeBroker = hasFieldInAny(
                classLoader,
                AOD_DOZE_TRIGGER_CANDIDATES,
                "mHost",
                AOD_DOZE_HOST
            ) && hasFieldInAny(
                classLoader,
                AOD_DOZE_TRIGGER_CANDIDATES,
                "mContext",
                "android.content.Context"
            ) && hasMethod(
                classLoader,
                AOD_DOZE_HOST,
                "fireAodState",
                "boolean",
                "java.lang.String"
            ),
            fullAod = hasNoArgMethod(classLoader, AOD_SETTINGS, "needFullAod")
        )
        logIfChanged()
    }

    /**
     * OS4 的 AOD 宿主不再以 `com.miui.aod.AODView` 出现：现场日志里 AodPositionHook /
     * AodBrightnessHook 都报 class absent，AodWakeBroker 报 DozeHost class not found。
     * 先做一次类名普查（后台线程、只读、每个进程一次），把新宿主名字带回日志，再按
     * 结构指纹接 hook——不在没有现场符号时猜 hook 目标。OS3 命中 AOD_VIEW 时永不进入这里。
     */
    private fun scheduleOs4AodCensus(classLoader: ClassLoader) {
        if (!PlatformVersion.isHyperOs4OrNewer) return
        if (os4AodCensusCount >= OS4_AOD_CENSUS_MAX_LOADERS) return
        if (!os4AodCensusedLoaders.add(classLoader)) return
        os4AodCensusCount++
        Thread({
            try {
                Thread.sleep(OS4_AOD_CENSUS_DELAY_MS)
                val aod = SymbolResolver.classNamesContaining(classLoader, "aod", OS4_AOD_CENSUS_LIMIT)
                val doze = SymbolResolver.classNamesContaining(classLoader, "doze", OS4_AOD_CENSUS_LIMIT)
                HookLogger.i(
                    TAG,
                    "OS4 AOD census loader=${classLoader.javaClass.simpleName} " +
                        "aod=${aod.size} doze=${doze.size} " +
                        "aodClasses=[${aod.joinToString(",")}] dozeClasses=[${doze.joinToString(",")}]"
                )
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                HookLogger.w(TAG, "OS4 AOD census failed", error)
            }
        }, "hyperglow-os4-aod-census").apply { isDaemon = true }.start()
    }

    /**
     * AOD 包存在但 AOD dex 尚未加载时,默认 loader 的快照必然缺少全部 AOD 探针。
     * 能力上报端应等 AOD loader 或超时后再发,避免把 4/16 的临时快照写成结算结果。
     */
    internal fun shouldDeferCapabilityReport(): Boolean =
        !aodLoaderObserved && aodVersion != "missing"

    @Synchronized
    fun observeContext(context: Context) {
        systemUiVersion = packageVersion(context, SYSTEM_UI_PACKAGE)
        aodVersion = packageVersion(context, AOD_PACKAGE)
        logIfChanged()
    }

    @Synchronized
    fun snapshot(): XiaomiCapabilityReport {
        val symbols = XiaomiSymbolSnapshot(
            aodSurface = aodSymbols.aodSurface,
            aodHostContainer = aodSymbols.aodHostContainer,
            aodPositionUpdates = aodSymbols.aodPositionUpdates,
            aodPositionTarget = aodSymbols.aodPositionTarget,
            aodLifetimeGuard = aodSymbols.aodLifetimeGuard,
            aodWakeBroker = aodSymbols.aodWakeBroker,
            lockscreenHost = defaultSymbols.lockscreenHost,
            lockscreenController = defaultSymbols.lockscreenController,
            lockscreenHostContainer = defaultSymbols.lockscreenHostContainer,
            lockscreenGeometry = defaultSymbols.lockscreenGeometry,
            linkageDirection = defaultSymbols.linkageDirection,
            linkageGeometry = defaultSymbols.linkageGeometry,
            raiseToAod = defaultSymbols.raiseToAod,
            lockscreenEditorGesture = defaultSymbols.lockscreenEditorGesture,
            fullAod = defaultSymbols.fullAod && aodSymbols.fullAod,
            videoDepth = defaultSymbols.videoDepth
        )
        val capabilities = resolveXiaomiCapabilities(symbols)
        val profileState = resolveXiaomiProfileState(capabilities)
        return XiaomiCapabilityReport(
            protocolVersion = 2,
            reportedAtUtcMillis = System.currentTimeMillis(),
            systemUiVersion = systemUiVersion,
            aodVersion = aodVersion,
            symbols = symbols,
            // 两个标志都描述已退役的版本比对(上游 6216fdc)。它们保留在 protocol v2 线上,
            // 让尚未重启的 hook 进程发出的旧报告仍能解码;现在永远为 false。
            verifiedRuntimeProfile = false,
            capabilities = capabilities,
            profileState = profileState,
            experimentalModeActive = false,
            rawProbes = symbols.rawProbes()
        )
    }

    @Synchronized
    fun hasCapability(capability: XiaomiCapability): Boolean = capability in snapshot().capabilities

    private fun logIfChanged() {
        val summary = snapshot().summary()
        if (summary == lastSummary) return
        lastSummary = summary
        HookLogger.i(TAG, summary)
    }

    private fun packageVersion(context: Context, packageName: String): String = runCatching {
        val info = context.packageManager.getPackageInfo(packageName, 0)
        val versionName = info.versionName.orEmpty().ifBlank { "unknown" }
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        "$versionName($versionCode)"
    }.getOrDefault("missing")

    private fun hasClass(classLoader: ClassLoader, className: String): Boolean =
        SymbolResolver.resolveClass(classLoader, CAPABILITY_FEATURE, className) != null

    private fun hasNoArgMethod(
        classLoader: ClassLoader,
        className: String,
        methodName: String
    ): Boolean = hasMethod(classLoader, className, methodName)

    /**
     * Walks the superclass chain, because that is how the fields are actually read: a value lives
     * on whatever class declares it, and `readHierarchyField` hands out the same walk at the point
     * of use. Stopping at the named class made a field hoisted into a base class by a ROM refactor
     * read as absent, and an absent probe is indistinguishable from a ROM that never had the
     * feature. SymbolResolver's bundled field probe performs the same superclass walk.
     */
    internal fun hasField(
        classLoader: ClassLoader,
        className: String,
        fieldName: String,
        expectedTypeName: String? = null
    ): Boolean = SymbolResolver.resolveField(
        classLoader,
        CAPABILITY_FEATURE,
        SymbolRequest.field(className, fieldName, expectedTypeName)
    ) != null

    /**
     * True when any candidate class declares [fieldName] (optionally assignable to
     * [expectedTypeName]). The MIUI AOD doze-trigger class has been relocated across ROM
     * versions (e.g. from `com.miui.aod.doze.DozeTriggers` to the AOSP `com.android.systemui`
     * package in HyperOS DEV), so the probe must not hardcode a single package.
     */
    internal fun hasFieldInAny(
        classLoader: ClassLoader,
        classNames: List<String>,
        fieldName: String,
        expectedTypeName: String? = null
    ): Boolean = classNames.any { hasField(classLoader, it, fieldName, expectedTypeName) }

    /**
     * Deliberately does NOT walk the superclass chain, unlike [hasField]. These probes gate hook
     * installation, and a hook binds to the exact declaring method: `AodSurfaceHook` resolves
     * `AODView.getDeclaredMethod("onAttachedToWindow")` and hooks that Method. Walking would report
     * the probe present via `android.view.View`, where the hook site would then either fail to
     * resolve or — far worse — bind `View.onAttachedToWindow` for every view in SystemUI. The probe
     * must answer the same question the hook site asks. SymbolResolver's bundled method lookup is
     * also exact-owner (getDeclaredMethod), so the gate mirrors the hook site.
     */
    internal fun hasMethod(
        classLoader: ClassLoader,
        className: String,
        methodName: String,
        vararg parameterTypeNames: String
    ): Boolean = SymbolResolver.resolveMethod(
        classLoader,
        CAPABILITY_FEATURE,
        SymbolRequest.method(className, methodName, *parameterTypeNames)
    ) != null

    /** Exact-owner no-arg method probe on an already-resolved host class (structural fallback). */
    private fun hasDeclaredNoArgMethod(owner: Class<*>, name: String): Boolean =
        owner.declaredMethods.any { it.name == name && it.parameterCount == 0 }

    /** Superclass-walking field probe on an already-resolved host class. */
    private fun hasFieldInHierarchy(
        owner: Class<*>,
        fieldName: String,
        expectedTypeName: String? = null
    ): Boolean {
        var type: Class<*>? = owner
        while (type != null && type != Any::class.java) {
            val field = type.declaredFields.firstOrNull { it.name == fieldName }
            if (field != null) {
                if (expectedTypeName == null) return true
                return field.type.name == expectedTypeName ||
                    runCatching {
                        Class.forName(expectedTypeName, false, owner.classLoader)
                            .isAssignableFrom(field.type)
                    }.getOrDefault(false)
            }
            type = type.superclass
        }
        return false
    }

    private const val CAPABILITY_FEATURE = "capability-probe"

    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private const val AOD_PACKAGE = "com.miui.aod"
    private const val AOD_VIEW = "com.miui.aod.AODView"
    private const val AOD_POSITION_CONTROLLER = "com.miui.aod.AODUpdatePositionController"
    private const val AOD_LIFETIME_CONTROLLER = "com.miui.aod.doze.MiuiShowStyleController"
    // The MIUI AOD doze-trigger class moved out of the `com.miui.aod.doze` package in newer
    // HyperOS builds (DEV-2313 hosts it as the AOSP `com.android.systemui.doze.DozeTriggers`).
    private val AOD_DOZE_TRIGGER_CANDIDATES = listOf(
        "com.miui.aod.doze.DozeTriggers",
        "com.android.systemui.doze.DozeTriggers",
        "com.miui.aod.DozeTriggers"
    )
    private const val AOD_DOZE_HOST = "com.miui.aod.DozeHost"
    private const val AOD_SETTINGS = "com.miui.aod.widget.AODSettings"
    private const val KEYGUARD_PANEL_SECTION =
        "com.android.keyguard.blueprint.KeyguardPanelViewSection"
    private const val KEYGUARD_PANEL_CONTROLLER =
        "com.android.keyguard.panel.KeyguardPanelViewController"
    private const val KEYGUARD_CLOCK_INJECTOR =
        "com.android.keyguard.injector.KeyguardClockInjector"
    private const val KEYGUARD_CLOCK_CONTAINER =
        "com.android.keyguard.clock.KeyguardClockContainer"
    private const val ANIMATION_HELPER = "com.android.keyguard.clock.animation.AnimationHelper"
    private const val ANIMATION_TRACKER = "com.android.keyguard.clock.animation.AnimationTracker"
    private const val KEYGUARD_SENSOR_INJECTOR =
        "com.android.keyguard.injector.KeyguardSensorInjector"
    private const val KEYGUARD_EDITOR_HELPER =
        "com.android.keyguard.editor.KeyguardEditorHelper"
    private const val LOCKSCREEN_MAGAZINE_CONTROLLER =
        "com.android.keyguard.magazine.LockScreenMagazineController"
    private const val POWER_MANAGER = "android.os.PowerManager"
    private const val FULL_AOD_MANAGER = "com.miui.interfaces.keyguard.IMiuiFullAodManager"
    private const val VIDEO_DEPTH_SURFACE_HOLDER = "com.miui.keyguard.VideoDepthSurfaceHolder"
}
