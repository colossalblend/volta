package com.ars3nb.volta.data.repository

import com.ars3nb.volta.core.ping.NetworkProbe
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.VpnConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltaRepositoryWindowTest {
    @Test fun directComparisonRequiresAnIdleDisconnectedOwner() {
        val idle = RepositoryStamp(1, RepositoryRoute(2, "net"), VpnConnectionState.DISCONNECTED, 7, 0)
        assertTrue(idle.canCompareDirect(busy = false, unrestricted = true))
        for (state in VpnConnectionState.entries.filter { it != VpnConnectionState.DISCONNECTED }) {
            assertFalse(idle.copy(state = state).canCompareDirect(false, true))
        }
        assertFalse(idle.canCompareDirect(true, true))
        assertFalse(idle.canCompareDirect(false, false))
        assertFalse(idle.copy(since = 1).canCompareDirect(false, true))
        assertFalse(idle.copy(route = RepositoryRoute(2, null)).canCompareDirect(false, true))
    }

    private val sample = NetworkProbe.Outcome(NetworkRegime.OPEN, emptyList(), 2, 3, 0, 3, 1000L)
    private val route = RepositoryRoute(1, "A")
    private val memo = RepositoryMemo(route, sample)

    @Test
    fun readingAt179SecondsCannotGiveAnOldMeasurementAnotherThreeMinutes() {
        val reused = requireNotNull(memo.read(route, now = 180_000L, maxAgeMs = 180_000L))
        assertSame(sample, reused)
        val republished = RepositoryMemo(route, reused)
        assertNull(republished.read(route, now = 181_000L, maxAgeMs = 180_000L))
        assertNull(republished.read(route, now = 182_000L, maxAgeMs = 180_000L))
        assertNull(republished.read(route, now = 999L, maxAgeMs = 180_000L))
    }

    @Test
    fun anUndatedOrSilentProbeCannotBeReused() {
        val unknown = sample.copy(measuredAtElapsedMs = -1L)
        assertNull(RepositoryMemo(route, unknown).read(route, 2_000L, 180_000L))
        val silent = sample.copy(foreignOk = 0)
        assertNull(RepositoryMemo(route, silent).read(route, 2_000L, 180_000L))
    }

    @Test
    fun routeChangeAndReturnToSameHandleBothRejectOldEvidence() {
        assertNull(memo.read(RepositoryRoute(1, "B"), 2_000L, 180_000L))
        assertNull(memo.read(RepositoryRoute(3, "A"), 2_000L, 180_000L))
        val unknown = RepositoryRoute(1, null)
        assertNull(RepositoryMemo(unknown, sample).read(unknown, 2_000L, 180_000L))
    }

    @Test
    fun anOldGuardCannotCommitToTheSameNodeAfterAReconnectOrSupersedingPick() {
        val stamp = RepositoryStamp(9, route, VpnConnectionState.CONNECTED, 42, 100)
        assertTrue(stamp.permits(stamp.copy(), active = true, online = true))
        assertFalse(stamp.permits(stamp, active = false, online = true))
        assertFalse(stamp.permits(stamp, active = true, online = false))
        assertFalse(stamp.permits(stamp.copy(attempt = 10), true, true))
        assertFalse(stamp.permits(stamp.copy(since = 101), true, true))
        assertFalse(stamp.permits(stamp.copy(route = RepositoryRoute(3, "A")), true, true))
        assertFalse(stamp.permits(stamp.copy(state = VpnConnectionState.DISCONNECTING), true, true))
    }

    @Test
    fun recoveryLeavesSpaceForTheOtherAllowedGroupAndAvoidsFailedOrProviderNodes() {
        val home = ServerEntity(
            remark = "home", address = "192.0.2.1", port = 443,
            uuid = "00000000-0000-4000-8000-000000000001", ewmaMs = 1
        )
        val servers = (1L..8L).map { home.copy(id = it) } +
            home.copy(id = 9, role = ServerRole.BYPASS_WHITELIST, ewmaMs = 1500) +
            home.copy(id = 10, role = ServerRole.AUTO, ewmaMs = 0) +
            home.copy(id = 11, uuid = "", ewmaMs = 0)
        val ids = recoveryCandidates(servers, setOf(1L, 2L)).map { it.id }
        assertEquals(4, ids.size)
        assertTrue(9L in ids)
        assertTrue(ids.none { it in setOf(1L, 2L, 10L) })
        assertFalse(11L in ids)
    }
}
