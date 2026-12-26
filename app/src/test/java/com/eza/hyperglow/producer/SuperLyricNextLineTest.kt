package com.eza.hyperglow.producer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [SuperLyricLyricProducer]'s next-line mapping and channel staleness override.
 *
 * SuperLyricApi 4.0 的 v4 帧本身携带整首 [com.hchen.superlyricapi.model.Lyric]，下一行直接
 * 从 `index + 1` 取；旧 3.x 的 `secondary` 语义由 SDK 的 LegacyTransport 归一，producer
 * 不再自己推断。这里钉住下一行文本/起点与行事件通道的 stale 窗口。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SuperLyricNextLineTest {

    private val producer = SuperLyricLyricProducer { 0L }

    @Test
    fun nextLineComesFromFollowingRowWithOwnStartTime() {
        val lyric = slLyric(
            id = "netease:next-1",
            title = "Test Song",
            artist = "Test Artist",
            lines = listOf(
                slLine("current line", 10_000L, 12_000L),
                slLine("next line", 12_500L, 14_000L)
            )
        )

        producer.listener.onLyric(slView(lyric, index = 0, position = 10_000L))

        val state = producer.state.value
        assertEquals("next line", state?.nextLine)
        assertEquals(12_500L, state?.nextLineStartMs)
        assertEquals("current line", state?.line)
    }

    @Test
    fun lastRowHasNoNextStart() {
        // 末行没有下一行:nextLine 诚实留空,nextLineStartMs 为 null(4.0 帧没有可推断的
        // 「下一行起点」,渲染端按 null 处理)。
        val lyric = slLyric(
            id = "netease:next-2",
            title = "Test Song",
            artist = "Test Artist",
            lines = listOf(slLine("only line", 10_000L, 12_000L))
        )

        producer.listener.onLyric(slView(lyric, index = 0, position = 10_000L))

        val state = producer.state.value
        assertEquals("", state?.nextLine)
        assertNull(state?.nextLineStartMs)
    }

    @Test
    fun zeroTimedRowKeepsNullNextStart() {
        val lyric = slLyric(
            id = "netease:next-3",
            title = "Test Song",
            artist = "Test Artist",
            lines = listOf(slLine("current line", 0L, 0L))
        )

        producer.listener.onLyric(slView(lyric, index = 0, position = 0L))

        assertNull(producer.state.value?.nextLineStartMs)
    }

    @Test
    fun lineEventChannelUsesWiderStalenessWindow() {
        // SuperLyric 只在行/状态变化时推送:间奏/疏歌词的正常行间隔 > 3s,若沿用统一的 3s
        // staleAfterMs,arbiter 会在歌中把本通道误判为死源并抖动回退链。
        val lyric = slLyric(
            id = "netease:next-4",
            title = "Test Song",
            artist = "Test Artist",
            lines = listOf(slLine("current line", 10_000L, 12_000L))
        )

        producer.listener.onLyric(slView(lyric, index = 0, position = 10_000L))

        val state = producer.state.value
        assertEquals(SuperLyricLyricProducer.LINE_EVENT_STALE_AFTER_MS, state?.staleAfterMs)
        assertTrue(state != null && state.staleAfterMs > LyricProducerState.STALE_AFTER_MS)
    }

    @Test
    fun upcomingLinesComeFromFollowingRowsUpToFive() {
        // 多行栈「未唱几行」:从下一行起连续取非空行,最多 5 条,第 1 条与 nextLine 同源;
        // 此前本通道只填 nextLine,仲裁选中 SuperLyric 时锁屏未唱永远只剩一行。
        val lyric = slLyric(
            id = "netease:upcoming-1",
            title = "Test Song",
            artist = "Test Artist",
            lines = listOf(
                slLine("current line", 10_000L, 12_000L),
                slLine("next line", 12_500L, 14_000L),
                slLine("second upcoming", 14_500L, 16_000L),
                slLine("", 16_500L, 17_000L),
                slLine("third upcoming", 17_500L, 18_000L),
                slLine("fourth upcoming", 18_500L, 19_000L),
                slLine("fifth upcoming", 19_500L, 20_000L),
                slLine("beyond limit", 20_500L, 21_000L)
            )
        )

        producer.listener.onLyric(slView(lyric, index = 0, position = 10_000L))

        val state = producer.state.value
        assertEquals("next line", state?.nextLine)
        assertEquals(
            listOf(
                "next line",
                "second upcoming",
                "third upcoming",
                "fourth upcoming",
                "fifth upcoming"
            ),
            state?.upcomingLines
        )
    }

    @Test
    fun lastRowHasNoUpcomingLines() {
        val lyric = slLyric(
            id = "netease:upcoming-2",
            title = "Test Song",
            artist = "Test Artist",
            lines = listOf(slLine("only line", 10_000L, 12_000L))
        )

        producer.listener.onLyric(slView(lyric, index = 0, position = 10_000L))

        val state = producer.state.value
        assertEquals("", state?.nextLine)
        assertEquals(emptyList<String>(), state?.upcomingLines)
    }
}
