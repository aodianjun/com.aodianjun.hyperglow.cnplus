package com.eza.hyperglow.root.aod

import com.eza.hyperglow.customization.LYRIC_AUTO_SIZE_MAX_PERCENT_MAX
import com.eza.hyperglow.customization.LYRIC_AUTO_SIZE_MAX_PERCENT_MIN
import com.eza.hyperglow.customization.LYRIC_AUTO_SIZE_MIN_PERCENT_MAX
import com.eza.hyperglow.customization.LYRIC_AUTO_SIZE_MIN_PERCENT_MIN

/**
 * 主歌词自适应大小的目标行数:
 * - Clip 模式布局恒单行 → 目标 1 行(缩到单行放得下);
 * - Wrap 模式取「歌词行数」1..5;
 * - 「不限制」(0)没有行数上限可适配,返回 0 表示不介入。
 */
internal fun lyricAutoSizeTargetLines(overflow: String, lineLimit: Int): Int = when {
    overflow == "Clip" -> 1
    lineLimit in 1..5 -> lineLimit
    else -> 0
}

/** 某字号倍率下的主歌词布局探针结果(实机与预览同构,喂给共享拟合算法)。 */
internal data class LyricAutoSizeProbe(
    val lineCount: Int,
    /** 所有行宽都不超过可用宽(临界「刚好凑成整行」由调用方给 0.5px 容差)。 */
    val fitsWidth: Boolean,
    /** 末行可见字数(字母/数字/汉字等,忽略空白与标点)。 */
    val lastLineVisibleChars: Int
)

/**
 * 主歌词自适应缩放系数(纯函数,可 JVM 单测):在允许字号范围内,综合「行数适配」与
 * 「末行不成孤字」选择字号:
 * 1. 上限能放进目标行数且末行不是孤字(多行时末行可见字数 <=1)→ 直接用上限(默认 100%
 *    即基准字号;用户调高上限时短句可放大填充);
 * 2. 上限/最佳适配字号出现「一行满、下一行只有一个字」时,在范围内逐档尝试更少行数的最大
 *    适配字号(目标 N-1、N-2 … 1):优先拿到「刚好凑成整行/多行较满」的排版,避免末行
 *    孤字;若范围内都避免不了,回退到最初的行数适配字号;
 * 3. 范围内下限都放不下目标行数 → 取下限(接受溢出/裁切,不无限缩小);
 * 4. 关闭/无目标行/参数非法 → 返回 1f 不介入。
 *
 * 每个候选字号只调用一次 [layoutAt](调用方内部按需缓存布局)。字号单调 ⇒ 同一目标行数下
 * 行数单调,bisection 稳定;孤字检查只影响目标行数档位选择,不改动最终布局引擎。
 */
internal fun adaptiveLyricFitScale(
    enabled: Boolean,
    minPercent: Int,
    maxPercent: Int,
    targetLines: Int,
    layoutAt: (scale: Float) -> LyricAutoSizeProbe
): Float {
    if (!enabled || targetLines < 1) return 1f
    val first = minPercent.coerceIn(
        LYRIC_AUTO_SIZE_MIN_PERCENT_MIN,
        LYRIC_AUTO_SIZE_MIN_PERCENT_MAX
    ) / 100f
    val second = maxPercent.coerceIn(
        LYRIC_AUTO_SIZE_MAX_PERCENT_MIN,
        LYRIC_AUTO_SIZE_MAX_PERCENT_MAX
    ) / 100f
    val minScale = minOf(first, second)
    val maxScale = maxOf(first, second)
    if (!minScale.isFinite() || !maxScale.isFinite() || minScale <= 0f || maxScale < minScale) {
        return 1f
    }
    val cache = HashMap<Float, LyricAutoSizeProbe>(16)
    fun probeAt(scale: Float): LyricAutoSizeProbe =
        cache.getOrPut(scale) { layoutAt(scale) }
    fun fits(probe: LyricAutoSizeProbe, target: Int): Boolean =
        probe.lineCount in 1..target && probe.fitsWidth
    fun isOrphan(probe: LyricAutoSizeProbe): Boolean =
        probe.lineCount > 1 && probe.lastLineVisibleChars <= 1
    fun fitFor(target: Int): Float {
        if (target < 1) return 1f
        val maxProbe = probeAt(maxScale)
        if (fits(maxProbe, target)) return maxScale
        val minProbe = probeAt(minScale)
        if (!fits(minProbe, target)) return minScale
        var low = minScale
        var high = maxScale
        repeat(LYRIC_FIT_BISECTION_STEPS) {
            val mid = (low + high) / 2f
            if (fits(probeAt(mid), target)) low = mid else high = mid
        }
        return low
    }

    val primary = fitFor(targetLines)
    val primaryProbe = probeAt(primary)
    if (!isOrphan(primaryProbe)) return primary
    // 末行孤字:在范围内尝试更少行数的最大适配字号(更容易凑成较满的行/单行)。
    for (target in targetLines - 1 downTo 1) {
        val candidate = fitFor(target)
        val probe = probeAt(candidate)
        if (fits(probe, targetLines) && !isOrphan(probe)) return candidate
    }
    return primary
}

/** 与辅助行拟合相同的二分步数:区间压到 ~1e-3 内,足以落在字号显示精度之下。 */
private const val LYRIC_FIT_BISECTION_STEPS = 12
