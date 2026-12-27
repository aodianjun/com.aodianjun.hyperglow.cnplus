package com.eza.hyperglow.root.aod

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import com.eza.hyperglow.customization.CustomFontContract
import com.eza.hyperglow.root.HookLogger
import com.eza.hyperglow.root.utils.PlatformVersion
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 歌词字体解析(预览与实机同源)。
 *
 * 两类上下文必须分开传入,这是 0.3.116 实机「自定义字体只同步预览」的根因:
 * - [assetContext] 用于内置字体:实机侧是模块包上下文(SystemUI 经
 *   `createPackageContext` 读模块 APK 的 `assets/fonts` 目录),预览侧就是应用自身。
 * - [cacheContext] 用于自定义字体:文件本体在应用私有目录(`0700`,SystemUI 读不到),
 *   只能经 ContentProvider 取流后落到**本进程可写**的 cacheDir。此前实现把副本写进
 *   assetContext(模块包)的 cacheDir,SystemUI 无写权限、`runCatching` 吞掉异常后静默
 *   回落 sans-serif-medium —— 预览正常、实机永远是回退字体。
 */
object LyricTypefaceResolver {
    private data class TypefaceKey(val family: String, val weight: String, val variant: String = "")

    private val cache = ConcurrentHashMap<TypefaceKey, Typeface>()

    const val FAMILY_NOTO_SC = "noto-sc"

    /** 跟随系统:取设备当前的系统字体(HyperOS 上为 MIUI 坐标系的 MiSans VF 实例),不读模块 assets。 */
    const val FAMILY_SYSTEM = "system"
    const val FAMILY_CUSTOM = CustomFontContract.FAMILY_CUSTOM

    private const val CUSTOM_VERSION_TTL_MS = 10_000L

    // 版本缓存按字体 id 分键:多字体共存时,同一 TTL 窗口内切换字体不能串版本。
    private val customVersionCache = ConcurrentHashMap<String, Pair<Long, String?>>()

    /**
     * [textSizeSp] 只在「跟随系统」下有意义:HyperOS 的系统字重规则按文字大小分档,
     * 传入实际字号才能得到和系统同字号文字一致的实例。
     */
    fun resolve(
        assetContext: Context,
        family: String,
        weight: String,
        cacheContext: Context = assetContext,
        textSizeSp: Float = 16f,
        italic: Boolean = false
    ): Typeface {
        if (CustomFontContract.isCustomFontFamily(family)) {
            return withSlant(resolveCustom(assetContext, cacheContext, family, weight), italic)
        }
        // 「跟随系统」直接取设备当前的系统字体,不读模块 assets、不入缓存:系统字体运行期
        // 切换后下一次 setContent 即跟上。
        if (family == FAMILY_SYSTEM) return resolveSystem(cacheContext, weight, textSizeSp, italic)
        val key = TypefaceKey(family, weight)
        cache[key]?.let { return withSlant(it, italic) }
        val fromAsset = runCatching {
            Typeface.createFromAsset(assetContext.assets, assetPath(family, weight))
        }
        val typeface = fromAsset.getOrElse {
            fallbackTypeface(family, weight)
        }
        cache[key] = typeface
        if (HookLogger.traceEnabled) {
            HookLogger.i(
                TAG,
                "font resolved kind=asset family=$family weight=$weight " +
                    "path=${assetPath(family, weight)} ok=${fromAsset.isSuccess} " +
                    "weightOut=${typeface.weight} styleOut=${typeface.style}"
            )
        }
        return withSlant(typeface, italic)
    }

    private fun withSlant(typeface: Typeface, italic: Boolean): Typeface =
        if (italic) italicOf(typeface) else typeface

    /** 斜体变体:跟随系统字体按同一 wght 直接建斜体实例,其它字体交给系统派生。 */
    fun italicOf(typeface: Typeface): Typeface =
        HyperOsSystemFont.italicOf(typeface) ?: Typeface.create(typeface, Typeface.ITALIC)

