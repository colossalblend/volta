package com.ars3nb.volta.core.gemini

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.core.vpn.XrayCore
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

/**
 * Opens gemini.google.com through a server and reads the verdict ([GeminiPage]).
 *
 * The app is outside its own VPN, so a plain request would ask from the phone's own
 * address. It goes through a SOCKS port instead: the running tunnel's check port
 * ([ConfigBuilder.EXIT_CHECK_PORT], which always leaves through the exit node, whatever
 * the routing says) for the server in use, or, while disconnected, a short-lived core
 * of its own with just that server and a local SOCKS inbound: the same throw-away
 * instance a real-delay measurement makes, only with a port to send a whole page through.
 * The host name goes to the exit unresolved, so Google sees the exit's DNS and address.
 */
class GeminiProbe(private val context: Context) {

    enum class Route {
        /** Through the running tunnel's check port. */
        TUNNEL,

        /** Through a core of its own made for this check. */
        OWN_CORE,

        /** Only through the tunnel: the server runs in a helper process (OpenFlux, AmneziaWG…). */
        ONLY_WHEN_CONNECTED,

        /** Not at all in this build. */
        NONE
    }

    companion object {
        /** One throw-away core at a time is plenty: each is a whole Xray instance. */
        private val ownCore = Mutex()

        private val base: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(GeminiMarkers.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(GeminiMarkers.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(GeminiMarkers.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .callTimeout(GeminiMarkers.TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .retryOnConnectionFailure(false)
                .build()
        }

        /** Servers whose traffic only a helper process carries: OpenFlux, AmneziaWG, Hysteria v1. */
        fun needsHelper(server: ServerEntity): Boolean =
            server.protocol == ProtocolType.OPENFLUX ||
                server.protocol == ProtocolType.AMNEZIAWG ||
                server.protocol == ProtocolType.HYSTERIA

        /** How [server] can be checked, given which server (if any) the tunnel runs on. */
        fun routeFor(server: ServerEntity, liveServerId: Long?): Route = when {
            liveServerId != null && liveServerId == server.id -> Route.TUNNEL
            liveServerId != null -> Route.ONLY_WHEN_CONNECTED
            ConfigBuilder.dialProblem(server) != null -> Route.NONE
            needsHelper(server) -> Route.ONLY_WHEN_CONNECTED
            !XrayCore.isCoreAvailable -> Route.NONE
            else -> Route.OWN_CORE
        }

        /**
         * The smallest config that serves [server] on a local SOCKS port: the probe
         * config real-delay measuring uses (the proxy outbound first, so it is the
         * default), plus one inbound.
         */
        internal fun ownCoreConfig(probeConfig: String, socksPort: Int): String {
            val root = JsonParser.parseString(probeConfig).asJsonObject
            val proxy = root.getAsJsonArray("outbounds").first().asJsonObject
            require(proxy.get("tag").asString == ConfigBuilder.PROXY_TAG && proxy.get("protocol").asString != "freedom")
            root.add("outbounds", JsonArray().apply { add(proxy) })
            root.add("inbounds", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("tag", "gemini-check")
                    addProperty("listen", "127.0.0.1")
                    addProperty("port", socksPort)
                    addProperty("protocol", "socks")
                    add("settings", JsonObject().apply {
                        addProperty("auth", "noauth")
                        addProperty("udp", false)
                    })
                })
            })
            return root.toString()
        }
    }

