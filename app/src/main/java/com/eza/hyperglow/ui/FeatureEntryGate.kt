/*
 * Copyright 2026 juren233 (HyperLyrics Enhanced)
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Adapted for HyperGlow CN+ ui/FeatureEntryGate.kt. This project is distributed under GPL-3.0; this file
 * retains the original Apache-2.0 notice.
 */
package com.eza.hyperglow.ui

/** 功能入口开关变化后，功能自身开关与暂存值的落点。 */
internal data class FeatureEntryGateOutcome(
    /** 需要写入功能自身开关的值；null 表示保持原值不变。 */
    val featureValue: Boolean? = null,
    /** 需要写入的暂存值；null 表示不写入。 */
    val stashValue: Boolean? = null,
    /** 是否需要清除暂存值。 */
    val clearStash: Boolean = false,
)

/**
 * 「功能入口」的停用与恢复规则。
 *
 * 关闭入口时功能整体停用，但用户自己的设置在关闭期间原样暂存，重新打开入口后恢复，
 * 因此关闭入口不会丢失关闭前的任何设置。当前 HyperGlow 尚未单列功能入口页，本规则先作为
 * 纯逻辑供后续按设备/品牌裁剪入口时复用，行为与 HyperLyrics Enhanced 对齐。
 */
internal object FeatureEntryGate {
    private const val STASH_PREFIX = "feature_entry_stash_"

    fun stashKey(featureKey: String): String = STASH_PREFIX + featureKey

    fun resolveOnEntryToggle(
        entryEnabled: Boolean,
        currentFeatureValue: Boolean,
        stashedValue: Boolean?,
    ): FeatureEntryGateOutcome = if (entryEnabled) {
        if (stashedValue == null) {
            // 未因入口关闭而停用过：功能开关保持原值，什么都不用写。
            FeatureEntryGateOutcome()
        } else {
            // 恢复入口关闭前的设置，并清理暂存。
            FeatureEntryGateOutcome(featureValue = stashedValue, clearStash = true)
        }
    } else {
        // 关闭入口：把功能自身开关置为停用；已有暂存时保留最早的值。
        FeatureEntryGateOutcome(
            featureValue = false,
            stashValue = stashedValue ?: currentFeatureValue,
        )
    }
}
