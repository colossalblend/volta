package com.ars3nb.volta.core.ping

import android.content.Context
import com.ars3nb.volta.R
import com.ars3nb.volta.core.balancer.AutoBalancer
import com.ars3nb.volta.core.balancer.RaceJudge
import com.ars3nb.volta.core.helper.ProxyHelper
import com.ars3nb.volta.core.openflux.OpenFluxLink
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.vpn.CertPins
import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.core.vpn.XrayCore
import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.SiteProbeResult
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** DNS and native calls can ignore cancellation. Their slot lasts until they actually return. */
internal class ProbeSlots(parallelism: Int) {
    private val slots = Semaphore(parallelism)
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun <T> run(block: suspend () -> T): T {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        val task = workers.async(start = CoroutineStart.LAZY) {
            slots.withPermit {
                caller.ensureActive()
                block()
            }
        }
        return try {
            task.await()
        } finally {
            task.cancel()
        }
    }
}

/** Fixed worker count, preserving input order even for long subscriptions. */
private suspend fun <T, R : Any> List<T>.mapLimited(parallelism: Int, probe: suspend (T) -> R): List<R> =
    coroutineScope {
        val next = AtomicInteger()
        val results = MutableList<R?>(size) { null }
        List(minOf(size, parallelism)) {
            async {
                while (true) {
                    ensureActive()
                    val i = next.getAndIncrement()
                    if (i >= size) break
                    results[i] = probe(this@mapLimited[i])
                }
            }
        }.awaitAll()
        results.requireNoNulls()
    }

/**
 * Measures how good a node is. Battery-friendly: short timeouts, bounded parallelism,
 * no persistent connections.
 *
 * [PingType.REAL_DELAY] asks the core for an actual round trip through the proxy via
 * `Libv2ray.measureOutboundDelay`, which spins a private throw-away instance — unlike
 * the old approach it never touches the running tunnel, so it works while connected.
 */
