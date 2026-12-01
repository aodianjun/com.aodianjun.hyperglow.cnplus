package com.eza.hyperglow.root.lockscreen

import com.eza.hyperglow.customization.SceneCompiler
import com.eza.hyperglow.root.surface.PlacementRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LockscreenSurfaceControllerTest {
    @Test
    fun selectedLineLimitExpandsEstimateAndNoLimitUsesSafeAreaCeiling() {
        val base = SceneCompiler.compile(SceneCompiler.safeDefaultDocument())
            .profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)
        val threeLines = estimatedLockscreenSceneHeight(base.copy(lyricLineLimit = 3), 1f)
        val fiveLines = estimatedLockscreenSceneHeight(base.copy(lyricLineLimit = 5), 1f)

        assertTrue(fiveLines > threeLines)
        assertTrue(estimatedLockscreenSceneHeight(base.copy(lyricLineLimit = 0), 1f).isInfinite())
    }

    @Test
    fun adaptiveSceneHeightFollowsMeasuredContentAndKeepsEstimateFallback() {
        // 实测内容驱动:内容多高卡片就多高(含进度条间距+卡片上下留白);估算只兜底无实测;
        // 「高度」设置仍是上限;lyricLineLimit=0 的无穷估算不影响实测路径。
        assertEquals(
            200f,
            adaptiveLockscreenSceneHeight(
                measuredContentStackPx = 150f,
                estimatedSceneHeightPx = 500f,
                progressHeightWithGapPx = 30f,
                cardVerticalPaddingPx = 20f,
                maximumPx = 800f
            ),
            0.0001f
        )
        assertEquals(
            500f,
            adaptiveLockscreenSceneHeight(
                measuredContentStackPx = 0f,
                estimatedSceneHeightPx = 500f,
                progressHeightWithGapPx = 30f,
                cardVerticalPaddingPx = 20f,
                maximumPx = 800f
            ),
            0.0001f
        )
        assertEquals(
            800f,
            adaptiveLockscreenSceneHeight(
                measuredContentStackPx = 900f,
                estimatedSceneHeightPx = 500f,
                progressHeightWithGapPx = 30f,
                cardVerticalPaddingPx = 20f,
                maximumPx = 800f
            ),
            0.0001f
        )
        assertEquals(
            200f,
            adaptiveLockscreenSceneHeight(
                measuredContentStackPx = 150f,
                estimatedSceneHeightPx = Float.POSITIVE_INFINITY,
                progressHeightWithGapPx = 30f,
                cardVerticalPaddingPx = 20f,
                maximumPx = 800f
            ),
            0.0001f
        )
    }

    @Test
    fun lockscreenKeepAwakeRequiresActiveVisiblePlayback() {
        assertTrue(shouldKeepLockscreenAwake(true, true, false, true, 1f))
        assertFalse(shouldKeepLockscreenAwake(false, true, false, true, 1f))
        assertFalse(shouldKeepLockscreenAwake(true, false, false, true, 1f))
        assertFalse(shouldKeepLockscreenAwake(true, true, true, true, 1f))
        assertFalse(shouldKeepLockscreenAwake(true, true, false, false, 1f))
        assertFalse(shouldKeepLockscreenAwake(true, true, false, true, 0f))
    }

    @Test
    fun refreshGateCoalescesUntilFrameConsumesRequest() {
        val gate = LatestFrameRequestGate()

        assertTrue(gate.request())
        assertFalse(gate.request())
        assertTrue(gate.consume())
        assertFalse(gate.consume())
        assertTrue(gate.request())
        gate.cancel()
        assertFalse(gate.consume())
    }

    @Test
    fun notificationMotionTrackerSignalsOnlyChangedFingerprints() {
        val tracker = LockscreenMotionChangeTracker()

        assertFalse(tracker.update(10L))
        assertFalse(tracker.update(10L))
        assertTrue(tracker.update(11L))
        tracker.clear()
        assertFalse(tracker.update(11L))
    }

    @Test
    fun identicalFrameGeometryDoesNotRequestAnotherLayoutPass() {
        assertFalse(frameLayoutGeometryChanged(100, 80, 12, 20, 100, 80, 12, 20))
        assertTrue(frameLayoutGeometryChanged(100, 80, 12, 20, 100, 81, 12, 20))
    }

    @Test
    fun reverseAnchorWaitsForMinimumDelayAndQuietGeometry() {
        val gate = LockscreenAnchorStabilityGate(48L, 32L, 240L)
        val initial = LockscreenSceneRect(44, 1420, 1156, 1900)
        val settled = LockscreenSceneRect(44, 1204, 1156, 1684)

        gate.start(1_000L, expectedRect = null)
        assertFalse(gate.observe(initial, 1_000L))
        assertFalse(gate.observe(initial, 1_047L))
        assertFalse(gate.observe(settled, 1_048L))
        assertFalse(gate.observe(settled, 1_079L))
        assertTrue(gate.observe(settled, 1_080L))
    }

    @Test
    fun reverseAnchorRejectsTransientLowerRectUntilPreAodRectReturns() {
        val gate = LockscreenAnchorStabilityGate(48L, 32L, 240L)
        val expected = LockscreenSceneRect(44, 1204, 1156, 1684)
        val transient = LockscreenSceneRect(44, 1420, 1156, 1900)

        gate.start(1_000L, expected)
        assertFalse(gate.observe(transient, 1_048L))
        assertFalse(gate.observe(transient, 1_239L))
        assertTrue(gate.observe(expected, 1_240L))
    }

    @Test
    fun reverseAnchorWithoutHistoryUsesBoundedFallbackBeforeCoordinatorTimeout() {
        val gate = LockscreenAnchorStabilityGate(48L, 32L, 240L)
        val first = LockscreenSceneRect(44, 1420, 1156, 1900)
        val changing = LockscreenSceneRect(44, 1380, 1156, 1860)

        gate.start(1_000L, expectedRect = null)
        assertFalse(gate.observe(first, 1_048L))
        assertTrue(gate.observe(changing, 1_240L))
    }

    @Test
    fun settledRectTrackerPreservesLastQuietLockscreenGeometry() {
        val tracker = LockscreenSettledRectTracker(96L)
        val settled = LockscreenSceneRect(44, 1204, 1156, 1684)
        val transient = LockscreenSceneRect(44, 1420, 1156, 1900)

        tracker.observe(settled, 1_000L)
        assertEquals(settled, tracker.settledRect(1_096L))
        tracker.observe(transient, 1_100L)
        assertEquals(settled, tracker.settledRect(1_150L))
    }

    @Test
    fun sceneStartsBelowClockAndReservesBottomArea() {
        assertEquals(
            LockscreenSceneRect(60, 316, 940, 780),
            calculateLockscreenSceneRect(1000, 900, 300, 16, 120, 880)
        )
    }

    @Test
    fun notificationCollisionShrinksSceneBeforeOverlap() {
        assertEquals(
            LockscreenSceneRect(60, 316, 940, 484),
            calculateLockscreenSceneRect(1000, 900, 300, 16, 120, 880, 500)
        )
    }

    @Test
    fun notificationAboveLyricRegionFailsClosed() {
        assertEquals(
            LockscreenSceneRect(60, 316, 940, 316),
            calculateLockscreenSceneRect(1000, 900, 300, 16, 120, 880, 250)
        )
    }

    @Test
    fun notificationCollisionUsesVisibleContentInsteadOfFullscreenStackContainer() {
        val candidates = listOf(
            LockscreenNotificationCandidate(
                "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout",
                0
            ),
            LockscreenNotificationCandidate(
                "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
                900,
                1200
            ),
            LockscreenNotificationCandidate(
                "com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaHeaderView",
                720,
                860
            )
        )

        assertEquals(720, topmostLockscreenNotificationTop(candidates, 2670))
        assertEquals(
            LockscreenNotificationBounds(720, 1200),
            lockscreenNotificationBounds(candidates, 2670)
        )
    }

    @Test
    fun aboveMediaPlanSplitsAroundMeasuredNotificationBlock() {
        val plan = planAboveMediaRegions(
            rootWidth = 1200,
            clockBottom = 578,
            topMargin = 50,
            mediaCardTop = 2100,
            mediaCardGap = 25,
            notificationGap = 25,
            notificationBounds = LockscreenNotificationBounds(1500, 1950, 42, 1158)
        )

        assertTrue(plan.notificationAdjusted)
        assertEquals(
            listOf(
                PlacementRect(0f, 1975f, 1200f, 2075f),
                PlacementRect(0f, 628f, 1200f, 1475f)
            ),
            plan.regions
        )
    }

    @Test
    fun aboveMediaPlanIgnoresNotificationsBelowMediaCard() {
        val plan = planAboveMediaRegions(
            rootWidth = 1200,
            clockBottom = 578,
            topMargin = 50,
            mediaCardTop = 2100,
            mediaCardGap = 25,
            notificationGap = 25,
            notificationBounds = LockscreenNotificationBounds(2200, 2400, 42, 1158)
        )

        assertFalse(plan.notificationAdjusted)
        assertEquals(listOf(PlacementRect(0f, 628f, 1200f, 2075f)), plan.regions)
    }

    @Test
    fun aboveMediaPlanIgnoresFailClosedFullScreenBounds() {
        // 通知栈 shown 但没有可见候选时,几何会 fail-closed 成全屏(左右边界为 0)。
        // 这种「未知」不能把歌词区域整块切没。
        val plan = planAboveMediaRegions(
            rootWidth = 1200,
            clockBottom = 578,
            topMargin = 50,
            mediaCardTop = 2100,
            mediaCardGap = 25,
            notificationGap = 25,
            notificationBounds = LockscreenNotificationBounds(0, 2400, 0, 0)
        )

        assertFalse(plan.notificationAdjusted)
        assertEquals(listOf(PlacementRect(0f, 628f, 1200f, 2075f)), plan.regions)
    }

    @Test
    fun aboveMediaPlanDropsRegionWhenNotificationsCoverClockToMediaCard() {
        val plan = planAboveMediaRegions(
            rootWidth = 1200,
            clockBottom = 578,
            topMargin = 50,
            mediaCardTop = 2100,
            mediaCardGap = 25,
            notificationGap = 25,
            notificationBounds = LockscreenNotificationBounds(600, 2100, 42, 1158)
        )

        assertTrue(plan.notificationAdjusted)
        assertTrue(plan.regions.isEmpty())
    }

    @Test
    fun belowMediaFallbackStartsUnderMediaCardOrNotificationBlock() {
        assertEquals(
            PlacementRect(0f, 1325f, 1200f, 2310f),
            belowMediaFallbackRegion(
                rootWidth = 1200,
                rootHeight = 2670,
                mediaCardTop = 955,
                mediaCardBottom = 1300,
                notificationGap = 25,
                bottomReserve = 360,
                notificationBounds = LockscreenNotificationBounds(820, 1300, 42, 1158)
            )
        )
    }

    @Test
    fun belowMediaFallbackUsesMeasuredNotificationBottomWhenMediaBottomIsUnknown() {
        assertEquals(
            PlacementRect(0f, 1325f, 1200f, 2310f),
            belowMediaFallbackRegion(
                rootWidth = 1200,
                rootHeight = 2670,
                mediaCardTop = 955,
                mediaCardBottom = null,
                notificationGap = 25,
                bottomReserve = 360,
                notificationBounds = LockscreenNotificationBounds(820, 1300, 42, 1158)
            )
        )
    }

    @Test
    fun belowMediaFallbackNeedsKnownMediaBottomOrMeasuredNotifications() {
        assertNull(
            belowMediaFallbackRegion(
                rootWidth = 1200,
                rootHeight = 2670,
                mediaCardTop = 955,
                mediaCardBottom = null,
                notificationGap = 25,
                bottomReserve = 360,
                notificationBounds = null
            )
        )
    }

    @Test
    fun belowMediaFallbackFailsClosedWhenBottomReserveExceedsSpace() {
        assertNull(
            belowMediaFallbackRegion(
                rootWidth = 1200,
                rootHeight = 2670,
                mediaCardTop = 2400,
                mediaCardBottom = 2600,
                notificationGap = 25,
                bottomReserve = 360,
                notificationBounds = null
            )
        )
    }

    @Test
    fun aboveMediaPlanClearsRealNotificationRowFromLyricArea() {
        // 实机 1080x2400@2.75 的一组几何(OS4):时钟底 591,媒体卡顶约 2169,
        // 通知行实测 1867..2070(左右 39..1041)。修复前歌词卡落在 1855..2136,
        // 正好被这条通知行盖住;修复后应取通知行上方的空带,卡片底边停在 1845。
        val plan = planAboveMediaRegions(
            rootWidth = 1080,
            clockBottom = 591,
            topMargin = 44,
            mediaCardTop = 2169,
            mediaCardGap = 33,
            notificationGap = 22,
            notificationBounds = LockscreenNotificationBounds(1867, 2070, 39, 1041)
        )

        assertTrue(plan.notificationAdjusted)
        assertEquals(
            listOf(
                PlacementRect(0f, 2092f, 1080f, 2136f),
                PlacementRect(0f, 635f, 1080f, 1845f)
            ),
            plan.regions
        )
        // 控制器取「能放下最小歌词高度的最大空带」→ 1845 是歌词卡底边,通知行在 1867,
        // 两者之间留 22px(8dp)间距。
        val chosen = plan.regions
            .filter { it.height >= 72f * 2.75f }
            .maxByOrNull { it.height }
        assertEquals(PlacementRect(0f, 635f, 1080f, 1845f), chosen)
    }

    @Test
    fun belowMediaFallbackKeepsLyricsVisibleWhenMediaCardIsSqueezedToClock() {
        // 通知把媒体卡顶到时钟底边(媒体卡 626..927),上方已无可用区;
        // 媒体卡/通知块下方到安全底边(2400-330=2070)仍有空间,歌词降到这里。
        assertEquals(
            PlacementRect(0f, 949f, 1080f, 2070f),
            belowMediaFallbackRegion(
                rootWidth = 1080,
                rootHeight = 2400,
                mediaCardTop = 626,
                mediaCardBottom = 927,
                notificationGap = 22,
                bottomReserve = 330,
                notificationBounds = LockscreenNotificationBounds(0, 927, 39, 1041)
            )
        )
    }

    @Test
    fun notificationLayoutChoosesLargerFreeRegionBelowMediaContent() {
        assertEquals(
            com.eza.hyperglow.root.surface.PlacementRect(0f, 1350f, 1200f, 2310f),
            largestLockscreenFreeRegion(
                rootWidth = 1200,
                rootHeight = 2670,
                clockBottom = 578,
                margin = 50,
                bottomReserve = 360,
                notificationBounds = LockscreenNotificationBounds(955, 1300)
            )
        )
    }

    @Test
    fun safeCardLayoutUsesRemainingRegionAfterNotifications() {
        assertEquals(
            com.eza.hyperglow.root.surface.PlacementRect(0f, 1325f, 1200f, 2310f),
            lockscreenCardRegionAfterNotifications(
                rootWidth = 1200,
                rootHeight = 2670,
                clockBottom = 578,
                topMargin = 50,
                notificationGap = 25,
                bottomReserve = 360,
                notificationBounds = LockscreenNotificationBounds(955, 1300)
            )
        )
    }

    @Test
    fun safeCardLayoutWithoutNotificationsStartsBelowClock() {
        assertEquals(
            com.eza.hyperglow.root.surface.PlacementRect(0f, 628f, 1200f, 2310f),
            lockscreenCardRegionAfterNotifications(
                rootWidth = 1200,
                rootHeight = 2670,
                clockBottom = 578,
                topMargin = 50,
                notificationGap = 25,
                bottomReserve = 360,
                notificationBounds = null
            )
        )
    }

    @Test
    fun notificationBoundsCarryNativeCardWidthForLyricOutline() {
        assertEquals(
            LockscreenNotificationBounds(900, 1300, 42, 1158),
            lockscreenNotificationBounds(
                listOf(
                    LockscreenNotificationCandidate(
                        "com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaHeaderView",
                        top = 900,
                        bottom = 1300,
                        left = 42,
                        right = 1158
                    )
                ),
                hostHeight = 2670
            )
        )
    }

    @Test
    fun notificationLayoutUsesActualHeightInsteadOfExpandedLayoutHeight() {
        assertEquals(
            LockscreenNotificationCandidate(
                className = "ExpandableNotificationRow",
                top = 1213,
                bottom = 1389,
                left = 44,
                right = 1156
            ),
            lockscreenNotificationCandidateFromLayout(
                className = "ExpandableNotificationRow",
                stackLeft = 0,
                stackTop = 0,
                childX = 44f,
                childY = 1213f,
                layoutWidth = 1112,
                layoutHeight = 404,
                actualHeight = 176,
                clipTopAmount = 0,
                clipBottomAmount = 0,
                clipBounds = LockscreenNotificationClipBounds(0, 0, 1112, 176)
            )
        )
    }

    @Test
    fun mediaAndNotificationUnionEndsAtActualVisibleBottom() {
        val media = lockscreenNotificationCandidateFromLayout(
            "MiuiMediaHeaderView", 0, 0, 44f, 597f,
            1112, 582, 582, 0, 0,
            LockscreenNotificationClipBounds(0, 0, 1112, 582)
        )!!
        val notification = lockscreenNotificationCandidateFromLayout(
            "ExpandableNotificationRow", 0, 0, 44f, 1213f,
            1112, 404, 176, 0, 0,
            LockscreenNotificationClipBounds(0, 0, 1112, 176)
        )!!

        assertEquals(
            LockscreenNotificationBounds(597, 1389, 44, 1156),
            lockscreenNotificationBounds(listOf(media, notification), 2670)
        )
    }

    @Test
    fun notificationClipAmountsLimitVisibleLayoutState() {
        assertEquals(
            LockscreenNotificationCandidate("ExpandableNotificationRow", 1020, 1170, 60, 1140),
            lockscreenNotificationCandidateFromLayout(
                "ExpandableNotificationRow", 0, 0, 40f, 1000f,
                1120, 300, 200, 20, 30,
                LockscreenNotificationClipBounds(20, 10, 1100, 180)
            )
        )
    }

    @Test
    fun invisibleNotificationChildrenAreReservedOnlyDuringLinkage() {
        assertFalse(shouldIncludeLockscreenNotificationChild(4, 0f, linkageActive = false))
        assertTrue(shouldIncludeLockscreenNotificationChild(4, 0f, linkageActive = true))
        assertTrue(shouldIncludeLockscreenNotificationChild(0, 1f, linkageActive = false))
        assertFalse(shouldIncludeLockscreenNotificationChild(8, 1f, linkageActive = true))
    }

    @Test
    fun cachedNotificationBoundsPersistWhileNotificationStateRemainsActive() {
        val valid = LockscreenNotificationBounds(955, 1300)

        assertEquals(
            LockscreenNotificationGeometry(valid, valid),
            resolveLockscreenNotificationGeometry(true, null, valid, 2670)
        )
    }

    @Test
    fun inactiveNotificationStateClearsCachedBoundsImmediately() {
        val valid = LockscreenNotificationBounds(955, 1300)

        assertEquals(
            LockscreenNotificationGeometry(null, null),
            resolveLockscreenNotificationGeometry(false, null, valid, 2670)
        )
    }

    @Test
    fun activeNotificationStateWithoutCachedBoundsFailsClosed() {
        assertEquals(
            LockscreenNotificationGeometry(
                effectiveBounds = LockscreenNotificationBounds(0, 2670),
                cachedBounds = null
            ),
            resolveLockscreenNotificationGeometry(true, null, null, 2670)
        )
    }

    @Test
    fun changedValidNotificationBoundsReplaceCachedBounds() {
        val cached = LockscreenNotificationBounds(955, 1300)
        val current = LockscreenNotificationBounds(893, 1380, 127, 1073)

        assertEquals(
            LockscreenNotificationGeometry(current, current),
            resolveLockscreenNotificationGeometry(true, current, cached, 2670)
        )
    }

    @Test
    fun smallNotificationJitterIsFilteredByDeadBand() {
        val last = LockscreenNotificationBounds(955, 1300)
        val jittered = LockscreenNotificationBounds(956, 1302) // < 8px drift

        // Per-frame animation jitter well within the dead band must keep the last applied bounds.
        assertEquals(last, stabilizeNotificationBounds(jittered, last, deadBandPx = 8))
    }

    @Test
    fun largeNotificationShiftBeyondDeadBandIsAdopted() {
        val last = LockscreenNotificationBounds(955, 1300)
        val shifted = LockscreenNotificationBounds(900, 1380) // > 8px drift

        // A real layout change beyond the dead band must be adopted as the new bounds.
        assertEquals(shifted, stabilizeNotificationBounds(shifted, last, deadBandPx = 8))
    }

    @Test
    fun absentNotificationBoundsClearStabilizedValue() {
        // A null current clears the bounds as before — the dead band never resurrects a stale value.
        assertNull(stabilizeNotificationBounds(null, LockscreenNotificationBounds(955, 1300), 8))
    }

    @Test
    fun clockBottomPrefersXiaomiAnchorAndUsesDeepestFallbackOnlyWhenMissing() {
        assertEquals(
            578,
            preferredLockscreenClockBottom(2670, preferred = 578, fallbacks = listOf(837, 994))
        )
        assertEquals(
            837,
            preferredLockscreenClockBottom(2670, preferred = 0, fallbacks = listOf(720, 837))
        )
        assertEquals(837, maximumLockscreenClockBottom(2670, listOf(578, 837, 720)))
        assertEquals(2670, maximumLockscreenClockBottom(2670, listOf(578, 3000)))
        assertEquals(0, maximumLockscreenClockBottom(2670, emptyList()))
    }

    @Test
    fun unknownNotificationContentDoesNotBypassFailClosedCaller() {
        val candidates = listOf(
            LockscreenNotificationCandidate("android.view.View", 500),
            LockscreenNotificationCandidate("unknown.CustomNotification", 600)
        )

        assertEquals(null, topmostLockscreenNotificationTop(candidates, 2670))
        assertTrue(
            isLockscreenNotificationContentClass(
                "com.android.systemui.statusbar.notification.zen.ZenModeView"
            )
        )
    }

    @Test
    fun impossibleGeometryFailsAsZeroHeight() {
        assertEquals(
            LockscreenSceneRect(60, 896, 940, 896),
            calculateLockscreenSceneRect(1000, 900, 880, 16, 20, 880)
        )
    }

    @Test
    fun visibilityRequiresEverySecurityAndCapabilityGate() {
        val allowed = LockscreenVisibilityInputs(
            featureEnabled = true,
            supported = true,
            defaultTheme = true,
            primaryDisplay = true,
            keyguardShowing = true,
            bouncerShowing = false,
            freshSnapshot = true,
            usableArea = true
        )

        assertTrue(shouldShowLockscreen(allowed))
        assertFalse(shouldShowLockscreen(allowed.copy(featureEnabled = false)))
        assertFalse(shouldShowLockscreen(allowed.copy(supported = false)))
        // 自定义主题不再硬拦;只要 usableArea/keyguard/bouncer/freshSnapshot 都过就显示。
        assertTrue(shouldShowLockscreen(allowed.copy(defaultTheme = false)))
        assertFalse(shouldShowLockscreen(allowed.copy(primaryDisplay = false)))
        assertFalse(shouldShowLockscreen(allowed.copy(keyguardShowing = false)))
        assertFalse(shouldShowLockscreen(allowed.copy(bouncerShowing = true)))
        assertFalse(shouldShowLockscreen(allowed.copy(freshSnapshot = false)))
        assertFalse(shouldShowLockscreen(allowed.copy(usableArea = false)))
    }

    @Test
    fun snapshotEligibilityRejectsDisabledDemoFailedAndStaleStates() {
        val snapshot = com.eza.hyperglow.root.projection.LyricSnapshot(
            revision = 1,
            trackGeneration = 1,
            updatedAtElapsedMs = 1_000,
            visible = true,
            playbackActive = true,
            lockscreenEnabled = true,
            original = "line"
        )

        assertTrue(shouldRenderLockscreenSnapshot(snapshot, true, false, 2_000))
        assertFalse(shouldRenderLockscreenSnapshot(snapshot, false, false, 2_000))
        assertFalse(shouldRenderLockscreenSnapshot(snapshot, true, true, 2_000))
        assertFalse(
            shouldRenderLockscreenSnapshot(
                snapshot.copy(metadata = "AOD DEMO · layout"),
                true,
                false,
                2_000
            )
        )
        assertFalse(shouldRenderLockscreenSnapshot(snapshot, true, false, 16_001))
        // Paused (non-playback) snapshots fall back to the tighter 5 s freshness window.
        assertFalse(shouldRenderLockscreenSnapshot(snapshot.copy(playbackActive = false), true, false, 6_001))
    }

    @Test
    fun pausedSnapshotFreezesAtProjectedPositionAndReleasesKeepAlive() {
        val snapshot = com.eza.hyperglow.root.projection.LyricSnapshot(
            visible = true,
            durationMs = 20_000L,
            positionMs = 4_000L,
            sampledAtElapsedMs = 1_000L,
            speed = 1.25f,
            keepAlive = true,
            original = "line"
        )

        val frozen = freezeLockscreenSnapshot(snapshot, 3_000L)

        assertEquals(6_500L, frozen.positionMs)
        assertEquals(3_000L, frozen.sampledAtElapsedMs)
        assertEquals(0f, frozen.speed)
        assertFalse(frozen.keepAlive)
        assertTrue(frozen.visible)
    }

    @Test
    fun lockscreenSnapshotLifetimeFollowsStockMediaPlayerPresence() {
        val live = com.eza.hyperglow.root.projection.LyricSnapshot(
            visible = true,
            playbackActive = true,
            original = "live"
        )
        val hidden = live.copy(visible = false)
        val retained = live.copy(original = "paused", speed = 0f)

        assertEquals(live, resolveLockscreenMediaSnapshot(live, retained, true))
        assertEquals(retained, resolveLockscreenMediaSnapshot(hidden, retained, true))
        assertEquals(null, resolveLockscreenMediaSnapshot(live, retained, false))
        assertEquals(null, resolveLockscreenMediaSnapshot(hidden, retained, false))
        assertEquals(
            live,
            resolveLockscreenMediaSnapshot(
                live,
                retained,
                mediaPlayerPresent = false,
                transitionSourceActive = true
            )
        )
        assertEquals(
            retained,
            resolveLockscreenMediaSnapshot(
                hidden,
                retained,
                mediaPlayerPresent = false,
                transitionSourceActive = true
            )
        )
    }

    @Test
    fun repeatedHiddenReplayKeepsFrozenPausedSnapshot() {
        val live = com.eza.hyperglow.root.projection.LyricSnapshot(
            visible = true,
            durationMs = 20_000L,
            positionMs = 4_000L,
            sampledAtElapsedMs = 1_000L,
            speed = 1f,
            original = "line"
        )
        val hidden = live.copy(
            visible = false,
            playbackActive = false,
            pauseRetentionEligible = true,
            updatedAtElapsedMs = 3_000L
        )
        val first = retainedLockscreenSnapshotAfterUpdate(hidden, live, null, null, 3_000L, 10_000L)!!
        val replayed = retainedLockscreenSnapshotAfterUpdate(hidden, live, first, null, 8_000L, 10_000L)

        assertEquals(first, replayed)
        assertEquals(6_000L, replayed!!.positionMs)
        assertEquals(0f, replayed.speed)
        assertEquals(
            null,
            retainedLockscreenSnapshotAfterUpdate(hidden, live, null, null, 13_000L, 10_000L)
        )
    }

    @Test
    fun disabledPauseShowContentClearsPausedLyricsImmediately() {
        // 「暂停时显示歌曲信息、歌词」关闭时,锁屏暂停边按终止态处理:
        // 不冻结歌曲信息与歌词,与 AOD 侧同一开关语义。
        val live = com.eza.hyperglow.root.projection.LyricSnapshot(
            visible = true,
            playbackActive = true,
            keepAlive = true,
            durationMs = 20_000L,
            positionMs = 4_000L,
            sampledAtElapsedMs = 1_000L,
            speed = 1f,
            original = "line"
        )
        val paused = live.copy(
            visible = false,
            playbackActive = false,
            pauseRetentionEligible = true,
            updatedAtElapsedMs = 3_000L
        )

        assertEquals(
            null,
            retainedLockscreenSnapshotAfterUpdate(
                paused, live, null, null, 3_000L, 30_000L,
                pauseRetentionEnabled = false
            )
        )
        // 已经驻留中的快照在开关关闭后同样不再保留。
        val retained = retainedLockscreenSnapshotAfterUpdate(
            paused, live, null, null, 3_000L, 30_000L
        )!!
        assertEquals(
            null,
            retainedLockscreenSnapshotAfterUpdate(
                paused, live, retained, null, 3_500L, 30_000L,
                pauseRetentionEnabled = false
            )
        )
        // 传输间隙驻留(仍在播放)不受该开关影响。
        val gap = live.copy(visible = false, updatedAtElapsedMs = 3_000L)
        assertTrue(
            retainedLockscreenSnapshotAfterUpdate(
                gap, live, null, null, 3_000L, 5_000L,
                pauseRetentionEnabled = false
            ) != null
        )
    }

    @Test
    fun nonSpotifyAndExpiredPauseSnapshotsDoNotRender() {
        val live = com.eza.hyperglow.root.projection.LyricSnapshot(
            visible = true,
            lockscreenEnabled = true,
            updatedAtElapsedMs = 1_000L,
            original = "line"
        )
        val paused = live.copy(
            playbackActive = false,
            pauseRetentionEligible = true,
            speed = 0f
        )

        assertFalse(shouldRenderLockscreenSnapshot(live, true, false, 2_000L))
        assertTrue(shouldRenderLockscreenSnapshot(paused, true, false, 2_000L))
        assertEquals(
            null,
            retainedLockscreenSnapshotAfterUpdate(
                paused.copy(visible = false),
                live.copy(playbackActive = true),
                null,
                null,
                3_000L,
                0L
            )
        )
    }

    @Test
    fun sameHostAttachIsIdempotentAndInsertionStaysBehindNativeChildren() {
        val host = Any()

        assertTrue(shouldReuseLockscreenHost(host, host, true))
        assertFalse(shouldReuseLockscreenHost(host, Any(), true))
        assertFalse(shouldReuseLockscreenHost(host, host, false))
        assertEquals(0, LOCKSCREEN_INSERTION_INDEX)
    }

    @Test
    fun hiddenNotificationStackDoesNotReserveScreenSpace() {
        assertTrue(shouldUseLockscreenNotificationGeometry(hasNotification = true, stackShown = true))
        assertFalse(shouldUseLockscreenNotificationGeometry(hasNotification = true, stackShown = false))
        assertFalse(shouldUseLockscreenNotificationGeometry(hasNotification = false, stackShown = true))
    }

    @Test
    fun missingThemeProbeDoesNotBlockLockscreen() {
        assertTrue(resolveDefaultTheme(null))
        assertTrue(resolveDefaultTheme(true))
        assertFalse(resolveDefaultTheme(false))
    }

    @Test
    fun liveProducerSnapshotAllowsLockscreenWithoutStockMediaHeader() {
        assertTrue(
            resolveLockscreenMediaPlayerPresent(
                stockMediaPlayerVisible = false,
                liveSnapshotVisible = true
            )
        )
        assertTrue(
            resolveLockscreenMediaPlayerPresent(
                stockMediaPlayerVisible = true,
                liveSnapshotVisible = false
            )
        )
        assertFalse(
            resolveLockscreenMediaPlayerPresent(
                stockMediaPlayerVisible = false,
                liveSnapshotVisible = false
            )
        )
    }

    @Test
    fun tailRestoreDefaultReleasesLockscreenCardPerSurfaceDelay() {
        // 同一快照(lineEnd=10_000、position=13_000):息屏 delay=3 已到点、锁屏 delay=10
        // 未到点,因此只有息屏解除系统内容抑制;20_000 时锁屏也到点。
        fun active(delaySeconds: Int, nowElapsedMs: Long) =
            com.eza.hyperglow.aod.tailTimeoutActive(
                tailEligible = true,
                lineStartMs = 5_000L,
                lineEndMs = 10_000L,
                positionMs = 13_000L,
                sampledAtElapsedMs = 13_000L,
                speed = 1f,
                nowElapsedMs = nowElapsedMs,
                delaySeconds = delaySeconds
            )

        assertTrue(active(delaySeconds = 3, nowElapsedMs = 13_000L))
        assertFalse(active(delaySeconds = 10, nowElapsedMs = 13_000L))
        assertTrue(active(delaySeconds = 10, nowElapsedMs = 20_000L))

        assertTrue(
            com.eza.hyperglow.root.aod.shouldReleaseStockForTailTimeout(
                tailActive = active(delaySeconds = 3, nowElapsedMs = 13_000L),
                tailTimeoutBehavior = "restore_default"
            )
        )
        assertFalse(
            com.eza.hyperglow.root.aod.shouldReleaseStockForTailTimeout(
                tailActive = active(delaySeconds = 10, nowElapsedMs = 13_000L),
                tailTimeoutBehavior = "restore_default"
            )
        )
    }

    @Test
    fun adaptiveClockAnchorUsesVisibleBottomOnlyWhenMismatchExceedsTolerance() {
        // OS4(tolerance=0): getClockBottom()=573,可见时钟底边=444 → 取 444,卡片不再被压低。
        assertEquals(444, adaptiveLockscreenClockBottom(573, listOf(0, 444, 444), 0))
        // 时钟未 attach/被裁掉时可见候选全 0,保留原解析值。
        assertEquals(573, adaptiveLockscreenClockBottom(573, listOf(0, 0, 0), 0))
        // 多个可见容器同时有效时取最深的一个,避免与容器内更低元素重叠。
        assertEquals(500, adaptiveLockscreenClockBottom(573, listOf(444, 500), 0))
        // 非 OS4:64dp(≈此测试的像素口径)以内保留原解析值;超过才补偿。
        assertEquals(573, adaptiveLockscreenClockBottom(573, listOf(540), 64))
        assertEquals(500, adaptiveLockscreenClockBottom(573, listOf(500), 64))
    }

    @Test
    fun adaptiveMediaHeaderAnchorPrefersVisibleBottomOnlyWhenMismatchExceedsTolerance() {
        // OS4(tolerance=0): 同一帧布局算式=1719,可见底边=1494;取 1494 后卡片落 1528。
        assertEquals(1494, adaptiveMediaHeaderBottom(1719, 1494, 0)!!)
        // 可见底边缺失时回退布局算式;两者都没有则不放置。
        assertEquals(1719, adaptiveMediaHeaderBottom(1719, 0, 0)!!)
        assertNull(adaptiveMediaHeaderBottom(null, 0, 0))
        // 非 OS4:容差内保留布局算式,超过才取可见底边。
        assertEquals(1719, adaptiveMediaHeaderBottom(1719, 1690, 32))
        assertEquals(1494, adaptiveMediaHeaderBottom(1719, 1494, 32))
    }
}
