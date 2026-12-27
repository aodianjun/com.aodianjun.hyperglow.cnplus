package com.eza.hyperglow.root.aod

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import com.eza.hyperglow.customization.CustomFontContract
import com.eza.hyperglow.root.HookLogger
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
    const val FAMILY_CUSTOM = CustomFontContract.FAMILY_CUSTOM

    private const val CUSTOM_VERSION_TTL_MS = 10_000L

    // 版本缓存按字体 id 分键:多字体共存时,同一 TTL 窗口内切换字体不能串版本。
    private val customVersionCache = ConcurrentHashMap<String, Pair<Long, String?>>()

    fun resolve(
        assetContext: Context,
        family: String,
        weight: String,
        cacheContext: Context = assetContext
    ): Typeface {
        if (CustomFontContract.isCustomFontFamily(family)) {
            return resolveCustom(assetContext, cacheContext, family, weight)
        }
        val key = TypefaceKey(family, weight)
        cache[key]?.let { return it }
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
        return typeface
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
     * [cacheContext] 自己的 cacheDir(文件名带版本号,字体更新后自然失效;同时清掉同前缀的
     * 历史副本避免无限增长)。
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
        return runCatching {
            val safeVersion = version.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            val target = File(cacheContext.cacheDir, "$CUSTOM_CACHE_PREFIX${id}_$safeVersion.ttf")
            if (!target.exists()) {
                val copied = runCatching {
                    val stream = cacheContext.contentResolver
                        .openInputStream(CustomFontContract.customFontUri(family))
                        ?: return@runCatching false
                    stream.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    true
                }.getOrDefault(false)
                if (!copied) return@runCatching null
                pruneStaleCopies(cacheContext, target.name)
            }
            target
        }.getOrNull()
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

    private fun pruneStaleCopies(cacheContext: Context, keepName: String) {
        runCatching {
            cacheContext.cacheDir.listFiles()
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
