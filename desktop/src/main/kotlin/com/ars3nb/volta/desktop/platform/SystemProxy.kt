package com.ars3nb.volta.desktop.platform

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.ptr.IntByReference
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.CancellationException

/**
 * The Windows proxy setting for the current user, switched to Volta's local HTTP proxy
 * while connected and given back afterwards.
 *
 * Persist the original and the exact settings we own before writing. A crash during
 * a port change can leave either endpoint active. Never infer ownership from a port
 * alone or discard the only backup when a write cannot be verified.
 */
class SystemProxy(
    private val backupFile: File,
    private val api: Api = WindowsApi
) {
    /** What Windows stores; null means "the value was not there". */
    data class Snapshot(
        val proxyEnable: Int? = null,
        val proxyServer: String? = null,
        val proxyOverride: String? = null,
        val autoConfigUrl: String? = null,
        val flags: Int? = null
    ) {
        // A legacy backup could be made when the WinINet query failed.
        internal fun effectiveFlags(): Int = flags ?: (WinApi.PROXY_TYPE_DIRECT or
            (if (proxyEnable == 1) WinApi.PROXY_TYPE_PROXY else 0) or
            (if (!autoConfigUrl.isNullOrBlank()) WinApi.PROXY_TYPE_AUTO_PROXY_URL else 0))

        internal fun valid(): Boolean = (proxyEnable == null || proxyEnable == 0 || proxyEnable == 1) &&
            (flags == null || flags in 0..15) &&
            listOfNotNull(proxyServer, proxyOverride, autoConfigUrl).none { '\u0000' in it }

        internal fun restoredBy(now: Snapshot): Boolean = this == now ||
            (flags == null && copy(flags = effectiveFlags()) == now)
    }

    // Shared with desktop/installer/src/Installer.cs. A non-null replacing marks an
    // unconfirmed write; it is cleared only after all five values have been read back.
    private data class Backup(
        val previous: Snapshot, val applied: String, val bypass: String, val replacing: Snapshot? = null
    ) {
        val expected get() = Snapshot(1, applied, bypass, null, WinApi.PROXY_TYPE_DIRECT or WinApi.PROXY_TYPE_PROXY)
    }

    private data class LegacyBackup(val previous: Snapshot, val applied: String)

    /** The few Windows calls this needs, so the logic can be tested without Windows. */
    interface Api {
        val available: Boolean
        fun read(): Snapshot
        fun write(snapshot: Snapshot): Boolean
    }

    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).serializeNulls().create()

    private inline fun attempt(block: () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** True while Volta's proxy is the one Windows uses. */
    @Synchronized
    fun isApplied(): Boolean = attempt {
        val backup = readBackup() ?: return false
        api.available && backup.replacing == null && api.read() == backup.expected
    }

    /**
     * Points Windows at 127.0.0.1:[httpPort]. Local addresses keep going direct, and so do
     * the user's [bypass] sites (each with everything under it): the per-app split of the
     * Android app has no counterpart here, a list of sites does. A reconnect must
     * still own the old configuration before it can request a different one.
     */
    @Synchronized
    fun apply(httpPort: Int, bypass: List<String> = emptyList()): Boolean = attempt {
        if (httpPort !in 1..65535 || !api.available) return false
        val old = readBackup()
        val before = api.read()
        if (!before.valid() || (old != null && (old.replacing != null || before != old.expected))) return false
        val next = Backup(old?.previous ?: before, "127.0.0.1:$httpPort", overrideFor(bypass))
        if (old == next) return true
        writeBackup(next.copy(replacing = before))
        // The user can change Settings while the file is being flushed.
        if (api.read() != before) {
            if (old == null) Files.delete(backupFile.toPath()) else writeBackup(old)
            return false
        }
        val ok = attempt verify@{
            if (!api.write(next.expected) || api.read() != next.expected) return@verify false
            writeBackup(next)
            true
        }
        if (!ok) restore()
        ok
    }

    /**
     * Puts back what was there before [apply]. If the user (or another program) changed
     * the proxy in the meantime, their setting stays and only the backup goes.
     */
    @Synchronized
    fun restore(): Boolean = attempt {
        val backup = readBackup() ?: return true
        if (!api.available) return false
        val now = api.read()
        if (!now.valid()) return false
        if (!backup.previous.restoredBy(now)) {
            if (now == backup.expected || now == backup.replacing) {
                if (backup.replacing == null) writeBackup(backup.copy(replacing = now))
                if (api.read() != now || !api.write(backup.previous) || !backup.previous.restoredBy(api.read())) return false
            } else if (backup.replacing != null) {
                // Ambiguous partial write. Keep the evidence, never guess which fields changed.
                return false
            }
            // A different snapshot after a *confirmed* write belongs to the user.
        }
        Files.delete(backupFile.toPath())
        true
    }

    /** At start: a backup left behind means Volta ended while connected. */
    @Synchronized
    fun recoverAfterCrash(): Boolean = attempt { backupFile.isFile && restore() }

    // Only absence means a new connection. I/O errors or malformed records must
    // fail the operation rather than turn today's localhost endpoint into a backup.
    private fun readBackup(): Backup? {
        val path = backupFile.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val json = requireNotNull(gson.fromJson(Files.readString(path), JsonObject::class.java))
        val backup = if (json.keySet() == setOf("previous", "applied")) {
            // Original Gson omitted nulls and did not store custom site exceptions.
            val old = gson.fromJson(json, LegacyBackup::class.java)
            require(Gson().toJsonTree(old) == json)
            Backup(old.previous, old.applied, BYPASS)
        } else {
            val record = gson.fromJson(json, Backup::class.java)
            require(gson.toJsonTree(record) == json)
            record
        }
        require(backup.previous.valid())
        require(backup.expected.isVolta())
        backup.replacing?.let { require(it == backup.previous || it.isVolta()) }
        return backup
    }

    private fun Snapshot.isVolta(): Boolean {
        val port = proxyServer?.substringAfterLast(':')?.toIntOrNull() ?: return false
        return valid() && port in 1..65535 && proxyServer == "127.0.0.1:$port" && proxyEnable == 1 && flags == 3 &&
            autoConfigUrl == null && (proxyOverride == BYPASS || proxyOverride?.endsWith(";$BYPASS") == true)
    }

    private fun writeBackup(backup: Backup) {
        val target = backupFile.absoluteFile.toPath()
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, "proxy-", ".tmp")
        try {
            tmp.toFile().outputStream().use {
                it.write(gson.toJson(backup).toByteArray())
                it.fd.sync()
            }
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    companion object {
        /**
         * Windows' bypass list: the local addresses, then each site the user listed as
         * itself and with everything under it (`example.com;*.example.com`).
         */
        fun overrideFor(sites: List<String>): String {
            val extra = sites.mapNotNull(::normalizeSite).distinct()
                .flatMap { if (it.startsWith("*.") || it.contains('*')) listOf(it) else listOf(it, "*.$it") }
            return (extra + BYPASS).joinToString(";")
        }

        /**
         * A site as the user typed it (a link, `www.` included, or a bare name) as Windows
         * wants it in the list; null for what can't be one.
         */
        fun normalizeSite(raw: String): String? {
            var t = raw.trim().lowercase()
            t = t.substringAfter("://")
            t = t.substringBefore('/').substringBefore('?').substringBefore('#')
            t = t.substringAfterLast('@').substringBefore(':')
            t = t.removePrefix("www.").trim('.')
            if (t.isBlank() || t.length > 253) return null
            if (!t.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '*' }) return null
            if (!t.contains('.') && t != "localhost") return null
            return t
        }

        /** Addresses that never go through the proxy: this PC and the local network. */
        const val BYPASS = "localhost;127.*;10.*;172.16.*;172.17.*;172.18.*;172.19.*;172.20.*;172.21.*;" +
            "172.22.*;172.23.*;172.24.*;172.25.*;172.26.*;172.27.*;172.28.*;172.29.*;172.30.*;" +
            "172.31.*;192.168.*;169.254.*;<local>"
    }
}

