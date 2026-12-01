package com.eza.hyperglow.customization

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归点：时钟收缩只在多行歌词栈启用时才有意义（2026-11-27）。
 * 存量的 `clockCollapse = true` 不能把单行歌词面也拉进收缩，否则关掉多行后时钟仍让位。
 */
class SceneCompilerClockCollapseTest {

    private fun compiledLockscreen(profile: SurfaceProfile): CompiledSurfaceProfile {
        val document = SceneCompiler.safeDefaultDocument().copy(
            profiles = mapOf(
                SceneCompiler.SURFACE_LOCKSCREEN to profile,
                SceneCompiler.SURFACE_AOD to SceneCompiler.safeAodProfile()
            )
        )
        return SceneCompiler.compile(document).profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
    }

    @Test
    fun clockCollapseIsOffWithoutMultiLineEvenWhenStoredOn() {
        val profile = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = false,
            clockCollapse = true
        )
        assertFalse(compiledLockscreen(profile).clockCollapse)
    }

    @Test
    fun clockCollapseFollowsMultiLineWhenUnset() {
        val profile = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = true,
            clockCollapse = null
        )
        assertTrue(compiledLockscreen(profile).clockCollapse)
    }

    @Test
    fun clockCollapseCanStillBeTurnedOffWithMultiLine() {
        val profile = SceneCompiler.safeLockscreenProfile().copy(
            multiLineLyrics = true,
            clockCollapse = false
        )
        assertFalse(compiledLockscreen(profile).clockCollapse)
    }
}