    internal suspend fun request(server: ServerEntity?, snapshot: GeminiAccess, guard: () -> Unit): GeminiResult {
        guard()
        if (server != null) return check(server, snapshot.serverId, guard)
        if (!snapshot.canCompare) throw CancellationException("Direct comparison unavailable")
        return withContext(Dispatchers.IO) {
            val manager = context.getSystemService(ConnectivityManager::class.java)
                ?: throw CancellationException("Unknown network")
            val network = try { manager.activeNetwork } catch (_: SecurityException) { null }
                ?: throw CancellationException("Unknown network")
            fetch(Proxy.NO_PROXY) {
                guard()
                if (!directNetwork(manager, network)) throw CancellationException("Network no longer eligible")
                guard()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun directNetwork(manager: ConnectivityManager, network: android.net.Network): Boolean = try {
        val caps = manager.getNetworkCapabilities(network)
        val networks = manager.allNetworks
        manager.activeNetwork == network && network in networks && manager.defaultProxy == null &&
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
            networks.all { other ->
                val info = manager.getNetworkCapabilities(other) ?: return@all false
                info.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    !info.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
    } catch (_: RuntimeException) { false }

    suspend fun check(server: ServerEntity, liveServerId: Long?, guard: () -> Unit = {}): GeminiResult = withContext(Dispatchers.IO) {
        guard()
        val result = try {
            when (routeFor(server, liveServerId)) {
                Route.TUNNEL -> fetch(socks(ConfigBuilder.EXIT_CHECK_PORT), guard)
                Route.OWN_CORE -> throughOwnCore(server, guard)
                Route.ONLY_WHEN_CONNECTED -> GeminiResult(GeminiStatus.BLOCKED_OR_ERROR, GeminiReason.NEEDS_CONNECTION)
                Route.NONE -> GeminiResult(GeminiStatus.BLOCKED_OR_ERROR, GeminiReason.CANNOT_DIAL)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            GeminiPage.failed(timeout = false)
        }
        guard()
        if (result.measuredAtMs == null) result.measured() else result
    }

    private fun socks(port: Int) = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))

    private suspend fun throughOwnCore(server: ServerEntity, guard: () -> Unit): GeminiResult = ownCore.withLock {
        guard()
        // Never open a separate, unproxied certificate-discovery connection.
        val probe = ConfigBuilder.buildProbe(server)
        val port = freePort()
            ?: return GeminiPage.failed(timeout = false)
        val core = XrayCore(context)
        try {
            guard()
            val started = core.start(ownCoreConfig(probe, port), tunFd = 0)
            guard()
            if (started.isFailure || !listens(port)) {
                return GeminiPage.failed(timeout = false).measured()
            }
            guard()
            fetch(socks(port), guard)
        } finally {
            runCatching { core.stop() }
        }
    }

    private fun GeminiResult.measured() = copy(checkedAt = System.currentTimeMillis(), measuredAtMs = SystemClock.elapsedRealtime())

    private suspend fun fetch(proxy: Proxy, guard: () -> Unit): GeminiResult {
        val deadline = SystemClock.elapsedRealtime() + GeminiMarkers.TIMEOUT_MS
        val client = base.newBuilder()
            .proxy(proxy)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    if (proxy != Proxy.NO_PROXY || hostname != GeminiMarkers.HOST) throw java.net.UnknownHostException()
                    guard()
                    return Dns.SYSTEM.lookup(hostname).also { guard() }
                }
            })
            .addNetworkInterceptor { chain -> guard(); chain.proceed(chain.request()) }
            .build()
        var request = Request.Builder()
            .url(GeminiMarkers.URL)
            .header("User-Agent", GeminiMarkers.USER_AGENT)
            .header("Accept", GeminiMarkers.ACCEPT)
            .header("Accept-Language", GeminiMarkers.ACCEPT_LANGUAGE)
            .get()
            .build()
        repeat(GeminiMarkers.MAX_REDIRECTS + 1) {
            guard()
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return GeminiPage.failed(timeout = true).measured()
            val call = client.newCall(request)
            call.timeout().timeout(remaining, TimeUnit.MILLISECONDS)
            val result = suspendCancellableCoroutine<GeminiResult?> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    guard()
                    val found = call.execute().use { response ->
                        guard()
                        if (response.isRedirect) {
                            val next = response.header("Location")?.let { request.url.resolve(it) }
                            if (next != null && next.isHttps && next.host == GeminiMarkers.HOST && next.port == 443 &&
                                next.username.isEmpty() && next.password.isEmpty() && next.encodedPath in setOf("/", "/app", "/app/")) {
                                request = request.newBuilder().url(next).build()
                                return@use null
                            }
                            return@use GeminiPage.evaluate(response.code, next?.toString().orEmpty(), "").measured()
                        }
                        val text = response.body?.let { body ->
                            val source = body.source()
                            val buffer = Buffer()
                            val limit = GeminiMarkers.BODY_LIMIT_BYTES.toLong()
                            while (buffer.size < limit) {
                                if (source.read(buffer, minOf(16_384L, limit - buffer.size)) == -1L) break
                            }
                            buffer.readString(buffer.size, body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
                        }.orEmpty()
                        GeminiPage.evaluate(response.code, response.request.url.toString(), text).measured()
                    }
                    continuation.resume(found)
                } catch (e: CancellationException) {
                    continuation.resumeWithException(e)
                } catch (e: Exception) {
                    continuation.resume(GeminiPage.failed(timeout = e is InterruptedIOException).measured())
                }
            }
            if (result != null) return result
        }
        return GeminiPage.failed(timeout = false).measured()
    }

    private fun freePort(): Int? = runCatching {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }.getOrNull()

    /** The core binds its inbound while starting; a few tries cover a slow phone. */
    private suspend fun listens(port: Int): Boolean {
        repeat(10) {
            val ok = runCatching {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
            }.isSuccess
            if (ok) return true
            delay(100)
        }
        return false
    }

}
