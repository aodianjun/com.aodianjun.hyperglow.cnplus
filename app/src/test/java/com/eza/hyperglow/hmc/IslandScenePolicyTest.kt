package com.eza.hyperglow.hmc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IslandScenePolicyTest {
    /** The lock screen at rest: lit, locked, no pad, nothing pulled over it. */
    private val rest = IslandScene(
        screenOn = true,
        keyguardShowing = true,
        keyguardOnScreen = true,
    )

    @Test
    fun lockScreenAtRestIsEligibleForEverything() {
        assertTrue(IslandScenePolicy.displayEligible(rest))
        assertTrue(IslandScenePolicy.canShow(rest))
        assertTrue(IslandScenePolicy.presentable(rest))
        assertTrue(IslandScenePolicy.morphAllowed(rest, onMainThread = true))
        assertTrue(
            IslandScenePolicy.morphStillEligible(rest, viewAttached = true, parentShown = true)
        )
    }

    @Test
    fun eachSceneTermAloneTakesTheRowAway() {
        val blockedScenes = listOf(
            rest.copy(screenOn = false),
            rest.copy(keyguardShowing = false),
            rest.copy(keyguardOnScreen = false),
            rest.copy(bouncerUp = true),
        )
        for (scene in blockedScenes) {
            assertFalse("scene=$scene", IslandScenePolicy.displayEligible(scene))
            assertFalse("scene=$scene", IslandScenePolicy.canShow(scene))
            assertFalse(
                "scene=$scene",
                IslandScenePolicy.morphAllowed(scene, onMainThread = true),
            )
        }
    }

    @Test
    fun openShadeStopsShowingAndTouchingButIsNotASceneBlock() {
        val shade = rest.copy(shadeOpen = true)
        assertTrue(IslandScenePolicy.displayEligible(shade))
        assertFalse(IslandScenePolicy.canShow(shade))
        assertFalse(IslandScenePolicy.morphAllowed(shade, onMainThread = true))
    }

    @Test
    fun padAndShadeStopTheRowWithoutMakingTheLockScreenUnpresentable() {
        assertTrue(IslandScenePolicy.presentable(rest.copy(bouncerUp = true)))
        assertTrue(IslandScenePolicy.presentable(rest.copy(shadeOpen = true)))
        assertFalse(IslandScenePolicy.presentable(rest.copy(keyguardShowing = false)))
    }

    @Test
    fun morphNeverStartsOffTheMainThread() {
        assertFalse(IslandScenePolicy.morphAllowed(rest, onMainThread = false))
    }

    @Test
    fun runningMorphOutlivesPadAndShadeButNotScreenOffOrUnlock() {
        val padAndShade = rest.copy(bouncerUp = true, shadeOpen = true)
        assertTrue(
            IslandScenePolicy.morphStillEligible(padAndShade, viewAttached = true, parentShown = true)
        )
        assertFalse(
            IslandScenePolicy.morphStillEligible(
                rest.copy(screenOn = false), viewAttached = true, parentShown = true
            )
        )
        assertFalse(
            IslandScenePolicy.morphStillEligible(
                rest.copy(keyguardShowing = false), viewAttached = true, parentShown = true
            )
        )
        assertFalse(IslandScenePolicy.morphStillEligible(rest, viewAttached = false, parentShown = true))
        assertFalse(IslandScenePolicy.morphStillEligible(rest, viewAttached = true, parentShown = false))
    }
}
