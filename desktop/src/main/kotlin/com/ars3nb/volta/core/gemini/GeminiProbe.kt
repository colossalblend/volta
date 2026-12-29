package com.ars3nb.volta.core.gemini

import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.desktop.core.Ports
import com.ars3nb.volta.desktop.core.WindowsCompat
import com.ars3nb.volta.desktop.core.XrayCore
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Opens gemini.google.com through a server and reads the verdict ([GeminiPage]), as the
 * Android app does.
 *
 * Volta's own requests never go through the Windows proxy it sets, so a plain request
 * would ask from this computer's address. It goes through a SOCKS port instead: the
 * running tunnel's check port (ConfigBuilder.EXIT_CHECK_PORT's inbound, which always
 * leaves through the exit node, whatever the routing says) for the server in use, or,
 * for any other server, a short-lived xray.exe of its own with just that server and a
 * local SOCKS inbound: the same throw-away core a real-delay measurement starts. The
 * host name goes to the exit unresolved ([SocksHttp]).
 */
class GeminiProbe(private val core: XrayCore, private val workDir: File) {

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
        /** One throw-away core at a time is plenty: each is a whole Xray process. */
        private val ownCore = Mutex()

        /** Servers whose traffic only a helper process carries: OpenFlux, AmneziaWG, Hysteria v1. */
        fun needsHelper(server: ServerEntity): Boolean =
            server.protocol == ProtocolType.OPENFLUX ||
                server.protocol == ProtocolType.AMNEZIAWG ||
                server.protocol == ProtocolType.HYSTERIA

        /**
         * How [server] can be checked, given which server (if any) the tunnel runs on.
         * A plain WireGuard `.conf` is dialled by the core itself on Windows (WindowsCompat),
         * so it needs no helper here.
         */
        fun routeFor(server: ServerEntity, liveServerId: Long?, coreAvailable: Boolean): Route {
            val adapted = WindowsCompat.adapt(server)
            return when {
                liveServerId != null && liveServerId == server.id -> Route.TUNNEL
                liveServerId != null -> Route.ONLY_WHEN_CONNECTED
                ConfigBuilder.dialProblem(adapted) != null -> Route.NONE
                needsHelper(adapted) -> Route.ONLY_WHEN_CONNECTED
                !coreAvailable -> Route.NONE
                else -> Route.OWN_CORE
            }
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

        private const val START_TIMEOUT_MS = 6_000L

        private val headers = mapOf("User-Agent" to GeminiMarkers.USER_AGENT, "Accept" to GeminiMarkers.ACCEPT,
            "Accept-Language" to GeminiMarkers.ACCEPT_LANGUAGE)

        internal suspend fun fetch(port: Int, url: String = GeminiMarkers.URL,
            timeoutMs: Long = GeminiMarkers.TIMEOUT_MS, guard: () -> Unit = {}): GeminiResult =
            read { socket, active ->
                SocksHttp.get(url, port, headers, timeoutMs, GeminiMarkers.BODY_LIMIT_BYTES, socket) { active(); guard() }
            }

        private suspend fun read(
            get: (AtomicReference<Socket?>, () -> Unit) -> SocksHttp.Response
        ): GeminiResult = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { continuation ->
                val socket = AtomicReference<Socket?>(null)
                continuation.invokeOnCancellation { runCatching { socket.get()?.close() } }
                try {
                    val response = get(socket) { if (!continuation.isActive) throw CancellationException("Cancelled") }
                    val result = GeminiPage.evaluate(response.code, response.finalUrl, response.body)
                    continuation.resume(result.measured())
                } catch (e: CancellationException) {
                    continuation.resumeWithException(e)
                } catch (e: Exception) {
                    continuation.resume(GeminiPage.failed(timeout = SocksHttp.isTimeout(e)).measured())
                }
            }
        }

        private fun GeminiResult.measured() = copy(checkedAt = System.currentTimeMillis(), measuredAtMs = System.nanoTime() / 1_000_000L)
    }

    internal suspend fun request(server: ServerEntity?, snapshot: GeminiAccess, guard: () -> Unit): GeminiResult {
        guard()
        if (server == null) {
            if (!snapshot.canCompare) throw CancellationException("Direct comparison unavailable")
            return read { socket, active -> SocksHttp.compare(headers, socket) { active(); guard() } }
        }
        return check(server, snapshot.serverId, snapshot.checkPort, guard)
    }

    suspend fun check(server: ServerEntity, liveServerId: Long?, tunnelPort: Int?, guard: () -> Unit = {}): GeminiResult {
        guard()
        val result = try {
            when (routeFor(server, liveServerId, core.isPresent)) {
                Route.TUNNEL -> tunnelPort?.takeIf { it in 1..65535 }?.let { fetch(it, guard = guard) }
                    ?: GeminiPage.failed(timeout = false)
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
        return if (result.measuredAtMs == null) result.measured() else result
    }

    private suspend fun throughOwnCore(server: ServerEntity, guard: () -> Unit): GeminiResult = ownCore.withLock {
        guard()
        val adapted = WindowsCompat.adapt(server)
        // Never open a separate, unproxied certificate-discovery connection.
        val probe = ConfigBuilder.buildProbe(adapted)
        val port = runCatching { Ports.pickMany(1).single() }.getOrNull()
            ?: return GeminiPage.failed(timeout = false)
        val file = File(workDir, "gemini-${UUID.randomUUID()}.json")
        var process: Process? = null
        try {
            val started = withContext(Dispatchers.IO) {
                workDir.mkdirs()
                file.writeText(ownCoreConfig(probe, port))
                val log = File(workDir, "gemini.log")
                if (log.length() > 256 * 1024) log.delete()
                guard()
                process = core.start(file, log)
                process != null && Ports.awaitListening(listOf(port), process, START_TIMEOUT_MS)
            }
            guard()
            if (!started) return GeminiPage.failed(timeout = false).measured()
            fetch(port, guard = guard)
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                process?.let { p ->
                    p.destroy()
                    if (!runCatching { p.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)) p.destroyForcibly()
                }
                file.delete()
            }
        }
    }
}
