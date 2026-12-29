package com.ars3nb.volta.core.openflux

import com.ars3nb.volta.core.helper.sendLine
import com.ars3nb.volta.core.helper.stopHelper
import com.ars3nb.volta.desktop.core.Ports
import com.ars3nb.volta.desktop.i18n.R
import com.ars3nb.volta.desktop.i18n.Res
import com.ars3nb.volta.desktop.platform.WinApi
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * The Android app's OpenFluxRunner on Windows: the OpenFlux client as a helper process
 * (openflux.exe, built by CI from the OpenFlux core at openflux/VERSION and
 * openflux/voltaflux for windows/amd64): a SOCKS5 proxy on [PORT] whose traffic leaves
 * through the carriers of an openflux:// link. The tunnel's proxy outbound points at
 * that port, so routing and filters work for an OpenFlux server as for any other.
 *
 * The same protocol as on Android: the request on the first line of stdin, commands on
 * the following ones, events on stdout. Its stdin stays open while it should run, so
 * it exits with Volta, and it is in Volta's job object, so Windows ends it if Volta is
 * killed.
 *
 * A captcha: Android shows the page in its own browser view and hands the cookies back.
 * Windows has no browser view inside Volta, so the page opens in the user's browser
 * ([onCaptcha]); the carrier gets no cookies from there, so «Готово» lets it carry on
 * (it retries, or moves on to the link's next carrier).
 */
object OpenFluxRunner {

    private const val PREFERRED_PORT = 10850
    private const val CONNECT_TIMEOUT_MS = 30_000L
    private const val CAPTCHA_TIMEOUT_MS = 180_000L

    sealed interface Status {
        data object Idle : Status
        data object Starting : Status
        data class Connected(val carrier: String) : Status

        /** A carrier hit a captcha or a login wall: the page must be passed in a browser. */
        data class Captcha(
            val url: String,
            /** The page belongs to the exit: it should be opened through this proxy. */
            val proxy: String,
            val reason: String,
            val carrier: String
        ) : Status

        data class Failed(val message: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Told when a carrier asks for a check; Volta opens the page in the browser. */
    @Volatile
    var onCaptcha: ((Status.Captcha) -> Unit)? = null

    @Volatile
    private var exe: File? = null

    @Volatile
    private var dataDir: File? = null

    @Volatile
    private var log: File? = null

    /** The helper's port for the next config; [start] picks it before the core starts. */
    @Volatile
    var PORT: Int = PREFERRED_PORT
        private set

    /** False when this build carries no OpenFlux helper (openflux.exe is missing). */
    val available: Boolean get() = exe?.isFile == true

    @Volatile
    private var process: Process? = null

    @Volatile
    private var runningLink: String? = null

    // Reserve before dispatch so a queued start cannot undo a later stop. Only
    // the owner may tear down a child, including cancellation on the return hop.
    private val requests = AtomicLong()
    private var owner = 0L

    fun init(dir: File, data: File, logFile: File?) {
        exe = File(dir, if (WinApi.isWindows) "openflux.exe" else "openflux")
        dataDir = data
        log = logFile
    }

    fun isRunning(): Boolean = process?.isAlive == true

    /** Whether the helper runs on [link] right now (only one runs at a time). */
    @Synchronized
    fun runs(link: String): Boolean = link.isNotBlank() && link == runningLink && isRunning()

    @Synchronized
    fun connectedOn(link: String): Boolean = runs(link) && _status.value is Status.Connected

    @Synchronized
    fun waitsForCheck(link: String): Boolean = runs(link) && _status.value is Status.Captcha

    /**
     * Starts the helper for [link] and waits until its carriers reach the exit. A captcha
     * on the way stretches the wait while the user passes it.
     */
    suspend fun start(link: String): Result<Unit> {
        currentCoroutineContext().ensureActive()
        val ticket = requests.incrementAndGet()
        var keep = false
        var reused = false
        try {
            val result = withContext(Dispatchers.IO) {
                synchronized(this@OpenFluxRunner) {
                    ensureActive()
                    checkRequest(ticket)
                    if (connectedOn(link)) {
                        owner = ticket
                        reused = true
                        return@withContext Result.success(Unit)
                    }
                    shutdown()
                    ensureActive()
                    checkRequest(ticket)
                    owner = ticket
                    val launched = launch(link, ticket)
                    if (launched.isFailure) return@withContext launched
                }
                awaitConnection(ticket)
            }
            currentCoroutineContext().ensureActive()
            checkRequest(ticket)
            keep = result.isSuccess
            return result
        } finally {
            if (!keep && !reused) withContext(NonCancellable + Dispatchers.IO) {
                synchronized(this@OpenFluxRunner) { if (owner == ticket) shutdown() }
            }
        }
    }

    private fun checkRequest(ticket: Long) {
        if (requests.get() != ticket) throw CancellationException("OpenFlux start superseded")
    }

    private fun launch(link: String, ticket: Long): Result<Unit> {
        val binary = exe
        if (binary == null || !binary.isFile) {
            return Result.failure(IllegalStateException(Res.string(R.string.servers_openflux_not_in_build)))
        }
        val dir = (dataDir ?: binary.parentFile).apply { mkdirs() }
        val port = Ports.pick(PREFERRED_PORT)
        val started = runCatching {
            ProcessBuilder(binary.absolutePath).directory(dir).start()
                .also { WinApi.bindToAppLifetime(it.pid()) }
        }.getOrElse {
            return Result.failure(
                IllegalStateException(Res.string(R.string.servers_openflux_start_failed, it.message.orEmpty()), it)
            )
        }
        process = started
        runningLink = link
        PORT = port
        _status.value = Status.Starting
        readEvents(started)
        readLog(started)
        checkRequest(ticket)
        try {
            started.sendLine(JsonObject().apply {
                addProperty("link", link)
                addProperty("listen", "127.0.0.1:$port")
                addProperty("dataDir", dir.absolutePath)
                addProperty("debug", 0)
            })
        } catch (e: IOException) {
            return Result.failure(IllegalStateException(Res.string(R.string.servers_openflux_stopped_on_start), e))
        }
        return Result.success(Unit)
    }

    private suspend fun awaitConnection(ticket: Long): Result<Unit> {
        val start = System.nanoTime()
        var limit = CONNECT_TIMEOUT_MS
        while (true) {
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                checkRequest(ticket)
                val state = _status.value
                if (state is Status.Failed) return Result.failure(IllegalStateException(state.message))
                if (!isRunning()) {
                    return Result.failure(IllegalStateException(Res.string(R.string.servers_openflux_stopped_on_start)))
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000
                if (state is Status.Captcha && limit == CONNECT_TIMEOUT_MS) limit = elapsed + CAPTCHA_TIMEOUT_MS
                if (elapsed >= limit) {
                    val id = if (state is Status.Captcha) R.string.servers_openflux_check_failed
                    else R.string.servers_openflux_timeout
                    return Result.failure(IllegalStateException(Res.string(id)))
                }
                if (state is Status.Connected) return Result.success(Unit)
            }
            delay(200)
        }
    }

    /** Stops the helper: closing its stdin lets it shut the proxy down cleanly first. */
    fun stop() {
        val ticket = requests.incrementAndGet()
        synchronized(this) { if (owner < ticket) shutdown() }
    }

    private fun shutdown() {
        val p = process
        process = null
        runningLink = null
        _status.value = Status.Idle
        p?.stopHelper()
    }

    /** For the self-test's pictures: back to nothing running. */
    internal fun reset() = stop()

    /** The Cookie header of a passed captcha page. */
    fun submitCookies(cookies: String) {
        command("cookies", "cookies", cookies)
    }

    /** The user is done with the page (or gave up): the carrier carries on without it. */
    fun cancelCaptcha() {
        command("cancelCaptcha", null, null)
    }

    @Synchronized
    private fun command(name: String, key: String?, value: String?) {
        val child = process ?: return
        if (_status.value !is Status.Captcha || owner != requests.get()) return
        try {
            child.sendLine(JsonObject().apply {
                addProperty("cmd", name)
                if (key != null) addProperty(key, value)
            })
            _status.value = Status.Starting
        } catch (_: IOException) {
            _status.value = Status.Failed(Res.string(R.string.servers_openflux_stopped))
        }
    }

    private fun readEvents(p: Process) = Thread({
        runCatching {
            p.inputStream.bufferedReader().forEachLine { line ->
                val e = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@forEachLine
                synchronized(this@OpenFluxRunner) {
                    if (process === p && _status.value !is Status.Failed) onEvent(e)
                }
            }
        }
        synchronized(this@OpenFluxRunner) {
            if (process === p && _status.value !is Status.Failed) {
                _status.value = Status.Failed(Res.string(R.string.servers_openflux_stopped))
            }
        }
    }, "openflux-events").apply { isDaemon = true }.start()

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
    }, "openflux-log").apply { isDaemon = true }.start()

    internal fun onEvent(e: JsonObject) {
        fun str(key: String) = e.get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        when (str("event")) {
            "connected" -> _status.value = Status.Connected(str("transport"))
            "disconnected" -> if (_status.value !is Status.Captcha) _status.value = Status.Starting
            "captcha" -> {
                val captcha = Status.Captcha(str("url"), str("proxy"), str("reason"), str("transport"))
                _status.value = captcha
                runCatching { onCaptcha?.invoke(captcha) }
            }

            "error" -> _status.value = Status.Failed(describe(str("code"), str("message")))
        }
    }

    /** The helper's own words are Russian already; link problems get plainer ones. */
    private fun describe(code: String, message: String): String =
        problemRes(code)?.let { Res.string(it) }
            ?: Res.string(R.string.servers_openflux_error, message.ifBlank { Res.string(R.string.servers_openflux_connect_failed) })

    /** The plain words for a link problem the helper reports by [code]; null for the rest. */
    internal fun problemRes(code: String): String? = when (code) {
        "not_link", "damaged", "case_changed" -> R.string.servers_openflux_link_damaged
        "unsupported_version" -> R.string.servers_openflux_link_newer
        "unknown_transport", "not_shareable" -> R.string.servers_openflux_unknown_transport
        "session_secret", "short_secret" -> R.string.servers_openflux_short_key
        else -> null
    }
}