    /**
     * 跟随系统:HyperOS 上走 [HyperOsSystemFont](按 MIUI 的可变字体坐标取 MiSans VF 实例,
     * Regular/Medium/Bold 分别对齐系统 medium/demibold/bold,并跟随系统「字重」滑块);
     * 其它 ROM 或反射失败时退回 Typeface.DEFAULT 的数值字重 400/500/700。
     */
    private fun resolveSystem(
        context: Context,
        weight: String,
        textSizeSp: Float,
        italic: Boolean
    ): Typeface {
        val configuration = runCatching { context.resources?.configuration }.getOrNull()
        HyperOsSystemFont.typeface(weight, textSizeSp, configuration, italic)?.let { return it }
        val weightValue = when (weight) {
            "Bold" -> 700
            "Medium" -> 500
            else -> 400
        }
        return runCatching { Typeface.create(Typeface.DEFAULT, weightValue, italic) }
            .getOrElse {
                Typeface.create(
                    "sans-serif",
                    if (weight == "Bold") Typeface.BOLD else Typeface.NORMAL
                )
            }
    }

    private fun resolveCustom(
        assetContext: Context,
        cacheContext: Context,
        family: String,
        weight: String
    ): Typeface {
        val id = CustomFontContract.fontIdOf(family) ?: run {
            if (HookLogger.traceEnabled) {
                HookLogger.i(TAG, "font resolved kind=custom-bad-id family=$family weight=$weight")
            }
            return fallbackTypeface(family, weight)
        }
        val version = customVersion(assetContext, cacheContext, family) ?: run {
            if (HookLogger.traceEnabled) {
                HookLogger.i(
                    TAG,
                    "font resolved kind=custom-no-version family=$family weight=$weight id=$id"
                )
            }
            return fallbackTypeface(family, weight)
        }
        val key = TypefaceKey(family, weight, version)
        cache[key]?.let { return it }
        val file = customFontFile(assetContext, cacheContext, family, id, version)
        val built = file?.let { customTypefaceFromFile(it, weight) }
        val typeface = built ?: fallbackTypeface(family, weight)
        cache[key] = typeface
        if (HookLogger.traceEnabled) {
            HookLogger.i(
                TAG,
                "font resolved kind=custom family=$family weight=$weight id=$id version=$version " +
                    "file=${file?.absolutePath ?: "none"} fileExists=${file?.exists() == true} " +
                    "fileSize=${file?.length() ?: -1L} built=${built != null} " +
                    "weightOut=${typeface.weight} styleOut=${typeface.style}"
            )
        }
        return typeface
    }

    /**
     * 自定义字体文件:应用的私有目录可读就直接用;SystemUI 读不到时经 Provider 取流并缓存到
     * 本进程可写的 cacheDir(文件名带版本号,字体更新后自然失效;同时清掉同前缀的历史副本
     * 避免无限增长)。
     *
     * 缓存位置不能只看 [cacheContext]:AOD 画布挂在 `com.miui.aod` 的窗口上下文上,HyperOS
     * 4.0.6 的 SystemUI 是独立 uid 时该包的 device-protected cacheDir 不可写
     * (open failed: ENOENT / cacheDirWritable=false),所以按 [fontCacheDirs] 的候选目录
     * 依次尝试,写成功且非空才算命中。
     */
    private fun customFontFile(
        assetContext: Context,
        cacheContext: Context,
        family: String,
        id: String,
        version: String
    ): File? {
        val local = CustomFontContract.fontFile(assetContext.filesDir, id)
        if (local.canRead()) return local
        val trace = HookLogger.traceEnabled
        val safeVersion = version.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        val fileName = "$CUSTOM_CACHE_PREFIX${id}_$safeVersion.ttf"
        val dirs = fontCacheDirs(cacheContext)
        val failures = ArrayList<String>(dirs.size)
        for (dir in dirs) {
            val target = File(dir, fileName)
            if (target.exists() && target.length() > 0L) {
                if (trace) {
                    HookLogger.i(TAG, "font file cached path=${target.absolutePath} bytes=${target.length()}")
                }
                return target
            }
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                failures += "dir=${dir.absolutePath} mkdir-failed"
                continue
            }
            var stage = "open"
            var failure: Throwable? = null
            val copied = runCatching {
                val stream = cacheContext.contentResolver
                    .openInputStream(CustomFontContract.customFontUri(family))
                    ?: return@runCatching false
                stream.use { input ->
                    stage = "write"
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                true
            }.onFailure { failure = it }.getOrDefault(false)
            if (!copied) {
                val reason = failure?.let { "${it.javaClass.name}:${it.message}" } ?: "open-null"
                failures += "dir=${dir.absolutePath} stage=$stage error=$reason " +
                    "dirWritable=${dir.canWrite()} targetExists=${target.exists()} " +
                    "targetBytes=${if (target.exists()) target.length() else -1L}"
                continue
            }
            if (trace) {
                HookLogger.i(TAG, "font file fetched path=${target.absolutePath} bytes=${target.length()}")
            }
            pruneStaleCopies(dir, target.name)
            return target
        }
        if (trace) {
            HookLogger.i(
                TAG,
                "font file fetch failed uri=${CustomFontContract.customFontUri(family)} " +
                    "candidates=${dirs.joinToString(",") { it.absolutePath }} " +
                    "failures=${failures.joinToString(" ; ")}"
            )
        }
        return null
    }

