package com.ars3nb.volta.core.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.ars3nb.volta.BuildConfig
import com.ars3nb.volta.MainActivity
import com.ars3nb.volta.R
import com.ars3nb.volta.core.vpn.VoltaVpnService
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.data.prefs.AppPreferences
import com.ars3nb.volta.data.repository.VoltaRepository
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** One APK of a build, as the build's update.json lists it. */
data class UpdateApk(val abi: String, val name: String, val size: Long, val sha256: String)

/** A build on GitHub and the APK of it that fits this phone. */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val xray: String,
    val apk: UpdateApk,
    /** A plain download link of the release asset: public, no key, no API. */
    val url: String
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAt: Long) : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val progress: Float) : UpdateState

    /** Downloaded and checked; Android's installer has it or Volta may not install yet. */
    data class Ready(val info: UpdateInfo, val needsPermission: Boolean = false) : UpdateState
    /** [message]: what went wrong, said to the user. */
    data class Failed(@param:StringRes val message: Int, val info: UpdateInfo? = null) : UpdateState
}

/**
 * Updates from the repository's GitHub Releases. A release (made by CI from a `v…` tag)
 * carries an update.json naming its build number and the APK for each CPU type. The app
 * reads that file from the latest release through GitHub's plain download link —
 * `releases/latest/download/update.json`, which always points at the newest published
 * release and never at a pre-release or a branch — so no key, no API and no rate limit.
 * When the release is newer than the app, the APK for this phone is downloaded, its
 * SHA-256 checked and handed to Android's installer. Every build is signed with the same
 * key, so it installs over.
 *
 * Builds for Google Play have no updater at all ([BuildConfig.OTA] is false): there the
 * store updates the app, and an app may not update itself around it.
 */
class AppUpdater(private val context: Context, private val scope: CoroutineScope) {

    private val prefs = AppPreferences(context)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /**
     * «Проверка обновлений»: on, Volta looks on launch and in the background and sends a
     * notification; off, it never looks by itself, but the «Проверить» button still works.
     * The old «Обновления из приложения» switch (1.1.30 only) counts as off here too.
     */
    val autoCheck = combine(prefs.updateAutoCheck, prefs.otaEnabled) { auto, legacy -> auto && legacy }

    /** False in the Google Play build: the store does the updating. */
    val enabled: Boolean get() = BuildConfig.OTA

    private var download: Job? = null
    private var operation = 0L

    private val direct = OkHttpClient.Builder()
        // Short, so a blocked GitHub falls through to the tunnel quickly.
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()

    /** Through the running tunnel, for networks that let only a whitelist through. */
    private val tunnel: OkHttpClient by lazy {
        direct.newBuilder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", VoltaRepository.LOCAL_HTTP_PORT)))
            .build()
    }

    /** «Бета-версии»: also the test build of the main branch, whichever is newer. */
    val beta = prefs.updateBeta

    suspend fun setBeta(enabled: Boolean) {
        prefs.setUpdateBeta(enabled)
        // Forget what was found on the other channel and look again.
        check(changeChannel = true)
    }

