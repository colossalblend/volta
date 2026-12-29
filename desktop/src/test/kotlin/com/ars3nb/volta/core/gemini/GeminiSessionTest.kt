package com.ars3nb.volta.core.gemini

import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.VpnConnectionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class GeminiSessionTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val off = GeminiAccess(1, 2, ConnectMode.MANUAL, null, 3, VpnConnectionState.DISCONNECTED)
    private val up = off.copy(vpnState = VpnConnectionState.CONNECTED, serverId = 7L, checkPort = 10807)
    private var server = ServerEntity(id = 7, remark = "sample", address = "proxy.invalid", port = 443)
    private var elapsed = 50L
    private var calls = 0
    private var writes = 0
    private var permitted = true
    private val reply = CompletableDeferred<Unit>()
    private val session = GeminiSession(scope, { server }, { permitted }, { _, _, guard ->
        guard()
        calls++
        if (calls == 1) withContext(NonCancellable) { reply.await() }
        GeminiResult(GeminiStatus.AVAILABLE, GeminiReason.FLAG_ON, checkedAt = 123, measuredAtMs = elapsed)
    }, { writes++ }, { elapsed })

    @After fun close() { reply.complete(Unit); scope.cancel() }

    @Test fun onlyExplicitlyPermittedDisconnectedSnapshotCanBeConfirmed() {
        val allowed = off.copy(directAllowed = true)
        session.checkDirect(allowed)
        for (state in VpnConnectionState.entries) {
            val access = if (state == VpnConnectionState.CONNECTED) up.copy(directAllowed = true)
                else off.copy(vpnState = state, directAllowed = state != VpnConnectionState.DISCONNECTED)
            session.updateAccess(access)
            session.checkDirect(session.access.value ?: allowed)
        }
        session.updateAccess(allowed)
        val previous = session.access.value!!
        session.updateAccess(null)
        session.updateAccess(allowed)
        session.checkDirect(previous)
        permitted = false
        session.checkDirect(session.access.value!!)
        assertEquals(0, calls)
        permitted = true
        reply.complete(Unit)
        session.checkDirect(session.access.value!!)
        assertEquals(1, calls)
        assertEquals(GeminiPath.DIRECT, session.directResult.value?.path)
        assertTrue(session.results.value.isEmpty())
        assertEquals(0, writes)
        session.updateAccess(up)
        assertNull(session.directResult.value)
    }

    @Test fun lateAnswerForSameServerCannotReplaceNewAttempt() {
        session.updateAccess(up)
        session.check(7)
        session.check(7)
        assertEquals(1, calls)
        session.updateAccess(up.copy(attemptId = 4))
        session.check(7)
        assertEquals(2, calls)
        elapsed = 200
        reply.complete(Unit)
        assertEquals(50L, session.results.value[7L]?.measuredAtMs)
        assertEquals(1, writes)
        assertTrue(session.running.value.isEmpty())
    }

    @Test fun changingServerConfigurationMidRequestDiscardsAnswer() {
        session.updateAccess(up)
        session.check(7)
        server = server.copy(port = 8443)
        reply.complete(Unit)
        assertTrue(session.results.value.isEmpty())
        assertEquals(0, writes)
    }

    @Test fun unknownRouteAndAnotherServerWhileConnectedNeverStartACheck() {
        session.check(7)
        session.updateAccess(up.copy(checkPort = null))
        session.check(7)
        session.updateAccess(up.copy(serverId = 8))
        session.check(7)
        session.check(0)
        assertEquals(0, calls)
    }

    @Test fun changesInvalidateTheVerdictEvenForTheSameServerAndPort() {
        reply.complete(Unit)
        for (next in listOf(up.copy(networkGeneration = 2), up.copy(attemptId = 3), up.copy(checkPort = 10808),
            up.copy(mode = ConnectMode.AUTO_HOME), up.copy(subscriptionId = 4), up.copy(configurationGeneration = 5), null)) {
            session.updateAccess(up)
            session.check(7)
            val current = session.results.value.getValue(7L)
            assertEquals(GeminiStatus.AVAILABLE, current.status)
            assertTrue(current.isFresh(50 + GeminiChecks.AUTO_FRESH_MS - 1, GeminiChecks.AUTO_FRESH_MS))
            assertFalse(current.isFresh(50 + GeminiChecks.AUTO_FRESH_MS, GeminiChecks.AUTO_FRESH_MS))
            session.updateAccess(next)
            assertEquals(GeminiReason.STALE, session.results.value.getValue(7L).reason)
        }
    }
}
