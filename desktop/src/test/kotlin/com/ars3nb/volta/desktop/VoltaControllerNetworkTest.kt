package com.ars3nb.volta.desktop

import com.ars3nb.volta.core.balancer.AutoBalancer
import com.ars3nb.volta.core.ping.PingEngine
import com.ars3nb.volta.core.ping.NetworkProbe
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.core.vpn.InternetCheck
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.IpInfo
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.desktop.core.LocalPorts
import com.ars3nb.volta.desktop.core.Tunnel
import com.ars3nb.volta.desktop.data.AppSettings
import com.ars3nb.volta.desktop.data.StoreData
import java.nio.file.Files
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltaControllerNetworkTest {
    @Test fun directComparisonRejectsPendingConnectionsAndUnknownRoutes() {
        val idle = RuntimeState()
        assertTrue(idle.canCompareDirect(false, false, true))
        for (state in VpnConnectionState.entries.filter { it != VpnConnectionState.DISCONNECTED }) {
            assertFalse(idle.copy(vpnState = state).canCompareDirect(false, false, true))
        }
        assertFalse(idle.canCompareDirect(true, false, true))
        assertFalse(idle.canCompareDirect(false, true, true))
        assertFalse(idle.canCompareDirect(false, false, false))
        assertFalse(idle.copy(proxyActive = true).canCompareDirect(false, false, true))
        assertFalse(idle.copy(internet = InternetCheck.Status.PORTAL).canCompareDirect(false, false, true))
    }

    private val home = ServerEntity(id = 1, address = "home.invalid", port = 443, uuid = "id", isSelected = true, failStreak = 2)
    private val provider = home.copy(id = 2, role = ServerRole.AUTO, isSelected = false, latencyMs = 10, failStreak = 0)
    private val ports = LocalPorts(1, 2, 3, 4)

    @Test
    fun incompleteOrSilentSiteChecksAreNotProofOfAnOfflineAdapter() {
        assertEquals(NetworkRegime.UNKNOWN, NetworkProbe.classify(0, 0))
        assertEquals(NetworkRegime.UNKNOWN, NetworkProbe.classify(1, 0))
        assertEquals(NetworkRegime.OPEN, NetworkProbe.classify(2, 0))
    }

    @Test
    fun singleSilentCandidateOrLostRouteCannotResetFailuresOrBecomeHistory() {
        val before = StoreData(servers = listOf(home), remembered = mapOf("NORMAL" to 9L))
        for (result in listOf(false, null)) {
            assertNull(before.confirmedExit(home, result))
        }
        val after = requireNotNull(before.confirmedExit(home, true))
        assertEquals(0, after.servers.single().failStreak)
        assertEquals(mapOf("NORMAL" to home.id), after.remembered)
        assertNull(before.copy(servers = emptyList()).confirmedExit(home, true))
        assertNull(before.copy(servers = listOf(home.copy(port = 444))).confirmedExit(home, true))
    }

    @Test
    fun manualProviderDoesNotBecomeAnAutoChoiceOrRollbackTarget() {
        val manual = provider.copy(isSelected = true)
        val data = StoreData(servers = listOf(manual), settings = AppSettings(connectMode = ConnectMode.MANUAL))
        assertTrue(requireNotNull(data.confirmedExit(manual, true)).remembered.isEmpty())
        assertNull(data.copy(settings = AppSettings()).confirmedExit(manual, true))
        assertNull(data.confirmedExit(manual, true, rollback = true))
        val renamed = manual.copy(role = ServerRole.NORMAL, roleManual = true, tags = "\nvolta:provider-auto")
        assertNull(StoreData(servers = listOf(renamed)).confirmedExit(renamed, true))
        assertFalse(AutoBalancer.poolFor(listOf(manual), BalancerScope.ALL).contains(manual))
    }

    @Test
    fun onlyA204OnTheCurrentExitCanConfirmIt() {
        for (code in listOf(200, 301, 302, 403, 405, 500, 511)) assertFalse(Tunnel.validResponse(code))
        assertTrue(Tunnel.validResponse(204))
    }

    @Test
    fun failedIpLookupAndLateOldPortResultCannotReplaceTheCurrentAddressOrChangeHistory() {
        val rt = RuntimeState(vpnState = VpnConnectionState.CONNECTED, connectedServerId = home.id, ports = ports)
        val ip = IpInfo(ip = "192.0.2.1")
        assertEquals(rt, rt.withExitIp(ports, null))
        assertEquals(rt, rt.withExitIp(ports, IpInfo()))
        assertEquals(rt, rt.withExitIp(ports.copy(), ip))
        assertEquals(rt.copy(ipInfo = ip), rt.withExitIp(ports, ip))
    }

    @Test
    fun returningToAAfterBAndWakeInvalidateThePreviousCheckEvenWhenStatusIsOk() {
        val a = InternetCheck.Path(InternetCheck.Status.OK, 10, null)
        val b = a.copy(ipv4 = 20)
        val tracker = InternetCheck.Tracker()
        val first = tracker.observe(a, 1000, 1000)
        assertEquals(first, tracker.observe(a, 2000, 2000))
        val changed = tracker.observe(b, 3000, 3000)
        val back = tracker.observe(a, 4000, 4000)
        assertTrue(first.generation < changed.generation && changed.generation < back.generation)
        assertTrue(back.generation < tracker.observe(a, 5000, 64000).generation)
        assertTrue(InternetCheck.Status.PORTAL.blocksConnect)
    }

    @Test
    fun removingTheLastOrdinaryNodeNeverSelectsTheProviderButManualStillWorks() {
        val controller = VoltaController(AppPaths(Files.createTempDirectory("volta-selection").toFile()))
        try {
            VoltaController.seed(controller, StoreData(servers = listOf(home, provider)))
            controller.deleteServer(home.id)
            assertFalse(controller.store.value.servers.single().isSelected)
            controller.selectServer(provider.id)
            assertEquals(ConnectMode.MANUAL, controller.store.value.settings.connectMode)
            assertEquals(provider.copy(isSelected = true), controller.store.value.servers.single())
        } finally {
            controller.scope.cancel()
            controller.store.flush()
        }
    }

    @Test
    fun aPreviousProviderCannotEscapeThroughAnEmptyOrFailedRace() = runBlocking {
        val previous = provider.copy(isSelected = true)
        val decision = AutoBalancer(PingEngine(null)).choose(emptyList(), BalancerScope.NORMAL, previous)
        assertNull(decision.selected)
        assertNull(AutoBalancer.select(emptyList(), previous, listOf(previous)))
        assertEquals(emptyList<ServerEntity>(), AutoBalancer.raceContenders(listOf(previous), previous, 0))
    }

    @Test
    fun deletionDoesNotReplaceAnExplicitManualChoiceWithAnotherNode() {
        val controller = VoltaController(AppPaths(Files.createTempDirectory("volta-manual").toFile()))
        try {
            val other = home.copy(id = 3, isSelected = false)
            VoltaController.seed(controller, StoreData(servers = listOf(home, other), settings = AppSettings(connectMode = ConnectMode.MANUAL)))
            controller.deleteServer(home.id)
            assertEquals(other, controller.store.value.servers.single())
        } finally {
            controller.scope.cancel()
            controller.store.flush()
        }
    }
}
