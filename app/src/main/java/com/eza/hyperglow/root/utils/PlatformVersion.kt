package com.eza.hyperglow.root.utils

import android.os.Build

/**
 * 平台代际门控。
 *
 * 现场教训：OS4.0.2.0 的 SystemUI 进程里 `Build.VERSION.SDK_INT` 并不是 37，按 API 判断会把
 * 整条 OS4 分支静默跳过（0.3.173 现场日志里一条 `OS4 anchor probe` 都没有）。因此以小米
 * 系统版本属性为准；属性缺失时才回退到 API 37。OS3 的取值路径不受影响。
 *
 * 版本串有两级口径：
 * - 大代际（OS3 / OS4）看主版本号：[isHyperOs4OrNewer]；
 * - 4.x 小版本差异看完整三元组（例如 4.0.6 起 SystemUI 改为独立 app uid，见
 *   [isHyperOs406OrNewer]）。`ro.mi.os.version.name` 往往只有 `OS4.0` 两段，完整版本在
 *   `ro.mi.os.version.incremental`（`OS4.0.6.0.XPKCNXM`）与 `Build.VERSION.INCREMENTAL` 里。
 */
internal object PlatformVersion {
    /** 已解析的系统版本号（`OS4.0.6.0.XPKCNXM` → 4.0.6）。 */
    data class HyperOsVersion(val major: Int, val minor: Int, val patch: Int) {
        /** 是否不低于给定版本（按主/次/修订顺序比较）。 */
        fun atLeast(major: Int, minor: Int, patch: Int): Boolean =
            this.major > major ||
                (this.major == major &&
                    (this.minor > minor || (this.minor == minor && this.patch >= patch)))
    }

    /** SystemUI 加载后按 OS4 专属接缝确认过的结果；优先级高于属性/API 推断。 */
    @Volatile
    private var confirmedOs4 = false

    val isHyperOs4OrNewer: Boolean
        get() = confirmedOs4 || inferredHyperOs4OrNewer

    /**
     * 现场诊断用：把读到的系统版本串原样带进日志，判定失败时能直接看出属性形态。
     * 优先完整 incremental（含修订号），其次 `ro.mi.os.version.name`（通常只有 `OS4.0`）。
     */
    val rawVersionName: String? by lazy {
        firstNonBlank(
            systemProperty(INCREMENTAL_PROPERTY),
            Build.VERSION.INCREMENTAL,
            systemProperty(HYPER_OS_VERSION_PROPERTY),
            getpropVersion(INCREMENTAL_PROPERTY),
            getpropVersion(HYPER_OS_VERSION_PROPERTY)
        )
    }

    /** 解析出的版本三元组；版本串缺失/格式不认识时为 null。 */
    val hyperOsVersion: HyperOsVersion? by lazy { parseVersion(rawVersionName) }

    /** 诊断日志用的可读版本号（如 `4.0.6`），解析不到时为 `unknown`。 */
    val versionLabel: String
        get() = hyperOsVersion?.let { "${it.major}.${it.minor}.${it.patch}" } ?: "unknown"

    /**
     * HyperOS 4.0.6 及以上。该代 SystemUI 改为独立 app uid（实测 10219，不再与 system /
     * com.miui.aod 共用 uid 1000），AOD 画布上下文（com.miui.aod 的 device-protected
     * Context）的 cacheDir 随之不可写。版本串解析不到时返回 false——调用方应同时接受
     * 运行时 uid 判别（`Process.myUid() != Process.SYSTEM_UID`）作兜底。
     */
    val isHyperOs406OrNewer: Boolean
        get() = hyperOsVersion?.atLeast(4, 0, 6) == true

    /**
     * 属性名在部分构建上不可读。KeyguardPanelViewController 的
     * `access$updateNotificationState` 是 OS4.0.2.0 独有的访问器（OS3 是实例方法
     * `onUpdateNotificationState`），拿它做一次类加载探针即可确认代际。
     */
    fun confirmFromSystemUiClassLoader(loader: ClassLoader) {
        if (confirmedOs4) return
        val os4Accessor = runCatching {
            Class.forName(KEYGUARD_PANEL_CONTROLLER, false, loader)
                .declaredMethods
                .any { it.name.startsWith("access$") && it.name.contains("updateNotificationState") }
        }.getOrDefault(false)
        if (os4Accessor) confirmedOs4 = true
    }

    private val inferredHyperOs4OrNewer: Boolean by lazy { detectHyperOs4OrNewer() }

    private fun detectHyperOs4OrNewer(): Boolean {
        val name = rawVersionName
        if (!name.isNullOrBlank()) {
            val major = OS_MAJOR.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: BARE_MAJOR.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (major != null) return major >= 4
        }
        return Build.VERSION.SDK_INT >= HYPER_OS_4_API
    }

    /**
     * 解析系统版本串：`OS4.0.6.0.XPKCNXM`、`HyperOS 4.0.2.0...`、裸 `4.0.2.0` 均可；
     * 只有两段（`OS4.0`）时修订号记 0。纯字符串解析，不读任何系统属性，便于单测。
     */
    internal fun parseVersion(raw: String?): HyperOsVersion? {
        if (raw.isNullOrBlank()) return null
        val match = PREFIXED_VERSION.find(raw) ?: BARE_VERSION.find(raw) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        val patch = match.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
        return HyperOsVersion(major, minor, patch)
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun systemProperty(key: String): String? = runCatching {
        (Class.forName("android.os.SystemProperties")
            .getDeclaredMethod("get", String::class.java)
            .invoke(null, key) as? String)?.trim()
    }.getOrNull()

    /**
     * App 进程受隐藏 API 限制时反射读不到 SystemProperties，用 `/system/bin/getprop`
     * 兜底；只读 `ro.*`，不需要 root。最多等 1 秒，避免异常设备卡住 UI 线程。
     */
    private fun getpropVersion(property: String): String? = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", property)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroy()
            return@runCatching null
        }
        output.trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    private const val HYPER_OS_VERSION_PROPERTY = "ro.mi.os.version.name"
    private const val INCREMENTAL_PROPERTY = "ro.mi.os.version.incremental"
    private const val HYPER_OS_4_API = 37
    private const val KEYGUARD_PANEL_CONTROLLER =
        "com.android.keyguard.panel.KeyguardPanelViewController"

    /** `OS4.0.2.0...` / `HyperOS 4...` 都取第一个数字。 */
    private val OS_MAJOR = Regex("""(?:OS|HyperOS)\s*(\d+)""", RegexOption.IGNORE_CASE)

    /** 少数构建只给裸版本号 `4.0.2.0`。 */
    private val BARE_MAJOR = Regex("""^\s*(\d+)\.\d+""")

    /** `OS4.0.6.0.XPKCNXM` / `HyperOS 4.0.2` 之类带前缀的版本串，最多取三段。 */
    private val PREFIXED_VERSION =
        Regex("""(?:HyperOS|OS)\s*(\d+)(?:\.(\d+))?(?:\.(\d+))?""", RegexOption.IGNORE_CASE)

    /** 裸版本号 `4.0.2.0`：首段后必须有点与第二段数字，避免把任意数字串当版本。 */
    private val BARE_VERSION = Regex("""^\s*(\d+)\.(\d+)(?:\.(\d+))?""")
}
