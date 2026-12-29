package com.ars3nb.volta.core.ping

import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepBoardEvidenceTest {
    @Test
    fun onlyAValidRoundTripThroughTheCandidateConfirmsAnExchange() {
        val real = PingResult("node", PingType.REAL_DELAY, 17, true)
        assertTrue(PingEngine.confirmsExchange(real))
        assertFalse(PingEngine.confirmsExchange(real.copy(success = false)))
        assertFalse(PingEngine.confirmsExchange(real.copy(latencyMs = -1)))
        assertFalse(PingEngine.confirmsExchange(real.copy(estimate = true)))
        assertFalse(PingEngine.confirmsExchange(real.copy(type = PingType.TCP)))
    }

    @Test
    fun aDirectAnswerIsUsefulButOnlyAnEstimateOfTheExit() {
        for (type in listOf(PingType.TCP, PingType.ICMP, PingType.HTTP_GET)) {
            val result = PingResult("node", type, 8, true, timestamp = 321)
            val cell = LiveCheck.of(result)
            assertTrue(cell.ok)
            assertTrue(cell.estimate)
            assertEquals(321L, cell.at)
        }
    }

    @Test
    fun aCarrierEstimateAndARealExchangeRemainDistinctInTheSameSweep() {
        val carrier = PingResult("node", PingType.REAL_DELAY, 12, true, estimate = true)
        val board = SweepBoard.IDLE.start(listOf(1L, 2L))
            .record(1L, carrier)
            .record(2L, carrier.copy(estimate = false))
            .finish()
        assertEquals(2, board.ok)
        assertTrue(board.cell(1L)!!.estimate)
        assertFalse(board.cell(2L)!!.estimate)
    }
}