    suspend fun setAutoCheck(enabled: Boolean) {
        prefs.setUpdateAutoCheck(enabled)
        if (enabled) {
            prefs.setOtaEnabled(true)
            check()
        } else {
            // Nothing announced while checks are off.
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    /** On opening the app: once per process, then at most every half hour. */
    suspend fun checkOnLaunch() {
        if (!enabled || !autoCheck.first()) return
        val recent = System.currentTimeMillis() - prefs.updateLastCheck.first() < LAUNCH_EVERY_MS
        if (_state.value is UpdateState.Idle || !recent) check()
    }

    /** From the hourly worker: every few hours, and a notification once per new build. */
    suspend fun checkInBackground() {
        if (!enabled || !autoCheck.first()) return
        if (System.currentTimeMillis() - prefs.updateLastCheck.first() < BACKGROUND_EVERY_MS) return
        val info = when (val found = check()) {
            is UpdateState.Available -> found.info
            is UpdateState.Ready -> found.info
            else -> return
        }
        if (info.versionCode > prefs.updateNotified.first()) {
            notifyAvailable(info)
            prefs.setUpdateNotified(info.versionCode)
        }
    }

    suspend fun check(): UpdateState = check(changeChannel = false)

    private suspend fun check(changeChannel: Boolean, retry: Boolean = false): UpdateState {
        if (!enabled) return UpdateState.Idle
        val caller = currentCoroutineContext()
        val current: UpdateState
        val id = synchronized(this) {
            caller.ensureActive()
            current = if (changeChannel || retry) UpdateState.Idle else _state.value
            if (current is UpdateState.Checking || current is UpdateState.Downloading) return current
            if (!changeChannel && !retry && download?.isActive == true) return current
            if (changeChannel) download?.cancel()
            _state.value = UpdateState.Checking
            if (!retry) ++operation
            operation
        }
        val now = System.currentTimeMillis()
        val next = try {
            withContext(Dispatchers.IO) {
                val found = findNewest()
                when {
                    // Nothing published yet: nothing to update to, and nothing wrong.
                    found == null -> UpdateState.UpToDate(now)

                    found.versionCode <= BuildConfig.VERSION_CODE -> UpdateState.UpToDate(now)

                    verified(found) -> UpdateState.Ready(found)
                    else -> UpdateState.Available(found)
                }
            }.also {
                if (synchronized(this) { operation == id }) prefs.setUpdateLastCheck(now)
            }
        } catch (e: CancellationException) {
            // The screen that asked went away mid-check. Left at Checking, every later
            // check would think one is still running and never look again.
            synchronized(this) { if (operation == id) _state.value = current }
            throw e
        } catch (e: Exception) {
            // Not only network errors: a malformed answer must not leave it at Checking.
            UpdateState.Failed(R.string.settings_update_error_check)
        }
        return synchronized(this) {
            if (operation != id) return UpdateState.Idle
            _state.value = if (retry && next is UpdateState.Available) UpdateState.Downloading(next.info, 0f) else next
            next
        }
    }

    /** The button: download what was found (or install what already is) and install it. */
    @Synchronized
    fun downloadAndInstall() {
        if (!enabled) return
        val info = when (val s = _state.value) {
            is UpdateState.Available -> s.info
            is UpdateState.Ready -> s.info
            is UpdateState.Failed -> s.info
            else -> null
        } ?: return
        if (download?.isActive == true || info.versionCode <= BuildConfig.VERSION_CODE) return
        val id = ++operation
        _state.value = UpdateState.Downloading(info, 0f)
        download = scope.launch { fetchAndInstall(info, retry = true) }.also { job ->
            job.invokeOnCompletion { error ->
                if (error is CancellationException) synchronized(this) {
                    if (operation == id && _state.value is UpdateState.Downloading) _state.value = UpdateState.Available(info)
                }
            }
        }
    }

    /** True once: the VPN was on when the installer was opened, so turn it back on. */
    suspend fun takeReconnectFlag(): Boolean =
        prefs.reconnectAfterUpdate.first().also { if (it) prefs.setReconnectAfterUpdate(false) }

    private suspend fun fetchAndInstall(info: UpdateInfo, retry: Boolean) {
        val result = withContext(Dispatchers.IO) {
            runCatching { if (!verified(info)) fetchApk(info) }
        }
        currentCoroutineContext().ensureActive()
        val error = result.exceptionOrNull()
        when {
            error == null -> install(info)
            error is CancellationException -> throw error
            // A newer build replaced this one on GitHub meanwhile: take that one.
            error is GoneException && retry -> {
                val next = check(changeChannel = false, retry = true)
                if (next is UpdateState.Available) fetchAndInstall(next.info, retry = false)
                else if (next is UpdateState.Ready) fetchAndInstall(next.info, retry = false)
            }

            else -> {
                val caller = currentCoroutineContext()
                synchronized(this) {
                    caller.ensureActive()
                    _state.value = UpdateState.Failed(
                        if (error is ChecksumException) R.string.settings_update_error_corrupt
                        else R.string.settings_update_error_download, info
                    )
                }
            }
        }
    }

    /** Hands the APK to Android's installer, first asking for the right to install. */
    private suspend fun install(info: UpdateInfo) {
        if (info.url == betaUrl(BuildConfig.UPDATE_REPO, info.apk.name) && !beta.first()) {
            _state.value = UpdateState.Idle
            return
        }
        currentCoroutineContext().ensureActive()
        if (!context.packageManager.canRequestPackageInstalls()) {
            _state.value = UpdateState.Ready(info, needsPermission = true)
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apkFile(info))
            prefs.setReconnectAfterUpdate(VoltaVpnService.state.value == VpnConnectionState.CONNECTED)
            currentCoroutineContext().ensureActive()
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            _state.value = UpdateState.Ready(info)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                try {
                    prefs.setReconnectAfterUpdate(false)
                } catch (failure: IOException) {
                    e.addSuppressed(failure)
                }
            }
            throw e
        } catch (_: Exception) {
            _state.value = UpdateState.Failed(R.string.settings_update_error_installer, info)
            prefs.setReconnectAfterUpdate(false)
        }
    }