class PingEngine(
    /** Also where the words of its results (and of the autobalancer's) come from. */
    val context: Context,
    private val batterySaver: Boolean = true,
    /**
     * A whole-list sweep someone watches: a handshake slower than [SWEEP_CONNECT_TIMEOUT_MS]
     * is a dead node for practical purposes, and waiting longer only holds the batch up.
     */
    private val sweep: Boolean = false
) {
    companion object {
        const val DELAY_TEST_URL = "https://www.gstatic.com/generate_204"

        /** A finalist slower than this to answer is no good to connect to anyway. */
        const val QUICK_TIMEOUT_MS = 4_500L

        /** In a whole-list sweep a node that needs longer than this is no use anyway. */
        const val SWEEP_TIMEOUT_MS = 4_000L

        /**
         * TCP handshakes cost next to nothing, so a sweep opens many at once; real-delay
         * runs each spin up a small core, so fewer of those overlap.
         */
        const val TCP_PARALLEL = 32
        const val HEAVY_PARALLEL = 8

        /**
         * "Check all": this many handshakes at once. More only queue up in the radio and
         * add their wait to each other's figure, so the numbers get worse, not faster.
         */
        const val SWEEP_PARALLEL = 16

        /** ICMP runs a ping process per node: fewer of those at a time. */
        const val ICMP_PARALLEL = 8

        /** A sweep's handshake deadline (see [sweep]). */
        const val SWEEP_CONNECT_TIMEOUT_MS = 2_000

        /** The connect-time race among the few best-known nodes: how long it may take… */
        const val RANKED_RACE_DEADLINE_MS = 2_500L

        /** …and how long a better-ranked node may be behind the first answer and still win. */
        const val RACE_GRACE_MS = 250L

        /** How long the connect-time race waits for any node to answer at all. */
        const val RACE_DEADLINE_MS = 3_000L

        /** The background check is patient: a slow mobile network is not a dead server. */
        const val GUARD_TIMEOUT_MS = 7_000L
        private const val GUARD_RETRY_PAUSE_MS = 1_500L

        private val sharedHttp: OkHttpClient by lazy { OkHttpClient() }

        private val nativeSlots = ProbeSlots(HEAVY_PARALLEL)
        private val tcpSlots = ProbeSlots(TCP_PARALLEL)

        /** Evidence for this candidate only. The service verifies the active tunnel separately. */
        fun confirmsExchange(result: PingResult): Boolean =
            result.type == PingType.REAL_DELAY && !result.estimate && result.success && result.latencyMs > 0

        /**
         * QUIC/UDP nodes (Hysteria, WireGuard, AmneziaWG, mKCP): a TCP handshake or an
         * HTTP request says nothing about them, so they skip the TCP sweep and go
         * straight to a real round trip instead of being written off before they were
         * measured.
         */
        fun speaksUdp(server: ServerEntity): Boolean =
            server.protocol == ProtocolType.HYSTERIA2 ||
                server.protocol == ProtocolType.HYSTERIA ||
                server.protocol == ProtocolType.WIREGUARD ||
                server.protocol == ProtocolType.AMNEZIAWG ||
                server.network.lowercase() in setOf("hysteria", "kcp", "mkcp")

        /**
         * OpenFlux nodes have a check of their own (see [openFluxDelay]): through the
         * helper when it runs on them, else a handshake with each of their carriers. It
         * is as cheap as a TCP sweep, so they skip the sweep and are always judged.
         */
        fun judgedByCarriers(server: ServerEntity): Boolean = server.protocol == ProtocolType.OPENFLUX

        /**
         * A page through any exit costs at least this many round trips (connect, TLS,
         * the request): an OpenFlux node judged from outside counts this many of its
         * carrier's handshakes, so its figure stands next to real round trips of others.
         */
        const val OPENFLUX_ROUND_TRIPS = 3

        /** Nodes worth spending a real-delay measurement on: the TCP-reachable ones. */
        internal fun reachableIds(tcpResults: List<Pair<Long, PingResult>>): Set<Long> =
            tcpResults.asSequence()
                .filter { it.second.success && it.second.latencyMs >= 0 }
                .map { it.first }
                .toSet()

        internal suspend fun race(
            contenders: List<ServerEntity>,
            deadlineMs: Long,
            graceMs: Long,
            realDelay: Boolean = false,
            probe: suspend (ServerEntity) -> PingResult
        ): RaceOutcome {
            currentCoroutineContext().ensureActive()
            if (deadlineMs <= 0 || contenders.isEmpty()) return RaceOutcome.NONE
            val candidates = contenders.take(AutoBalancer.RACE_SIZE)
            val confirmationRanks = candidates.indices.filterTo(mutableSetOf()) {
                realDelay || speaksUdp(candidates[it]) || judgedByCarriers(candidates[it])
            }
            val judge = RaceJudge(candidates.size, graceMs, confirmationRanks)
            val confirmed = BooleanArray(candidates.size)
            val replies = mutableMapOf<Long, PingResult>()
            val events = Channel<Pair<Int, PingResult?>>(candidates.size)
            val start = System.nanoTime()
            fun elapsed() = (System.nanoTime() - start) / 1_000_000
            withTimeoutOrNull(deadlineMs) {
                val runners = candidates.mapIndexed { rank, server ->
                    launch {
                        val result = try {
                            probe(server)
                        } catch (e: CancellationException) {
                            events.close(e)
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        ensureActive()
                        events.trySend(rank to result)
                    }
                }
                try {
                    while (!judge.decided(elapsed())) {
                        val limit = judge.waitLimit(elapsed())
                        val (rank, result) = if (limit == null) events.receive() else {
                            withTimeoutOrNull(limit) { events.receive() } ?: break
                        }
                        val now = elapsed()
                        if (now >= deadlineMs) break
                        confirmed[rank] = result != null && confirmsExchange(result)
                        if (result != null && result.success && result.latencyMs > 0) replies[candidates[rank].id] = result
                        judge.record(rank, result?.success == true, result?.latencyMs ?: -1, now, confirmed[rank])
                    }
                } finally {
                    runners.forEach { it.cancel() }
                }
            }
            currentCoroutineContext().ensureActive()
            val lead = judge.leader()
            return RaceOutcome(
                winner = lead?.let { candidates[it] },
                latencyMs = lead?.let(judge::latencyOf) ?: -1,
                asked = candidates.size,
                answered = judge.answers,
                confirmed = lead != null && confirmed[lead], replies = replies
            )
        }
    }

    private val httpClient: OkHttpClient by lazy {
        // Built on one shared client: an engine is made per measurement, and a client of
        // its own each time meant a new connection pool and thread pool per tap.
        sharedHttp.newBuilder()
            .connectTimeout(if (batterySaver) 2 else 4, TimeUnit.SECONDS)
            .readTimeout(if (batterySaver) 2 else 4, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .callTimeout(if (batterySaver) 3 else 5, TimeUnit.SECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val connectTimeoutMs = if (batterySaver || sweep) SWEEP_CONNECT_TIMEOUT_MS else 4000
    private val httpCallTimeoutMs = if (batterySaver) 3000L else 5000L
    private val realDelayTimeoutMs = (if (batterySaver) 6 else 10) * 1000L
    private val tcpGate = Semaphore(if (sweep) SWEEP_PARALLEL else TCP_PARALLEL)
    private val heavyLimit = if (batterySaver) HEAVY_PARALLEL - 2 else HEAVY_PARALLEL

    suspend fun pingServer(server: ServerEntity, type: PingType = PingType.TCP): PingResult =
        measure(server, type, realDelayTimeoutMs)

    private fun needsRoundTrip(server: ServerEntity, type: PingType): Boolean =
        type == PingType.REAL_DELAY || judgedByCarriers(server) || (type != PingType.ICMP && speaksUdp(server))

    private suspend fun measure(server: ServerEntity, type: PingType, timeoutMs: Long): PingResult {
        currentCoroutineContext().ensureActive()
        if (needsRoundTrip(server, type)) return realDelay(server, timeoutMs)
        return when (type) {
            PingType.TCP -> tcpPing(server.address, server.port)
            PingType.ICMP -> icmpPing(server.address)
            PingType.HTTP_GET -> withTimeoutOrNull(httpCallTimeoutMs) { httpGetPing(server) }
                ?: PingResult(server.remark, type, -1, false, estimate = true)
            PingType.REAL_DELAY -> realDelay(server, timeoutMs)
        }
    }

    /**
     * Plain HTTP GET at the node itself. Unlike a TCP handshake this proves something is
     * actually serving on the port, which is what distinguishes a live CDN-fronted node
     * from an address that merely accepts connections.
     */
    private suspend fun httpGetPing(server: ServerEntity): PingResult = withContext(Dispatchers.IO) {
        if (server.address.isBlank()) {
            return@withContext PingResult(
                server.remark, PingType.HTTP_GET, -1, false, context.getString(R.string.servers_ping_no_address),
                estimate = true
            )
        }
        val authority = if (server.address.contains(':') && !server.address.startsWith("[")) {
            "[${server.address}]:${server.port}"
        } else {
            "${server.address}:${server.port}"
        }
        for (url in listOf("https://$authority/", "http://$authority/")) {
            ensureActive()
            val result = httpPing(url)
            if (result.success) {
                return@withContext result.copy(target = server.remark)
            }
        }
        PingResult(server.remark, PingType.HTTP_GET, -1, false, context.getString(R.string.servers_ping_no_answer),
            estimate = true)
    }

    suspend fun tcpPing(host: String, port: Int): PingResult = tcpGate.withPermit {
        currentCoroutineContext().ensureActive()
        if (host.isBlank()) {
            return@withPermit PingResult(
                host, PingType.TCP, -1, false, context.getString(R.string.servers_ping_no_address), estimate = true
            )
        }
        try {
            // Closing the socket interrupts connect. A slow resolver may still own the slot,
            // but it must not start a connection after the caller has left.
            Socket().use { socket ->
                withTimeoutOrNull(connectTimeoutMs.toLong()) {
                    tcpSlots.run {
                        val start = System.nanoTime()
                        val address = InetSocketAddress(host, port)
                        currentCoroutineContext().ensureActive()
                        socket.tcpNoDelay = true
                        socket.connect(address, connectTimeoutMs)
                        val ms = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
                        PingResult(host, PingType.TCP, ms, true, estimate = true)
                    }
                } ?: PingResult(host, PingType.TCP, -1, false, estimate = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            PingResult(host, PingType.TCP, -1, false, e.message.orEmpty(), estimate = true)
        }
    }

    /** First answer from the head of an already ranked tier. */
    suspend fun firstToAnswer(
        servers: List<ServerEntity>,
        deadlineMs: Long = RACE_DEADLINE_MS
    ): RaceOutcome = race(servers.filterNot(::speaksUdp), deadlineMs, 0) {
        measure(it, PingType.TCP, deadlineMs)
    }

    /** How a connect-time race ended: the winner (null: nobody answered) and its figure. */
    data class RaceOutcome(
        val winner: ServerEntity?,
        val latencyMs: Long,
        val asked: Int,
        val answered: Int,
        val confirmed: Boolean = false,
        val replies: Map<Long, PingResult> = emptyMap()
    ) {
        companion object {
            val NONE = RaceOutcome(null, -1, 0, 0)
        }
    }

    /**
     * The few best-known nodes at once, [contenders] best first (see [RaceJudge]): each
     * with its cheapest honest check (a handshake; a real round trip for UDP nodes; the
     * carriers for OpenFlux). Ends as soon as the verdict can't change, at most after
     * [deadlineMs]; a dead node in the list costs nothing but its own slot.
     */
    suspend fun raceRanked(
        contenders: List<ServerEntity>,
        deadlineMs: Long = RANKED_RACE_DEADLINE_MS,
        graceMs: Long = RACE_GRACE_MS,
        type: PingType = PingType.REAL_DELAY
    ): RaceOutcome = race(contenders, deadlineMs, graceMs, realDelay = type == PingType.REAL_DELAY) {
        measure(it, type, deadlineMs)
    }

    /** Actual latency through the node, measured by the core itself. */
    private suspend fun realDelay(
        server: ServerEntity,
        timeoutMs: Long = realDelayTimeoutMs
    ): PingResult = withTimeoutOrNull(timeoutMs) {
        performDelay(server, timeoutMs)
    // The budget includes queueing and setup: expiry alone cannot charge an exit failure.
    } ?: PingResult(server.remark, PingType.REAL_DELAY, -1, false,
        context.getString(R.string.servers_ping_node_no_answer), estimate = true)

    private suspend fun performDelay(server: ServerEntity, timeoutMs: Long): PingResult = withContext(Dispatchers.IO) {
        val type = PingType.REAL_DELAY
        if (judgedByCarriers(server)) return@withContext openFluxDelay(server, timeoutMs)
        val problem = ConfigBuilder.dialProblem(server)
        if (problem != null) {
            return@withContext PingResult(server.remark, type, -1, false, problem, estimate = true)
        }
        ConfigBuilder.helperSpec(server)?.let { spec ->
            val ms = if (ProxyHelper.running == spec && ProxyHelper.isRunning()) {
                throughHelper(ProxyHelper.PORT, timeoutMs).takeIf {
                    ProxyHelper.running == spec && ProxyHelper.isRunning()
                } ?: -1L
            } else {
                nativeSlots.run { ProxyHelper.probe(spec, DELAY_TEST_URL, timeoutMs) }
            }
            return@withContext PingResult(
                target = server.remark,
                type = type,
                latencyMs = ms,
                success = ms > 0,
                message = if (ms > 0) "" else context.getString(R.string.servers_ping_node_no_answer)
            )
        }
        if (!XrayCore.isCoreAvailable) {
            if (speaksUdp(server)) return@withContext PingResult(server.remark, type, -1, false, estimate = true)
            return@withContext tcpPing(server.address, server.port)
        }
        val config = runCatching { ConfigBuilder.buildProbe(server) }.getOrNull()
            ?: return@withContext PingResult(
                server.remark, type, -1, false, context.getString(R.string.servers_ping_prepare_failed), estimate = true
            )
        // The native call blocks and ignores cancellation, so it runs detached: the
        // timeout then really ends the wait instead of sitting out the core's own
        // 10+ s deadline on a dead node.
        val ms = nativeSlots.run {
            // A certificate pin costs a handshake, so it is made here, under the deadline.
            val pinned = CertPins.apply(server)
            currentCoroutineContext().ensureActive()
            val probe = if (pinned === server) config else {
                runCatching { ConfigBuilder.buildProbe(pinned) }.getOrDefault(config)
            }
            currentCoroutineContext().ensureActive()
            XrayCore.measureOutboundDelay(context, probe, DELAY_TEST_URL)
        }
        PingResult(
            target = server.remark,
            type = type,
            latencyMs = ms,
            success = ms > 0,
            message = if (ms > 0) "" else context.getString(R.string.servers_ping_node_no_answer)
        )
    }

    /**
     * An OpenFlux node. Its helper running on this very link (the tunnel is on it): a
     * real round trip through the helper's proxy, which is through the exit, the truest
     * figure there is. Otherwise nothing can go through it without starting a helper —
     * seconds, sometimes a captcha, and an exit serves one client at a time, so a test
     * client would knock the real one off. It is then judged from outside: all its
     * carriers are knocked on at once (the exit's own port for direct, the service for
     * a document) and the best one that answers, the one the core would use, gives the
     * figure: [OPENFLUX_ROUND_TRIPS] of its handshakes, and never less than the node
     * gave the last time traffic really went through it (its smoothed figure, which
     * only real round trips move). Such a result is marked [PingResult.estimate].
     */
    private suspend fun openFluxDelay(server: ServerEntity, timeoutMs: Long): PingResult {
        val type = PingType.REAL_DELAY
        if (!OpenFluxRunner.available) {
            return PingResult(
                server.remark, type, -1, false, context.getString(R.string.servers_openflux_not_in_build), estimate = true
            )
        }
        if (OpenFluxRunner.runs(server.rawLink)) {
            val ms = throughHelper(OpenFluxRunner.PORT, timeoutMs)
                .takeIf { OpenFluxRunner.runs(server.rawLink) } ?: -1L
            return PingResult(
                server.remark, type, ms, ms > 0,
                if (ms > 0) "" else context.getString(R.string.servers_ping_node_no_answer)
            )
        }
        val endpoints = OpenFluxLink.parse(server.rawLink)?.endpoints.orEmpty()
        if (endpoints.isEmpty()) {
            return PingResult(
                server.remark, type, -1, false, context.getString(R.string.servers_openflux_link_unreadable), estimate = true
            )
        }
        val knocks = endpoints.take(AutoBalancer.RACE_SIZE).mapLimited(AutoBalancer.RACE_SIZE) { e ->
            e to tcpPing(e.host, e.port)
        }
        // Best first already: the core sends traffic over the best carrier that works.
        val (carrier, knock) = knocks.firstOrNull { it.second.success }
            ?: return PingResult(
                server.remark, type, -1, false,
                context.getString(R.string.servers_openflux_carriers_silent),
                estimate = true
            )
        val figure = maxOf(knock.latencyMs.coerceAtLeast(1) * OPENFLUX_ROUND_TRIPS, server.ewmaMs)
        return PingResult(
            target = server.remark,
            type = type,
            latencyMs = figure,
            success = true,
            message = OpenFluxLink.carrierName(context, carrier.type),
            estimate = true
        )
    }

    /** Never reuse a previous helper's connection when its loopback port changes owner. */
    private suspend fun throughHelper(port: Int, timeoutMs: Long): Long {
        val client = httpClient.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val start = System.nanoTime()
        val ok = try {
            client.newCall(
                Request.Builder().url(DELAY_TEST_URL).header("User-Agent", "Volta/1.0").get().build()
            ).awaitCode() == 204
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            false
        }
        return if (ok) ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L) else -1L
    }

    private suspend fun Call.awaitCode(): Int = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val code = response.use { it.code }
                continuation.resume(code)
            }

            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }
        })
    }

    /**
     * Does [server] still carry traffic? A real round trip through it, made by this app,
     * which is outside its own tunnel: the answer is about the server itself, not about
     * the tunnel running on it. One more try before saying no, so a single lost packet
     * is not taken for a dead server.
     */
    suspend fun stillAnswers(server: ServerEntity, attempts: Int = 2): PingResult {
        currentCoroutineContext().ensureActive()
        if (attempts <= 0) return PingResult(server.remark, PingType.REAL_DELAY, -1, false, estimate = true)
        val result = withTimeoutOrNull(GUARD_TIMEOUT_MS) {
            var answer = realDelay(server, GUARD_TIMEOUT_MS)
            repeat(attempts - 1) {
                if (confirmsExchange(answer) || answer.estimate) return@withTimeoutOrNull answer
                delay(GUARD_RETRY_PAUSE_MS)
                answer = realDelay(server, GUARD_TIMEOUT_MS)
            }
            answer
        }
        currentCoroutineContext().ensureActive()
        return result ?: PingResult(server.remark, PingType.REAL_DELAY, -1, false, estimate = true)
    }

    suspend fun httpPing(url: String): PingResult = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Volta/1.0")
                .get()
                .build()
            val code = httpClient.newCall(req).awaitCode()
            val ms = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
            PingResult(url, PingType.HTTP_GET, ms, true, "HTTP $code", estimate = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            PingResult(url, PingType.HTTP_GET, -1, false, e.message.orEmpty(), estimate = true)
        }
    }

    private suspend fun icmpPing(host: String): PingResult = withContext(Dispatchers.IO) {
        val timeoutSeconds = if (batterySaver || sweep) 2 else 4
        val start = System.nanoTime()
        try {
            val process = ProcessBuilder(
                "/system/bin/ping", "-c", "1", "-W", timeoutSeconds.toString(), host
            ).redirectErrorStream(true).start()
            val finished = try {
                runInterruptible { process.waitFor((timeoutSeconds + 1).toLong(), TimeUnit.SECONDS) }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
            ensureActive()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val reportedMs = Regex("time[=<]([0-9.]+)\\s*ms")
                .find(output)?.groupValues?.get(1)?.toDoubleOrNull()?.toLong()
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val success = finished && process.exitValue() == 0
            PingResult(
                host,
                PingType.ICMP,
                if (success) reportedMs ?: elapsedMs else -1,
                success,
                if (success) "ICMP" else output.lineSequence().firstOrNull().orEmpty(),
                estimate = true
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            PingResult(host, PingType.ICMP, -1, false, e.message.orEmpty(), estimate = true)
        }
    }

    /**
     * Network regime probe. Delegates to [NetworkProbe], which runs the two-stage
     * ladder (foreign 204 endpoints, then Russian hosts over DNS/TCP/HEAD).
     */
    suspend fun probeSites(): List<SiteProbeResult> = NetworkProbe(batterySaver).run().probes

    /** One small group across all protocols. A preflight shares its candidate's budget. */
    suspend fun pingServersQuick(
        servers: List<ServerEntity>,
        type: PingType,
        finalists: Int = 4
    ): List<Pair<Long, PingResult>> {
        currentCoroutineContext().ensureActive()
        val picks = servers.sortedBy { it.score }.take(finalists.coerceIn(0, AutoBalancer.RACE_SIZE))
        return picks.mapLimited(AutoBalancer.RACE_SIZE) { server ->
            val result = withTimeoutOrNull(QUICK_TIMEOUT_MS) {
                if (type == PingType.REAL_DELAY && !needsRoundTrip(server, PingType.TCP)) {
                    val tcp = tcpPing(server.address, server.port)
                    if (!tcp.success || !XrayCore.isCoreAvailable) return@withTimeoutOrNull tcp
                }
                measure(server, type, QUICK_TIMEOUT_MS)
            } ?: PingResult(server.remark, type, -1, false, estimate = true)
            server.id to result
        }
    }

    /**
     * [rounds] more samples for each of a few finalists, one after another per node so
     * the samples are spread in time, nodes in parallel.
     */
    suspend fun resample(
        servers: List<ServerEntity>,
        type: PingType,
        rounds: Int
    ): Map<Long, List<PingResult>> = servers.mapLimited(if (batterySaver) 4 else 6) { server ->
        server.id to List(rounds) { pingServer(server, type) }
    }.toMap()

    /**
     * Measures a whole list. Real-delay runs are expensive, so a cheap TCP sweep
     * filters out dead addresses first and only the reachable ones are timed properly.
     */
    suspend fun pingServers(
        servers: List<ServerEntity>,
        type: PingType,
        maxParallel: Int = TCP_PARALLEL,
        heavyParallel: Int = if (batterySaver) HEAVY_PARALLEL - 2 else HEAVY_PARALLEL,
        realDelayTimeoutMs: Long? = null,
        /** Called as each node is judged, so a long list fills in as it goes. */
        onResult: (suspend (Long, PingResult) -> Unit)? = null
    ): List<Pair<Long, PingResult>> = coroutineScope {
        ensureActive()
        if (servers.isEmpty()) return@coroutineScope emptyList()
        val parallel = maxParallel.coerceIn(1, if (type == PingType.ICMP) ICMP_PARALLEL else TCP_PARALLEL)
        val heavy = heavyParallel.coerceIn(1, minOf(parallel, heavyLimit))
        val timeout = realDelayTimeoutMs ?: this@PingEngine.realDelayTimeoutMs
        suspend fun deliver(id: Long, result: PingResult): Pair<Long, PingResult> {
            currentCoroutineContext().ensureActive()
            onResult?.invoke(id, result)
            currentCoroutineContext().ensureActive()
            return id to result
        }

        if (type == PingType.REAL_DELAY) {
            // UDP nodes have no handshake to sweep with, OpenFlux ones a check of their own:
            // both go straight to the real measurement.
            val skipsSweep = { s: ServerEntity -> speaksUdp(s) || judgedByCarriers(s) }
            val tcp = pingServers(servers.filterNot(skipsSweep), PingType.TCP, parallel)
            val reachable = reachableIds(tcp) + servers.filter(skipsSweep).map { it.id }
            val results = tcp.toMap().toMutableMap()
            for ((id, result) in tcp) {
                if (id !in reachable || !XrayCore.isCoreAvailable) deliver(id, result)
            }
            val candidates = servers.filter { skipsSweep(it) || (it.id in reachable && XrayCore.isCoreAvailable) }
            results.putAll(candidates.mapLimited(heavy) { server ->
                deliver(server.id, measure(server, type, timeout))
            })
            return@coroutineScope servers.map { it.id to results.getValue(it.id) }
        }

        val gate = Semaphore(heavy)
        servers.mapLimited(parallel) { server ->
            val result = if (needsRoundTrip(server, type)) {
                gate.withPermit { measure(server, type, timeout) }
            } else {
                measure(server, type, timeout)
            }
            deliver(server.id, result)
        }
    }
}
