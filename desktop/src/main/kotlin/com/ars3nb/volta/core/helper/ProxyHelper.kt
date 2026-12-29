package com.ars3nb.volta.core.helper

import com.ars3nb.volta.desktop.core.Ports
import com.ars3nb.volta.desktop.i18n.R
import com.ars3nb.volta.desktop.i18n.Res
import com.ars3nb.volta.desktop.platform.WinApi
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Android app's ProxyHelper on Windows: AmneziaWG (1.x, 2.x, 3.x), Hysteria v1 and
 * Hysteria2 with obfuscation, which the Xray core cannot speak, run in voltaproxy.exe —
 * the same helper/voltaproxy program, built by CI for windows/amd64 and shipped next to
 * xray.exe. It serves a SOCKS5 proxy on [PORT]; the tunnel's proxy outbound points
 * there, so routing, filters and the system proxy work for these servers exactly as for
 * any other.
 *
 * Its stdin stays open while it should run, so it exits with Volta; it is also put in
 * Volta's job object, so Windows ends it if Volta is killed.
 */
object ProxyHelper {

    /** The port Android uses; another one when something on this computer holds it. */
    private const val PREFERRED_PORT = 10860
    private const val START_TIMEOUT_MS = 15_000L

    /** What the helper runs: a kind and its config (.conf text or share link). */
    data class Spec(val kind: String, val config: String) {
        companion object {
            const val AWG = "awg"
            const val HYSTERIA = "hysteria"
            const val HYSTERIA2 = "hysteria2"
        }
    }

    @Volatile
    private var exe: File? = null

    @Volatile
    private var log: File? = null

    /** The helper's port for the next config; [start] picks it before the core starts. */
    @Volatile
    var PORT: Int = PREFERRED_PORT
        private set

    /** False when this build carries no helper (voltaproxy.exe is missing). */
    val available: Boolean get() = exe?.isFile == true

    private class Session(val spec: Spec, val process: Process, val port: Int) {
        @Volatile var ready = false
    }

    @Volatile
    private var session: Session? = null

    val running: Spec? get() = session?.takeIf { it.ready }?.spec

    // Same credentials always take the same slot. Never start a second AWG
    // client for a live session, even while the first one is starting.
    private val probeSlots = Array(8) { Mutex() }
    private val probes = mutableMapOf<Spec, Process>()

    @Volatile
    private var probeEpoch = Any()

    /** [dir] holds voltaproxy.exe; the helper's own log goes to [logFile]. */
    fun init(dir: File, logFile: File?) {
        exe = File(dir, if (WinApi.isWindows) "voltaproxy.exe" else "voltaproxy")
        log = logFile
    }

    fun isRunning(): Boolean = session?.let { it.ready && it.process.isAlive } == true

