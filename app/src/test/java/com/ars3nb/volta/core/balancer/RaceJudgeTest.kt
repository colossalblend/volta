package com.ars3nb.volta.core.balancer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RaceJudgeTest {

    @Test
    fun previousServerDoesNotWinBeforeOtherMeasurementsArrive() {
        val judge = RaceJudge(size = 4, graceMs = 250)
        judge.record(rank = 0, ok = true, latencyMs = 378, at = 378)
        assertFalse(judge.decided(now = 378))
        judge.record(rank = 2, ok = true, latencyMs = 47, at = 390)
        assertEquals(2, judge.leader())
        assertEquals(47L, judge.latencyOf(2))
        assertTrue(judge.decided(now = 628))
    }

    @Test
    fun slowerRememberedNodeCannotOverrideFasterMeasurement() {
        val judge = RaceJudge(size = 3, graceMs = 250)
        judge.record(rank = 2, ok = true, latencyMs = 40, at = 40)
        assertFalse(judge.decided(now = 40))
        judge.record(rank = 0, ok = true, latencyMs = 180, at = 180)
        assertFalse(judge.decided(now = 180))
        assertEquals(2, judge.leader())
    }

    @Test
    fun afterTheGraceTheFirstAnswerTakesIt() {
        val judge = RaceJudge(size = 3, graceMs = 250)
        judge.record(rank = 1, ok = true, latencyMs = 50, at = 50)
        assertFalse(judge.decided(now = 299))
        assertEquals(1L, judge.waitLimit(now = 299))
        assertTrue(judge.decided(now = 300))
        assertEquals(1, judge.leader())
        // The favourite answering after that changes nothing: the race was over.
    }

    @Test
    fun rememberedTcpCannotEndTheRaceWhileAnExitCanStillConfirm() {
        val judge = RaceJudge(size = 3, graceMs = 250, confirmationRanks = setOf(1, 2))
        judge.record(rank = 0, ok = true, latencyMs = 10, at = 10)
        assertFalse(judge.decided(now = 10))
        judge.record(rank = 2, ok = true, latencyMs = 80, at = 80, confirmed = true)
        assertEquals(2, judge.leader())
        assertFalse(judge.decided(now = 80))
        judge.record(rank = 1, ok = true, latencyMs = 120, at = 120, confirmed = true)
        assertEquals(2, judge.leader())
        assertTrue(judge.decided(now = 120))
    }

    @Test
    fun confirmationNeverExtendsTheGracePeriodOrRevivesFailure() {
        val judge = RaceJudge(size = 3, graceMs = 250, confirmationRanks = setOf(1, 2))
        judge.record(rank = 0, ok = true, latencyMs = 10, at = 10)
        judge.record(rank = 1, ok = false, latencyMs = -1, at = 110, confirmed = true)
        assertEquals(0, judge.leader())
        assertEquals(1L, judge.waitLimit(now = 259))
        assertTrue(judge.decided(now = 260))
        judge.record(rank = 2, ok = true, latencyMs = 261, at = 261, confirmed = true)
        assertEquals(0, judge.leader())
    }

    @Test
    fun aQueuedLateAnswerCannotChangeTheWinnerAfterTheGracePeriod() {
        val judge = RaceJudge(size = 2, graceMs = 250)
        judge.record(rank = 1, ok = true, latencyMs = 40, at = 40)
        judge.record(rank = 0, ok = true, latencyMs = 291, at = 291)
        assertTrue(judge.decided(now = 291))
        assertEquals(1, judge.leader())
        assertEquals(1, judge.answers)
    }

    @Test
    fun failedFavouritesStopTheWaitEarly() {
        val judge = RaceJudge(size = 3, graceMs = 250)
        judge.record(rank = 2, ok = true, latencyMs = 30, at = 30)
        judge.record(rank = 0, ok = false, latencyMs = -1, at = 35)
        assertFalse(judge.decided(now = 35))
        judge.record(rank = 1, ok = false, latencyMs = -1, at = 50)
        assertTrue(judge.decided(now = 50))
        assertEquals(2, judge.leader())
        assertEquals(1, judge.answers)
    }

    @Test
    fun nobodyAnsweringIsNoWinnerOnceAllAreOut() {
        val judge = RaceJudge(size = 2, graceMs = 250)
        assertNull(judge.waitLimit(now = 0))
        judge.record(rank = 0, ok = false, latencyMs = -1, at = 10)
        assertFalse(judge.decided(now = 10))
        judge.record(rank = 1, ok = false, latencyMs = -1, at = 20)
        assertTrue(judge.decided(now = 20))
        assertNull(judge.leader())
        assertEquals(0, judge.answers)
    }

    @Test
    fun aSecondReportForTheSameContenderIsIgnored() {
        val judge = RaceJudge(size = 2, graceMs = 250)
        judge.record(rank = 1, ok = false, latencyMs = -1, at = 10)
        judge.record(rank = 1, ok = true, latencyMs = 20, at = 20)
        assertNull(judge.leader())
        judge.record(rank = 7, ok = true, latencyMs = 5, at = 30)
        assertNull(judge.leader())
    }
}
