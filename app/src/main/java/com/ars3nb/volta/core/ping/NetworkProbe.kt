package com.ars3nb.volta.core.ping

import android.os.SystemClock
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.SiteCategory
import com.ars3nb.volta.data.model.SiteProbeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Samples the existing control sites on the app's route. These groups are selection
 * hints only: neither the type of access network nor a working VPN exit can be inferred.
 * The caller owns route/portal checks and discards results from obsolete attempts.
 */
class NetworkProbe(
    private val batterySaver: Boolean = true
) {
    val homeHosts: List<Pair<String, String>> = HOME_HOSTS
    val lteHosts: List<Pair<String, String>> = LTE_HOSTS

    enum class Observation {
        SUCCESS, REDIRECT, LOGIN_REQUIRED, HTTP_ERROR, DNS_ERROR, TLS_ERROR, TIMEOUT, IO_ERROR, NO_DATA
    }

    data class Outcome(
        val regime: NetworkRegime,
        /** Completed samples only. Totals below count configured targets, including unobserved ones. */
        val probes: List<SiteProbeResult>,
        val foreignOk: Int,
        val foreignTotal: Int,
        val localOk: Int,
        val localTotal: Int,
        /** Start of this measurement on SystemClock.elapsedRealtime; -1 means no known age. */
        val measuredAtElapsedMs: Long = -1L,
        val observations: Map<String, Observation> = emptyMap(),
        val budgetExpired: Boolean = false
    ) {
        val portalSuspected: Boolean get() = Observation.LOGIN_REQUIRED in observations.values
        val hasAnyNetwork: Boolean get() = !portalSuspected && (foreignOk > 0 || localOk > 0)
    }

    suspend fun run(): Outcome = measure(fast = false)

    suspend fun runFast(): Outcome = measure(fast = true)

    fun isMajority(success: Int, total: Int): Boolean = total > 0 && success * 2 >= total

    private data class Sample(val site: SiteProbeResult, val observation: Observation)

    private suspend fun measure(fast: Boolean): Outcome = withContext(Dispatchers.IO) {
        // Share workers across checks, but never borrow sockets from an earlier route.
        val client = baseClient.newBuilder().connectionPool(ConnectionPool(0, 30, TimeUnit.SECONDS)).build()
        measure(fast, SystemClock::elapsedRealtime) { request -> head(client.newCall(request)) }
    }

    internal suspend fun measure(
        fast: Boolean,
        now: () -> Long,
        budgetMs: Long = if (fast) FAST_MIN_WAIT_MS else 2 * FAST_MIN_WAIT_MS,
        exchange: suspend (Request) -> Int
    ): Outcome {
        val started = now()
        val targets = homeHosts.map { it to SiteCategory.FOREIGN } +
            lteHosts.map { it to SiteCategory.RU_WHITELIST }
        val gate = Semaphore(if (batterySaver && !fast) 4 else 6)
        val samples = mutableMapOf<String, Sample>()
        // The device may wake up after the budget, before the coroutine timer runs.
        fun expired() = now() - started >= budgetMs

        val finished = withTimeoutOrNull(budgetMs) {
            val pending = targets.associate { (target, category) ->
                val (host, label) = target
                host to async {
                    gate.withPermit {
                        currentCoroutineContext().ensureActive()
                        if (expired()) null else probe(host, label, category, now, exchange)
                    }
                }
            }.toMutableMap()
            try {
                while (pending.isNotEmpty()) {
                    val sample = select<Sample?> {
                        pending.values.forEach { task -> task.onAwait { it } }
                    }
                    if (sample == null || expired()) return@withTimeoutOrNull false
                    val host = sample.site.host
                    pending.remove(host)
                    samples[host] = sample
                    if (sample.observation == Observation.LOGIN_REQUIRED) break
                    // Keep already completed evidence (including a possible 511) before returning early.
                    if (fast && pending.values.none { it.isCompleted } &&
                        homeHosts.count { samples[it.first]?.site?.reachable == true } >= MIN_SUCCESSES
                    ) break
                }
                true
            } finally {
                pending.values.forEach { it.cancel() }
            }
        } ?: false
        currentCoroutineContext().ensureActive()

        val observations = targets.associate { (target, _) ->
            target.first to (samples[target.first]?.observation ?: Observation.NO_DATA)
        }
        val probes = observations.keys.mapNotNull { samples[it]?.site }
        val homeOk = probes.count { it.category == SiteCategory.FOREIGN && it.reachable }
        val lteOk = probes.count { it.category == SiteCategory.RU_WHITELIST && it.reachable }
        val hint = classify(homeOk, lteOk)
        // HTTP responses and DNS/TLS failures do not establish that only one group works.
        val homeSilent = homeHosts.all { (host, _) ->
            observations[host] == Observation.TIMEOUT || observations[host] == Observation.IO_ERROR
        }
        val regime = when {
            Observation.LOGIN_REQUIRED in observations.values -> NetworkRegime.UNKNOWN
            hint == NetworkRegime.WHITELIST_ONLY && (!finished || !homeSilent) -> NetworkRegime.UNKNOWN
            else -> hint
        }
        return Outcome(
            regime, probes, homeOk, homeHosts.size, lteOk, lteHosts.size,
            measuredAtElapsedMs = started, observations = observations, budgetExpired = !finished
        )
    }

    private suspend fun probe(
        host: String,
        label: String,
        category: SiteCategory,
        now: () -> Long,
        exchange: suspend (Request) -> Int
    ): Sample {
        val request = Request.Builder()
            .url("https://$host/")
            .head()
            .header("User-Agent", USER_AGENT)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        val start = now()
        val observation = try {
            when (exchange(request)) {
                in 200..299 -> Observation.SUCCESS
                in 300..399 -> Observation.REDIRECT
                511 -> Observation.LOGIN_REQUIRED
                else -> Observation.HTTP_ERROR
            }
        } catch (_: UnknownHostException) {
            Observation.DNS_ERROR
        } catch (_: SSLException) {
            Observation.TLS_ERROR
        } catch (_: InterruptedIOException) {
            Observation.TIMEOUT
        } catch (_: IOException) {
            Observation.IO_ERROR
        }
        val success = observation == Observation.SUCCESS
        val latency = if (success) (now() - start).coerceAtLeast(1L) else -1L
        return Sample(SiteProbeResult(host, label, category, latency, success), observation)
    }

    private suspend fun head(call: Call): Int = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val code = response.use { it.code }
                if (continuation.isActive) continuation.resume(code)
            }

            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        })
    }

    companion object {
        val HOME_HOSTS: List<Pair<String, String>> = listOf(
            "google.com" to "Google",
            "ars3nb.ru" to "ars3nb",
            "calculator888.ru" to "calculator888"
        )

        val LTE_HOSTS: List<Pair<String, String>> = listOf(
            "vk.ru" to "VK",
            "ya.ru" to "Yandex",
            "appbank.pw" to "appbank"
        )

        /** Group hint for a completed sample. Silence alone cannot establish loss of the route. */
        fun classify(homeOk: Int, lteOk: Int): NetworkRegime = when {
            homeOk >= MIN_SUCCESSES -> NetworkRegime.OPEN
            homeOk == 0 && lteOk >= MIN_SUCCESSES -> NetworkRegime.WHITELIST_ONLY
            else -> NetworkRegime.UNKNOWN
        }

        private const val MIN_SUCCESSES = 2
        const val FAST_MIN_WAIT_MS = 2_000L
        private const val TCP_TIMEOUT_MS = 1200L
        private const val HTTP_TIMEOUT_MS = 1800L
        private const val USER_AGENT = "Volta/1.0"

        private val baseClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(TCP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .callTimeout(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }
}