    /**
     * Starts the helper for [spec] and waits until its proxy listens. Already running for
     * the same server: nothing to do.
     */
    fun start(spec: Spec): Result<Unit> {
        val started = synchronized(this) {
            if (spec == running && isRunning()) return Result.success(Unit)
            stopSession()
            probes.remove(spec)?.stopHelper(graceful = false)
            val binary = exe
            if (binary == null || !binary.isFile) {
                return Result.failure(IllegalStateException(Res.string(R.string.home_helper_not_in_build, label(spec))))
            }
            val port = Ports.pick(PREFERRED_PORT)
            val child = runCatching { launch(binary) }.getOrElse {
                return Result.failure(IllegalStateException(
                    Res.string(R.string.home_helper_launch_failed, label(spec), it.message.orEmpty()), it
                ))
            }
            Session(spec, child, port).also { session = it }
        }
        try {
            val child = started.process
            readLog(child)
            if (session !== started) throw CancellationException("Helper start superseded")
            child.sendLine(JsonObject().apply {
                addProperty("kind", spec.kind)
                addProperty("config", spec.config)
                addProperty("listen", "127.0.0.1:${started.port}")
            })
            val first = firstEvent(child, START_TIMEOUT_MS)
            synchronized(this) {
                if (session !== started) throw CancellationException("Helper start superseded")
                if (first?.str("event") != "ready" || !child.isAlive) {
                    val why = first?.str("message")?.takeIf { it.isNotBlank() }
                        ?: Res.string(if (first == null) R.string.home_helper_no_answer else R.string.home_helper_stopped)
                    return Result.failure(IllegalStateException("${label(spec)}: $why"))
                }
                PORT = started.port
                started.ready = true
                return Result.success(Unit)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Helper start interrupted")
        } catch (e: IOException) {
            if (session !== started) throw CancellationException("Helper start superseded")
            return Result.failure(IllegalStateException(Res.string(R.string.home_helper_stopped), e))
        } finally {
            synchronized(this) {
                if (session === started && !started.ready) stopSession()
            }
        }
    }

    private fun stopSession() {
        val previous = session ?: return
        session = null
        previous.process.stopHelper(graceful = previous.ready)
    }

    @Synchronized
    fun stop() {
        probeEpoch = Any()
        stopSession()
        probes.values.forEach { it.stopHelper(graceful = false) }
        probes.clear()
    }

    /** Queueing and the helper's own startup are part of the probe budget. */
    suspend fun probe(spec: Spec, url: String, timeoutMs: Long): Long {
        val epoch = probeEpoch
        val slot = probeSlots[(spec.hashCode() and Int.MAX_VALUE) % probeSlots.size]
        return withTimeoutOrNull(timeoutMs) {
            slot.withLock {
                withContext(Dispatchers.IO) { probeOnce(spec, url, timeoutMs, epoch) }
            }
        } ?: -1L
    }

    private suspend fun probeOnce(spec: Spec, url: String, timeoutMs: Long, epoch: Any): Long {
        val context = currentCoroutineContext()
        val live: Session?
        val child: Process
        synchronized(this) {
            context.ensureActive()
            if (epoch !== probeEpoch) throw CancellationException("Helper stopped")
            live = session?.takeIf { it.spec == spec && it.process.isAlive }
            if (live != null) {
                if (!live.ready) throw CancellationException("Helper starting")
                child = live.process
            } else {
                val binary = exe
                if (binary == null || !binary.isFile) return -1L
                child = runCatching { launch(binary) }.getOrNull() ?: return -1L
                probes[spec] = child
            }
        }
        if (live != null) {
            val delay = runInterruptible { probeLive(live.port, url, timeoutMs) }
            if (session !== live || !child.isAlive) throw CancellationException("Helper changed")
            return delay
        }
        try {
            val event = try {
                runInterruptible {
                    readLog(child)
                    child.sendLine(JsonObject().apply {
                        addProperty("kind", spec.kind)
                        addProperty("config", spec.config)
                        addProperty("probe", url)
                        addProperty("timeoutMs", timeoutMs)
                    })
                    child.outputStream.close()
                    firstEvent(child, timeoutMs)
                }
            } catch (_: IOException) {
                null
            }
            synchronized(this) {
                if (probes[spec] !== child) throw CancellationException("Probe superseded")
            }
            return if (event?.str("event") == "delay") event.get("ms")?.asLong ?: -1L else -1L
        } finally {
            synchronized(this) {
                if (probes[spec] === child) {
                    probes.remove(spec)
                    child.stopHelper(graceful = false)
                }
            }
        }
    }

    private fun probeLive(port: Int, url: String, timeoutMs: Long): Long {
        val start = System.nanoTime()
        return runCatching {
            val c = URI(url).toURL()
                .openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpURLConnection
            try {
                c.connectTimeout = timeoutMs.toInt()
                c.readTimeout = timeoutMs.toInt()
                c.instanceFollowRedirects = false
                c.useCaches = false
                val code = c.responseCode
                if (code !in 200..299 || (c.url.path == "/generate_204" && code != 204)) return -1L
            } finally {
                c.disconnect()
            }
            ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
        }.getOrDefault(-1L)
    }

    private fun launch(binary: File): Process =
        ProcessBuilder(binary.absolutePath)
            .directory(binary.parentFile)
            .start()
            .also { WinApi.bindToAppLifetime(it.pid()) }

    /**
     * The helper's first event line, or null if none came in [timeoutMs]. Its stdout is
     * read to the end on a thread of its own, so a chatty helper never blocks on a full pipe.
     */
    private fun firstEvent(p: Process, timeoutMs: Long): JsonObject? {
        val lines = java.util.concurrent.LinkedBlockingQueue<String>(1)
        Thread({
            runCatching { p.inputStream.bufferedReader().forEachLine { lines.offer(it) } }
            lines.offer("") // EOF before the first event also wakes a stopped startup.
        }, "voltaproxy-events").apply {
            isDaemon = true
            start()
        }
        val line = lines.poll(timeoutMs, TimeUnit.MILLISECONDS)
        return line?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
    }

    private fun readLog(p: Process) = Thread({
        val target = log
        runCatching {
            p.errorStream.bufferedReader().forEachLine { line ->
                if (target != null) runCatching {
                    if (target.length() > 1_000_000) target.delete()
                    target.appendText(line + "\n")
                }
            }
        }
    }, "voltaproxy-log").apply { isDaemon = true }.start()

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun label(spec: Spec) = when (spec.kind) {
        Spec.AWG -> "AmneziaWG"
        Spec.HYSTERIA -> "Hysteria"
        else -> "Hysteria2"
    }
}
