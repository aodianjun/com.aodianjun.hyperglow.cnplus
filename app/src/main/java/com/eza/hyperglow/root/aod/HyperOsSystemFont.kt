package com.eza.hyperglow.root.aod

import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * HyperOS「跟随系统」字体:按 MIUI 自己的可变字体坐标取 MiSans VF 实例。
 *
 * 直接 `Typeface.create(Typeface.DEFAULT, w, false)` 拿到的是 fonts.xml 的标称字重
 * (400/500/700),HyperOS 把它们压成 wght 330/380/450 —— 其中 Regular 比系统 UI 自己的
 * 文字细(锁屏媒体卡歌名/歌手是 mipro-demibold = 450),也比 HLE 的 follow-system
 * (wght 380)细,表现为「选了跟随系统但不像系统字体」。
 *
 * 这里复刻 HLE IslandSystemFontWeight 的做法:反射 `miui.util.font.FontWght` 的档位表和
 * `miui.util.TypefaceHelper` 的字体路径,按语义字重 + 文字大小档位 + 用户「字重」滑块
 * (key_miui_font_weight_scale)算出 wght,直接从 MiSansVF.ttf 建实例。建出来的 Typeface
 * 不再被 MIUI 的 Paint 钩子二次替换(实测 wght 即最终值)。非 HyperOS 机型或反射失败
 * 返回 null,由 [LyricTypefaceResolver] 走 AOSP 回退。
 *
 * 二进制名已对 OS4.0.4.0 的 miui-framework.jar classes.dex 核对(2026-12-27)。
 */
internal object HyperOsSystemFont {
    /** 系统字重滑块(设置 → 显示 → 字体 → 字重)的默认档位。 */
    const val DEFAULT_SCALE = 50

    private const val SETTINGS = "miui.util.font.FontSettings"
    private const val TYPE = "miui.util.font.FontType"
    private const val WEIGHT = "miui.util.font.FontWght"
    private const val HELPER = "miui.util.TypefaceHelper"
    private const val MIUI_CONFIGURATION = "android.content.res.MiuiConfiguration"
    private const val CONFIG_SCALE = "key_var_font_scale"

    /** 每个文字大小档位交给 getScaleWght 的代表字号:该函数只按档位取规则,不连续取值。 */
    private val GRADE_SAMPLE_SP = floatArrayOf(8f, 16f, 24f)

    private data class CacheKey(
        val weight: String,
        val italic: Boolean,
        val adjustment: Int,
        val scale: Int,
        val grade: Int,
        val path: String
    )

    private data class Api(
        val settings: Class<*>,
        val scaleField: Field,
        val type: Any,
        val load: Method,
        val index: Method,
        val scale: Method,
        val path: Method
    )

    private val cache = ConcurrentHashMap<CacheKey, Typeface>()

    private class Produced(val weight: Int, val axis: Int, val path: String)

    /** 本对象建出的正体实例 → 建它用的参数,供 [italicOf] 按同一 wght 生成斜体。 */
    private val produced = ConcurrentHashMap<Typeface, Produced>()
    private val italics = ConcurrentHashMap<Typeface, Typeface>()

    private val api: Api? by lazy {
        runCatching { resolveApi() }.getOrNull()
    }

    private val configurationFields: Pair<Field, Field>? by lazy {
        runCatching {
            val extraConfig = Configuration::class.java.getDeclaredField("extraConfig").apply { isAccessible = true }
            val extraData = Class.forName(MIUI_CONFIGURATION).getDeclaredField("extraData").apply { isAccessible = true }
            extraConfig to extraData
        }.getOrNull()
    }

    private fun resolveApi(): Api {
        val settings = Class.forName(SETTINGS)
        val type = Class.forName(TYPE)
        val weight = Class.forName(WEIGHT)
        fun static(owner: Class<*>, name: String, result: Class<*>, vararg args: Class<*>) =
            owner.getDeclaredMethod(name, *args).apply {
                check(Modifier.isStatic(modifiers) && returnType == result) { "unexpected $name" }
                isAccessible = true
            }
        return Api(
            settings = settings,
            scaleField = settings.getDeclaredField("sFontScale").apply {
                check(Modifier.isStatic(modifiers) && type == Int::class.javaPrimitiveType) { "unexpected sFontScale" }
                isAccessible = true
            },
            type = requireNotNull(type.enumConstants).first { (it as Enum<*>).name == "MIUI" },
            load = static(settings, "loadFontSetting", Boolean::class.javaPrimitiveType!!),
            index = static(
                weight, "getWeightIdx",
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!, type
            ),
            scale = static(
                weight, "getScaleWght",
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Float::class.javaPrimitiveType!!, type
            ),
            path = static(Class.forName(HELPER), "getFontPath", String::class.java, type)
        )
    }