    /**
     * The latest published release, or null when there is none yet. With «Бета-версии»
     * on, also the main branch's rolling test build, and whichever is newer wins. Every
     * build is signed with the same key and numbered by one counter, so either installs
     * over the other.
     */
    private suspend fun findNewest(): UpdateInfo? {
        val repo = BuildConfig.UPDATE_REPO
        val stable = fetchText(latestUrl(repo, "update.json"))?.let { text ->
            parseManifest(text)?.takeIf { it.tag != BETA_TAG } ?: throw IOException("invalid release manifest")
        }
        val beta = if (prefs.updateBeta.first()) {
            // A missing or broken test build must not hide a good release.
            try {
                fetchText(betaUrl(repo, "update.json"))?.let { parseManifest(it) }
            } catch (e: IOException) {
                if (stable == null) throw e
                null
            }
        } else {
            null
        }
        return selectUpdate(repo, stable, beta, Build.SUPPORTED_ABIS.toList(), BuildConfig.DEBUG)
    }

    /** The body, or null when GitHub says there's nothing there (or not for us). */
    private fun fetchText(url: String): String? = route { client ->
        client.newCall(request(url)).execute().use { response ->
            when {
                response.code == 200 -> {
                    val body = response.body ?: throw IOException("empty manifest")
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    val input = body.byteStream()
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (bytes.size() + n > 256 * 1024) throw IOException("manifest too large")
                        bytes.write(buffer, 0, n)
                    }
                    bytes.toString("UTF-8")
                }
                response.code in NOT_THERE -> null
                else -> throw IOException("HTTP ${response.code}")
            }
        }
    }

    private suspend fun fetchApk(info: UpdateInfo) {
        val target = apkFile(info)
        val job = currentCoroutineContext()
        route { client ->
            job.ensureActive()
            client.newCall(request(info.url))
                .execute().use { response ->
                    if (response.code in NOT_THERE) throw GoneException()
                    if (response.code != 200) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("empty body")
                    saveApk(target, info.apk, body.byteStream(), body.contentLength(), { trusted(it, info) }) { progress ->
                        synchronized(this) {
                            job.ensureActive()
                            _state.value = UpdateState.Downloading(info, progress)
                        }
                    }
                }
        }
    }

    /**
     * Always directly first (Volta is outside its own tunnel), then — only if that failed
     * and the VPN is on — once more through the tunnel, for networks where GitHub is
     * blocked or only a whitelist gets through.
     */
    private fun <T> route(call: (OkHttpClient) -> T): T {
        return try {
            call(direct)
        } catch (e: IOException) {
            if (e is ChecksumException || VoltaVpnService.state.value != VpnConnectionState.CONNECTED) throw e
            call(tunnel)
        }
    }

    private fun request(url: String): Request =
        Request.Builder().url(url).header("User-Agent", "Volta/${BuildConfig.VERSION_NAME}").build()

    private fun updateDir() = File(context.cacheDir, "update")
    private fun apkFile(info: UpdateInfo) = File(updateDir(), info.apk.name)

    private fun verified(info: UpdateInfo): Boolean {
        val file = apkFile(info)
        if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() != info.apk.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest()).equals(info.apk.sha256, ignoreCase = true) && trusted(file, info)
    }

    @Suppress("DEPRECATION")
    private fun trusted(file: File, info: UpdateInfo): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (archive.packageName != context.packageName || info.versionCode <= BuildConfig.VERSION_CODE) return false
        if (Build.VERSION.SDK_INT >= 28) {
            if (archive.longVersionCode != info.versionCode.toLong() || archive.longVersionCode <= installed.longVersionCode) return false
            val signer = archive.signingInfo ?: return false
            return acceptsSigners(
                installed.signingInfo?.apkContentsSigners?.toSet().orEmpty(),
                signer.apkContentsSigners?.toSet().orEmpty(), signer.signingCertificateHistory?.toSet().orEmpty()
            )
        }
        return archive.versionCode == info.versionCode && archive.versionCode > installed.versionCode &&
            acceptsSigners(installed.signatures?.toSet().orEmpty(), archive.signatures?.toSet().orEmpty(), emptySet())
    }

    private fun notifyAvailable(info: UpdateInfo) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.settings_update_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = context.getString(R.string.settings_update_channel_desc) }
        )
        val open = PendingIntent.getActivity(
            context, 20,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_update)
            .setContentTitle(context.getString(R.string.settings_update_notify_title))
            .setContentText(context.getString(R.string.settings_update_notify_text, info.versionName))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // Without the notification permission on Android 13+ this just isn't shown.
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    /** The build on GitHub was replaced by a newer one: its file is gone. */
    private class GoneException : Exception()

    private class ChecksumException : IOException("checksum mismatch")

    data class Manifest(
        val versionCode: Int,
        val versionName: String,
        val xray: String,
        val apks: List<UpdateApk>,
        /** The release's tag, so the APK is fetched from this very release. */
        val tag: String = ""
    )

    companion object {
        private const val CHANNEL_ID = "volta_updates"
        private const val NOTIFICATION_ID = 7102
        private val LAUNCH_EVERY_MS = TimeUnit.MINUTES.toMillis(30)
        private val BACKGROUND_EVERY_MS = TimeUnit.HOURS.toMillis(6)

        /** No release published yet (404), or the repository went private (401/403). */
        private val NOT_THERE = setOf(401, 403, 404)

        /** The rolling pre-release CI keeps for the main branch (android.yml: apk-<branch>). */
        internal const val BETA_TAG = "apk-main"
        private val RELEASE_TAG = Regex("v[A-Za-z0-9._+-]+")
        private val APK_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._+-]*\\.apk", RegexOption.IGNORE_CASE)
        private val SHA256 = Regex("[0-9a-fA-F]{64}")

        internal fun <T> acceptsSigners(installed: Set<T>, candidate: Set<T>, history: Set<T>): Boolean =
            installed.isNotEmpty() && (installed == candidate ||
                (installed.size == 1 && candidate.size == 1 && history.containsAll(installed) && history.containsAll(candidate)))

        internal fun selectUpdate(
            repo: String, stable: Manifest?, beta: Manifest?, abis: List<String>, debug: Boolean
        ): UpdateInfo? {
            val test = beta?.takeIf { it.tag.isEmpty() || it.tag == BETA_TAG }?.copy(tag = BETA_TAG)
            return listOfNotNull(stable?.takeUnless { it.tag == BETA_TAG }, test).mapNotNull { m ->
                val apk = pickApk(m.apks, abis, debug) ?: return@mapNotNull null
                UpdateInfo(m.versionCode, m.versionName, m.xray, apk, assetUrl(repo, m.tag, apk.name))
            }.maxByOrNull { it.versionCode }
        }

        internal fun saveApk(
            target: File, apk: UpdateApk, input: InputStream, contentLength: Long,
            trusted: (File) -> Boolean, progress: (Float) -> Unit
        ) {
            if (contentLength >= 0 && contentLength != apk.size) throw ChecksumException()
            val dir = target.absoluteFile.parentFile ?: throw IOException("no download directory")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create download directory")
            if (dir.usableSpace in 1L until apk.size) throw IOException("not enough space")
            // PackageManager needs the APK suffix even before the file is published.
            val part = File.createTempFile("volta-", ".part.apk", dir)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var read = 0L
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n > apk.size - read) throw ChecksumException()
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        read += n
                        progress(read.toFloat() / apk.size)
                    }
                    if (read != apk.size || !hex(digest.digest()).equals(apk.sha256, true)) throw ChecksumException()
                    output.fd.sync()
                }
                if (!trusted(part)) throw ChecksumException()
                progress(1f)
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                part.delete()
            }
        }

        /** A file of the main branch's test build. */
        internal fun betaUrl(repo: String, file: String): String =
            "https://github.com/$repo/releases/download/$BETA_TAG/$file"

        /** GitHub's link to a file of the newest published (non-pre-)release. */
        internal fun latestUrl(repo: String, file: String): String =
            "https://github.com/$repo/releases/latest/download/$file"

        /**
         * The APK's own link in its release. Pinned to the tag when the manifest names
         * one, so a release published mid-download can't swap the file under the checksum.
         */
        internal fun assetUrl(repo: String, tag: String, file: String): String =
            if (tag.isBlank()) latestUrl(repo, file)
            else "https://github.com/$repo/releases/download/$tag/$file"

        internal fun parseManifest(json: String): Manifest? = runCatching {
            val root = JsonParser.parseString(json).asJsonObject
            val tag = root.get("tag")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            if (tag.isNotEmpty() && tag != BETA_TAG && !RELEASE_TAG.matches(tag)) return null
            Manifest(
                versionCode = root.get("versionCode").asString.toIntOrNull()?.takeIf { it > 0 } ?: return null,
                versionName = root.get("versionName")?.asString.orEmpty(),
                xray = root.get("xray")?.takeIf { !it.isJsonNull }?.asString.orEmpty(),
                tag = tag,
                apks = root.getAsJsonArray("apks").map { item ->
                    val o = item.asJsonObject
                    UpdateApk(
                        abi = o.get("abi").asString,
                        name = o.get("name").asString,
                        size = o.get("size")?.asString?.toLongOrNull() ?: 0L,
                        sha256 = o.get("sha256")?.asString.orEmpty()
                    )
                }
            )
        }.getOrNull()

        /**
         * The APK for this phone: its own CPU type, the debug flavour for a debug build
         * where there is one, the universal APK as the last resort. An APK without a
         * checksum is never taken, since nothing could tell a broken download from it.
         */
        internal fun pickApk(apks: List<UpdateApk>, abis: List<String>, debug: Boolean): UpdateApk? {
            val usable = apks.filter { SHA256.matches(it.sha256) && APK_NAME.matches(it.name) && it.size > 0 }
            for (abi in abis) {
                if (debug) usable.firstOrNull { it.abi == "$abi-debug" }?.let { return it }
                usable.firstOrNull { it.abi == abi }?.let { return it }
            }
            return usable.firstOrNull { it.abi == "universal" }
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
