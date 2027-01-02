package com.ars3nb.volta.core.balancer

import com.ars3nb.volta.core.ping.NetworkProbe
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.SiteCategory
import com.ars3nb.volta.data.model.SiteProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import com.ars3nb.volta.core.ping.PingEngine

class AutoBalancerTest {
    @Test fun portalDiscardsEvenSuccessfulSpeculativeRaces() = runBlocking {
        val portal = NetworkProbe.Outcome(NetworkRegime.UNKNOWN, emptyList(), 0, 3, 0, 3,
            observations = mapOf("site" to NetworkProbe.Observation.LOGIN_REQUIRED))
        val result = parallelStartup(listOf(server(1)), null, emptyMap(), { portal }) {
            PingEngine.RaceOutcome(it.first(), 20, 1, 1)
        }
        assertTrue(result.second.isEmpty())
    }

    @Test fun startupOverlapsBothGroupsWithSitesAndCancelsUnusedGroup() = runBlocking {
        val home = listOf(server(1), server(2), server(3))
        val lte = (4L..6L).map { server(it, ServerRole.BYPASS_WHITELIST) }
        val started = CompletableDeferred<Unit>()
        val other = CompletableDeferred<Unit>()
        val sites = CompletableDeferred<Unit>()
        var cancelled = false
        val result = withTimeout(2000) {
            parallelStartup(home + lte, null, emptyMap(), {
                sites.complete(Unit); started.await(); other.await()
                NetworkProbe.Outcome(NetworkRegime.OPEN, emptyList(), 2, 3, 0, 3)
            }) { group ->
                assertEquals(2, group.size)
                sites.await()
                if (group.first().role == ServerRole.NORMAL) {
                    started.complete(Unit)
                    PingEngine.RaceOutcome(group.first(), 30, 2, 1)
                } else {
                    other.complete(Unit)
                    try { awaitCancellation() } finally { cancelled = true }
                }
            }
        }
        assertTrue(cancelled)
        assertEquals(ServerRole.NORMAL, result.second.single().winner?.role)
    }

    @Test fun gamingPrefersStableRepliesAndKeepsDefaultScoring() {
        val swing = AutoBalancer.quality(listOf(30L, 35L, 105L))
        val steady = AutoBalancer.quality(listOf(55L, 55L, 55L))
        assertEquals(53L, AutoBalancer.effectiveMs(swing, 0))
        assertTrue(AutoBalancer.effectiveMs(swing, 0, true) > AutoBalancer.effectiveMs(steady, 0, true))
        assertTrue(AutoBalancer.effectiveMs(steady.copy(loss = 0.3), 0, true) > AutoBalancer.effectiveMs(steady.copy(loss = 0.3), 0))
    }

    private fun probe(category: SiteCategory, reachable: Boolean) =
        SiteProbeResult("https://x", "x", category, if (reachable) 40 else -1, reachable)

    private fun server(
        id: Long,
        role: ServerRole = ServerRole.NORMAL,
        ewma: Long = -1,
        fails: Int = 0,
        favorite: Boolean = false
    ) = ServerEntity(
        id = id,
        remark = "N$id",
        protocol = ProtocolType.VLESS,
        address = "n$id.example",
        port = 443,
        uuid = "id",
        ewmaMs = ewma,
        failStreak = fails,
        isFavorite = favorite,
        role = role
    )

    private fun ranked(id: Long, ewma: Long, ok: Boolean = true, favorite: Boolean = false) =
        AutoBalancer.Ranked(server(id, favorite = favorite), ewma, ewma, ok)

    // ------------------------------------------------------------------ regime

    @Test
    fun foreignReachabilityWinsOverWhitelist() {
        val regime = AutoBalancer.detectRegime(
            listOf(
                probe(SiteCategory.FOREIGN, true),
                probe(SiteCategory.RU_WHITELIST, true)
            )
        )
        assertEquals(NetworkRegime.OPEN, regime)
    }

    @Test
    fun onlyRussianSitesMeansWhitelistRegime() {
        val regime = AutoBalancer.detectRegime(
            listOf(
                probe(SiteCategory.FOREIGN, false),
                probe(SiteCategory.RU_WHITELIST, true)
            )
        )
        assertEquals(NetworkRegime.WHITELIST_ONLY, regime)
    }

