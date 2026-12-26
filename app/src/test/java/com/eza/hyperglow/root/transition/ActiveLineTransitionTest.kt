package com.eza.hyperglow.root.transition

import org.junit.Assert.assertEquals
import org.junit.Test

class ActiveLineTransitionTest {

    @Test
    fun lineOverlayMovesScalesAndHandsOverAlpha() {
        val source = TransitionRect(100f, 200f, 300f, 400f)
        val target = TransitionRect(200f, 400f, 600f, 800f)

        val start = lineOverlayPose(source, target, 0f)
        assertEquals(0.5f, start.scaleX, 0.0001f)
        assertEquals(0.5f, start.scaleY, 0.0001f)
        assertEquals(-200f, start.translationX, 0.0001f)
        assertEquals(-300f, start.translationY, 0.0001f)
        assertEquals(1f, start.alpha, 0.0001f)

        val middle = lineOverlayPose(source, target, 0.5f)
        assertEquals(0.75f, middle.scaleX, 0.0001f)
        assertEquals(-100f, middle.translationX, 0.0001f)
        assertEquals(lineOverlayAlpha(0.5f), middle.alpha, 0.0001f)
        assert(middle.alpha > 0.9f)

        val end = lineOverlayPose(source, target, 1f)
        assertEquals(1f, end.scaleX, 0.0001f)
        assertEquals(1f, end.scaleY, 0.0001f)
        assertEquals(0f, end.translationX, 0.0001f)
        assertEquals(0f, end.translationY, 0.0001f)
        assertEquals(0f, end.alpha, 0.0001f)
    }

    @Test
    fun lineOverlayPreservesAspectWhenDestinationWrapsTaller() {
        val source = TransitionRect(100f, 200f, 300f, 400f)
        val wrappedTarget = TransitionRect(200f, 200f, 600f, 1200f)
        val pose = lineOverlayPose(source, wrappedTarget, 0f)
        assertEquals(0.5f, pose.scaleX, 0.0001f)
        assertEquals(pose.scaleX, pose.scaleY, 0.0001f)
    }

    @Test
    fun alignmentAnchorTracksActiveLineCenter() {
        SurfaceAlignmentAnchor.clearLockscreenActiveLine()
        SurfaceAlignmentAnchor.updateLockscreenActiveLine(TransitionRect(20f, 1200f, 1000f, 1400f))
        assertEquals(1300f, SurfaceAlignmentAnchor.lockscreenActiveLineCenterY!!, 0.01f)
        SurfaceAlignmentAnchor.updateLockscreenActiveLine(null)
        assertEquals(1300f, SurfaceAlignmentAnchor.lockscreenActiveLineCenterY!!, 0.01f)
        SurfaceAlignmentAnchor.updateLockscreenActiveLine(TransitionRect(20f, 100f, 1000f, 100f))
        assertEquals(1300f, SurfaceAlignmentAnchor.lockscreenActiveLineCenterY!!, 0.01f)
        SurfaceAlignmentAnchor.clearLockscreenActiveLine()
        assertEquals(null, SurfaceAlignmentAnchor.lockscreenActiveLineCenterY)
    }

    @Test
    fun lineOverlayAlphaFadesGraduallyIntoDestination() {
        assertEquals(1f, lineOverlayAlpha(0f), 0.0001f)
        assertEquals(1f, lineOverlayAlpha(0.42f), 0.0001f)
        // Midpoint of the fade runs from 0.42..1.0, where smoothstep gives 0.5.
        assertEquals(0.5f, lineOverlayAlpha(0.71f), 0.0001f)
        assertEquals(0f, lineOverlayAlpha(1f), 0.0001f)
        assertEquals(0f, lineOverlayAlpha(2f), 0.0001f)
    }

    @Test
    fun glyphLayoutMatchesWholeLineWhenOnlyScaledOrMoved() {
        val sourceRect = TransitionRect(0f, 0f, 100f, 50f)
        val targetRect = TransitionRect(100f, 100f, 300f, 200f)
        val sourceGlyphs = listOf(
            LinkageGlyphOnScreen('你', TransitionRect(10f, 10f, 40f, 40f)),
            LinkageGlyphOnScreen('好', TransitionRect(50f, 10f, 80f, 40f))
        )
        val targetGlyphs = listOf(
            LinkageGlyphOnScreen('你', TransitionRect(120f, 120f, 180f, 180f)),
            LinkageGlyphOnScreen('好', TransitionRect(200f, 120f, 260f, 180f))
        )
        assert(glyphLayoutMatchesWholeLine(sourceGlyphs, targetGlyphs, sourceRect, targetRect))
    }

    @Test
    fun glyphLayoutRequiresGlyphPathWhenDestinationWraps() {
        val sourceRect = TransitionRect(0f, 0f, 100f, 50f)
        val wrappedRect = TransitionRect(100f, 100f, 300f, 300f)
        val sourceGlyphs = listOf(
            LinkageGlyphOnScreen('你', TransitionRect(10f, 10f, 40f, 40f)),
            LinkageGlyphOnScreen('好', TransitionRect(50f, 10f, 80f, 40f))
        )
        val wrappedGlyphs = listOf(
            LinkageGlyphOnScreen('你', TransitionRect(110f, 120f, 150f, 180f)),
            LinkageGlyphOnScreen('好', TransitionRect(160f, 120f, 200f, 180f))
        )
        assert(!glyphLayoutMatchesWholeLine(sourceGlyphs, wrappedGlyphs, sourceRect, wrappedRect))
    }
}
