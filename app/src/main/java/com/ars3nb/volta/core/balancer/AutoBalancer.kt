package com.ars3nb.volta.core.balancer

import androidx.annotation.StringRes
import com.ars3nb.volta.R
import com.ars3nb.volta.core.locale.UiText
import com.ars3nb.volta.core.ping.NetworkProbe
import com.ars3nb.volta.core.ping.PingEngine
import com.ars3nb.volta.core.server.ServerClassifier
import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.SiteCategory
import com.ars3nb.volta.data.model.SiteProbeResult
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal suspend fun parallelStartup(
    servers: List<ServerEntity>, current: ServerEntity?, remembered: Map<BalancerScope, Long>,
    sites: suspend () -> NetworkProbe.Outcome,
    race: suspend (List<ServerEntity>) -> PingEngine.RaceOutcome
): Pair<NetworkProbe.Outcome, List<PingEngine.RaceOutcome>> = coroutineScope {
    val network = async { sites() }
    val races = listOf(BalancerScope.NORMAL, BalancerScope.BYPASS).mapNotNull { group ->
        val pool = AutoBalancer.poolFor(servers, group)
        val holder = pool.firstOrNull { it.id == current?.id } ?: pool.firstOrNull { it.id == remembered[group] }
        val known = AutoBalancer.raceContenders(pool, holder, System.currentTimeMillis(), size = 2)
        val picks = (known + AutoBalancer.raceTiers(pool).firstOrNull().orEmpty()).distinctBy { it.id }.take(2)
        if (picks.isEmpty()) null else group to async { race(picks) }
    }.toMap()
    try {
        val outcome = network.await()
        val preferred = AutoBalancer.groupOf(BalancerScope.ALL, outcome.regime)
        val relevant = races[preferred]?.let { listOf(it) } ?: races.values
        outcome to if (outcome.portalSuspected) emptyList() else relevant.map { it.await() }
    } finally {
        races.values.forEach { it.cancel() }
    }
}

/**
 * App-side autobalancer, exposed to the user as three explicit actions.
 *
 * [BalancerScope.ALL] first asks [NetworkProbe] what the local network allows and only
 * then measures the pool that suits the answer — regular exits on an open connection,
 * bypass exits under a white-list regime, and *nothing at all* when there is no network,
 * because pinging servers over a dead link only manufactures false failures.
 *
 * [BalancerScope.NORMAL] and [BalancerScope.BYPASS] skip the site probe entirely and
 * measure their own pool directly.
 *
 * Switching is sticky: the node in use keeps its place unless a challenger is both
 * meaningfully and proportionally faster, which stops the selection flapping.
 */
