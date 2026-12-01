package com.eza.hyperglow.producer

import com.eza.hyperglow.bridge.SpicyBridgeDocument
import com.eza.hyperglow.bridge.SpicyBridgeRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResponseCreditPolicyTest {

    private fun row(
        text: String,
        startMs: Long,
        endMs: Long,
        fillEndMs: Long = endMs,
        role: String = "LEAD"
    ): SpicyBridgeRow = SpicyBridgeRow(
        role = role,
        startMs = startMs,
        endMs = endMs,
        fillEndMs = fillEndMs,
        alignedRight = false,
        text = text,
        romanized = "",
        translated = "",
        words = emptyList()
    )

    private fun document(
        responseCredit: String,
        rows: List<SpicyBridgeRow> = listOf(row("最后一句", 10_000L, 12_000L))
    ): SpicyBridgeDocument = SpicyBridgeDocument(
        producerId = "spicy",
        generation = 1,
        trackUri = "spotify:track:test",
        provider = "spotify",
        language = "zh",
        type = "syllable",
        durationMs = 120_000L,
        processingVersion = 1,
        rows = rows,
        responseCredit = responseCredit
    )

    @Test
    fun blankOrMissingCreditNeverTakesOver() {
        assertNull(responseCreditLineAt(document(""), 12_000L))
        assertNull(responseCreditLineAt(null, 12_000L))
    }

    @Test
    fun creditAppearsOnlyAfterTheLastLeadVocalEnds() {
        val doc = document("作词 某某\n作曲 某某")
        assertNull(responseCreditLineAt(doc, 11_999L))
        assertEquals("作词 某某\n作曲 某某", responseCreditLineAt(doc, 12_000L))
    }

    @Test
    fun creditWindowIsTenSecondsLong() {
        val doc = document("署名")
        assertEquals("署名", responseCreditLineAt(doc, 12_000L + RESPONSE_CREDIT_VISIBLE_MS - 1))
        assertNull(responseCreditLineAt(doc, 12_000L + RESPONSE_CREDIT_VISIBLE_MS))
    }

    @Test
    fun anchorUsesTheClampedFillEnd() {
        // fillEndMs 越过行尾时以 min(fillEnd, end) 作锚:行尾 5s,填充写到 9.9s 不算数。
        val doc = document(
            "署名",
            rows = listOf(row("领唱", 1_000L, 5_000L, fillEndMs = 9_900L))
        )
        assertNull(responseCreditLineAt(doc, 4_999L))
        assertEquals("署名", responseCreditLineAt(doc, 5_000L))
    }

    @Test
    fun backgroundRowsDoNotAnchorTheCredit() {
        // 只有非 LEAD 行(伴唱/间奏)时不接管:没有领唱结束点就没有尾奏起点。
        val doc = document(
            "署名",
            rows = listOf(
                row("回声", 1_000L, 2_000L, role = "BACKGROUND"),
                row("", 3_000L, 4_000L)
            )
        )
        assertNull(responseCreditLineAt(doc, 2_000L))
        assertNull(responseCreditLineAt(doc, 10_000L))
    }

    @Test
    fun noLeadRowsAtAllYieldsNoAnchor() {
        assertNull(responseCreditLineAt(document("署名", rows = emptyList()), 12_000L))
    }
}