    /**
     * 字体副本候选缓存目录(按优先级),按系统代际分流:
     * - HyperOS 4.0.4 及更早:SystemUI 与 com.miui.aod 同为 system uid(1000),AOD 画布
     *   视图上下文(com.miui.aod 的 device-protected Context)的 cacheDir 可直接写,
     *   优先用它(与旧行为一致);
     * - HyperOS 4.0.6 起:SystemUI 以独立 app uid 运行(实测 10219),该 cacheDir 属于
     *   别的 uid 不可写(ENOENT / cacheDirWritable=false),优先用本进程 Application 或
     *   com.android.systemui 自己的 cacheDir(CE/DE)。
     *
     * 代际识别以 [PlatformVersion.isHyperOs406OrNewer] 为准(解析系统版本串,不依赖
     * SDK_INT);版本串读不到时退回运行时 uid 判别(Process.myUid() != SYSTEM_UID,
     * 与 AodLyricBridgeService / CallerValidator 的 SystemUI uid 动态解析同口径)。
     * 两代都保留全量候选依次尝试,cacheDir 失效时可继续回落。
     */
    private fun fontCacheDirs(cacheContext: Context): List<File> {
        val dirs = ArrayList<File>(4)
        fun add(dir: File?) {
            if (dir != null && dirs.none { it.absolutePath == dir.absolutePath }) dirs += dir
        }
        val viewCacheDir = runCatching { cacheContext.cacheDir }.getOrNull()
        val ownCacheDir = runCatching {
            (cacheContext.applicationContext ?: cacheContext).cacheDir
        }.getOrNull()
        val systemUiContext = runCatching {
            cacheContext.createPackageContext("com.android.systemui", 0)
        }.getOrNull()
        val systemUiCacheDir = runCatching { systemUiContext?.cacheDir }.getOrNull()
        val systemUiDeCacheDir = runCatching {
            systemUiContext?.createDeviceProtectedStorageContext()?.cacheDir
        }.getOrNull()
        val isolatedSystemUi = PlatformVersion.isHyperOs406OrNewer ||
            android.os.Process.myUid() != android.os.Process.SYSTEM_UID
        if (isolatedSystemUi) {
            // HyperOS 4.0.6+:SystemUI 独立 uid,AOD 视图上下文 cacheDir 不属于本进程。
            add(ownCacheDir)
            add(systemUiCacheDir)
            add(systemUiDeCacheDir)
            add(viewCacheDir)
        } else {
            // HyperOS 4.0.4 及更早:与 com.miui.aod 同为 system uid,视图 cacheDir 可用。
            add(viewCacheDir)
            add(ownCacheDir)
            add(systemUiCacheDir)
            add(systemUiDeCacheDir)
        }
        return dirs
    }

