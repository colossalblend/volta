package com.ars3nb.volta.desktop.update

import com.ars3nb.volta.desktop.i18n.R
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * The whole update path against a release site on this machine, laid out as GitHub's:
 * `latest/download/windows-update.json`, the `apk-main` pre-release with a newer test
 * build, and the installers. Used by the unit tests and by the packaged app's self-test,
 * so what ships is known to find, download, check and start an update, and to refuse a
 * damaged download.
 */
object UpdateDrill {

    /** A short report; throws when anything is off. */
    fun run(work: File): String {
        val repo = "volta/test"
        val good = ByteArray(300_000) { (it * 31 % 251).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(good).joinToString("") { "%02x".format(it) }
        fun manifest(code: Int, tag: String, name: String, hash: String, size: Int = good.size) =
            """{"versionCode":$code,"versionName":"1.1.$code","tag":"$tag","xray":"v0",""" +
                """"installer":{"name":"$name","size":$size,"sha256":"$hash"}}"""
        val files = mapOf(
            "/$repo/releases/latest/download/windows-update.json" to manifest(500, "v1.1.500", "stable-setup.exe", sha).toByteArray(),
            "/$repo/releases/download/apk-main/windows-update.json" to manifest(501, "apk-main", "beta-setup.exe", sha).toByteArray(),
            "/$repo/releases/download/apk-main/beta-setup.exe" to good,
            "/$repo/releases/download/v1.1.500/stable-setup.exe" to good,
            "/bad/releases/latest/download/windows-update.json" to manifest(600, "v9", "bad-setup.exe", "0".repeat(64)).toByteArray(),
            "/bad/releases/download/v9/bad-setup.exe" to good,
            "/short/releases/latest/download/windows-update.json" to manifest(601, "v9", "bad-setup.exe", sha, good.size + 1).toByteArray(),
            "/short/releases/download/v9/bad-setup.exe" to good,
            "/long/releases/latest/download/windows-update.json" to manifest(602, "v9", "bad-setup.exe", sha, good.size - 1).toByteArray(),
            "/long/releases/download/v9/bad-setup.exe" to good,
            "/broken/releases/latest/download/windows-update.json" to manifest(603, "v9", "bad-setup.exe", sha).toByteArray(),
            "/broken/releases/download/v9/bad-setup.exe" to good.copyOf(100),
            "/wrong/releases/latest/download/windows-update.json" to manifest(604, "apk-main", "bad-setup.exe", sha).toByteArray(),
            "/fallback/releases/latest/download/windows-update.json" to manifest(500, "v1", "stable.exe", sha).toByteArray(),
            "/fallback/releases/download/apk-main/windows-update.json" to manifest(700, "apk-main", "../bad.exe", sha).toByteArray()
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = files[ex.requestURI.path]
            if (body == null) {
                ex.sendResponseHeaders(404, -1)
            } else {
                // Chunked responses exercise the stream limit without a Content-Length hint.
                ex.sendResponseHeaders(200, if (ex.requestURI.path.endsWith("bad-setup.exe")) 0 else body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            ex.close()
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val site = "http://127.0.0.1:${server.address.port}"
            val started = AtomicReference<File?>()
            var beta = false
            val update = File(work, "update").apply { mkdirs() }
            val old = File(update, "beta-setup.exe").apply { writeText("previous") }
            val updater = AppUpdater(
                scope = scope,
                downloadDir = update,
                repo = repo,
                site = site,
                currentCode = 400,
                beta = { beta },
                launchInstaller = { f, _ -> started.set(f); true }
            )
            // Stable only: the published release.
            val stable = runBlocking { updater.check() }
            require(stable is UpdateState.Available && stable.info.versionCode == 500) { "stable: $stable" }
            // «Бета-версии»: the newer test build of main wins.
            beta = true
            val found = runBlocking { updater.recheck() }
            require(found is UpdateState.Available && found.info.versionCode == 501) { "beta: $found" }
            updater.downloadAndInstall()
            require(waitFor { started.get() != null || updater.state.value is UpdateState.Failed }) { "no install: ${updater.state.value}" }
            val file = started.get() ?: error("download failed: ${updater.state.value}")
            require(file == old && AppUpdater.sha256(file) == sha && updater.state.value is UpdateState.Ready) { "${updater.state.value}" }

            // Already this build: nothing to do.
            val same = AppUpdater(scope, File(work, "same"), repo, site, currentCode = 501, beta = { true })
            require(runBlocking { same.check() } is UpdateState.UpToDate) { "up to date expected" }

            val older = AppUpdater(scope, update, repo, site, currentCode = 502)
            require(runBlocking { older.check() } is UpdateState.UpToDate)
            val wrong = AppUpdater(scope, update, "wrong", site, currentCode = 1)
            require(runBlocking { wrong.check() } is UpdateState.Failed)
            val fallback = AppUpdater(scope, update, "fallback", site, currentCode = 1, beta = { true })
            require((runBlocking { fallback.check() } as UpdateState.Available).info.versionCode == 500)

            // A corrupt or incomplete replacement must not cost us the previous file.
            for (scenario in listOf("bad", "short", "long", "broken")) {
                val dir = File(work, scenario).apply { mkdirs() }
                val previous = File(dir, "bad-setup.exe").apply { writeText("previous") }
                val bad = AppUpdater(scope, dir, scenario, site, currentCode = 1, launchInstaller = { f, _ -> started.set(f); true })
                require(runBlocking { bad.check() } is UpdateState.Available) { "$scenario: ${bad.state.value}" }
                bad.downloadAndInstall()
                require(waitFor { bad.state.value is UpdateState.Failed }) { "$scenario: ${bad.state.value}" }
                require(started.get() == file && (bad.state.value as UpdateState.Failed).message == R.string.settings_update_error_corrupt)
                require(dir.listFiles()?.singleOrNull() == previous && previous.readText() == "previous")
            }
            return "found 500, beta 501, ${good.size} B checked and started, damaged and incomplete files refused"
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    private fun waitFor(timeoutMs: Long = 15_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }
}
