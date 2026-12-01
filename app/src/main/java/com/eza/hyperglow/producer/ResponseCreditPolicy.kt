package com.eza.hyperglow.producer

import com.eza.hyperglow.bridge.SpicyBridgeDocument

/**
 * 尾奏应答署名（responseCredit）的展示窗口：最后一句领唱结束后 10 秒内。
 *
 * 上游 amarinne/hyperglow v0.4 `ResponseCreditOutroPolicy` 同口径；CN+ 侧改为纯函数，
 * 由 Spicy 生产者在每次取样时按当前位置判定（生产者每拍都会重算，不需要额外的会话计时）。
 */
internal const val RESPONSE_CREDIT_VISIBLE_MS = 10_000L

/**
 * 最后一句「领唱」的结束时间：只统计 role=LEAD 且文本非空的行，取 min(fillEndMs, endMs)
 * （与渲染侧的行窗钳制一致）。没有领唱行时返回 0，表示整份文档没有可用的尾奏锚点。
 */
internal fun lastLeadVocalEndMs(document: SpicyBridgeDocument): Long =
    document.rows.maxOfOrNull { row ->
        if (row.role == "LEAD" && row.text.isNotBlank()) minOf(row.fillEndMs, row.endMs) else 0L
    } ?: 0L

/**
 * 当前位置是否落在尾奏署名窗口内；命中时返回要整段展示的文本。
 *
 * 规则：
 * - 文档缺省或 `responseCredit` 为空 → 不接管（旧文档行为不变）；
 * - 位置早于最后一句领唱结束 → 不接管；
 * - 位置在 [lastLeadVocalEndMs] 起 [RESPONSE_CREDIT_VISIBLE_MS] 内 → 展示整段署名。
 *
 * 只做位置判定：seek 回窗口外会立即让位，seek 进窗口则直接展示（上游按 elapsed 计时，
 * 语义等价且更简单）。
 */
internal fun responseCreditLineAt(
    document: SpicyBridgeDocument?,
    positionMs: Long
): String? {
    if (document == null) return null
    val credit = document.responseCredit.takeIf { it.isNotBlank() } ?: return null
    val lastVocalEndMs = lastLeadVocalEndMs(document)
    if (lastVocalEndMs <= 0L) return null
    if (positionMs < lastVocalEndMs) return null
    if (positionMs >= lastVocalEndMs + RESPONSE_CREDIT_VISIBLE_MS) return null
    return credit
}
