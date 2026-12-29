package com.ars3nb.volta.desktop.update

import com.ars3nb.volta.desktop.i18n.R
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The installer of a Windows build, as the build's windows-update.json lists it.
 * [silentArgs]: how to run it unattended as an update (Volta's own installer: `--silent
 * --update --launch`, it closes Volta, keeps %APPDATA%\Volta and starts the new one);
 * empty for an installer that only knows its own window.
 */
data class UpdateAsset(val name: String, val size: Long, val sha256: String, val silentArgs: List<String> = emptyList())

/** A build on GitHub and its installer. */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val xray: String,
    val asset: UpdateAsset,
    /** A plain download link of the release asset: public, no key, no API. */
    val url: String
)

/** The same states as the Android updater (core/update/AppUpdater.kt). */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAt: Long) : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val progress: Float) : UpdateState

    /** Downloaded and checked; the installer is starting (or could not be started). */
    data class Ready(val info: UpdateInfo, val needsPermission: Boolean = false) : UpdateState

    /** [message]: what went wrong, a text key (R.string). */
    data class Failed(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/**
 * Updates from the repository's GitHub Releases, the way the Android app updates itself.
 * Every Windows build (windows.yml) puts a windows-update.json next to its installer:
 * the build number (100 + the run number, as the APKs count), the version, and the
 * installer's name, size and SHA-256. Volta reads it from the newest published release
 * through GitHub's plain download link (`releases/latest/download/…`), and with
 * «Бета-версии» also from the main branch's rolling pre-release `apk-main`; whichever is
 * newer wins. A newer build's installer is downloaded, its SHA-256 checked, started, and
 * Volta quits so the installer can replace it. Requests go directly first and, only if
 * that fails while the VPN is on, once more through Volta's own proxy.
 *
 * [currentCode] is this build's number (0 for a build made by hand, which then takes any
 * published build). [tunnelPort] gives the running tunnel's HTTP port, or null.
 */
class AppUpdater(
    private val scope: CoroutineScope,
    private val downloadDir: File,
    private val repo: String = DEFAULT_REPO,
    /** Where releases are served; a local server in the self-test. */
    private val site: String = SITE,
    private val currentCode: Int = currentVersionCode(),
    private val userAgent: String = "Volta/Windows",
    private val tunnelPort: () -> Int? = { null },
    private val beta: () -> Boolean = { false },
    /** Starts the installer (with these arguments) and quits Volta; false when it could not be started. */
    private val launchInstaller: (File, List<String>) -> Boolean = { _, _ -> false }
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var download: Job? = null
    private var operation = 0L

    @Volatile
    var lastCheck: Long = 0
        private set

    /** For the self-test's pictures: show [s] as if it had been found. */
    internal fun pretend(s: UpdateState) {
        _state.value = s
    }

    /** On start-up and then now and then: at most every [every] ms. */
    suspend fun checkIfDue(every: Long = LAUNCH_EVERY_MS): UpdateState {
        val recent = System.currentTimeMillis() - lastCheck < every
        if (_state.value is UpdateState.Idle || !recent) return check()
        return _state.value
    }

    /** Forget what was found (the channel changed) and look again. */
    suspend fun recheck(): UpdateState = check(changeChannel = true)

    suspend fun check(): UpdateState = check(changeChannel = false)

    private suspend fun check(changeChannel: Boolean, retry: Boolean = false): UpdateState {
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
                    found == null || found.versionCode <= currentCode -> UpdateState.UpToDate(now)
                    verified(found) -> UpdateState.Ready(found)
                    else -> UpdateState.Available(found)
                }
            }
        } catch (e: CancellationException) {
            synchronized(this) { if (id == operation) _state.value = current }
            throw e
        } catch (e: Exception) {
            // Not only network errors: a malformed answer must not leave it at Checking.
            UpdateState.Failed(R.string.settings_update_error_check)
        }
        return synchronized(this) {
            if (operation != id) return UpdateState.Idle
            if (next !is UpdateState.Failed) lastCheck = now
            _state.value = if (retry && next is UpdateState.Available) UpdateState.Downloading(next.info, 0f) else next
            next
        }
    }

    /** The button: download what was found (or start what already is) and install it. */
    @Synchronized
    fun downloadAndInstall() {
        val info = when (val s = _state.value) {
            is UpdateState.Available -> s.info
            is UpdateState.Ready -> s.info
            is UpdateState.Failed -> s.info
            else -> null
        } ?: return
        if (download?.isActive == true || info.versionCode <= currentCode) return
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

    private suspend fun fetchAndInstall(info: UpdateInfo, retry: Boolean) {
        val result = withContext(Dispatchers.IO) { runCatching { if (!verified(info)) fetch(info) } }
        currentCoroutineContext().ensureActive()
        val error = result.exceptionOrNull()
        when {
            error == null -> install(info)
            error is CancellationException -> throw error
            // A newer build replaced this one on GitHub meanwhile: take that one.
            error is GoneException && retry -> {
                when (val next = check(changeChannel = false, retry = true)) {
                    is UpdateState.Available -> fetchAndInstall(next.info, retry = false)
                    is UpdateState.Ready -> fetchAndInstall(next.info, retry = false)
                    else -> Unit
                }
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

    private suspend fun install(info: UpdateInfo) {
        currentCoroutineContext().ensureActive()
        if (info.url == betaUrl(repo, info.asset.name, site) && !beta()) {
            _state.value = UpdateState.Idle
            return
        }
        _state.value = UpdateState.Ready(info)
        val ok = try {
            launchInstaller(file(info), info.asset.silentArgs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!ok) _state.value = UpdateState.Failed(R.string.settings_update_error_installer, info)
    }

    private fun findNewest(): UpdateInfo? {
        val stable = fetchText(latestUrl(repo, MANIFEST, site))?.let {
            parseManifest(it)?.takeIf { m -> m.tag != BETA_TAG && m.installer != null }
                ?: throw IOException("invalid release manifest")
        }
        val test = if (beta()) {
            // A missing or broken test build must not hide a good release.
            try {
                fetchText(betaUrl(repo, MANIFEST, site))?.let(::parseManifest)
                    ?.takeIf { it.installer != null && (it.tag.isEmpty() || it.tag == BETA_TAG) }?.copy(tag = BETA_TAG)
            } catch (e: IOException) {
                if (stable == null) throw e
                null
            }
        } else null
        val manifest = listOfNotNull(stable, test).maxByOrNull { it.versionCode } ?: return null
        val asset = manifest.installer ?: return null
        return UpdateInfo(
            versionCode = manifest.versionCode,
            versionName = manifest.versionName,
            xray = manifest.xray,
            asset = asset,
            url = assetUrl(repo, manifest.tag, asset.name, site)
        )
    }

    private fun fetchText(url: String): String? = route { proxy ->
        val c = open(url, proxy)
        try {
            when (val code = c.responseCode) {
                200 -> c.inputStream.use {
                    val bytes = it.readNBytes(MAX_MANIFEST_SIZE + 1)
                    if (bytes.size > MAX_MANIFEST_SIZE || (c.contentLengthLong >= 0 && c.contentLengthLong != bytes.size.toLong())) {
                        throw IOException("invalid manifest size")
                    }
                    bytes.toString(Charsets.UTF_8)
                }
                in NOT_THERE -> null
                else -> throw IOException("HTTP $code")
            }
        } finally {
            c.disconnect()
        }
    }

    private suspend fun fetch(info: UpdateInfo) {
        val target = file(info)
        val context = currentCoroutineContext()
        route { proxy ->
            context.ensureActive()
            val c = open(info.url, proxy)
            try {
                val code = c.responseCode
                if (code in NOT_THERE) throw GoneException()
                if (code != 200) throw IOException("HTTP $code")
                c.inputStream.use { input ->
                    saveInstaller(target, info.asset, input, c.contentLengthLong) { progress ->
                        synchronized(this) {
                            context.ensureActive()
                            _state.value = UpdateState.Downloading(info, progress)
                        }
                    }
                }
            } finally {
                c.disconnect()
            }
        }
    }

    /** Directly first, then (only if that failed and the VPN is on) through Volta's proxy. */
    private fun <T> route(call: (Proxy) -> T): T = try {
        call(Proxy.NO_PROXY)
    } catch (e: IOException) {
        if (e is GoneException || e is ChecksumException) throw e
        val port = tunnelPort() ?: throw e
        call(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
    }

    private fun open(url: String, proxy: Proxy): HttpURLConnection =
        (URI(url).toURL().openConnection(proxy) as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent)
        }

    private fun file(info: UpdateInfo) = File(downloadDir, info.asset.name)

    private fun verified(info: UpdateInfo): Boolean {
        val f = file(info)
        if (!f.isFile || Files.isSymbolicLink(f.toPath()) || f.length() != info.asset.size) return false
        return sha256(f).equals(info.asset.sha256, ignoreCase = true)
    }

    private class GoneException : IOException("gone")
    private class ChecksumException : IOException("checksum mismatch")

    data class Manifest(
        val versionCode: Int,
        val versionName: String,
        val xray: String,
        val tag: String,
        val installer: UpdateAsset?
    )

    companion object {
        const val DEFAULT_REPO = "colossalblend/volta"
        const val MANIFEST = "windows-update.json"
        private const val MAX_MANIFEST_SIZE = 256 * 1024
        private val RELEASE_TAG = Regex("v[A-Za-z0-9._+-]+")
        private val SETUP_NAME = Regex("[a-z0-9][a-z0-9._+-]*\\.exe", RegexOption.IGNORE_CASE)
        private val DEVICE_NAME = Regex("(?:con|prn|aux|nul|com[0-9]|lpt[0-9])", RegexOption.IGNORE_CASE)
        private val SHA256 = Regex("[0-9a-fA-F]{64}")
        private val UPDATE_ARGS = listOf("--silent", "--update", "--launch")

        /** The rolling pre-release CI keeps for the main branch (as on Android). */
        const val BETA_TAG = "apk-main"

        val LAUNCH_EVERY_MS: Long = TimeUnit.MINUTES.toMillis(30)
        val BACKGROUND_EVERY_MS: Long = TimeUnit.HOURS.toMillis(6)

        private val NOT_THERE = setOf(401, 403, 404)

        /** The build number the packaged app was made with (-Dvolta.versionCode). */
        fun currentVersionCode(): Int = System.getProperty("volta.versionCode")?.toIntOrNull() ?: 0

        const val SITE = "https://github.com"

        fun betaUrl(repo: String, file: String, site: String = SITE) = "$site/$repo/releases/download/$BETA_TAG/$file"
        fun latestUrl(repo: String, file: String, site: String = SITE) = "$site/$repo/releases/latest/download/$file"

        /** Pinned to the tag when the manifest names one, so the file can't change mid-download. */
        fun assetUrl(repo: String, tag: String, file: String, site: String = SITE) =
            if (tag.isBlank()) latestUrl(repo, file, site) else "$site/$repo/releases/download/$tag/$file"

        /**
         * windows-update.json: `versionCode`, `versionName`, `tag`, `xray`, and the
         * installer as `installer: {name, size, sha256, silent}` (`silent`: the arguments
         * for an unattended update, absent for an older build's installer). An installer without a proper
         * checksum is never taken: nothing could tell a broken download from it.
         */
        fun parseManifest(json: String): Manifest? = runCatching {
            val root = JsonParser.parseString(json).asJsonObject
            fun JsonObject.str(k: String) = get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val tag = root.get("tag")?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            if (tag.isNotEmpty() && tag != BETA_TAG && !RELEASE_TAG.matches(tag)) return null
            val code = root.str("versionCode").toIntOrNull()?.takeIf { it > 0 } ?: return null
            val installer = root.get("installer")?.takeIf { it.isJsonObject }?.asJsonObject?.let { o ->
                val silent = o.get("silent")?.takeUnless { it.isJsonNull }?.asJsonArray?.map { it.asString }.orEmpty()
                if (silent.isNotEmpty() && silent != UPDATE_ARGS) return@let null
                val name = o.str("name")
                if (!SETUP_NAME.matches(name) || DEVICE_NAME.matches(name.substringBefore('.'))) return@let null
                if (name.contains("-windows-", true) && !name.endsWith("-windows-x64-setup.exe", true)) return@let null
                if (!SHA256.matches(o.str("sha256"))) return@let null
                val size = o.str("size").toLongOrNull()?.takeIf { it > 0 } ?: return@let null
                UpdateAsset(name, size, o.str("sha256"), silent)
            }
            Manifest(
                versionCode = code,
                versionName = root.str("versionName"),
                xray = root.str("xray"),
                tag = tag,
                installer = installer
            )
        }.getOrNull()

        internal fun saveInstaller(
            target: File, asset: UpdateAsset, input: InputStream, contentLength: Long, progress: (Float) -> Unit
        ) {
            if (contentLength >= 0 && contentLength != asset.size) throw ChecksumException()
            val dir = target.absoluteFile.parentFile ?: throw IOException("no download directory")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create download directory")
            if (dir.usableSpace in 1L until asset.size) throw IOException("not enough space")
            val part = File.createTempFile("volta-", ".part", dir)
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var read = 0L
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n > asset.size - read) throw ChecksumException()
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        read += n
                        progress(read.toFloat() / asset.size)
                    }
                    if (read != asset.size || !hex(digest.digest()).equals(asset.sha256, true)) throw ChecksumException()
                    output.fd.sync()
                }
                progress(1f)
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                part.delete()
            }
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return hex(digest.digest())
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
