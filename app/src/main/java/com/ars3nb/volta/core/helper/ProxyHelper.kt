package com.ars3nb.volta.core.helper

import android.content.Context
import android.util.Log
import com.ars3nb.volta.BuildConfig
import com.ars3nb.volta.R
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Protocols the Xray core cannot speak — AmneziaWG (1.x, 2.x, 3.x) and Hysteria v1, plus
 * Hysteria2 with obfuscation — run in a helper process (libvoltaproxy.so, built in CI
 * from helper/voltaproxy on amneziawg-go and sing-quic). It serves a SOCKS5 proxy on
 * [PORT]; the tunnel's proxy outbound points there, so routing, DNS and split
 * tunnelling work for these servers exactly as for any other.
 *
 * Its own process for the same reasons as OpenFlux: a second Go runtime next to
 * Xray's would fight it over signals, and sing-quic is GPL. It runs under Volta's uid,
 * so it is outside the VPN; its stdin stays open while it should run, so it exits
 * with the app.
 */
object ProxyHelper {

    const val PORT = 10860
    private const val BINARY = "libvoltaproxy.so"
    private const val TAG = "VoltaProxy"
    private const val START_TIMEOUT_MS = 15_000L

    /** What the helper runs: a kind and its config (.conf text or share link). */
    data class Spec(val kind: String, val config: String) {
        companion object {
            const val AWG = "awg"
            const val HYSTERIA = "hysteria"
            const val HYSTERIA2 = "hysteria2"
        }
    }

    /** False when this build carries no helper; set once at app start. */
    @Volatile
    var available: Boolean = true
        private set

    private class Session(val spec: Spec, val process: Process) {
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

    private var nativeDir: String = ""

    fun init(context: Context) {
        // Never null on a phone; it is under Robolectric (the screen tests).
        nativeDir = context.applicationInfo.nativeLibraryDir.orEmpty()
        available = binary().canExecute()
    }

    fun isRunning(): Boolean = session?.let { it.ready && it.process.isAlive } == true

    /**
     * Starts the helper for [spec] and waits until its proxy listens. Already running
     * for the same server: nothing to do. [context] gives the error texts their language.
     */
    fun start(context: Context, spec: Spec): Result<Unit> {
        val started = synchronized(this) {
            if (spec == running && isRunning()) return Result.success(Unit)
            stopSession()
            probes.remove(spec)?.stopHelper(graceful = false)
            val exe = binary()
            if (!exe.canExecute()) {
                return Result.failure(IllegalStateException(context.getString(R.string.home_helper_not_in_build, label(spec))))
            }
            val child = runCatching { launch(exe) }.getOrElse {
                return Result.failure(IllegalStateException(
                    context.getString(R.string.home_helper_launch_failed, label(spec), it.message.orEmpty()), it
                ))
            }
            Session(spec, child).also { session = it }
        }
        try {
            val child = started.process
            readLog(child)
            if (session !== started) throw CancellationException("Helper start superseded")
            child.sendLine(JsonObject().apply {
                addProperty("kind", spec.kind)
                addProperty("config", spec.config)
                addProperty("listen", "127.0.0.1:$PORT")
            })
            val first = firstEvent(child, START_TIMEOUT_MS)
            synchronized(this) {
                if (session !== started) throw CancellationException("Helper start superseded")
                if (first?.str("event") != "ready" || !child.isAlive) {
                    val why = first?.str("message")?.takeIf { it.isNotBlank() } ?: context.getString(
                        if (first == null) R.string.home_helper_no_answer else R.string.home_helper_stopped
                    )
                    return Result.failure(IllegalStateException("${label(spec)}: $why"))
                }
                started.ready = true
                return Result.success(Unit)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Helper start interrupted")
        } catch (e: IOException) {
            if (session !== started) throw CancellationException("Helper start superseded")
            return Result.failure(IllegalStateException(context.getString(R.string.home_helper_stopped), e))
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
                val exe = binary()
                if (!exe.canExecute()) return -1L
                child = runCatching { launch(exe) }.getOrNull() ?: return -1L
                probes[spec] = child
            }
        }
        if (live != null) {
            val delay = probeLive(url, timeoutMs)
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

    private suspend fun probeLive(url: String, timeoutMs: Long): Long {
        val request = runCatching { Request.Builder().url(url).build() }.getOrNull() ?: return -1L
        val client = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", PORT)))
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
        val start = System.nanoTime()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(-1L)

                override fun onResponse(call: Call, response: Response) {
                    val ok = response.use {
                        it.isSuccessful && (request.url.encodedPath != "/generate_204" || it.code == 204)
                    }
                    continuation.resume(if (ok) ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1) else -1L)
                }
            })
        }
    }

    private fun launch(exe: File): Process =
        ProcessBuilder(exe.absolutePath)
            .apply { if (BuildConfig.DEBUG) environment()["VOLTA_DEBUG"] = "1" }
            .start()

    /** The helper's first event line, or null if none came in [timeoutMs]. */
    private fun firstEvent(p: Process, timeoutMs: Long): JsonObject? {
        var line: String? = null
        val reader = Thread({
            line = runCatching { p.inputStream.bufferedReader().readLine() }.getOrNull()
        }, "voltaproxy-events").apply {
            isDaemon = true
            start()
        }
        reader.join(timeoutMs)
        return line?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
    }

    private fun readLog(p: Process) = Thread({
        runCatching { p.errorStream.bufferedReader().forEachLine { Log.d(TAG, it) } }
    }, "voltaproxy-log").apply { isDaemon = true }.start()

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun label(spec: Spec) = when (spec.kind) {
        Spec.AWG -> "AmneziaWG"
        Spec.HYSTERIA -> "Hysteria"
        else -> "Hysteria2"
    }

    private fun binary() = File(nativeDir, BINARY)
}