    /**
     * 自定义字体按字重从字体文件构建,不走 `Typeface.create(base, style)` 二次派生。
     *
     * HyperOS 的 `createFromFile` 会把 MiSans/MiPro 可变字体族追加进字体族集合(族名改写为
     * `fallback-font`),`Typeface.create` 又被 `FontManagerStub.getReplacedFontWithStyle`
     * 接管;请求 `BOLD` 时系统可变字体族的字重匹配胜过只有常规字重的自定义字体,正在播放的
     * 歌词行(用用户字重)于是回落成系统字体,而固定 Regular 的其余行仍是自定义字体。
     *
     * 直接从字体文件构造:`setWeight(700)` 声明字重;可变字体(带 wght 轴)再设 `wght=700`
     * 真正变粗;静态单字重字体保持文件本身字形,也不会被换成系统字体。
     */
    private fun customTypefaceFromFile(file: File, weight: String): Typeface? {
        if (weight != "Bold") return runCatching { Typeface.createFromFile(file) }.getOrNull()
        return runCatching {
            val builder = Font.Builder(file).setWeight(BOLD_WEIGHT)
            if (hasWeightAxis(file)) {
                builder.setFontVariationSettings("'wght' $BOLD_WEIGHT")
            }
            val font = builder.build()
            Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
                .setSystemFallback("sans-serif")
                .setStyle(FontStyle(BOLD_WEIGHT, FontStyle.FONT_SLANT_UPRIGHT))
                .build()
        }.getOrNull() ?: runCatching { Typeface.createFromFile(file) }.getOrNull()
    }

    /** 字体文件是否带可变 `wght` 轴(只有可变字体才设 wght 坐标,静态字体设了会构建失败)。 */
    private fun hasWeightAxis(file: File): Boolean = runCatching {
        Font.Builder(file).build().axes?.any { it.tag == "wght" } == true
    }.getOrDefault(false)

    fun invalidateCustomCache() {
        customVersionCache.clear()
    }

    fun customVersion(context: Context, cacheContext: Context, family: String): String? {
        val id = CustomFontContract.fontIdOf(family) ?: return null
        val now = System.currentTimeMillis()
        customVersionCache[id]?.let { (fetchedAt, version) ->
            if (now - fetchedAt < CUSTOM_VERSION_TTL_MS) return version
        }
        val local = CustomFontContract.fontFile(context.filesDir, id)
        val version = if (local.canRead()) {
            "${local.lastModified()}_${local.length()}"
        } else {
            queryProviderVersion(cacheContext, family)
        }
        customVersionCache[id] = now to version
        return version
    }

    private fun queryProviderVersion(cacheContext: Context, family: String): String? = runCatching {
        // Provider 的 call() 只拿得到 arg、拿不到 URI;字体 id 必须走 arg。
        // 传 null 会被 Provider 当成历史单槽 custom.ttf,多字体 id 永远查不到版本,
        // 最终静默回退默认字体(预览正常、实机不生效)。
        val id = CustomFontContract.fontIdOf(family) ?: return@runCatching null
        val result = cacheContext.contentResolver.call(
            CustomFontContract.customFontUri(family),
            CustomFontContract.METHOD_VERSION,
            id,
            null
        )
        result?.getString(CustomFontContract.EXTRA_VERSION)
    }.getOrNull()

    private fun pruneStaleCopies(dir: File, keepName: String) {
        runCatching {
            dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(CUSTOM_CACHE_PREFIX) && it.name != keepName }
                ?.forEach { it.delete() }
        }
    }

    private fun fallbackTypeface(family: String, weight: String): Typeface {
        val fallback = if (family == "apple") "sans-serif" else "sans-serif-medium"
        return Typeface.create(fallback, if (weight == "Bold") Typeface.BOLD else Typeface.NORMAL)
    }

    internal fun assetPath(family: String, weight: String): String = when {
        family == "noto" -> "fonts/NotoSans-" + when (weight) {
            "Bold" -> "Bold"
            "Medium" -> "Medium"
            else -> "Regular"
        } + ".ttf"
        family == FAMILY_NOTO_SC -> "fonts/NotoSansSC-" + when (weight) {
            "Bold" -> "Bold"
            else -> "Regular"
        } + ".ttf"
        family == "apple" ->
            if (weight == "Regular") "fonts/lyrics_medium.ttf" else "fonts/sf-pro-display-bold.ttf"
        weight == "Bold" -> "fonts/sf-pro-display-bold.ttf"
        else -> "fonts/spotifymix-medium.ttf"
    }

    private const val CUSTOM_CACHE_PREFIX = "custom_font_"
    private const val BOLD_WEIGHT = 700
    private const val TAG = "LyricTypefaceResolver"
}
