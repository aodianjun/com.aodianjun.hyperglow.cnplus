package com.eza.hyperglow.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpicyDocumentCommitOrderTest {
    private val identity =
        SpicyDocumentSessionIdentity("spicy", 12, "spotify:track:4uLU6hMCjMI75M1A2tKUQC")

    @Test
    fun successiveArrivalsCommitInOrder() {
        val order = SpicyDocumentCommitOrder()
        val revisions = (1..3).map { index ->
            order.nextArrivalRevision().also { revision ->
                assertTrue("arrival $index", order.accept(identity, revision))
            }
        }

        assertEquals(listOf(1L, 2L, 3L), revisions)
    }

    @Test
    fun anArrivalThatDoesNotAdvanceTheSameSessionIsRejected() {
        val order = SpicyDocumentCommitOrder()
        val committed = order.nextArrivalRevision()
        assertTrue(order.accept(identity, committed))

        assertFalse(order.accept(identity, committed))
        assertFalse(order.accept(identity, committed - 1L))
    }

    @Test
    fun aDifferentSessionStartsItsOwnOrder() {
        val order = SpicyDocumentCommitOrder()
        val first = order.nextArrivalRevision()
        assertTrue(order.accept(identity, first))

        val nextTrack = identity.copy(trackUri = "spotify:track:next")
        assertTrue(order.accept(nextTrack, order.nextArrivalRevision()))
        // A session that differs at all is not compared against the previous session's order.
        assertTrue(order.accept(nextTrack.copy(generation = 13), first))
    }

    /**
     * 桥关开一次:Android 销毁并重建 service,而 store 仍在同一进程里保留已提交的序号。
     * service 自己计数的版本重建后从 1 重开,对同一 producer/generation/track 已提交的 7 来说
     * 是过期值,producer 重连时重放的同一份文档会被 `commit-order revision=1` 拒绝,
     * 整首歌失去计时。
     */
    @Test
    fun aRecreatedServiceCanCommitTheSameDocumentAgain() {
        val order = SpicyDocumentCommitOrder()
        var committed = 0L
        repeat(7) {
            committed = order.nextArrivalRevision().also { revision ->
                assertTrue(order.accept(identity, revision))
            }
        }
        assertEquals(7L, committed)

        // 出问题的形状:序号按 service 实例计数。
        var serviceScopedRevision = 0L
        assertFalse(order.accept(identity, ++serviceScopedRevision))

        // 序号现在由比较它的一方分配,service 重建无法把它回退。
        assertTrue(order.accept(identity, order.nextArrivalRevision()))
    }

    @Test
    fun aStaleArrivalIsStillRejectedAfterTheServiceIsRecreated() {
        val order = SpicyDocumentCommitOrder()
        val before = order.nextArrivalRevision()
        assertTrue(order.accept(identity, before))

        // 重建后的 service 先提交新文档,再排空上一个实例排队的解析结果:乱序仍然拒绝。
        val after = order.nextArrivalRevision()
        assertTrue(order.accept(identity, after))
        assertFalse(order.accept(identity, before))
    }

    @Test
    fun theStoreAllocatesArrivalRevisionsForEveryServiceInstance() {
        val first = SpicyBridgeDocumentStore.nextArrivalRevision()
        val second = SpicyBridgeDocumentStore.nextArrivalRevision()

        assertEquals(first + 1L, second)
    }
}