    /**
     * 语义字重 → MIUI 档位:getWeightIdx 取「第一个不小于该值」的档,所以 450 落在
     * mipro-medium 档(默认滑块下 wght 380,与 HLE follow-system 一致),700 落在
     * mipro-demibold 档(450,媒体卡原生标题同款),900 落在 mipro-bold 档(630)。
     * [fontWeightAdjustment] 为 AOSP 的 Configuration.fontWeightAdjustment,未定义时按 0。
     */
    internal fun semanticWeight(weight: String, fontWeightAdjustment: Int): Int {
        val base = when (weight) {
            "Bold" -> 900
            "Medium" -> 700
            else -> 450
        }
        val adjustment = if (fontWeightAdjustment == UNDEFINED_ADJUSTMENT) 0 else fontWeightAdjustment
        return (base + adjustment).coerceIn(1, 1000)
    }

    /** 复刻 FontScaleRules.getSizeGrade:0 小字(<12dp),1 常规,2 大字(>20dp)。 */
    internal fun sizeGrade(textSizeSp: Float): Int = when {
        textSizeSp > 20f -> 2
        textSizeSp > 0f && textSizeSp < 12f -> 0
        else -> 1
    }

    /** 系统字重档位:优先进程配置里的 key_var_font_scale,其次框架维护的 FontSettings.sFontScale。 */
    internal fun resolveScale(configScale: Int?, staticScale: Int?): Int =
        (configScale ?: staticScale ?: DEFAULT_SCALE).coerceIn(0, 100)

    private fun configurationScale(configuration: Configuration?): Int? = runCatching {
        val fields = configurationFields ?: return null
        val extra = fields.first.get(configuration) ?: return null
        val data = fields.second.get(extra) as? android.os.Bundle ?: return null
        if (data.containsKey(CONFIG_SCALE)) data.getInt(CONFIG_SCALE).takeIf { it in 0..100 } else null
    }.getOrNull()

    /**
     * 返回跟随系统的 MiSans VF 实例;非 HyperOS、字体文件不可读或反射失败时返回 null。
     * 结果按(字重、斜体、字重修正、系统档位、文字大小档位、字体路径)缓存。
     * MiSans VF 没有斜体轴,[italic] 只声明样式,由绘制侧合成倾斜,与系统 TextView 一致。
     */
    fun typeface(
        weight: String,
        textSizeSp: Float,
        configuration: Configuration?,
        italic: Boolean = false
    ): Typeface? {
        val api = api ?: return null
        val adjustment = configuration?.fontWeightAdjustment ?: UNDEFINED_ADJUSTMENT
        val semantic = semanticWeight(weight, adjustment)
        val grade = sizeGrade(textSizeSp)
        val sampleSp = GRADE_SAMPLE_SP[grade]
        return runCatching {
            val path = api.path.invoke(null, api.type) as? String ?: return@runCatching null
            if (!File(path).canRead()) return@runCatching null
            synchronized(api.settings) {
                val scale = resolveScale(configurationScale(configuration), api.scaleField.getInt(null))
                val key = CacheKey(weight, italic, adjustment, scale, grade, path)
                cache[key]?.let { return@synchronized it }
                val previous = api.scaleField.getInt(null)
                try {
                    // 与 HLE 同样只在首次同步一次系统设置,之后由框架的 onMiuiFontChanged 维护。
                    if (!settingsLoaded) {
                        api.load.invoke(null)
                        settingsLoaded = true
                    }
                    api.scaleField.setInt(null, scale)
                    val index = api.index.invoke(null, semantic, false, api.type) as Int
                    val axis = api.scale.invoke(null, index, sampleSp, api.type) as Int
                    build(path, semantic, axis, italic)
                } finally {
                    api.scaleField.setInt(null, previous)
                }.also { cache[key] = it }
            }
        }.getOrNull()
    }

    /**
     * [typeface] 若是本对象建出的正体实例,返回同一 wght 的斜体实例;否则返回 null,由调用方
     * 走 `Typeface.create(tf, ITALIC)`。系统派生会经 MIUI 钩子按档位名重算字重,把 380 打回 330。
     */
    fun italicOf(typeface: Typeface): Typeface? {
        val source = produced[typeface] ?: return null
        return italics.getOrPut(typeface) { build(source.path, source.weight, source.axis, italic = true) }
    }

    private fun build(path: String, weight: Int, axis: Int, italic: Boolean): Typeface {
        val slant = if (italic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT
        val font = Font.Builder(File(path))
            .setWeight(weight)
            .setSlant(slant)
            .setFontVariationSettings("'wght' $axis")
            .build()
        val typeface = Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
            .setSystemFallback("sans-serif")
            .setStyle(FontStyle(weight, slant))
            .build()
        if (!italic) produced[typeface] = Produced(weight, axis, path)
        return typeface
    }

    /** Configuration.FONT_WEIGHT_ADJUSTMENT_UNDEFINED 的本机取值,不引用隐藏常量。 */
    private const val UNDEFINED_ADJUSTMENT = Int.MAX_VALUE

    @Volatile
    private var settingsLoaded = false
}
