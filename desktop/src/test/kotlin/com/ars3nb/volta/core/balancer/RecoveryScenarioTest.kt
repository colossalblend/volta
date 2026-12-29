package com.ars3nb.volta.core.balancer

import com.ars3nb.volta.core.ping.NetworkProbe
import com.ars3nb.volta.core.ping.PingEngine
import com.ars3nb.volta.core.ping.SweepBoard
import com.ars3nb.volta.core.server.ServerClassifier
import com.ars3nb.volta.core.vpn.InternetCheck
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.desktop.confirmedExit
import com.ars3nb.volta.desktop.data.AppSettings
import com.ars3nb.volta.desktop.data.StoreData
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryScenarioTest {
    private var nowMs = 1_000L
    private val home = ServerEntity(
        id = 1, subscriptionId = 10, remark = "Home", address = "home.example", port = 443,
        uuid = "00000000-0000-4000-8000-000000000001", latencyMs = 35, lastPingAt = nowMs
    )
    private val lte = home.copy(id = 2, remark = "LTE", address = "lte.example", role = ServerRole.BYPASS_WHITELIST)
    private val provider = home.copy(id = 3, remark = "Auto", address = "auto.example", role = ServerRole.AUTO)
    private val balancer = AutoBalancer(PingEngine(tester = null))

    @Test
    fun s02_freshGroupAndSubscriptionChangeExcludeThePreviousPick() {
        val other = lte.copy(id = 4, subscriptionId = 20, address = "other.example", latencyMs = 10)
        val library = listOf(home, lte, provider, other)
        val scope = checkNotNull(ConnectMode.AUTO_HOME_LTE.scope)
        val first = SubscriptionScope.pool(library, 10, scope)
        val open = AutoBalancer.filterByRegime(first, NetworkProbe.classify(3, 3))
        assertEquals(listOf(1L), open.map { it.id })

        nowMs += 2_000
        val partial = NetworkProbe.classify(0, 3)
        val onLte = AutoBalancer.raceContenders(AutoBalancer.filterByRegime(first, partial), home, nowMs)
        assertEquals(listOf(2L), onLte.map { it.id })

        nowMs += 100
        val changed = SubscriptionScope.pool(library, 20, scope)
        val next = AutoBalancer.raceContenders(AutoBalancer.filterByRegime(changed, partial), onLte.single(), nowMs)
        assertEquals(listOf(4L), next.map { it.id })
    }

    @Test
    fun s05_manualAtoBtoARejectsBothOldRepliesEvenWhenTheIdMatchesAgain() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val replies = List(3) { CompletableDeferred<Unit>() }
        val started = mutableListOf<Long>()
        val finished = mutableListOf<Long>()
        val switches = LastWins<Long>(scope, quietMs = 0) { id ->
            started += id
            replies[started.lastIndex].await()
            finished += id
        }
        try {
            val first = switches.submit(home.id)
            val middle = switches.submit(lte.id)
            val latest = switches.submit(home.id)
            assertEquals(listOf(1L, 2L, 1L), started)
            replies[2].complete(Unit)
            replies[1].complete(Unit)
            replies[0].complete(Unit)
            assertEquals(listOf(1L), finished)
            assertFalse(switches.isLatest(first))
            assertFalse(switches.isLatest(middle))
            assertTrue(switches.isLatest(latest))
            switches.cancel()
            assertFalse(switches.isLatest(latest))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun s05_oldSuccessAndTimeoutCannotOverwriteNewerResultsAfterReturningToA() {
        val ids = listOf(home.id, lte.id)
        val a = SweepBoard.IDLE.start(ids)
        val oldSuccess = PingResult("home", PingType.REAL_DELAY, 15, true, timestamp = nowMs)
        nowMs += 100
        val b = a.finish().start(ids)
        val oldTimeout = PingResult("lte", PingType.REAL_DELAY, -1, false, timestamp = nowMs)
        nowMs += 100
        val restored = b.finish().start(ids)
            .record(home.id, PingResult("home", PingType.REAL_DELAY, -1, false, timestamp = nowMs))
            .record(lte.id, PingResult("lte", PingType.REAL_DELAY, 80, true, timestamp = nowMs))

        // Deliver out of order while both ids still belong to the running sweep.
        val afterB = restored.record(lte.id, oldTimeout)
        assertEquals(1, afterB.ok)
        assertEquals(80L, afterB.cell(lte.id)?.latencyMs)
        val afterA = afterB.record(home.id, oldSuccess)
        assertEquals(1, afterA.ok)
        assertEquals(nowMs, afterA.cell(home.id)?.at)
        assertEquals(2, afterA.done)

        nowMs += 50
        val retry = afterA.record(home.id, PingResult("home", PingType.REAL_DELAY, 40, true, timestamp = nowMs))
        assertEquals(2, retry.ok)
        assertEquals(40L, retry.cell(home.id)?.latencyMs)
    }

    @Test
    fun aFavouriteDeliveredPastTheGraceCannotDisplaceTheTimelyReply() {
        val race = RaceJudge(size = 2, graceMs = 250)
        val start = nowMs
        nowMs += 50
        race.record(rank = 1, ok = true, latencyMs = 50, at = nowMs - start)
        nowMs += 249
        assertFalse(race.decided(nowMs - start))
        assertEquals(1L, race.waitLimit(nowMs - start))
        // The last receive started in time, but the consumer resumed after the deadline.
        nowMs += 2
        race.record(rank = 0, ok = true, latencyMs = 301, at = nowMs - start)
        assertTrue(race.decided(nowMs - start))
        assertEquals(1, race.leader())
    }

    @Test
    fun s06_offlineAtStartupOrDuringRecheckDoesNotMeasureOrSwitch() = runBlocking {
        val offline = NetworkProbe.Outcome(NetworkRegime.BLOCKED, emptyList(), 0, 3, 0, 3)
        for (quick in listOf(true, false)) {
            val current = if (quick) null else home
            val result = balancer.choose(
                servers = listOf(home, lte), scope = BalancerScope.ALL, current = current,
                quick = quick, knownNetwork = offline, remembered = mapOf(BalancerScope.NORMAL to home.id),
                onPhase = { error("Unexpected phase while offline: $it") }
            )
            assertTrue(result.retryLater)
            assertTrue(result.ranked.isEmpty())
            assertFalse(result.switched)
            assertEquals(current?.id, result.previous?.id)
            assertTrue(result.selected == null || result.selected?.id == current?.id)
        }
    }

    @Test
    fun s09_refreshRemovingSelectedNodeLeavesNoAutomaticReplacementAmongProviderBalancers() = runBlocking {
        val selected = home.copy(isSelected = true)
        val refreshed = ServerClassifier.mergeProviderUpdate(
            previous = listOf(selected, provider), incoming = listOf(provider.copy(id = 0)), subscriptionId = 10
        )
        assertEquals(provider.id, refreshed.single().id)
        val result = balancer.choose(
            servers = refreshed, scope = BalancerScope.NORMAL, current = selected, quick = true,
            remembered = mapOf(BalancerScope.NORMAL to selected.id),
            onPhase = { error("Provider balancer entered $it") }
        )
        assertNull(result.selected)
        assertFalse(result.switched)
        assertTrue(result.ranked.isEmpty())
    }

    @Test
    fun s10_switchingToHomeWhileLteIsBeingCheckedRejectsItsLateSuccess() {
        val data = StoreData(
            servers = listOf(home, lte, provider), settings = AppSettings(connectMode = ConnectMode.AUTO_HOME_LTE)
        )
        val accepted = checkNotNull(data.confirmedExit(lte, true))
        assertEquals(lte.id, accepted.remembered[BalancerScope.BYPASS.name])
        val restricted = data.copy(settings = data.settings.copy(connectMode = ConnectMode.AUTO_HOME))
        assertNull(restricted.confirmedExit(lte, true))
        val recovered = checkNotNull(restricted.confirmedExit(home, true))
        assertEquals(mapOf(BalancerScope.NORMAL.name to home.id), recovered.remembered)
        assertEquals(home.id, recovered.servers.single { it.isSelected }.id)
    }

    @Test
    fun s06_ipv6RouteLossAndPortalInvalidateEvenAnIdenticalRestoredPath() {
        val tracker = InternetCheck.Tracker()
        val a = InternetCheck.Path(InternetCheck.Status.OK, null, 11)
        val offline = InternetCheck.Path(InternetCheck.Status.NO_NETWORK, null, null)
        val portal = InternetCheck.Path(InternetCheck.Status.PORTAL, null, null)
        val events = listOf(a, offline, offline, portal, a, a).map { path ->
            nowMs += 2_000
            tracker.observe(path, nowMs, nowMs)
        }
        assertEquals(listOf(false, true, true, true, false, false), events.map { it.path.status.blocksConnect })
        val first = events.first().generation
        assertEquals(listOf(0L, 1L, 1L, 2L, 3L, 3L), events.map { it.generation - first })
    }

    @Test
    fun s10_staleEthernetAddressAndLinkLocalWifiCannotMaskLossOrDelayRecovery() {
        val ethernet = InternetCheck.Adapter(
            name = "eth0", displayName = "Ethernet", up = true, loopback = false, virtual = false,
            addresses = listOf(InetAddress.getByName("192.0.2.1"))
        )
        val down = ethernet.copy(up = false)
        val wifi = ethernet.copy(
            name = "wifi0", displayName = "Wi-Fi", addresses = listOf(InetAddress.getByName("192.0.2.2"))
        )
        val acquiring = wifi.copy(addresses = listOf(InetAddress.getByName("169.254.1.1")))
        val stub = ethernet.copy(name = "Teredo", displayName = "Teredo Tunneling Pseudo-Interface")
        val snapshots = listOf(
            listOf(ethernet, stub), listOf(down, stub), listOf(down, stub, acquiring),
            listOf(down, stub, wifi), listOf(ethernet, wifi), listOf(ethernet, stub)
        )
        val blocked = snapshots.map { InternetCheck.decide(it).blocksConnect }
        assertEquals(listOf(false, true, true, false, false, false), blocked)
    }
}
