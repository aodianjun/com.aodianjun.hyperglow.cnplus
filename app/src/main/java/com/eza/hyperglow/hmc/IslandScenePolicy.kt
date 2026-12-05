// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 btm_m
package com.eza.hyperglow.hmc

/** What the lock screen looks like right now, as the island's gates ask about it. */
internal data class IslandScene(
    val screenOn: Boolean = false,
    val keyguardShowing: Boolean = false,
    val keyguardOnScreen: Boolean = false,
    val bouncerUp: Boolean = false,
    val shadeOpen: Boolean = false,
)

/**
 * Whether the capsule row may be shown, touched and morphed, as a pure function of the scene.
 *
 * This is HyperMusicCover's Main - `islandsDisplayEligible`, `miniPlayerCanShow`,
 * `miniPlayerMorphAllowed`, `islandMorphStillEligible` - without the system reads, so the rules
 * are testable: [HmcMain] only gathers the [IslandScene] and delegates here.
 */
internal object IslandScenePolicy {
    /**
     * The lock screen is what is on the screen. The keyguard being locked does not mean the lock
     * screen is what is on top: with the PIN pad up the clock stays shown and the keyguard stays
     * locked, so the pad is asked about on its own.
     */
    fun displayEligible(scene: IslandScene): Boolean =
        scene.screenOn && scene.keyguardShowing && scene.keyguardOnScreen && !scene.bouncerUp

    /** The row can be shown and touched; the notification centre open over it takes both away. */
    fun canShow(scene: IslandScene): Boolean = displayEligible(scene) && !scene.shadeOpen

    /** Shown, as opposed to touchable: the pad and the centre only stop the touches. */
    fun presentable(scene: IslandScene): Boolean = scene.keyguardShowing

    /** Asked at gesture start: never off the main thread, never while the row could not be shown. */
    fun morphAllowed(scene: IslandScene, onMainThread: Boolean): Boolean =
        onMainThread && canShow(scene)

    /**
     * The per-frame guard of a running morph. The pad and the centre are not asked: a morph that
     * is under way is left to land. The screen going off is, because the frames it needs stop
     * then and an animation left mid-flight never settles.
     */
    fun morphStillEligible(scene: IslandScene, viewAttached: Boolean, parentShown: Boolean): Boolean =
        viewAttached && parentShown && scene.screenOn && scene.keyguardShowing
}
