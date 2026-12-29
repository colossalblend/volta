package com.ars3nb.volta.core.openflux

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import com.ars3nb.volta.BuildConfig
import com.ars3nb.volta.R
import com.ars3nb.volta.core.helper.sendLine
import com.ars3nb.volta.core.helper.stopHelper
import com.ars3nb.volta.ui.openflux.OpenFluxCaptchaActivity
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
 * The OpenFlux client, run as a helper process (libopenflux.so, built in CI from the
 * OpenFlux core and openflux/voltaflux): a SOCKS5 proxy on [PORT] whose traffic leaves
 * through the carriers of an openflux:// link — Yandex Docs, Mail.ru, a direct line to
 * the exit. The tunnel's proxy outbound points at that port, so routing, DNS and
 * split tunnelling work for an OpenFlux server exactly as for any other.
 *
 * Its own process rather than a library: the OpenFlux core is a Go runtime of its own,
 * which next to Xray's in one process would fight it over signal handlers, and it is
 * GPL-licensed, so it stays a separate program that Volta talks to over a socket. It
 * runs under Volta's uid, so it is outside the VPN like the rest of the app. Its stdin
 * stays open while it should run: if Volta dies, the helper notices and exits.
 */
object OpenFluxRunner {

    const val PORT = 10850
    private const val BINARY = "libopenflux.so"
    private const val TAG = "OpenFlux"
    private const val CHANNEL_ID = "volta_openflux"
    private const val NOTIFICATION_ID = 7103
    private const val CONNECT_TIMEOUT_MS = 30_000L
    private const val CAPTCHA_TIMEOUT_MS = 180_000L

    sealed interface Status {
        data object Idle : Status
        data object Starting : Status
        data class Connected(val carrier: String) : Status

        /** A carrier hit a captcha or a login wall: the page must be passed in a browser. */
        data class Captcha(
            val url: String,
            /** Open the page through this proxy: the check belongs to the exit. */
            val proxy: String,
            val reason: String,
            val carrier: String
        ) : Status

