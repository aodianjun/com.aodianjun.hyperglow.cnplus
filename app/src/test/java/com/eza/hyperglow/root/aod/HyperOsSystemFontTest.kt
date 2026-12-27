package com.eza.hyperglow.root.aod

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * HyperOS「跟随系统」的纯函数守卫:语义字重档位、文字大小档位与系统字重滑块的取值规则。
 *
 * 档位表按 OS4.0.4.0 的 miui-framework(反射读到并实测标定)原样内联,用来钉死
 * Regular/Medium/Bold 在默认滑块下应落在的 wght;MIUI 改表时本测试不会红,但能保证
 * 我们这侧的语义字重选择不再漂移。
 */
class HyperOsSystemFontTest {
    /** FontWght.WEIGHT_ARRAY / MIUI_WGHT:标称字重 → 档位下标 → MiSans VF 的 wght。 */
    private val weightArray = intArrayOf(100, 200, 300, 350, 400, 500, 700, 800, 900, 950)
    private val miuiWght = intArrayOf(150, 200, 250, 305, 330, 380, 450, 520, 630, 700)

    /** FontWght.getWeightIdx:取第一个不小于该字重的档;≥950 取末档。 */
    private fun weightIndex(weight: Int): Int {
        if (weight >= 950) return weightArray.lastIndex
        return weightArray.indexOfFirst { weight <= it }
    }

    private fun axis(weight: String, adjustment: Int = Int.MAX_VALUE): Int =
        miuiWght[weightIndex(HyperOsSystemFont.semanticWeight(weight, adjustment))]

    @Test
    fun regularMatchesHleFollowSystemAndMediumMatchesMediaCardTitle() {
        // HLE follow-system 的语义字重是 450 → mipro-medium 档;媒体卡原生歌名是 demibold(450)。
        assertEquals(380, axis("Regular"))
        assertEquals(450, axis("Medium"))
        // Bold 必须是真正的粗体,不能停在 demibold(旧实现 Typeface.create(DEFAULT, 700) 只有 450)。
        assertEquals(630, axis("Bold"))
    }

    @Test
    fun semanticWeightAddsFontWeightAdjustmentAndIgnoresUndefined() {
        assertEquals(450, HyperOsSystemFont.semanticWeight("Regular", Int.MAX_VALUE))
        assertEquals(450, HyperOsSystemFont.semanticWeight("Regular", 0))
        assertEquals(500, HyperOsSystemFont.semanticWeight("Regular", 50))
        assertEquals(650, HyperOsSystemFont.semanticWeight("Medium", -50))
        assertEquals(1000, HyperOsSystemFont.semanticWeight("Bold", 200))
        assertEquals(1, HyperOsSystemFont.semanticWeight("Regular", -2000))
    }

    @Test
    fun sizeGradeFollowsMiuiRules() {
        assertEquals(1, HyperOsSystemFont.sizeGrade(0f))
        assertEquals(0, HyperOsSystemFont.sizeGrade(8f))
        assertEquals(0, HyperOsSystemFont.sizeGrade(11.9f))
        assertEquals(1, HyperOsSystemFont.sizeGrade(12f))
        assertEquals(1, HyperOsSystemFont.sizeGrade(20f))
        assertEquals(2, HyperOsSystemFont.sizeGrade(20.1f))
        assertEquals(2, HyperOsSystemFont.sizeGrade(36f))
    }

    @Test
    fun scalePrefersProcessConfigurationThenStaticThenDefault() {
        assertEquals(80, HyperOsSystemFont.resolveScale(configScale = 80, staticScale = 50))
        assertEquals(30, HyperOsSystemFont.resolveScale(configScale = null, staticScale = 30))
        assertEquals(HyperOsSystemFont.DEFAULT_SCALE, HyperOsSystemFont.resolveScale(null, null))
        assertEquals(100, HyperOsSystemFont.resolveScale(configScale = 500, staticScale = null))
        assertEquals(0, HyperOsSystemFont.resolveScale(configScale = -5, staticScale = null))
    }
}
