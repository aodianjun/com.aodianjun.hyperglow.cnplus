package com.eza.hyperglow.root.surface

import com.eza.hyperglow.customization.CompiledSurfaceProfile
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.TransitionPreset
import com.eza.hyperglow.customization.WidgetSpec
import com.eza.hyperglow.root.aod.aodLayoutIgnoresClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「允许重叠」(behind_system) 下歌词按锚点位置直接绘制,系统时钟不参与布局。issue #275 的时钟
 * 读数是整屏容器(0..2510):避开系统内容时没有可用的空间,允许重叠时不能因此不显示。
 */
class PlacementEngineOverlapTest {
    private val canvas = PlacementRect(0f, 0f, 1156f, 2510f)
    private val margin = 60f
    private val lyricHeight = canvas.height * 0.5f
    private val lyrics = listOf(WidgetMeasurement(WidgetSpec(type = "lyrics"), lyricHeight))

    @Test
    fun avoidingSystemContentHasNoRoomWhenTheClockCoversTheRoot() {
        assertFalse(aodLayoutIgnoresClock("avoid"))
        assertTrue(aodLayoutIgnoresClock("behind_system"))

        assertNull(
            resolve("avoid", anchor = "below_stock_clock", clockBottom = canvas.height + margin)
                .contentRect
        )
    }

    @Test
    fun allowOverlapDrawsBelowTheClockAnchorAtTheCanvasTop() {
        val placed = resolve("behind_system", anchor = "below_stock_clock", clockBottom = 1000f)
        val rootSized = resolve(
            "behind_system",
            anchor = "below_stock_clock",
            clockBottom = canvas.height + margin
        )

        // The clock bottom does not move the lyrics: both readings place them identically.
        assertEquals(placed, rootSized)
        assertEquals(0f, placed.contentRect!!.top, 0.01f)
        assertEquals(lyricHeight, placed.contentRect!!.height, 0.01f)
    }

    @Test
    fun allowOverlapDrawsACustomPositionRegardlessOfTheClock() {
        val placed = resolve(
            "behind_system",
            anchor = "custom_vertical_bias",
            clockBottom = canvas.height + margin
        )

        assertEquals(
            (canvas.height - lyricHeight) * 0.7f,
            placed.contentRect!!.top,
            0.01f
        )
    }

    private fun resolve(collisionPolicy: String, anchor: String, clockBottom: Float) =
        PlacementEngine.resolve(
            profile(collisionPolicy, anchor),
            PlacementEnvironment(
                safeCanvas = canvas,
                stockClockBottom = clockBottom + margin,
                bottomReserveTop = canvas.height - margin
            ),
            lyrics,
            minimumLyricHeight = 40f
        )

    private fun profile(collisionPolicy: String, anchor: String) = CompiledSurfaceProfile(
        surface = SceneCompiler.SURFACE_AOD,
        enabled = true,
        anchor = anchor,
        widthFraction = 0.9f,
        maxHeightFraction = 0.5f,
        verticalBias = 0.7f,
        collisionPolicy = collisionPolicy,
        widgets = lyrics.map { it.spec },
        transition = TransitionPreset(),
        alignment = "auto",
        secondaryMode = "Main only",
        metadataVisible = false,
        metadataAnchor = "top",
        weight = "Medium",
        textSize = "normal",
        textSizeCustom = 100,
        fontFamily = "spotify",
        animation = "Gradient",
        glow = "Off",
        lineSyncFillMode = "Top to bottom",
        overflow = "Wrap",
        adaptiveSectioning = true,
        palette = emptyMap()
    )
}
