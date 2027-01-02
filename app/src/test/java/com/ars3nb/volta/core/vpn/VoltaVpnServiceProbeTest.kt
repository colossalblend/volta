package com.ars3nb.volta.core.vpn

import com.ars3nb.volta.data.model.VpnConnectionState

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltaVpnServiceProbeTest {
    @Test fun handoverRetriesBackOffWithoutClosingTheTunnelOrCyclingNodes() {
        assertEquals(0L, handoverDelayMs(0))
        assertEquals(1_000L, handoverDelayMs(1))
        assertEquals(2_000L, handoverDelayMs(2))
        assertEquals(15_000L, handoverDelayMs(12))
        assertEquals(15_000L, handoverDelayMs(Int.MAX_VALUE))
    }

    @Test fun aSuccessfulFirstProbeDoesNotWaitForAnotherAttempt() = runBlocking {
        var probes = 0
        val result = verifyTunnel(2, 350, { true }) { probes++; true }
        assertEquals(true, result)
        assertEquals(1, probes)
    }

    @Test fun offlineKeepsRetryingUntilTheSameRequestStarts() = runBlocking {
        val waits = mutableListOf<Long>()
        var calls = 0
        retryOfflineStart(wait = { waits.add(it) }) { ++calls == 8 }
        assertEquals(8, calls)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 15000L, 15000L, 15000L), waits)
    }

    @Test fun cancelDuringOfflineWaitStopsBeforeAnotherPick() {
        var calls = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                retryOfflineStart(wait = { throw CancellationException() }) { calls++; false }
            }
        }
        assertEquals(1, calls)
    }
    @Test fun missingNetworkCallbackCannotLeaveTheFirstConnectionPendingForever() {
        assertFalse(initialExitExpired(14_999, true, true, false))
        assertTrue(initialExitExpired(15_000, true, true, false))
        assertFalse(initialExitExpired(15_000, false, true, false))
        assertFalse(initialExitExpired(15_000, true, false, false))
        assertFalse(initialExitExpired(15_000, true, true, true))
    }

    @Test fun aProbeThatNeverCallsBackIsBoundedAndCanBeRetried() = runBlocking {
        var calls = 0
        val result = verifyTunnel(2, 0, { true }, timeoutMs = 100) {
            if (++calls == 1) kotlinx.coroutines.awaitCancellation()
            true
        }
        assertEquals(true, result)
        assertEquals(2, calls)
    }
    @Test
    fun onlyAConfirmedCurrentExitPublishesConnected() {
        assertEquals(VpnConnectionState.CONNECTING, exitState(verified = false, current = true))
        assertEquals(VpnConnectionState.CONNECTED, exitState(verified = true, current = true))
        assertNull(exitState(verified = true, current = false))
        assertNull(exitState(verified = false, current = false))
    }

    @Test
    fun sameIdCannotValidateAnOldSelectionAndDeletionVetoesSuccess() {
        assertTrue(selectionMatches(7, 7, 3, 3))
        assertFalse(selectionMatches(7, 7, 3, 5))
        assertFalse(selectionMatches(7, null, 3, 3))
        assertFalse(selectionMatches(7, 8, 3, 3))
    }

    @Test
    fun checksCannotUseTheProfileSocksPortOrReuseAnotherCoresConnections() {
        val base = OkHttpClient()
        val first = exitProbeClient(base)
        val second = exitProbeClient(base)
        assertEquals(Proxy.Type.SOCKS, first.proxy?.type())
        assertEquals(InetSocketAddress("127.0.0.1", ConfigBuilder.EXIT_CHECK_PORT), first.proxy?.address())
        assertFalse(first.followRedirects)
        assertNotSame(first.connectionPool, second.connectionPool)
    }

    @Test
    fun onlyTheExpectedApplicationReplyConfirmsTheExit() = runBlocking {
        for (code in listOf(200, 302, 403, 405, 500, 503)) {
            assertFalse("HTTP $code", probeThroughTunnel(replies(code, code)))
        }
        assertFalse(probeThroughTunnel(replies(null, null)))
        assertTrue(probeThroughTunnel(replies(403, 204)))
        assertTrue(probeThroughTunnel(replies(204, null)))
    }

    @Test
    fun aTransientFailureIsRetriedAndOnlyRepeatedFailuresCanMoveTheTunnel() = runBlocking {
        var calls = 0
        assertEquals(true, verifyTunnel(2, 0, { true }) { ++calls == 2 })
        assertEquals(2, calls)
        calls = 0
        assertEquals(false, verifyTunnel(2, 0, { true }) { calls++; false })
        assertEquals(2, calls)
    }

    @Test
    fun lossOfNetworkOrNewerRequestDiscardsBothLateSuccessAndLateFailure() = runBlocking {
        for (reply in listOf(true, false)) {
            var current = true
            var calls = 0
            val verdict = verifyTunnel(2, 0, { current }) {
                calls++
                current = false
                reply
            }
            assertNull(verdict)
            assertEquals(1, calls)
        }
        assertNull(verifyTunnel(2, 0, { false }) { error("No probe while offline") })
    }

    @Test
    fun cancellationIsNeverAProbeFailure() {
        assertThrows(CancellationException::class.java) {
            runBlocking { verifyTunnel(2, 0, { true }) { throw CancellationException() } }
        }
    }

    @Test
    fun notificationStopDuringBackoffOrProviderCannotIssueAReplacement() = runBlocking {
        var requestSeq = 1
        var commands = 0
        val plan = VoltaVpnService.ConnectionPlan(10L, "new", "fresh")
        withCurrentReplacement(0, { requestSeq == 0 }, { error("Obsolete request") }) { commands++ }
        withCurrentReplacement(0, { requestSeq == 1 }, { requestSeq++; plan }) { commands++ }
        assertEquals(0, commands)
        withCurrentReplacement(0, { requestSeq == 2 }, { plan }) { commands++ }
        assertEquals(1, commands)
    }

    @Test
    fun aDeletedOrChangedRollbackTargetCannotResurrectTheCachedConfig() = runBlocking {
        val saved = VoltaVpnService.ConnectionPlan(10L, "old", "stale")
        assertNull(rollbackTarget(11L, saved) { _, _ -> null })
        assertNull(rollbackTarget(11L, saved) { _, _ -> saved.copy(serverId = 12L) })
        val rebuilt = saved.copy(configJson = "fresh")
        assertEquals(rebuilt.copy(origin = SwitchOrigin.FALLBACK), rollbackTarget(11L, saved) { failed, back ->
            assertEquals(11L, failed)
            assertEquals(10L, back)
            rebuilt
        })
    }

    @Test
    fun onlyTheSwitchForTheVerifiedTargetCanFinishAfterAHandover() {
        val moving = VoltaVpnService.Switching(5, "A", 7, "B")
        assertEquals(moving, pendingSwitch(moving, 5))
        assertNull(pendingSwitch(moving, 7))
        assertNull(pendingSwitch(null, 7))
    }

    // Intercept before DNS or sockets; even a test failure cannot contact a real host.
    private fun replies(google: Int?, cloudflare: Int?): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val status = when (request.url.host) {
                "www.gstatic.com" -> google
                "cp.cloudflare.com" -> cloudflare
                else -> null
            } ?: throw IOException("No answer")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("Probe").body("".toResponseBody()).build()
        }.build()
}
