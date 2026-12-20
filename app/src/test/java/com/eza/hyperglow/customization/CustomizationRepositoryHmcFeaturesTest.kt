package com.eza.hyperglow.customization

import com.eza.hyperglow.root.customization.CompiledCustomizationBundleCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 回归点：`CustomizationRepository.toSurfaceProfile()` 是逐字段重建（canonicalize 用）。
 * 漏掉 HMC 锁屏开关会让设置页拨动后保存一次就被清回默认，实机表现为“开关无效”。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CustomizationRepositoryHmcFeaturesTest {

    private fun context() = RuntimeEnvironment.getApplication()

    @Test
    fun saveAndLoadKeepsLockscreenHmcFeatures() {
        val lockscreen = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = true,
            clockCollapse = true,
            musicIsland = true,
            islandGestures = true,
            mediaCardTitleTap = true,
            multiLineActiveYPercent = 40,
            multiLineBlurScalePercent = 150,
            multiLineDistanceBlurStartLine = 3,
            multiLineDarkenPercent = 175,
            multiLineTextSizePercent = 120,
            multiLineActiveTextSizePercent = 130,
            multiLineInactiveTextSizePercent = 80,
            multiLineTextShadow = false
        )
        val document = SceneCompiler.safeDefaultDocument().copy(
            profiles = mapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to lockscreen,
                SceneCompiler.SURFACE_AOD to SceneCompiler.safeAodProfile()
            )
        )
        assertTrue(CustomizationRepository.saveDocument(context(), document))

        val loaded = CustomizationRepository.loadDocument(context())
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertTrue(loaded.multiLineLyrics)
        assertTrue(loaded.clockCollapse == true)
        assertTrue(loaded.musicIsland == true)
        assertTrue(loaded.islandGestures == true)
        assertTrue(loaded.mediaCardTitleTap == true)
        assertEquals(40, loaded.multiLineActiveYPercent)
        assertEquals(150, loaded.multiLineBlurScalePercent)
        assertEquals(3, loaded.multiLineDistanceBlurStartLine)
        assertEquals(175, loaded.multiLineDarkenPercent)
        assertEquals(120, loaded.multiLineTextSizePercent)
        assertEquals(130, loaded.multiLineActiveTextSizePercent)
        assertEquals(80, loaded.multiLineInactiveTextSizePercent)
        assertEquals(false, loaded.multiLineTextShadow)
    }

    @Test
    fun linkedSurfacesStillCarryLockscreenHmcFeatures() {
        val lockscreen = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = true,
            clockCollapse = true,
            musicIsland = true,
            islandGestures = true,
            mediaCardTitleTap = true
        )
        val document = SceneCompiler.safeDefaultDocument().copy(
            linkSurfaces = true,
            profiles = mapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to lockscreen,
                SceneCompiler.SURFACE_AOD to SceneCompiler.safeAodProfile()
            )
        )
        assertTrue(CustomizationRepository.saveDocument(context(), document))

        val loaded = CustomizationRepository.loadDocument(context())
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertTrue(loaded.multiLineLyrics)
        assertTrue(loaded.clockCollapse == true)
        assertTrue(loaded.musicIsland == true)
        assertTrue(loaded.islandGestures == true)
        assertTrue(loaded.mediaCardTitleTap == true)
    }

    @Test
    fun wireBundleRoundtripKeepsHmcFeatures() {
        val lockscreen = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = true,
            clockCollapse = true,
            musicIsland = true,
            islandGestures = true,
            mediaCardTitleTap = true
        )
        val document = SceneCompiler.safeDefaultDocument().copy(
            profiles = mapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to lockscreen,
                SceneCompiler.SURFACE_AOD to SceneCompiler.safeAodProfile()
            )
        )
        val compiled = SceneCompiler.compile(document)
        val bundle = CompiledCustomizationBundleCodec.toBundle(compiled, userId = 0)
        val decoded = CompiledCustomizationBundleCodec.fromBundle(bundle, expectedUserId = 0)
        assertTrue(decoded != null)
        val lock = decoded!!.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertTrue(lock.multiLineLyrics)
        assertTrue(lock.clockCollapse)
        assertTrue(lock.musicIsland)
        assertTrue(lock.islandGestures)
        assertTrue(lock.mediaCardTitleTap)
    }
}
