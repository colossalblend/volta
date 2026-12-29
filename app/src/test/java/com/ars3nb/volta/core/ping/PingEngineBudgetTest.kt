package com.ars3nb.volta.core.ping

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class PingEngineBudgetTest {
    private val engine = PingEngine(RuntimeEnvironment.getApplication())

    // Missing addresses exercise validation and result delivery without opening sockets.
    private fun servers(count: Int) = (1L..count.toLong()).map {
        ServerEntity(id = it, remark = "node-$it", address = "", port = 443)
    }

    @Test
    fun cancellationDuringTheFirstUnreachableResultStopsTheBatch() = runBlocking {
        val delivered = mutableListOf<Long>()
        val job = launch {
            engine.pingServers(servers(10), PingType.REAL_DELAY) { id, _ ->
                delivered += id
                currentCoroutineContext().cancel()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(1L), delivered)
    }

    @Test
    fun quickCheckDoesNotSweepTheSubscriptionOrReportSkippedNodesAsDead() = runBlocking {
        for (size in listOf(10, 100, 1_000)) {
            val results = engine.pingServersQuick(servers(size), PingType.REAL_DELAY)
            assertEquals(listOf(1L, 2L, 3L, 4L), results.map { it.first })
            assertTrue(results.all { !it.second.success && it.second.estimate })
        }
    }

    @Test
    fun neitherFastRaceSchedulesTheWholeTier() = runBlocking {
        for (size in listOf(10, 100, 1_000)) {
            val all = servers(size)
            assertEquals(4, engine.firstToAnswer(all).asked)
            assertEquals(4, engine.raceRanked(all).asked)
            assertEquals(PingEngine.RaceOutcome.NONE, engine.raceRanked(all, deadlineMs = 0))
        }
    }

    @Test
    fun theUdpPathHonoursTheSweepBudgetEvenForATcpRequest() = runBlocking {
        val udp = servers(1).single().copy(protocol = ProtocolType.WIREGUARD)
        val result = engine.pingServers(listOf(udp), PingType.TCP, realDelayTimeoutMs = 0).single().second
        assertEquals(PingType.REAL_DELAY, result.type)
        assertTrue(!result.success)
        assertTrue(result.estimate)
    }

    @Test
    fun anUnreadableCarrierLinkDoesNotChargeAnExitFailure() = runBlocking {
        val carrier = servers(1).single().copy(protocol = ProtocolType.OPENFLUX)
        val result = engine.pingServer(carrier, PingType.REAL_DELAY)
        assertTrue(!result.success && result.estimate)
    }

    @Test
    fun explicitSweepStillReportsEveryNodeInInputOrder() = runBlocking {
        val all = servers(100)
        val results = engine.pingServers(all, PingType.TCP, maxParallel = 3)
        assertEquals(all.map { it.id }, results.map { it.first })
    }

    @Test
    fun invalidLatencyNeverStartsAnExpensiveMeasurement() {
        val invalid = PingResult("node", PingType.TCP, -1, true)
        assertTrue(PingEngine.reachableIds(listOf(1L to invalid)).isEmpty())
    }
}