    @Test
    fun nothingReachableMeansBlocked() {
        assertEquals(
            NetworkRegime.BLOCKED,
            AutoBalancer.detectRegime(listOf(probe(SiteCategory.FOREIGN, false)))
        )
    }

    @Test
    fun whitelistRegimePrefersBypassNodesButNeverEmptiesThePool() {
        val pool = listOf(
            server(1, ServerRole.NORMAL),
            server(2, ServerRole.BYPASS_WHITELIST),
            server(3, ServerRole.AUTO)
        )
        val filtered = AutoBalancer.filterByRegime(pool, NetworkRegime.WHITELIST_ONLY)
        assertEquals(listOf(2L), filtered.map { it.id })

        // With no bypass nodes tagged at all, the user still gets something to connect to,
        // but never a provider balancer.
        val noBypass = listOf(server(1, ServerRole.NORMAL), server(3, ServerRole.AUTO))
        assertEquals(
            listOf(1L),
            AutoBalancer.filterByRegime(noBypass, NetworkRegime.WHITELIST_ONLY).map { it.id }
        )
    }

    // -------------------------------------------------------------------- ewma

    @Test
    fun firstSampleSeedsTheAverageAndLaterOnesSmoothIt() {
        assertEquals(100L, AutoBalancer.blendEwma(-1, 100))
        // 100 -> 200 moves only part of the way, not all of it.
        val blended = AutoBalancer.blendEwma(100, 200)
        assertTrue(blended in 101..199)
        assertEquals(140L, blended)
    }

    @Test
    fun failedMeasurementLeavesTheAverageAlone() {
        assertEquals(120L, AutoBalancer.blendEwma(120, -1))
    }

    // -------------------------------------------------------------- hysteresis

    @Test
    fun marginallyFasterNodeDoesNotStealTheConnection() {
        // 500 -> 460 clears 30ms but is only an 8% win.
        assertFalse(AutoBalancer.beats(ranked(2, 460), ranked(1, 500)))
        // 120 -> 100 is 20ms: below the absolute margin.
        assertFalse(AutoBalancer.beats(ranked(2, 100), ranked(1, 120)))
        // 200 -> 130 clears both 30ms and the 0.85 ratio.
        assertTrue(AutoBalancer.beats(ranked(2, 130), ranked(1, 200)))
        // 1000 -> 900 clears the 30ms margin but is only a 10% win.
        assertFalse(AutoBalancer.beats(ranked(2, 900), ranked(1, 1000)))
        // The case from the field: 44 ms waiting behind a 119 ms node in use.
        assertTrue(AutoBalancer.beats(ranked(2, 44), ranked(1, 119)))
    }

    @Test
    fun clearlyFasterNodeTakesOver() {
        assertTrue(AutoBalancer.beats(ranked(2, 80), ranked(1, 400)))
    }

    @Test
    fun unmeasuredChallengerNeverWinsAndUnmeasuredHolderAlwaysLoses() {
        assertFalse(AutoBalancer.beats(ranked(2, -1), ranked(1, 300)))
        assertTrue(AutoBalancer.beats(ranked(2, 300), ranked(1, -1)))
    }

    // ------------------------------------------------------------------- score

    @Test
    fun rankingPrefersLowLatencyHealthyFavourites() {
        val fast = ranked(1, 100)
        val fastFavourite = ranked(2, 100, favorite = true)
        val slow = ranked(3, 400)
        val dead = ranked(4, 100, ok = false)

        val order = listOf(slow, dead, fast, fastFavourite).sortedBy { it.score }.map { it.server.id }
        assertEquals(listOf(2L, 1L, 3L, 4L), order)
    }

    // ------------------------------------------------------------------ scopes

    @Test
    fun eachScopePicksItsOwnPoolAndProviderBalancersAreInNone() {
        val pool = listOf(
            server(1, ServerRole.NORMAL),
            server(2, ServerRole.BYPASS_WHITELIST),
            server(3, ServerRole.AUTO)
        )

        assertEquals(
            listOf(1L, 2L),
            AutoBalancer.poolFor(pool, BalancerScope.ALL).map { it.id }
        )
        assertEquals(
            listOf(1L),
            AutoBalancer.poolFor(pool, BalancerScope.NORMAL).map { it.id }
        )
        assertEquals(
            listOf(2L),
            AutoBalancer.poolFor(pool, BalancerScope.BYPASS).map { it.id }
        )
    }