/** The real thing: HKCU Internet Settings plus WinINet's per-connection options. */
object WindowsApi : SystemProxy.Api {
    private const val KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"
    private val root = WinApi.Root.CURRENT_USER

    override val available: Boolean get() = WinApi.isWindows

    // The general WinApi getters intentionally conflate absence and access errors.
    // A restore must distinguish them and must not convert REG_EXPAND_SZ to REG_SZ.
    private fun present(name: String, kind: Int): Boolean {
        val type = IntByReference()
        val noExpand = 0x10000000 // RRF_NOEXPAND
        val rc = Advapi32.INSTANCE.RegGetValue(WinReg.HKEY_CURRENT_USER, KEY, name,
            Advapi32.RRF_RT_ANY or noExpand, type, null as Pointer?, null)
        if (rc == WinError.ERROR_FILE_NOT_FOUND) return false
        check(rc == WinError.ERROR_SUCCESS && type.value == kind)
        return true
    }

    private fun string(name: String): String? = if (present(name, WinNT.REG_SZ))
        Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, KEY, name) else null

    override fun read(): SystemProxy.Snapshot = SystemProxy.Snapshot(
        proxyEnable = if (present("ProxyEnable", WinNT.REG_DWORD))
            Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, KEY, "ProxyEnable") else null,
        proxyServer = string("ProxyServer"),
        proxyOverride = string("ProxyOverride"),
        autoConfigUrl = string("AutoConfigURL"),
        flags = checkNotNull(WinApi.queryPerConnectionFlags())
    )

    override fun write(snapshot: SystemProxy.Snapshot): Boolean {
        // WinINet first: it keeps the binary DefaultConnectionSettings in step, which is
        // what the Settings page and browsers read.
        val perConnection = WinApi.setPerConnection(
            flags = snapshot.effectiveFlags(),
            server = snapshot.proxyServer,
            bypass = snapshot.proxyOverride,
            autoConfigUrl = snapshot.autoConfigUrl
        )
        if (!perConnection) return false
        // Then the plain values, exactly as they were (absent ones removed).
        var ok = if (snapshot.proxyEnable == null) WinApi.regDelete(root, KEY, "ProxyEnable")
            else WinApi.regSetInt(root, KEY, "ProxyEnable", snapshot.proxyEnable)
        ok = setOrDelete("ProxyServer", snapshot.proxyServer) && ok
        ok = setOrDelete("ProxyOverride", snapshot.proxyOverride) && ok
        ok = setOrDelete("AutoConfigURL", snapshot.autoConfigUrl) && ok
        return WinApi.notifyProxyChanged() && ok
    }

    private fun setOrDelete(name: String, value: String?): Boolean =
        if (value == null) WinApi.regDelete(root, KEY, name) else WinApi.regSetString(root, KEY, name, value)
}
