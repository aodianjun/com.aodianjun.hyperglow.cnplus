package com.eza.hyperglow.hmc.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricSourceRaceTest {

    private data class Result(val source: String, val wordTimed: Boolean, val score: Int)

    private fun race() = LyricSourceRace<Result>(
        { it.wordTimed },
        { it.score }
    )

    @Test
    fun firstLineResultIsReplacedByWordTimedResult() {
        val race = race()
        assertTrue(race.offer(Result("KUWO", wordTimed = false, score = 2)))
        assertTrue(race.offer(Result("QM", wordTimed = true, score = 1)))
        assertFalse(race.offer(Result("KUGOU", wordTimed = false, score = 3)))
        assertEquals("QM", race.selected()?.source)
    }

    @Test
    fun higherScoreReplacesWithinSameKind() {
        val race = race()
        assertTrue(race.offer(Result("NE", wordTimed = true, score = 1)))
        assertTrue(race.offer(Result("QM", wordTimed = true, score = 2)))
        assertFalse(race.offer(Result("KUWO", wordTimed = true, score = 2)))
        assertEquals("QM", race.selected()?.source)
    }

    @Test
    fun equalOrLowerScoresKeepFirstArrival() {
        val race = race()
        assertTrue(race.offer(Result("NE", wordTimed = true, score = 95)))
        assertFalse(race.offer(Result("QM", wordTimed = true, score = 95)))
        assertFalse(race.offer(Result("KUGOU", wordTimed = true, score = 90)))
        assertEquals("NE", race.selected()?.source)
    }

    @Test
    fun nullCandidatesAreIgnored() {
        val race = race()
        assertFalse(race.offer(null))
        assertEquals(null, race.selected())
    }
}
