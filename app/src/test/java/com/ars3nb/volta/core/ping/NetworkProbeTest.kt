package com.ars3nb.volta.core.ping

import com.ars3nb.volta.core.ping.NetworkProbe.Observation
import com.ars3nb.volta.data.model.NetworkRegime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class NetworkProbeTest {

    @Test
    fun probesTheHostsFromTheSpec() {
        assertEquals(listOf("google.com", "ars3nb.ru", "calculator888.ru"), NetworkProbe.HOME_HOSTS.map { it.first })
        assertEquals(listOf("vk.ru", "ya.ru", "appbank.pw"), NetworkProbe.LTE_HOSTS.map { it.first })
    }

    @Test
    fun twoLocalSuccessesCanSuggestTheLteGroup() {
        assertEquals(NetworkRegime.WHITELIST_ONLY, NetworkProbe.classify(homeOk = 0, lteOk = 2))
    }

    @Test
    fun oneHostCannotSettleTheGroup() {
        assertEquals(NetworkRegime.UNKNOWN, NetworkProbe.classify(homeOk = 1, lteOk = 3))
        assertEquals(NetworkRegime.UNKNOWN, NetworkProbe.classify(homeOk = 1, lteOk = 0))
        assertEquals(NetworkRegime.UNKNOWN, NetworkProbe.classify(homeOk = 0, lteOk = 1))
        assertEquals(NetworkRegime.OPEN, NetworkProbe.classify(homeOk = 2, lteOk = 0))
    }

    @Test
    fun silenceDoesNotProveTheDeviceIsOffline() {
        assertEquals(NetworkRegime.UNKNOWN, NetworkProbe.classify(homeOk = 0, lteOk = 0))
    }

    @Test
    fun tcpWithoutTlsAndDnsFailureDoNotProveAccess() = runBlocking {
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }) { request ->
            assertTrue(request.url.isHttps)
            assertEquals("HEAD", request.method)
            when (request.url.host) {
                "google.com" -> throw SSLHandshakeException("TCP only")
                "ars3nb.ru" -> throw UnknownHostException()
                else -> throw SocketTimeoutException()
            }
        }
        assertEquals(Observation.TLS_ERROR, outcome.observations["google.com"])
        assertEquals(Observation.DNS_ERROR, outcome.observations["ars3nb.ru"])
        assertEquals(Observation.TIMEOUT, outcome.observations["ya.ru"])
        assertFalse(outcome.budgetExpired)
        assertFalse(outcome.hasAnyNetwork)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun redirectsAndErrorPagesAreResponsesButNotSuccesses() = runBlocking {
        val codes = mapOf(
            "google.com" to 302, "ars3nb.ru" to 403, "calculator888.ru" to 405,
            "vk.ru" to 301, "ya.ru" to 503, "appbank.pw" to 307
        )
        val outcome = NetworkProbe().measure(fast = false, now = { 100L }) { request ->
            codes.getValue(request.url.host)
        }
        assertEquals(Observation.REDIRECT, outcome.observations["google.com"])
        assertEquals(Observation.HTTP_ERROR, outcome.observations["ars3nb.ru"])
        assertEquals(Observation.HTTP_ERROR, outcome.observations["calculator888.ru"])
        assertEquals(Observation.HTTP_ERROR, outcome.observations["ya.ru"])
        assertFalse(outcome.portalSuspected)
        assertFalse(outcome.hasAnyNetwork)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun loginRequiredOverridesSuccessfulControlSites() = runBlocking {
        val outcome = NetworkProbe().measure(fast = false, now = { 100L }) { request ->
            if (request.url.host == "vk.ru") 511 else 200
        }
        assertTrue(outcome.portalSuspected)
        assertFalse(outcome.hasAnyNetwork)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun aSingleSuccessIsPartialConnectivity() = runBlocking {
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }) { request ->
            if (request.url.host == "ya.ru") 204 else 503
        }
        assertTrue(outcome.hasAnyNetwork)
        assertEquals(1, outcome.localOk)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun localSuccessesDoNotOutvoteHomeHttpResponses() = runBlocking {
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }) { request ->
            if (request.url.host in listOf("vk.ru", "ya.ru")) 200 else 403
        }
        assertTrue(outcome.hasAnyNetwork)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun failedHomeDnsDoesNotForceTheLocalGroup() = runBlocking {
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }) { request ->
            if (request.url.host in listOf("vk.ru", "ya.ru")) 200 else throw UnknownHostException()
        }
        assertTrue(outcome.hasAnyNetwork)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun failedHomeTlsDoesNotForceTheLocalGroup() = runBlocking {
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }) { request ->
            if (request.url.host in listOf("vk.ru", "ya.ru")) 200 else throw SSLHandshakeException("TLS")
        }
        assertTrue(outcome.hasAnyNetwork)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun localHintNeedsCompletedHomeFailuresAndMultipleSuccesses() = runBlocking {
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }) { request ->
            if (request.url.host in listOf("vk.ru", "ya.ru")) 200 else throw SocketTimeoutException()
        }
        assertEquals(6, outcome.probes.size)
        assertEquals(NetworkRegime.WHITELIST_ONLY, outcome.regime)
    }

    @Test
    fun noBudgetDoesNotStartOrFailAnyRequest() = runBlocking {
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }, budgetMs = 0L) {
            error("no request allowed")
        }
        assertTrue(outcome.budgetExpired)
        assertFalse(outcome.hasAnyNetwork)
        assertTrue(outcome.probes.isEmpty())
        assertEquals(6, outcome.observations.values.count { it == Observation.NO_DATA })
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun wakingAfterTheDeadlineDropsLateAnswersAndStopsQueuedRequests() = runBlocking {
        var clock = 0L
        var started = 0
        val outcome = NetworkProbe().measure(fast = false, now = { clock }) {
            started++
            clock = 60_000L
            200
        }
        assertEquals(1, started)
        assertTrue(outcome.budgetExpired)
        assertTrue(outcome.probes.isEmpty())
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
    }

    @Test
    fun slowHomeResponsesCanStillSettleTheGroupDespiteOneFailedTarget() = runBlocking {
        val localAnswered = CompletableDeferred<Unit>()
        var local = 0
        var clock = 100L
        val outcome = NetworkProbe().measure(fast = true, now = { clock }) { request ->
            when (request.url.host) {
                "google.com" -> throw UnknownHostException()
                "ars3nb.ru", "calculator888.ru" -> {
                    localAnswered.await()
                    clock = 1_600L
                    200
                }
                else -> {
                    if (++local == 3) localAnswered.complete(Unit)
                    204
                }
            }
        }
        assertEquals(NetworkRegime.OPEN, outcome.regime)
        assertEquals(2, outcome.foreignOk)
        assertEquals(100L, outcome.measuredAtElapsedMs)
    }

    @Test
    fun earlyOpenDoesNotInventFailuresForUnfinishedCalls() = runBlocking {
        val pending = CompletableDeferred<Int>()
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }) { request ->
            if (request.url.host in listOf("ars3nb.ru", "google.com")) 204 else pending.await()
        }
        assertEquals(NetworkRegime.OPEN, outcome.regime)
        assertFalse(outcome.budgetExpired)
        assertEquals(2, outcome.probes.size)
        assertTrue(outcome.probes.all { it.reachable })
        assertEquals(4, outcome.observations.values.count { it == Observation.NO_DATA })
        assertEquals(3, outcome.foreignTotal)
        assertEquals(3, outcome.localTotal)
    }

    @Test
    fun expiredBudgetLeavesSlowHomeUnknownEvenWithLocalSuccesses() = runBlocking {
        val pending = CompletableDeferred<Int>()
        val outcome = NetworkProbe().measure(fast = true, now = { 100L }, budgetMs = 200L) { request ->
            if (request.url.host in listOf("ya.ru", "vk.ru")) 200 else pending.await()
        }
        assertTrue(outcome.budgetExpired)
        assertTrue(outcome.hasAnyNetwork)
        assertEquals(2, outcome.localOk)
        assertEquals(NetworkRegime.UNKNOWN, outcome.regime)
        assertEquals(2, outcome.probes.size)
        assertEquals(Observation.NO_DATA, outcome.observations["google.com"])
    }

    @Test(expected = CancellationException::class)
    fun cancelledExchangeIsNotAProbeFailure() {
        runBlocking {
            NetworkProbe().measure(fast = false, now = { 100L }) { throw CancellationException() }
        }
    }

    @Test
    fun parentCancellationStopsPendingRequestsWithoutPublishing() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Int>()
        var stopped = 0
        var published = false
        val run = async {
            NetworkProbe().measure(fast = true, now = { 100L }) {
                started.complete(Unit)
                try {
                    pending.await()
                } finally {
                    stopped++
                }
            }
            published = true
        }
        started.await()
        run.cancel()
        run.join()
        assertTrue(stopped > 0)
        assertFalse(published)
    }
}