    @Test
    fun openFluxNodesAreInTheirGroupAndRaceAfterTheRest() {
        val ofHome = server(1, ServerRole.NORMAL).copy(protocol = ProtocolType.OPENFLUX, network = "direct")
        val ofLte = server(2, ServerRole.BYPASS_WHITELIST).copy(protocol = ProtocolType.OPENFLUX, network = "yandex")
        val home = server(3, ServerRole.NORMAL, ewma = 300)
        val lte = server(4, ServerRole.BYPASS_WHITELIST, ewma = 200)
        val all = listOf(ofHome, ofLte, home, lte)

        assertEquals(listOf(1L, 3L), AutoBalancer.poolFor(all, BalancerScope.NORMAL).map { it.id })
        assertEquals(listOf(2L, 4L), AutoBalancer.poolFor(all, BalancerScope.BYPASS).map { it.id })
        assertEquals(listOf(1L, 2L, 3L, 4L), AutoBalancer.poolFor(all, BalancerScope.ALL).map { it.id })
        assertEquals(
            listOf(2L, 4L),
            AutoBalancer.filterByRegime(all, NetworkRegime.WHITELIST_ONLY).map { it.id }
        )
        // A white-listed network with only an OpenFlux node for LTE still has one to use.
        assertEquals(
            listOf(2L),
            AutoBalancer.filterByRegime(listOf(ofHome, ofLte, home), NetworkRegime.WHITELIST_ONLY).map { it.id }
        )

        // The connect-time race: regular nodes (best known first), OpenFlux only after.
        assertEquals(
            listOf(listOf(4L, 3L), listOf(1L, 2L)),
            AutoBalancer.raceTiers(all).map { tier -> tier.map { it.id } }
        )
        assertEquals(listOf(listOf(2L)), AutoBalancer.raceTiers(listOf(ofLte)).map { tier -> tier.map { it.id } })
    }

    @Test
    fun aGuessNeverPushesOutANodeThatWorks() {
        val holder = server(1, ewma = 400)
        val openFlux = server(2).copy(protocol = ProtocolType.OPENFLUX, network = "yandex")
        val other = server(3, ewma = 380)
        val pool = listOf(holder, openFlux, other)
        fun rank(s: ServerEntity, ms: Long, ok: Boolean = true) = AutoBalancer.Ranked(s, ms, ms, ok)

        // The OpenFlux node only looks fast (its carrier is next door, its exit never
        // timed): the node in use stays.
        val ranked = listOf(rank(openFlux, 90), rank(other, 380), rank(holder, 400))
        assertEquals(1L, AutoBalancer.select(ranked, holder, pool, guessed = setOf(2L))?.id)
        // Once its exit has been timed, it competes like anyone.
        assertEquals(2L, AutoBalancer.select(ranked, holder, pool)?.id)
        // The node in use failed: the guess is better than nothing.
        val failing = listOf(rank(openFlux, 90), rank(holder, -1, ok = false))
        assertEquals(2L, AutoBalancer.select(failing, holder, pool, guessed = setOf(2L))?.id)
        // No node to beat (connect time, a node that just died): the best that answered.
        assertEquals(2L, AutoBalancer.select(ranked, null, pool, guessed = setOf(2L))?.id)
        // A clearly faster measured node still takes over past the guess.
        val faster = listOf(rank(openFlux, 90), rank(other, 150), rank(holder, 400))
        assertEquals(3L, AutoBalancer.select(faster, holder, pool, guessed = setOf(2L))?.id)
        // Nothing answered: keep the holder.
        val silent = listOf(rank(openFlux, -1, ok = false), rank(holder, -1, ok = false))
        assertEquals(1L, AutoBalancer.select(silent, holder, pool, guessed = setOf(2L))?.id)
    }

    @Test
    fun aRememberedEstimateLosesToAConfirmedExitEvenWithOldHistory() {
        val remembered = server(1, ewma = 10, favorite = true)
        val working = server(2, ewma = 350)
        val pool = listOf(remembered, working)
        val tcp = AutoBalancer.Ranked(remembered, 5, 10, true)
        val exit = AutoBalancer.Ranked(working, 350, 350, true, confirmed = true)
        for (holder in listOf(remembered, working, null)) {
            assertEquals(working, AutoBalancer.select(listOf(tcp, exit), holder, pool))
        }
        assertFalse(AutoBalancer.beats(tcp, exit))
        assertTrue(AutoBalancer.beats(exit, tcp))
    }

