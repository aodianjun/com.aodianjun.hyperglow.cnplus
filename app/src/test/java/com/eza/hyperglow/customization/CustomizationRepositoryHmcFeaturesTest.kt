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
            stackedCapsule = true,
            islandGestures = true,
            mediaCardTitleTap = true,
            multiLineActiveYPercent = 40,
            multiLineBlurScalePercent = 150,
            multiLineDistanceBlurStartLine = 3,
            multiLineDarkenPercent = 175,
            multiLineTextSizePercent = 120,
            multiLineActiveTextSizePercent = 130,
            multiLineInactiveTextSizePercent = 80,
            multiLineTextShadow = false,
            lyricTextShadow = true,
            lyricTextShadowOpacityPercent = 77,
            lyricTextShadowBlurPercent = 140,
            lyricTextShadowOffsetXPercent = -30,
            lyricTextShadowOffsetYPercent = 180,
            lyricActiveSungOpacityPercent = 91,
            lyricActiveUnsungOpacityPercent = 62,
            lyricUnsungOpacityPercent = 55,
            lyricSungOpacityPercent = 88,
            lyricGlassFont = true,
            surfaceTransitionAnimation = false,
            islandProgressGlow = true,
            islandGlowCoverColor = true,
            islandProgressGradient = true,
            islandProgressColor = "#12AB34",
            islandProgressStyle = ISLAND_PROGRESS_STYLE_TOP_BIDIRECTIONAL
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
        assertTrue(loaded.stackedCapsule)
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
        assertEquals(true, loaded.lyricTextShadow)
        assertEquals(77, loaded.lyricTextShadowOpacityPercent)
        assertEquals(140, loaded.lyricTextShadowBlurPercent)
        assertEquals(-30, loaded.lyricTextShadowOffsetXPercent)
        assertEquals(180, loaded.lyricTextShadowOffsetYPercent)
        assertEquals(91, loaded.lyricActiveSungOpacityPercent)
        assertEquals(62, loaded.lyricActiveUnsungOpacityPercent)
        assertEquals(55, loaded.lyricUnsungOpacityPercent)
        assertEquals(88, loaded.lyricSungOpacityPercent)
        assertEquals(true, loaded.lyricGlassFont)
        assertEquals(false, loaded.surfaceTransitionAnimation)
        assertEquals(true, loaded.islandProgressGlow)
        assertEquals(true, loaded.islandGlowCoverColor)
        assertEquals(true, loaded.islandProgressGradient)
        assertEquals("#12AB34", loaded.islandProgressColor)
        assertEquals(ISLAND_PROGRESS_STYLE_TOP_BIDIRECTIONAL, loaded.islandProgressStyle)
    }

    @Test
    fun linkedSurfacesStillCarryLockscreenHmcFeatures() {
        val lockscreen = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = true,
            clockCollapse = true,
            musicIsland = true,
            stackedCapsule = true,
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
        assertTrue(loaded.stackedCapsule)
        assertTrue(loaded.islandGestures == true)
        assertTrue(loaded.mediaCardTitleTap == true)
    }

    @Test
    fun wireBundleRoundtripKeepsHmcFeatures() {
        val lockscreen = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = true,
            clockCollapse = true,
            musicIsland = true,
            stackedCapsule = true,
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
        assertTrue(lock.stackedCapsule)
        assertTrue(lock.islandGestures)
        assertTrue(lock.mediaCardTitleTap)
    }
    @Test
    fun originalAndMultiLineProfilesAreDecoupled() {
        val original = SceneCompiler.safeLockscreenProfile().copy(
            enabled = true,
            multiLineLyrics = false,
            lyricActiveSungOpacityPercent = 31,
            lyricActiveUnsungOpacityPercent = 41,
            lyricUnsungOpacityPercent = 51,
            lyricSungOpacityPercent = 61,
            lyricGlassFont = false
        )
        val multi = original.copy(
            multiLineLyrics = true,
            lyricActiveSungOpacityPercent = 72,
            lyricActiveUnsungOpacityPercent = 82,
            lyricUnsungOpacityPercent = 92,
            lyricSungOpacityPercent = 67,
            lyricGlassFont = true
        )
        val baseDoc = SceneCompiler.safeDefaultDocument().copy(
            profiles = mapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to original,
                SceneCompiler.SURFACE_LOCKSCREEN_MULTI to multi,
                SceneCompiler.SURFACE_AOD to SceneCompiler.safeAodProfile()
            )
        )
        val originalCompiled = SceneCompiler.compile(baseDoc)
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals(31, originalCompiled.lyricActiveSungOpacityPercent)
        assertEquals(41, originalCompiled.lyricActiveUnsungOpacityPercent)
        assertEquals(false, originalCompiled.lyricGlassFont)

        val multiDoc = baseDoc.copy(
            profiles = baseDoc.profiles + (
                SceneCompiler.SURFACE_LOCKSCREEN to original.copy(multiLineLyrics = true)
            )
        )
        val multiCompiled = SceneCompiler.compile(multiDoc)
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        assertEquals(72, multiCompiled.lyricActiveSungOpacityPercent)
        assertEquals(82, multiCompiled.lyricActiveUnsungOpacityPercent)
        assertEquals(92, multiCompiled.lyricUnsungOpacityPercent)
        assertEquals(67, multiCompiled.lyricSungOpacityPercent)
        assertEquals(true, multiCompiled.lyricGlassFont)

        assertTrue(CustomizationRepository.saveDocument(context(), baseDoc))
        val loaded = CustomizationRepository.loadDocument(context())
        val loadedOriginal = loaded.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val loadedMulti = loaded.profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN_MULTI)
        assertEquals(31, loadedOriginal.lyricActiveSungOpacityPercent)
        assertEquals(false, loadedOriginal.lyricGlassFont)
        assertEquals(72, loadedMulti.lyricActiveSungOpacityPercent)
        assertEquals(true, loadedMulti.lyricGlassFont)
    }

}