class AutoBalancer(
    private val pingEngine: PingEngine,
    private val networkProbe: NetworkProbe = NetworkProbe()
) {

    companion object {
        internal fun canMeasure(network: NetworkProbe.Outcome, startingOnActivePath: Boolean) =
            network.hasAnyNetwork || (startingOnActivePath && !network.portalSuspected)

        /** A challenger must beat the current node by at least this much… */
        const val SWITCH_MARGIN_MS = 30L

        /** …and by this ratio, so 500ms→460ms does not trigger a reconnect. */
        const val SWITCH_MARGIN_RATIO = 0.85

        /** Weight of a fresh sample in the smoothed latency. */
        private const val EWMA_ALPHA = 0.4

        /** How many of the fastest nodes get extra samples before the final pick. */
        const val FINALISTS = 3

        /** Extra samples per finalist. */
        const val REFINE_ROUNDS = 2

        /**
         * The remembered node is taken unmeasured at connect time unless it failed this
         * many times in a row; one bad check (a network change) doesn't disqualify it.
         */
        const val INSTANT_MAX_FAILS = 2

        /** A lost sample costs as much as this much extra latency. */
        const val LOSS_PENALTY_MS = 1_200L

        /** Each recent failure in a row adds this to a node's figure. */
        const val FAIL_STREAK_PENALTY_MS = 40L

        /** How many of the best-known nodes the connect-time race starts with. */
        const val RACE_SIZE = 4

        /** A measurement younger than this counts as recent for the connect-time race. */
        const val RECENT_MS = 12 * 60 * 60_000L

        private val historyOrder = compareBy<ServerEntity> { it.score }.thenBy { it.id }
        private val rankOrder = compareBy<Ranked> { !it.confirmed }.thenBy { it.score }.thenBy { it.server.id }

        /**
         * Who races at connect time, best first: the node that worked last time in this
         * group (unless it keeps failing), then the healthy measured ones by their record,
         * recently measured before stale. OpenFlux nodes only as that remembered node:
         * their handshake reaches a carrier, not the exit ([raceTiers]). Empty when
         * nothing was ever measured: then the whole group races.
         */
        fun raceContenders(
            pool: List<ServerEntity>,
            holder: ServerEntity?,
            now: Long,
            size: Int = RACE_SIZE,
            recentMs: Long = RECENT_MS
        ): List<ServerEntity> {
            val eligible = poolFor(pool, BalancerScope.ALL)
            val first = eligible.firstOrNull { it.id == holder?.id && it.failStreak < INSTANT_MAX_FAILS }
            val known = eligible
                .filter { it.id != first?.id && it.protocol != ProtocolType.OPENFLUX }
                .filter { it.isHealthy && it.latencyMs > 0 }
                .sortedWith(compareBy<ServerEntity> {
                    it.lastPingAt <= 0 || it.lastPingAt > now || now - it.lastPingAt > recentMs
                }.thenBy { it.latencyMs }.then(historyOrder))
            return (listOfNotNull(first) + known).take(size)
        }

        /** Folds a node's samples (-1 = no answer) into median, spread and loss. */
        fun quality(samples: List<Long>): Quality {
            val good = samples.filter { it > 0 }.sorted()
            if (good.isEmpty()) return Quality(-1, 0, 1.0)
            val mid = good.size / 2
            val median = if (good.size % 2 == 1) good[mid] else (good[mid - 1] + good[mid]) / 2
            return Quality(
                medianMs = median,
                jitterMs = good.last() - good.first(),
                loss = 1.0 - good.size.toDouble() / samples.size
            )
        }

        /**
         * One comparable figure per node, from this run's samples: the median the user
         * sees, nudged by a quarter of the spread (a node swinging 60↔600 ms is worse
         * than a steady 155), lost samples and recent failures. Ordinary nodes end up
         * within a few ms of their median. -1 when the node never answered.
         */
        fun effectiveMs(q: Quality, failStreak: Int, gaming: Boolean = false): Long {
            if (q.medianMs < 0) return -1
            return q.medianMs + (if (gaming) q.jitterMs else q.jitterMs / 4) +
                (q.loss * LOSS_PENALTY_MS * (if (gaming) 2 else 1)).toLong() +
                failStreak.coerceIn(0, 3) * FAIL_STREAK_PENALTY_MS
        }

        internal fun rank(server: ServerEntity, results: List<PingResult>, gaming: Boolean = false): Ranked {
            // Never mix a carrier/host handshake into the exit's median or mask its losses.
            val exit = results.filter { it.type == PingType.REAL_DELAY && !it.estimate }
            val samples = exit.ifEmpty { results }
            val quality = quality(samples.map { if (it.success) it.latencyMs else -1L })
            val figure = effectiveMs(quality, server.failStreak, gaming)
            val ok = figure >= 0
            val confirmed = exit.any { PingEngine.confirmsExchange(it) }
            return Ranked(
                server = server,
                latencyMs = quality.medianMs,
                ewmaMs = if (confirmed) blendEwma(server.ewmaMs, figure) else server.ewmaMs,
                ok = ok,
                jitterMs = quality.jitterMs,
                samples = samples.size,
                successfulSamples = samples.count { it.success && it.latencyMs > 0 },
                figureMs = figure,
                confirmed = confirmed
            )
        }

        /** Which group a run serves, to know whose remembered node to favour. */
        fun groupOf(scope: BalancerScope, regime: NetworkRegime): BalancerScope? = when (scope) {
            BalancerScope.ALL -> when (regime) {
                NetworkRegime.OPEN -> BalancerScope.NORMAL
                NetworkRegime.WHITELIST_ONLY -> BalancerScope.BYPASS
                else -> null
            }

            else -> scope
        }

        fun blendEwma(previous: Long, sample: Long): Long {
            if (sample < 0) return previous
            if (previous < 0) return sample
            return (previous * (1 - EWMA_ALPHA) + sample * EWMA_ALPHA).toLong()
        }

        fun detectRegime(probes: List<SiteProbeResult>): NetworkRegime {
            val foreignOk = probes.any { it.category == SiteCategory.FOREIGN && it.reachable }
            val ruOk = probes.any { it.category == SiteCategory.RU_WHITELIST && it.reachable }
            return when {
                foreignOk -> NetworkRegime.OPEN
                ruOk -> NetworkRegime.WHITELIST_ONLY
                else -> NetworkRegime.BLOCKED
            }
        }

        /**
         * Nodes a scope may pick from. Provider balancers (role AUTO) are in none of
         * them: Volta balances by itself, a balancer behind it only hides which exit
         * is actually in use. Every protocol takes part, OpenFlux included: its helper
         * is started (or swapped) by the tunnel like the core is.
         */
        fun poolFor(servers: List<ServerEntity>, scope: BalancerScope): List<ServerEntity> =
            servers.filter { server ->
                ServerClassifier.isAutoCandidate(server) && when (scope) {
                    BalancerScope.ALL -> true
                    BalancerScope.NORMAL -> server.role == ServerRole.NORMAL
                    BalancerScope.BYPASS -> server.role == ServerRole.BYPASS_WHITELIST
                }
            }

        /**
         * The order of the connect-time race: regular nodes first, OpenFlux only when
         * none of them answered. A race of handshakes finds the nearest node, and an
         * OpenFlux node's handshake reaches its carrier (a big service next door), not
         * its exit: it would win every race while saying nothing about the exit, and
         * starting its helper costs seconds the race is meant to save.
         */
        fun raceTiers(pool: List<ServerEntity>): List<List<ServerEntity>> =
            poolFor(pool, BalancerScope.ALL).partition { it.protocol != ProtocolType.OPENFLUX }
                .toList()
                .map { tier -> tier.sortedWith(historyOrder) }
                .filter { it.isNotEmpty() }

        fun filterByRegime(
            servers: List<ServerEntity>,
            regime: NetworkRegime
        ): List<ServerEntity> {
            val all = poolFor(servers, BalancerScope.ALL)
            return groupForRegime(all, regime)
        }

        private fun groupForRegime(eligible: List<ServerEntity>, regime: NetworkRegime): List<ServerEntity> =
            when (regime) {
                NetworkRegime.OPEN -> eligible.filter { it.role == ServerRole.NORMAL }.ifEmpty { eligible }
                NetworkRegime.WHITELIST_ONLY -> eligible.filter { it.role == ServerRole.BYPASS_WHITELIST }.ifEmpty { eligible }
                NetworkRegime.BLOCKED, NetworkRegime.UNKNOWN -> eligible
            }

        /**
         * The node a run settles on, from this run's [ranked] figures. The node to beat
         * ([holder]) stays unless a challenger [beats] it; one that failed is replaced by
         * the best that answered; when nothing answered, the holder is kept rather than
         * a jump made to a dead node.
         *
         * [confirmedId] is a live exit verified by the caller for this attempt. A failed
         * probe or a missing sample cannot by itself invalidate that proof. Without it,
         * only this run's round trips can outrank handshakes and [guessed] carrier times.
         */
        fun select(
            ranked: List<Ranked>,
            holder: ServerEntity?,
            pool: List<ServerEntity>,
            guessed: Set<Long> = emptySet(),
            confirmedId: Long? = null
        ): ServerEntity? {
            val eligible = poolFor(pool, BalancerScope.ALL).associateBy { it.id }
            val live = confirmedId?.let { eligible[it] }
            val current = live ?: holder?.let { eligible[it.id] }
            val answers = ranked.filter { it.ok && eligible[it.server.id] == it.server }
            val incumbent = answers.firstOrNull { it.server.id == current?.id }
            if (live != null && incumbent?.confirmed != true) return live
            val best = answers.asSequence()
                .filter { incumbent == null || it == incumbent || it.server.id !in guessed }
                .minWithOrNull(rankOrder)
                ?: return current ?: eligible.values.minWithOrNull(historyOrder)
            return if (incumbent == null || beats(best, incumbent)) best.server else incumbent.server
        }

        /**
         * Hysteresis: a challenger replaces the node in use only when it is both
         * absolutely and relatively faster in this very run, so ordinary jitter cannot
         * cause a reconnect while a clearly faster node always wins.
         */
        fun beats(challenger: Ranked, holder: Ranked): Boolean {
            val c = challenger.figureMs
            val h = holder.figureMs
            if (!challenger.ok || c < 0) return false
            if (!holder.ok || h < 0) return true
            if (challenger.confirmed != holder.confirmed) return challenger.confirmed
            return (h - c) >= SWITCH_MARGIN_MS && c <= h * SWITCH_MARGIN_RATIO
        }
    }

    /** What a run is doing right now, for the connect button's caption. */
    enum class Phase { PROBING_NETWORK, MEASURING, REFINING }

    data class Quality(val medianMs: Long, val jitterMs: Long, val loss: Double)

    data class Ranked(
        val server: ServerEntity,
        val latencyMs: Long,
        val ewmaMs: Long,
        val ok: Boolean,
        val jitterMs: Long = 0,
        val samples: Int = 1,
        /** This run's figure ([effectiveMs]); the choice is made on it, not on history. */
        val figureMs: Long = latencyMs,
        /** A successful application round trip via this candidate in this run, never an old EWMA. */
        val confirmed: Boolean = false,
        val successfulSamples: Int = if (ok) 1 else 0
    ) {
        val score: Long
            get() = when {
                !ok -> Long.MAX_VALUE / 4
                figureMs >= 0 -> figureMs - if (server.isFavorite) 40 else 0
                else -> Long.MAX_VALUE / 8
            }
    }

    data class Decision(
        val scope: BalancerScope,
        val regime: NetworkRegime,
        val selected: ServerEntity?,
        val previous: ServerEntity?,
        val switched: Boolean,
        val ranked: List<Ranked>,
        val probes: List<SiteProbeResult>,
        /** What the user is told; read in the screen's language when it is shown. */
        val reason: UiText,
        /** True when nothing could be measured, so the caller should retry later. */
        val retryLater: Boolean = false,
        /** Picked the fast way at connect time; a full comparison should follow. */
        val quick: Boolean = false,
        /** Original probe including its acquisition time, also when supplied from the cache. */
        val network: NetworkProbe.Outcome? = null
    ) {
        val measured: Boolean get() = ranked.isNotEmpty()
    }

    suspend fun choose(
        servers: List<ServerEntity>,
        scope: BalancerScope,
        current: ServerEntity? = null,
        pingType: PingType = PingType.REAL_DELAY,
        onPhase: (Phase) -> Unit = {},
        remembered: Map<BalancerScope, Long> = emptyMap(),
        /** Connect-time mode: answer in a second or two, refine after connecting. */
        quick: Boolean = false,
        /** A fresh network check for this same network, so it need not be repeated. */
        knownNetwork: NetworkProbe.Outcome? = null,
        /**
         * Quick mode may take the remembered node unmeasured. Off when the caller wants
         * numbers first, e.g. the background check after the group changed.
         */
        instant: Boolean = true,
        /** Only a fresh application exchange on this path and attempt, never the remembered id. */
        confirmedId: Long? = null,
        startingOnActivePath: Boolean = false,
        gaming: Boolean = false
    ): Decision {
        val eligible = poolFor(servers, scope)
        if (eligible.isEmpty()) {
            val reason = if (servers.isEmpty()) R.string.servers_balancer_no_servers else R.string.servers_balancer_group_empty
            return empty(scope, NetworkRegime.UNKNOWN, current, text(reason))
        }
        val dialable = eligible.filter { ConfigBuilder.canDial(it) }
        if (dialable.isEmpty()) {
            return empty(scope, NetworkRegime.UNKNOWN, current, text(R.string.servers_balancer_none_dialable))
        }

        val startup = if (startingOnActivePath && quick && scope == BalancerScope.ALL && knownNetwork == null) {
            onPhase(Phase.PROBING_NETWORK)
            parallelStartup(dialable, current, remembered, { networkProbe.runFast() }) {
                pingEngine.raceRanked(it, type = pingType)
            }
        } else null
        val network = knownNetwork ?: startup?.first ?: if (scope == BalancerScope.ALL) {
            onPhase(Phase.PROBING_NETWORK)
            if (quick) networkProbe.runFast() else networkProbe.run()
        } else null
        val regime = network?.regime ?: NetworkRegime.UNKNOWN
        val probes = network?.probes.orEmpty()
        if (network != null && !canMeasure(network, quick && startingOnActivePath)) {
            // Pausing is not permission to dial a previous selection or mark nodes failed.
            return empty(scope, regime, current, text(R.string.servers_balancer_offline))
                .copy(probes = probes, retryLater = true, network = network)
        }

        val live = dialable.firstOrNull { it.id == confirmedId }
        if (quick && live != null) {
            val why = if (live.id == current?.id) R.string.servers_balancer_kept else R.string.servers_balancer_picked
            return quickDecision(scope, regime, live, current, network, text(why, live.remark))
        }
        // A regime is a preference in Home+LTE. Keep a working, in-scope exit in the comparison.
        val preferred = if (scope == BalancerScope.ALL) groupForRegime(dialable, regime) else dialable
        val pool = if (live != null && live !in preferred) preferred + live else preferred
        val group = groupOf(scope, regime)
        val holder = live ?: pool.firstOrNull { it.id == current?.id }
            ?: remembered[group]?.let { id -> pool.firstOrNull { it.id == id } }

        fun measuredRows(races: List<PingEngine.RaceOutcome>): List<Ranked> {
            val replies = races.flatMap { it.replies.entries }.associate { it.key to it.value }
            return pool.mapNotNull { node -> replies[node.id]?.let { rank(node, listOf(it)) } }
                .filter { it.ok }.sortedWith(compareBy<Ranked> { !it.confirmed }.thenBy { it.latencyMs })
        }
        if (startup != null) {
            val rows = measuredRows(startup.second)
            rows.firstOrNull()?.let { best ->
                val why = text(R.string.servers_pick_why_race, best.server.remark, startup.second.sumOf { it.asked }, best.latencyMs)
                return quickDecision(scope, regime, best.server, current, network, why).copy(ranked = rows)
            }
        }

        // Connect-time fast path: no full measuring before the tunnel is up. The node that
        // worked last time in this group and the best ones on record race each other
        // (a handshake each, all at once); the first to answer is taken, the remembered
        // one winning a near tie. Only when none of them answers does the whole group
        // race. The health check right after connecting vouches for the winner (and
        // fails over if it doesn't), and the full comparison runs once the tunnel is up
        // and moves it to the fastest node: the user doesn't sit through it.
        if (quick && instant) {
            val contenders = raceContenders(pool, holder, System.currentTimeMillis())
            if (contenders.isNotEmpty()) {
                onPhase(Phase.MEASURING)
                val race = pingEngine.raceRanked(contenders, type = pingType)
                race.winner?.let { pick ->
                    val why = if (pick.id == holder?.id) {
                        text(R.string.servers_pick_why_remembered, pick.remark, race.latencyMs)
                    } else {
                        text(R.string.servers_pick_why_race, pick.remark, race.asked, race.latencyMs)
                    }
                    return quickDecision(scope, regime, pick, current, network, why).copy(
                        ranked = measuredRows(listOf(race))
                    )
                }
            }
            onPhase(Phase.MEASURING)
            for (tier in raceTiers(pool)) {
                // A failed exit check must not immediately win again with only a TCP handshake.
                val tried = contenders.map { it.id }.toSet()
                val reserve = tier.filterNot { it.id in tried }.take(if (tried.isEmpty()) RACE_SIZE else 2)
                val race = pingEngine.raceRanked(reserve, type = pingType)
                val pick = race.winner ?: continue
                val why = if (race.latencyMs > 0) {
                    text(R.string.servers_pick_why_race, pick.remark, race.asked, race.latencyMs)
                } else {
                    text(R.string.servers_balancer_connecting, pick.remark)
                }
                return quickDecision(scope, regime, pick, current, network, why).copy(
                    ranked = measuredRows(listOf(race))
                )
            }
        }

        onPhase(Phase.MEASURING)
        val first = if (gaming && !quick && live != null) {
            val shortlist = (listOf(live) + raceContenders(pool, live, System.currentTimeMillis()) +
                raceTiers(pool).flatten()).distinctBy { it.id }.take(RACE_SIZE)
            pingEngine.resample(shortlist, PingType.REAL_DELAY, 1).mapValues { it.value.single() }
        } else if (quick) {
            pingEngine.pingServersQuick(pool, pingType).toMap()
        } else {
            pingEngine.pingServers(pool, pingType, realDelayTimeoutMs = PingEngine.SWEEP_TIMEOUT_MS).toMap()
        }
        // Unobserved candidates retain their stored health, even if a sweep ended early.
        val judged = pool.filter { it.id in first }
        val samples = first.mapValues { mutableListOf(it.value) }

        // Stage two: the few fastest (and the holder) are measured again, so one lucky
        // sample cannot win and a jittery or lossy node loses to a steady one.
        val alive = judged.filter { first.getValue(it.id).let { r -> r.success && r.latencyMs > 0 } }
            .sortedWith(compareBy<ServerEntity> { !PingEngine.confirmsExchange(first.getValue(it.id)) }
                .thenBy { first.getValue(it.id).latencyMs }.thenBy { it.id })
        val finalists = alive.take(FINALISTS).let { top ->
            if (holder != null && holder in alive && top.none { it.id == holder.id }) top + holder else top
        }
        if (!quick && (finalists.size >= 2 || (gaming && finalists.isNotEmpty()))) {
            onPhase(Phase.REFINING)
            pingEngine.resample(finalists, pingType, REFINE_ROUNDS).forEach { (id, results) ->
                samples[id]?.addAll(results)
            }
        }

        val ranked = judged.map { rank(it, samples.getValue(it.id), gaming) }.sortedWith(rankOrder)
        val guessed = samples.filterValues { results -> results.all { it.estimate } }.keys
        val comparable = if (gaming && live != null && !quick) {
            ranked.filter { it.server.id == live.id || it.successfulSamples >= 2 }
        } else ranked
        val selected = select(comparable, holder, pool, guessed, live?.id)
        val switched = selected != null && selected.id != current?.id

        return Decision(
            scope = scope,
            regime = regime,
            selected = selected,
            previous = current,
            switched = switched,
            ranked = ranked,
            probes = probes,
            reason = describe(scope, regime, ranked, selected, switched, current),
            retryLater = live == null && ranked.none { it.ok },
            quick = quick,
            network = network
        )
    }

    private fun quickDecision(
        scope: BalancerScope,
        regime: NetworkRegime,
        pick: ServerEntity,
        current: ServerEntity?,
        network: NetworkProbe.Outcome?,
        why: UiText
    ) = Decision(
        scope = scope,
        regime = regime,
        selected = pick,
        previous = current,
        switched = pick.id != current?.id,
        ranked = emptyList(),
        probes = network?.probes.orEmpty(),
        reason = why,
        quick = true,
        network = network
    )

    private fun empty(
        scope: BalancerScope,
        regime: NetworkRegime,
        current: ServerEntity?,
        reason: UiText
    ) = Decision(
        scope = scope,
        regime = regime,
        selected = null,
        previous = current,
        switched = false,
        ranked = emptyList(),
        probes = emptyList(),
        reason = reason
    )

    private fun describe(
        scope: BalancerScope,
        regime: NetworkRegime,
        ranked: List<Ranked>,
        selected: ServerEntity?,
        switched: Boolean,
        previous: ServerEntity?
    ): UiText {
        val alive = ranked.count { it.ok }
        val ms = ranked.firstOrNull { it.server.id == selected?.id }?.takeIf { it.ok }?.latencyMs
        val speed: UiText = ms?.let { UiText.Raw(" · ") + text(R.string.servers_ms, it) } ?: UiText.Raw("")
        val group = when (groupOf(scope, regime)) {
            BalancerScope.NORMAL -> "Standard"
            BalancerScope.BYPASS -> "LTE"
            else -> null
        }
        val said = when {
            selected == null -> text(R.string.servers_balancer_none_suitable)
            alive == 0 -> text(R.string.servers_balancer_none_answered, selected.remark)
            switched -> text(R.string.servers_balancer_picked, selected.remark) + speed
            previous != null && previous.id == selected.id ->
                text(R.string.servers_balancer_kept, selected.remark) + speed
            else -> text(R.string.servers_balancer_picked, selected.remark) + speed
        }
        return if (group == null) said else text(R.string.servers_balancer_in_group, group, said)
    }

    /** What the user is told; the screen reads it in its own language. */
    private fun text(@StringRes id: Int, vararg args: Any): UiText = UiText.of(id, *args)
}
