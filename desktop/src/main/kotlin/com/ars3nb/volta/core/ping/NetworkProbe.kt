package com.ars3nb.volta.core.ping

import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.SiteCategory
import com.ars3nb.volta.data.model.SiteProbeResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Decides what the *local* network currently allows, so the app knows which server
 * group can work here.
 *
 * HTTPS samples are group hints. Silence is inconclusive; the route monitor owns offline state.
 *
 * Volta's own requests never go through the system proxy it sets, so the probe describes
 * the real network even while the VPN is up.
 */
class NetworkProbe(
    private val batterySaver: Boolean = true
) {

    /** Hosts that only answer on an unrestricted (home) connection. */
    val homeHosts: List<Pair<String, String>> = HOME_HOSTS

    /** Hosts that stay reachable under a mobile-operator whitelist. */
    val lteHosts: List<Pair<String, String>> = LTE_HOSTS

    data class Outcome(
        val regime: NetworkRegime,
        val probes: List<SiteProbeResult>,
        val foreignOk: Int,
        val foreignTotal: Int,
        val localOk: Int,
        val localTotal: Int
    ) {
        val hasAnyNetwork: Boolean get() = regime != NetworkRegime.BLOCKED
    }

    /** All six hosts at once: an answer costs the slowest probe, not the sum. */
    suspend fun run(): Outcome = coroutineScope {
        val gate = Semaphore(if (batterySaver) 4 else 6)

        val home = homeHosts.map { (host, label) ->
            async { gate.withPermit { hostProbe(host, label, SiteCategory.FOREIGN) } }
        }
        val lte = lteHosts.map { (host, label) ->
            async { gate.withPermit { hostProbe(host, label, SiteCategory.RU_WHITELIST) } }
        }
        val homeResults = home.awaitAll()
        val lteResults = lte.awaitAll()
        val homeOk = homeResults.count { it.reachable }
        val lteOk = lteResults.count { it.reachable }

        Outcome(
            regime = classify(homeOk, lteOk),
            probes = homeResults + lteResults,
            foreignOk = homeOk,
            foreignTotal = homeResults.size,
            localOk = lteOk,
            localTotal = lteResults.size
        )
    }

    /**
     * The connect-time variant: answers as soon as the answer is clear instead of
     * waiting for every probe to time out.
     *
     *  - Two Home hosts answering settle it at once.
     *  - LTE hosts answering while no Home host has after [FAST_MIN_WAIT_MS] means a
     *    whitelist: blocked hosts never answer, so waiting out their whole timeout
     *    ladder (≈12 s) told us nothing new.
     *  - Nothing at all: wait for the single attempt per host to finish.
     *
     * Probes run in their own scope, so returning early doesn't wait for sockets that
     * are still blocked in connect().
     */
    suspend fun runFast(): Outcome {
        val started = System.nanoTime()
        val results = ConcurrentHashMap<String, SiteProbeResult>()
        val probeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val all = homeHosts.map { it to SiteCategory.FOREIGN } + lteHosts.map { it to SiteCategory.RU_WHITELIST }
        val jobs = all.map { (host, category) ->
            probeScope.launch {
                results[host.first] = hostProbe(host.first, host.second, category, attempts = 1)
            }
        }
        try {
            while (true) {
                val done = results.values
                if (done.count { it.category == SiteCategory.FOREIGN && it.reachable } >= 2) break
                val lteOk = done.any { it.category == SiteCategory.RU_WHITELIST && it.reachable }
                if (lteOk && (System.nanoTime() - started) / 1_000_000 >= FAST_MIN_WAIT_MS) break
                if (jobs.all { it.isCompleted }) break
                delay(40)
            }
        } finally {
            probeScope.cancel()
        }

        val probes = all.mapNotNull { (host, _) -> results[host.first] }
        val homeOk = probes.count { it.category == SiteCategory.FOREIGN && it.reachable }
        val lteOk = probes.count { it.category == SiteCategory.RU_WHITELIST && it.reachable }
        return Outcome(
            regime = classify(homeOk, lteOk),
            probes = probes,
            foreignOk = homeOk,
            foreignTotal = homeHosts.size,
            localOk = lteOk,
            localTotal = lteHosts.size
        )
    }

    /** Half or more of the endpoints answering counts as "the open internet works". */
    fun isMajority(success: Int, total: Int): Boolean = total > 0 && success * 2 >= total

    // ------------------------------------------------------------------ probing

    private suspend fun hostProbe(
        host: String,
        label: String,
        category: SiteCategory,
        attempts: Int = ATTEMPTS
    ): SiteProbeResult {
        repeat(attempts) {
            val ms = hostAttempt(host)
            if (ms >= 0) return SiteProbeResult(host, label, category, ms, true)
        }
        return SiteProbeResult(host, label, category, -1, false)
    }

    private suspend fun hostAttempt(host: String): Long = withContext(Dispatchers.IO) {
        if (resolve(host) < 0) return@withContext -1L

        head("https://$host")
    }

    // ------------------------------------------------------------------ helpers

    /** DNS on a worker thread: a hung resolver otherwise blocks past every timeout. */
    private fun resolve(host: String): Long {
        val start = System.nanoTime()
        return try {
            dnsExecutor.submit<InetAddress> { InetAddress.getByName(host) }
                .get(DNS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            elapsed(start)
        } catch (_: TimeoutException) {
            -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun head(url: String): Long {
        val start = System.nanoTime()
        var connection: HttpURLConnection? = null
        return try {
            connection = (URI(url).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = TCP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS.toInt()
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (connection.responseCode in 200..299) elapsed(start) else -1L
        } catch (_: Exception) {
            -1L
        } finally {
            connection?.disconnect()
        }
    }

    private fun elapsed(startNanos: Long): Long =
        ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)

    companion object {
        internal val UNKNOWN = Outcome(NetworkRegime.UNKNOWN, emptyList(), 0, 0, 0, 0)

        val HOME_HOSTS: List<Pair<String, String>> = listOf(
            "google.com" to "Google",
            "ars3nb.ru" to "ars3nb",
            "calculator888.ru" to "calculator888"
        )

        val LTE_HOSTS: List<Pair<String, String>> = listOf(
            "vk.ru" to "VK",
            "ya.ru" to "Яндекс",
            "appbank.pw" to "appbank"
        )

        fun classify(homeOk: Int, lteOk: Int): NetworkRegime = when {
            homeOk >= 2 -> NetworkRegime.OPEN
            homeOk == 0 && lteOk >= 2 -> NetworkRegime.WHITELIST_ONLY
            else -> NetworkRegime.UNKNOWN
        }

        private const val ATTEMPTS = 2

        /** Long enough for a Home host's DNS + TCP on a slow but open network. */
        const val FAST_MIN_WAIT_MS = 2_000L
        private const val DNS_TIMEOUT_MS = 1200L
        private const val TCP_TIMEOUT_MS = 1200
        private const val HTTP_TIMEOUT_MS = 1800L
        private const val USER_AGENT = "Volta/1.0"

        private val dnsExecutor: ExecutorService = Executors.newCachedThreadPool()
    }
}
