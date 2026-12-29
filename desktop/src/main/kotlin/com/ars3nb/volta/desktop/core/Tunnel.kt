package com.ars3nb.volta.desktop.core

import com.ars3nb.volta.desktop.AppPaths
import com.ars3nb.volta.desktop.platform.SystemProxy
import com.ars3nb.volta.desktop.platform.WindowsTun
import com.ars3nb.volta.desktop.platform.WinApi
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** The local ports of a running tunnel. */
data class LocalPorts(val socks: Int, val http: Int, val exitCheck: Int, val metrics: Int)

/**
 * The running connection: one Xray process with Volta's config, and the Windows proxy
 * pointing at it. Only one at a time; [start] replaces whatever ran before.
 */
class Tunnel(
    private val core: XrayCore,
    private val paths: AppPaths,
    val systemProxy: SystemProxy
) {
    class StartException(message: String) : Exception(message)

    @Volatile private var ownsTun = false
    @Volatile var cleanupFailed = false
        private set

    val tunActive: Boolean get() = ownsTun && isRunning && !cleanupFailed

    private fun tunReady(): Boolean = try {
        WindowsTun.verifyReady()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }

    private fun released(): Boolean = !ownsTun || runCatching { WindowsTun.verifyStopped() }.getOrDefault(false)

    @Volatile
    private var process: Process? = null

    @Volatile
    var ports: LocalPorts? = null
        private set

    /** Set just before Volta stops the core itself, so its exit isn't taken for a crash. */
    @Volatile
    private var stopping = false

    val isRunning: Boolean get() = process?.isAlive == true

    /** Free local ports for a new tunnel, the preferred ones when nobody else holds them. */
    private fun choosePorts(preferredSocks: Int, preferredHttp: Int): LocalPorts {
        val socks = Ports.pick(preferredSocks)
        val http = Ports.pick(preferredHttp, avoid = setOf(socks))
        val (exit, metrics) = Ports.pickMany(2, avoid = setOf(socks, http))
        return LocalPorts(socks, http, exit, metrics)
    }

    /**
     * Stops whatever ran before (so its ports are free again), builds the config for the
     * new ports, starts the core and waits for it. Throws [StartException] with the
     * core's own last words when it doesn't come up.
     */
    @Synchronized
    fun start(
        preferredSocks: Int,
        preferredHttp: Int,
        buildConfig: (LocalPorts) -> String,
        onExit: (Int) -> Unit,
        ensureCurrent: () -> Unit = {},
        tunProcesses: List<String>? = null
    ): LocalPorts {
        ensureCurrent()
        if (tunProcesses != null && (paths.proxyBackup.exists() || systemProxy.isApplied()))
            throw StartException("TUN: system proxy")
        if (!stop(restoreProxy = false)) throw StartException("TUN: cleanup")
        val ports = choosePorts(preferredSocks, preferredHttp)
        if (!core.isPresent) throw StartException("xray.exe")
        ensureCurrent()
        val p: Process
        try {
            val config = prepareConfig(buildConfig(ports), tunProcesses) { json, apps ->
                val resources = AppPaths.resourcesDir()
                if (core.exe.canonicalFile != AppPaths.xrayExe(resources).canonicalFile) throw StartException("TUN: xray.exe")
                WindowsTun.prepare(resources, json, apps).also { ownsTun = true }
            }
            ensureCurrent()
            paths.runDir.mkdirs()
            val file = File(paths.runDir, "config.json")
            file.writeText(config)
            if (paths.coreLog.length() > 2L * 1024 * 1024) paths.coreLog.delete()
            runCatching { paths.logDir.mkdirs(); paths.coreLog.appendText("\n---- ${java.time.LocalDateTime.now()}\n") }
            ensureCurrent()
            stopping = false
            p = core.launch(file, paths.coreLog)
            process = p
            val bound = WinApi.bindToAppLifetime(p.pid())
            if (ownsTun) {
                if (!bound) throw StartException("TUN: Windows job")
                paths.corePid.writeText(p.pid().toString())
            } else runCatching { paths.corePid.writeText(p.pid().toString()) }
            if (!Ports.awaitListening(listOf(ports.socks, ports.http, ports.exitCheck), p, 8_000)) {
                val why = if (p.isAlive) "timeout" else "exit ${p.exitValue()}"
                throw StartException(if (ownsTun) "TUN: $why" else paths.coreLog.tailLines(3).ifBlank { why })
            }
            ensureCurrent()
            if (ownsTun && !tunReady()) throw StartException("TUN: adapter or routes unavailable")
            ensureCurrent()
            if (!p.isAlive) throw StartException("exit ${p.exitValue()}")
        } catch (e: Exception) {
            stop(restoreProxy = false)
            if (e is CancellationException || e is StartException) throw e
            throw StartException(if (tunProcesses != null) "TUN: ${e.javaClass.simpleName}" else e.message.orEmpty())
        }
        this.ports = ports
        p.onExit().thenAccept { gone ->
            synchronized(this) {
                if (process !== gone) return@synchronized
                process = null
                this.ports = null
                if (!stopping) {
                    // Nobody may be left pointing at a dead port.
                    if (ownsTun) {
                        cleanupFailed = !released()
                        ownsTun = cleanupFailed
                    } else systemProxy.restore()
                    if (!cleanupFailed) runCatching { paths.corePid.delete() }
                    onExit(runCatching { gone.exitValue() }.getOrDefault(-1))
                }
            }
        }
        return ports
    }

    /**
     * Another node under the running tunnel: the old core goes, the new one comes up on
     * the same local ports (the old one has just let go of them), so Windows' proxy
     * setting keeps pointing at the right place and programs only see a short pause.
     * When a port was taken meanwhile, a free one is used and [LocalPorts.http] differs
     * from the old one: the caller then points Windows at the new port. Throws
     * [StartException] like [start]; nothing runs then, and the caller decides.
     */
    fun swap(
        buildConfig: (LocalPorts) -> String,
        onExit: (Int) -> Unit,
        fallbackSocks: Int,
        fallbackHttp: Int,
        ensureCurrent: () -> Unit = {},
        tunProcesses: List<String>? = null
    ): LocalPorts {
        val old = ports
        if (old != null && ownsTun != (tunProcesses != null)) throw StartException("TUN: mode changed")
        return start(old?.socks ?: fallbackSocks, old?.http ?: fallbackHttp, buildConfig, onExit, ensureCurrent, tunProcesses)
    }

    /** Points Windows at the tunnel. */
    @Synchronized
    fun applySystemProxy(bypass: List<String> = emptyList()): Boolean {
        if (ownsTun || cleanupFailed) return false
        val p = ports ?: return false
        return systemProxy.apply(p.http, bypass)
    }

    @Synchronized
    fun stop(restoreProxy: Boolean = true): Boolean {
        stopping = true
        if (restoreProxy && !ownsTun) systemProxy.restore()
        val p = process
        ports = null
        if (p != null) {
            runCatching { p.destroy() }
            if (!runCatching { p.waitFor(3, TimeUnit.SECONDS) }.getOrDefault(false)) {
                runCatching { p.destroyForcibly().waitFor(3, TimeUnit.SECONDS) }
            }
        }
        cleanupFailed = p?.isAlive == true || !released()
        if (cleanupFailed) return false
        process = null
        ownsTun = false
        runCatching { paths.corePid.delete() }
        return true
    }

    /**
     * A round trip through the exit-check port, which always leaves through the server:
     * true when the tunnel carries traffic.
     */
    fun check(timeoutMs: Int = 8_000): Boolean {
        val p = ports ?: return false
        return CHECK_URLS.any { url -> ports === p && answers(p.exitCheck, url, timeoutMs) } &&
            (!ownsTun || tunReady()) && ports === p && isRunning
    }

    /**
     * The check right after a switch, short since the user is watching it: both hosts at
     * once, the first answer wins, so a working node is confirmed in about a second and
     * one slow host doesn't double the wait.
     */
    suspend fun checkQuick(timeoutMs: Int = 3_500): Boolean {
        val p = ports ?: return false
        val race = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val verdict = CompletableDeferred<Boolean>()
        val runners = CHECK_URLS.map { url ->
            race.launch { if (answers(p.exitCheck, url, timeoutMs)) verdict.complete(true) }
        }
        race.launch {
            runners.joinAll()
            verdict.complete(false)
        }
        return try {
            verdict.await() && (!ownsTun || tunReady()) && ports === p && isRunning
        } finally {
            // The calls still waiting are left to their own timeouts, not waited for.
            race.cancel()
        }
    }

    private fun answers(port: Int, url: String, timeoutMs: Int): Boolean = runCatching {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        val c = URI(url).toURL().openConnection(proxy) as HttpURLConnection
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("Connection", "close")
            validResponse(c.responseCode)
        } finally {
            c.disconnect()
        }
    }.getOrDefault(false)

    /** A core left running by a Volta that was killed: found by its pid file and ended. */
    fun killLeftover() {
        val pid = runCatching { paths.corePid.readText().trim().toLong() }.getOrNull() ?: return
        ProcessHandle.of(pid).ifPresent { h ->
            val cmd = h.info().command().orElse("")
            if (cmd.endsWith("xray.exe", ignoreCase = true) || cmd.endsWith("/xray")) h.destroyForcibly()
        }
        runCatching { paths.corePid.delete() }
    }

    companion object {
        /** Null is proxy mode; an empty exclusion list still requires a working TUN. */
        internal fun prepareConfig(json: String, processes: List<String>?, prepare: (String, List<String>) -> String): String {
            if (processes == null) return json
            return try {
                prepare(json, processes).also { require(it.isNotBlank() && it != json) { "Missing TUN inbound" } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw StartException("TUN: ${e.message.orEmpty()}")
            } catch (_: LinkageError) {
                throw StartException("TUN: Windows API")
            }
        }

        internal fun validResponse(code: Int) = code == 204

        val CHECK_URLS = listOf(
            "https://www.gstatic.com/generate_204",
            "https://cp.cloudflare.com/generate_204"
        )
    }
}