        data class Failed(val message: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** False when this build carries no OpenFlux helper; set once at app start. */
    @Volatile
    var available: Boolean = true
        private set

    @Volatile
    private var process: Process? = null

    @Volatile
    private var runningLink: String? = null

    @Volatile
    private var appContext: Context? = null

    // Reserve before dispatch so a queued start cannot undo a later stop. Only
    // the owner may tear down a child, including cancellation on the return hop.
    private val requests = AtomicLong()
    private var owner = 0L

    fun init(context: Context) {
        appContext = context.applicationContext
        available = binary(context).canExecute()
    }

    fun isRunning(): Boolean = process?.isAlive == true

    /**
     * Whether the helper runs on [link] right now. Only one runs at a time (one port,
     * and an exit serves one client): a page through [PORT] then goes through that very
     * exit, which is how a running OpenFlux server is measured.
     */
    @Synchronized
    fun runs(link: String): Boolean = link.isNotBlank() && link == runningLink && isRunning()

    /** The helper runs on [link] and its carriers reach the exit: [start] has nothing to do. */
    @Synchronized
    fun connectedOn(link: String): Boolean = runs(link) && _status.value is Status.Connected

    /** The helper runs on [link] and waits for a check to be passed in the browser. */
    @Synchronized
    fun waitsForCheck(link: String): Boolean = runs(link) && _status.value is Status.Captcha

    /**
     * Starts the helper for [link] and waits until its carriers reach the exit. A captcha
     * on the way stretches the wait while the user passes it. Already running for the
     * same link and connected: nothing to do.
     */
    suspend fun start(context: Context, link: String): Result<Unit> {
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
                    val launched = launch(context, link, ticket)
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

    private fun launch(context: Context, link: String, ticket: Long): Result<Unit> {
        appContext = context.applicationContext
        val exe = binary(context)
        if (!exe.canExecute()) {
            return Result.failure(
                IllegalStateException(context.getString(R.string.servers_openflux_not_in_build))
            )
        }
        val dataDir = File(context.filesDir, "openflux").apply { mkdirs() }
        val started = runCatching {
            ProcessBuilder(exe.absolutePath)
                .directory(dataDir)
                .apply { environment()["TMPDIR"] = context.cacheDir.absolutePath }
                .start()
        }.getOrElse {
            return Result.failure(
                IllegalStateException(context.getString(R.string.servers_openflux_start_failed, it.message.orEmpty()), it)
            )
        }
        process = started
        runningLink = link
        _status.value = Status.Starting
        readEvents(started)
        readLog(started)
        checkRequest(ticket)
        try {
            started.sendLine(JsonObject().apply {
                addProperty("link", link)
                addProperty("listen", "127.0.0.1:$PORT")
                addProperty("dataDir", dataDir.absolutePath)
                addProperty("debug", if (BuildConfig.DEBUG) 2 else 0)
            })
        } catch (e: IOException) {
            return Result.failure(IllegalStateException(text(R.string.servers_openflux_stopped_on_start), e))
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
                    return Result.failure(IllegalStateException(text(R.string.servers_openflux_stopped_on_start)))
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000
                if (state is Status.Captcha && limit == CONNECT_TIMEOUT_MS) limit = elapsed + CAPTCHA_TIMEOUT_MS
                if (elapsed >= limit) {
                    val id = if (state is Status.Captcha) R.string.servers_openflux_check_failed
                    else R.string.servers_openflux_timeout
                    return Result.failure(IllegalStateException(text(id)))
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
        if (p != null) clearCaptchaNotice()
        _status.value = Status.Idle
        p?.stopHelper()
    }

    /** The Cookie header of the passed captcha page. Still refused, it is asked again. */
    fun submitCookies(cookies: String) {
        command("cookies", "cookies", cookies)
    }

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
            _status.value = Status.Failed(text(R.string.servers_openflux_stopped))
        }
        clearCaptchaNotice()
    }

    private fun readEvents(p: Process) = Thread({
        runCatching {
            p.inputStream.bufferedReader().forEachLine { line ->
                val e = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
                    ?: return@forEachLine
                synchronized(this@OpenFluxRunner) {
                    if (process === p && _status.value !is Status.Failed) onEvent(e)
                }
            }
        }
        // The helper is gone. When nobody stopped it, that is a failure (its own error
        // event, if it sent one, says more).
        synchronized(this@OpenFluxRunner) {
            if (process === p && _status.value !is Status.Failed) {
                _status.value = Status.Failed(text(R.string.servers_openflux_stopped))
            }
        }
    }, "openflux-events").apply { isDaemon = true }.start()

    private fun readLog(p: Process) = Thread({
        runCatching {
            p.errorStream.bufferedReader().forEachLine { Log.d(TAG, it) }
        }
    }, "openflux-log").apply { isDaemon = true }.start()

    private fun onEvent(e: JsonObject) {
        fun str(key: String) = e.get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        when (str("event")) {
            "connected" -> {
                clearCaptchaNotice()
                _status.value = Status.Connected(str("transport"))
            }

            "disconnected" -> if (_status.value !is Status.Captcha) _status.value = Status.Starting
            "captcha" -> {
                val captcha = Status.Captcha(str("url"), str("proxy"), str("reason"), str("transport"))
                _status.value = captcha
                showCaptchaNotice(captcha)
            }

            "captchaFailed" -> Log.w(TAG, "captcha answer refused: ${str("message")}")
            "error" -> _status.value = Status.Failed(describe(str("code"), str("message")))
        }
    }

    /** The helper's own words are Russian already; link problems get plainer ones. */
    private fun describe(code: String, message: String): String =
        problemRes(code)?.let { text(it) }
            ?: text(R.string.servers_openflux_error, message.ifBlank { text(R.string.servers_openflux_connect_failed) })

    /** The plain words for a link problem the helper reports by [code]; null for the rest. */
    @StringRes
    internal fun problemRes(code: String): Int? = when (code) {
        "not_link", "damaged", "case_changed" -> R.string.servers_openflux_link_damaged
        "unsupported_version" -> R.string.servers_openflux_link_newer
        "unknown_transport", "not_shareable" -> R.string.servers_openflux_unknown_transport
        "session_secret", "short_secret" -> R.string.servers_openflux_short_key
        else -> null
    }

    /**
     * Words in the app's language. [appContext] is set before the helper starts, so it is
     * there for everything the helper reports; without it, only the resource's number.
     */
    private fun text(@StringRes id: Int, vararg args: Any): String =
        appContext?.getString(id, *args) ?: "#$id ${args.joinToString()}".trim()

    private fun binary(context: Context) = File(context.applicationInfo.nativeLibraryDir, BINARY)

    private fun showCaptchaNotice(captcha: Status.Captcha) {
        val context = appContext ?: return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "OpenFlux", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = context.getString(R.string.servers_openflux_channel_description) }
        )
        val open = PendingIntent.getActivity(
            context, 30,
            Intent(context, OpenFluxCaptchaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentTitle(context.getString(R.string.servers_openflux_captcha_title))
            .setContentText(
                context.getString(
                    R.string.servers_openflux_captcha_text,
                    OpenFluxLink.carrierName(context, captcha.carrier.substringBefore('-'))
                )
            )
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun clearCaptchaNotice() {
        val context = appContext ?: return
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }
}