    @Test
    fun confirmationIsScopedToTheCurrentMeasurement() {
        val node = server(1, ewma = 200)
        val real = PingResult("n1.example", PingType.REAL_DELAY, 280, true)
        for (type in listOf(PingType.TCP, PingType.HTTP_GET, PingType.ICMP)) {
            assertFalse(AutoBalancer.rank(node, listOf(real.copy(type = type))).confirmed)
        }
        val carrier = real.copy(estimate = true, latencyMs = 5)
        val estimate = AutoBalancer.rank(node, listOf(carrier))
        assertFalse(estimate.confirmed)
        assertEquals(200L, estimate.ewmaMs)
        val failed = real.copy(success = false, latencyMs = -1)
        assertFalse(AutoBalancer.rank(node, listOf(failed)).confirmed)
        val tcp = real.copy(type = PingType.TCP, estimate = true, latencyMs = 5)
        val broken = AutoBalancer.rank(node, listOf(tcp, failed))
        assertFalse(broken.ok)
        assertFalse(broken.confirmed)
        assertEquals(200L, broken.ewmaMs)
        val mixed = AutoBalancer.rank(node, listOf(real, carrier, failed))
        assertTrue(mixed.confirmed)
        assertEquals(280L, mixed.latencyMs)
        assertTrue(mixed.figureMs > 280L)
    }

    @Test
    fun estimatesCannotHideTheSwitchMarginsBetweenConfirmedExits() {
        val pool = listOf(server(1), server(2), server(3))
        fun pick(ms: Long) = AutoBalancer.select(
            listOf(ranked(3, 5), ranked(2, ms).copy(confirmed = true), ranked(1, 200).copy(confirmed = true)),
            pool.first(), pool
        )
        assertEquals(1L, pick(171)?.id)
        assertEquals(2L, pick(170)?.id)
    }

    @Test
    fun anUnmeasuredLiveExitStaysUnlessItIsOutsideTheAllowedPool() {
        val live = server(1)
        val tcp = ranked(2, 10)
        val pool = listOf(live, tcp.server)
        assertEquals(live, AutoBalancer.select(listOf(tcp), null, pool, confirmedId = live.id))
        assertEquals(tcp.server, AutoBalancer.select(listOf(tcp), live, listOf(tcp.server), confirmedId = live.id))
    }

    @Test
    fun providerBalancersAreNeverContendersWinnersOrFallbacks() {
        val auto = server(1, ServerRole.AUTO, ewma = 5).copy(latencyMs = 5, lastPingAt = 100)
        val one = listOf(auto)
        val result = AutoBalancer.Ranked(auto, 5, 5, true)
        for (scope in BalancerScope.entries) assertTrue(AutoBalancer.poolFor(one, scope).isEmpty())
        for (regime in NetworkRegime.entries) assertTrue(AutoBalancer.filterByRegime(one, regime).isEmpty())
        assertTrue(AutoBalancer.raceContenders(one, auto, now = 100).isEmpty())
        assertTrue(AutoBalancer.raceTiers(one).isEmpty())
        assertEquals(null, AutoBalancer.select(listOf(result), auto, one))
        assertEquals(null, AutoBalancer.select(emptyList(), auto, one))
        assertEquals(null, AutoBalancer.select(emptyList(), null, one))
        val home = server(2, ewma = 200)
        assertEquals(home, AutoBalancer.select(listOf(result), auto, one + home))
        assertEquals(home, AutoBalancer.select(emptyList(), auto, one + home))
    }

    @Test
    fun aProviderNameStillExcludesAManuallyRegroupedNode() {
        val provider = server(1, ewma = 5).copy(remark = "Auto", roleManual = true, latencyMs = 5)
        val pool = listOf(provider)
        assertTrue(AutoBalancer.poolFor(pool, BalancerScope.NORMAL).isEmpty())
        assertTrue(AutoBalancer.raceContenders(pool, provider, now = 100).isEmpty())
        assertTrue(AutoBalancer.raceTiers(pool).isEmpty())
        assertEquals(null, AutoBalancer.select(emptyList(), provider, pool, confirmedId = provider.id))
    }

