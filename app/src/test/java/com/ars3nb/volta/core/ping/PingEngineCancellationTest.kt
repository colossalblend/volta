package com.ars3nb.volta.core.ping

import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PingEngineCancellationTest {
    private val tcp = ServerEntity(id = 1, remark = "tcp", address = "", port = 443)
    private val udp = tcp.copy(id = 2, protocol = ProtocolType.WIREGUARD)

    @Test
    fun aRankedHandshakeWaitsForAnActualExchangeWithinTheGraceWindow() = runBlocking {
        val result = PingEngine.race(listOf(tcp, udp), 2_500, 250) {
            if (it == tcp) PingResult("tcp", PingType.TCP, 1, true)
            else PingResult("udp", PingType.REAL_DELAY, 25, true)
        }
        assertEquals(udp, result.winner)
        assertTrue(result.confirmed)
    }

    @Test
    fun returningTheWinnerCancelsOutstandingProbes() = runBlocking {
        val stopped = CompletableDeferred<Unit>()
        val result = PingEngine.race(listOf(udp, tcp), 2_500, 0) {
            if (it == udp) {
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            PingResult("tcp", PingType.TCP, 3, true, estimate = true)
        }
        assertEquals(tcp, result.winner)
        assertFalse(result.confirmed)
        assertTrue(stopped.isCompleted)
    }

    @Test
    fun cancellingTheCallerAlsoCancelsTheCandidates() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val owner = async {
            PingEngine.race(listOf(udp), 2_500, 250) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        entered.await()
        owner.cancelAndJoin()
        assertTrue(owner.isCancelled)
        assertTrue(stopped.isCompleted)
    }

    @Test
    fun anUninterruptibleCallKeepsItsSlotAndACancelledWaiterNeverDials(): Unit = runBlocking {
        val slots = ProbeSlots(1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        withTimeout(5_000) {
            val owner = async {
                slots.run {
                    withContext(NonCancellable) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            }
            try {
                entered.await()
                owner.cancelAndJoin()
                assertNull(withTimeoutOrNull(100) { slots.run { late.complete(Unit) } })
            } finally {
                release.complete(Unit)
            }
            assertEquals(7, slots.run { 7 })
            assertFalse(late.isCompleted)
        }
    }
}
