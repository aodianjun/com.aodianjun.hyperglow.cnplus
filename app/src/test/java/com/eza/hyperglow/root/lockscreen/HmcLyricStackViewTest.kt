package com.eza.hyperglow.root.lockscreen

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import com.eza.hyperglow.customization.CustomizationDocument
import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.customization.SurfaceProfile
import com.eza.hyperglow.root.projection.LyricSnapshot
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class HmcLyricStackViewTest {

    private fun profileWithMultiLine(): com.eza.hyperglow.customization.CompiledSurfaceProfile {
        val document = CustomizationDocument(
            id = "test_hmc",
            name = "test",
            linkSurfaces = false,
            profiles = linkedMapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to SurfaceProfile(
                    enabled = true,
                    multiLineLyrics = true
                ),
                SceneCompiler.SURFACE_AOD to SurfaceProfile(enabled = true)
            )
        )
        return SceneCompiler.compile(document).profiles.getValue(
            SceneCompiler.SURFACE_LOCKSCREEN
        )
    }

    @Test
    fun multiLineFlagSurvivesCompilation() {
        assertTrue(profileWithMultiLine().multiLineLyrics)
    }

    @Test
    fun drawsAfterTwoSnapshotsWithoutThrowing() {
        val context = RuntimeEnvironment.getApplication()
        val view = HmcLyricStackView(context)
        val profile = profileWithMultiLine()
        view.layout(0, 0, 1080, 720)

        val now = SystemClock.elapsedRealtime()
        val first = LyricSnapshot(
            trackGeneration = 1L,
            playbackActive = true,
            original = "first line",
            translated = "第一行",
            romanized = "first line",
            lineStartMs = 0L,
            lineEndMs = 1_000L,
            positionMs = 500L,
            sampledAtElapsedMs = now,
            speed = 1f
        )
        view.setSnapshot(first, profile)

        val second = first.copy(
            original = "second line",
            translated = "第二行",
            romanized = "second line",
            lineStartMs = 1_000L,
            lineEndMs = 2_000L,
            positionMs = 1_500L
        )
        view.setSnapshot(second, profile)

        val bitmap = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
    }
}