    @Test
    fun aRemovedOrReclassifiedHolderCannotReenterThePoolThroughHistory() {
        val old = server(1, ewma = 5).copy(latencyMs = 5)
        val rank = AutoBalancer.Ranked(old, 5, 5, true)
        for (pool in listOf(emptyList(), listOf(old.copy(role = ServerRole.AUTO)))) {
            assertTrue(AutoBalancer.raceContenders(pool, old, now = 100).isEmpty())
            assertEquals(null, AutoBalancer.select(listOf(rank), old, pool))
            assertEquals(null, AutoBalancer.select(emptyList(), old, pool))
        }
        val changed = old.copy(address = "replacement.example")
        assertEquals(listOf(changed), AutoBalancer.raceContenders(listOf(changed), old, now = 100))
    }

    @Test
    fun equalScoresRemainDeterministicAcrossSubscriptionReordering() {
        val pool = listOf(3L, 1L, 2L).map { server(it, ewma = 100).copy(latencyMs = 100, lastPingAt = 90) }
        for (order in listOf(pool, pool.reversed())) {
            val ranked = order.map { AutoBalancer.Ranked(it, 100, 100, true) }
            assertEquals(listOf(1L, 2L, 3L), AutoBalancer.raceContenders(order, null, 100).map { it.id })
            assertEquals(listOf(1L, 2L, 3L), AutoBalancer.raceTiers(order).single().map { it.id })
            assertEquals(1L, AutoBalancer.select(ranked, null, order)?.id)
            assertEquals(1L, AutoBalancer.select(emptyList(), null, order)?.id)
            assertEquals(3L, AutoBalancer.select(ranked, pool.first(), order)?.id)
        }
    }

    @Test
    fun futureHistoryDoesNotOutrankARecentMeasurement() {
        val future = server(1, ewma = 5).copy(latencyMs = 5, lastPingAt = 101)
        val recent = server(2, ewma = 80).copy(latencyMs = 80, lastPingAt = 95)
        val contenders = AutoBalancer.raceContenders(listOf(future, recent), null, now = 100)
        assertEquals(listOf(recent, future), contenders)
    }

    @Test
    fun openNetworkUsesNormalNodesAndWhitelistUsesBypassNodes() {
        val pool = listOf(
            server(1, ServerRole.NORMAL),
            server(2, ServerRole.BYPASS_WHITELIST)
        )

        assertEquals(
            listOf(1L),
            AutoBalancer.filterByRegime(pool, NetworkRegime.OPEN).map { it.id }
        )
        assertEquals(
            listOf(2L),
            AutoBalancer.filterByRegime(pool, NetworkRegime.WHITELIST_ONLY).map { it.id }
        )
    }

    @Test
    fun halfTheEndpointsAnsweringCountsAsAnOpenInternet() {
        val probe = NetworkProbe()
        // Matches the SpeedTester rule: success * 2 >= total.
        assertTrue(probe.isMajority(2, 4))
        assertTrue(probe.isMajority(3, 4))
        assertFalse(probe.isMajority(1, 4))
        assertFalse(probe.isMajority(0, 0))
    }

    // ------------------------------------------------------------------- score

    @Test
    fun serverScoreSinksFlakyAndUnmeasuredNodes() {
        val healthy = server(1, ewma = 200)
        val flaky = server(2, ewma = 200, fails = 3)
        val unmeasured = server(3)

        assertTrue(healthy.score < flaky.score)
        assertTrue(flaky.score < unmeasured.score)
        assertTrue(healthy.isHealthy)
        assertFalse(flaky.isHealthy)
        assertFalse(unmeasured.isHealthy)
    }

    @Test
    fun medianAndSpreadIgnoreLostSamples() {
        val q = AutoBalancer.quality(listOf(120, -1, 80, 100))
        assertEquals(100L, q.medianMs)
        assertEquals(40L, q.jitterMs)
        assertEquals(0.25, q.loss, 1e-9)
        assertEquals(-1L, AutoBalancer.quality(listOf(-1, -1)).medianMs)
    }

    @Test
    fun steadyNodeBeatsAJitteryOneWithTheSameMedian() {
        val steady = AutoBalancer.effectiveMs(AutoBalancer.quality(listOf(150, 155, 160)), 0)
        val jittery = AutoBalancer.effectiveMs(AutoBalancer.quality(listOf(60, 150, 600)), 0)
        assertTrue("steady=$steady jittery=$jittery", steady < jittery)
    }

    @Test
    fun lostSamplesAndRecentFailuresOutweighAFewMilliseconds() {
        val clean = AutoBalancer.effectiveMs(AutoBalancer.quality(listOf(200, 210, 205)), 0)
        val lossy = AutoBalancer.effectiveMs(AutoBalancer.quality(listOf(90, -1, 95)), 0)
        assertTrue("clean=$clean lossy=$lossy", clean < lossy)

        val once = AutoBalancer.quality(listOf(100))
        assertTrue(AutoBalancer.effectiveMs(once, 2) > AutoBalancer.effectiveMs(once, 0))
        assertEquals(-1L, AutoBalancer.effectiveMs(AutoBalancer.quality(listOf(-1, -1)), 0))
    }

    @Test
    fun homeLteRunRemembersTheGroupTheNetworkNeeds() {
        assertEquals(BalancerScope.NORMAL, AutoBalancer.groupOf(BalancerScope.ALL, NetworkRegime.OPEN))
        assertEquals(
            BalancerScope.BYPASS,
            AutoBalancer.groupOf(BalancerScope.ALL, NetworkRegime.WHITELIST_ONLY)
        )
        assertEquals(null, AutoBalancer.groupOf(BalancerScope.ALL, NetworkRegime.BLOCKED))
        assertEquals(BalancerScope.BYPASS, AutoBalancer.groupOf(BalancerScope.BYPASS, NetworkRegime.UNKNOWN))
    }

    // ------------------------------------------------------------------ connect-time race

    @Test
    fun theRaceStartsWithTheRememberedNodeThenTheBestRecentOnes() {
        val now = 100 * 60 * 60_000L
        val recentFast = server(1, ewma = 381).copy(latencyMs = 47, lastPingAt = now - 60_000)
        val recentSlow = server(2, ewma = 90).copy(latencyMs = 90, lastPingAt = now - 60_000)
        val staleFastest = server(3, ewma = 20).copy(latencyMs = 20, lastPingAt = now - AutoBalancer.RECENT_MS - 1)
        val holder = server(4, ewma = 150).copy(latencyMs = 150, lastPingAt = now - 60_000)
        val never = server(5)
        val pool = listOf(recentFast, recentSlow, staleFastest, holder, never)

        val contenders = AutoBalancer.raceContenders(pool, holder, now)

        // The node that worked here last, then recent before stale, each by its record;
        // a node never measured has nothing to race on.
        assertEquals(listOf(4L, 1L, 2L, 3L), contenders.map { it.id })
    }

    @Test
    fun theRaceIsSmallAndLeavesOutFailingAndGuessedNodes() {
        val now = 100 * 60 * 60_000L
        fun measured(id: Long, ms: Long) = server(id, ewma = ms).copy(latencyMs = ms, lastPingAt = now)
        val pool = (1L..8L).map { measured(it, 10 * it) } +
            measured(20, 5).copy(failStreak = 1) +
            measured(21, 5).copy(protocol = ProtocolType.OPENFLUX)
        val failingHolder = measured(30, 50).copy(failStreak = AutoBalancer.INSTANT_MAX_FAILS)

        val contenders = AutoBalancer.raceContenders(pool + failingHolder, failingHolder, now)

        assertEquals(AutoBalancer.RACE_SIZE, contenders.size)
        assertEquals(listOf(1L, 2L, 3L, 4L), contenders.map { it.id })
    }

    @Test
    fun anOpenFluxHolderStillRacesAndAHolderOutsideThePoolDoesNot() {
        val now = 1_000L
        val pool = listOf(server(1, ewma = 40).copy(latencyMs = 40, lastPingAt = now))
        val openFlux = server(2).copy(protocol = ProtocolType.OPENFLUX)

        assertEquals(listOf(2L, 1L), AutoBalancer.raceContenders(pool + openFlux, openFlux, now).map { it.id })
        assertEquals(listOf(1L), AutoBalancer.raceContenders(pool, openFlux, now).map { it.id })
        assertTrue(AutoBalancer.raceContenders(listOf(server(9)), null, now).isEmpty())
    }
}
