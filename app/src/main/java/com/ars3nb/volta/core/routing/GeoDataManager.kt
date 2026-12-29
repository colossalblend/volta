package com.ars3nb.volta.core.routing

import com.ars3nb.volta.data.model.RoutingProfileEntity
import com.ars3nb.volta.data.model.RoutingRuleDto
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Happ-style routing geodata, kept separately for every subscription.
 *
 * A Happ routing profile may name its own `Geoipurl` / `Geositeurl`. Those files are
 * downloaded next to the core's assets as a versioned pair. Legacy names remain readable. The
 * subscription's rules are rewritten from `geoip:ru` to `ext:geoip_s<ID>.dat:ru`. Xray
 * resolves `ext:` names inside its asset directory, so two subscriptions can ship
 * different lists under the same tag without ever seeing each other's files, and the
 * bundled geoip.dat / geosite.dat stay untouched for everything else.
 *
 * Refresh contract (the same as Happ): files are fetched again when the provider bumps
 * `LastUpdated`, when a URL changes, when a file is missing, or after [MAX_AGE_MS].
 */
class GeoDataManager(private val assetDir: File) {

    data class Files(val geoip: File, val geosite: File) {
        val geoipName: String get() = geoip.name
        val geositeName: String get() = geosite.name
    }

    private val pending = mutableMapOf<Long, String>()
    private fun index(id: Long) = File(assetDir, "geo_s$id.current")
    private fun versions(id: Long) = index(id).takeIf { it.isFile }?.readLines().orEmpty()
    private fun files(id: Long, version: String) = Files(
        geoip = File(assetDir, "geoip_s$id$version.dat"),
        geosite = File(assetDir, "geosite_s$id$version.dat")
    )

    private fun version(row: String?) = row.orEmpty().substringBefore('|').also {
        require(it.isEmpty() || it.matches(Regex("_[a-f0-9-]{36}")))
    }

    @Synchronized fun filesFor(subscriptionId: Long) = files(subscriptionId, version(versions(subscriptionId).firstOrNull()))

    /** Names of the files that are actually present for this subscription, or null. */
    @Synchronized fun installed(subscriptionId: Long): GeoNames? {
        val files = filesFor(subscriptionId)
        val ip = files.geoip.takeIf { it.isFile && it.length() > 0 }?.name
        val site = files.geosite.takeIf { it.isFile && it.length() > 0 }?.name
        return if (ip == null && site == null) null else GeoNames(ip, site)
    }

    /** True when [profile]'s geodata should be downloaded (again). */
    @Synchronized fun isStale(subscriptionId: Long, profile: RoutingProfileEntity, previous: RoutingProfileEntity?): Boolean {
        if (profile.geoipUrl.isBlank() && profile.geositeUrl.isBlank()) return false
        val active = installed(subscriptionId) ?: return true
        if ((active.geoip != null) != profile.geoipUrl.isNotBlank()) return true
        if ((active.geosite != null) != profile.geositeUrl.isNotBlank()) return true
        val row = versions(subscriptionId).firstOrNull()
        if (row != null && row.substringAfterLast('|') != fingerprint(profile)) return true
        if (previous == null) return true
        if (previous.geoipUrl != profile.geoipUrl || previous.geositeUrl != profile.geositeUrl) return true
        if (previous.geoVersion != profile.geoVersion) return true
        return System.currentTimeMillis() - previous.geoUpdatedAt !in 0..MAX_AGE_MS
    }

    fun download(subscriptionId: Long, profile: RoutingProfileEntity, client: OkHttpClient = http,
                 isCurrent: () -> Boolean = { true }): Boolean = install(subscriptionId, profile, isCurrent) { url, target ->
        val request = Request.Builder().url(url).header("User-Agent", "Volta/1.0 (Android)").get().build()
        client.newBuilder().followSslRedirects(false).build().newCall(request).execute().use { response ->
            require(response.code == 200 && response.request.url.isHttps)
            val body = requireNotNull(response.body)
            GeoDatabase.copy(body.byteStream(), body.contentLength(), target)
        }
    }

    private fun fingerprint(profile: RoutingProfileEntity): String {
        val source = listOf(profile.geoipUrl, profile.geositeUrl, profile.geoVersion).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    // Both files are immutable. A single atomic pointer change publishes the pair or neither.
    internal fun install(id: Long, profile: RoutingProfileEntity, isCurrent: () -> Boolean = { true },
                         fetch: (String, File) -> Unit): Boolean {
        if (profile.sourceSubscriptionId != null && profile.sourceSubscriptionId != id) return false
        if (!isCurrent()) return false
        val token = "_" + UUID.randomUUID()
        val candidate = files(id, token)
        synchronized(this) { pending[id] = token }
        var committed = false
        fun current() = synchronized(this) { pending[id] == token } && isCurrent()
        return try {
            require(profile.geoipUrl.isNotBlank() || profile.geositeUrl.isNotBlank())
            require(assetDir.isDirectory || assetDir.mkdirs())
            val rules = RoutingEngine.parseRules(profile.rulesJson).filter { it.enabled }
            for ((url, target) in listOf(profile.geoipUrl to candidate.geoip, profile.geositeUrl to candidate.geosite)) {
                if (url.isBlank()) continue
                val uri = URI.create(url)
                require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null)
                if (!current()) return false
                fetch(url, target)
                if (!current()) return false
                val ip = target == candidate.geoip
                val prefix = if (ip) "geoip:" else "geosite:"
                val tags = rules.flatMap { if (ip) it.ips else it.domains }.map { it.trim().lowercase() }
                    .filter { it.startsWith(prefix) && it != "geoip:private" }
                    .map { it.removePrefix(prefix).removePrefix("!").substringBefore('@') }.toSet()
                GeoDatabase.validate(target, ip, tags)
            }
            synchronized(this) {
                if (!current()) return false
                val old = versions(id)
                val previous = old.firstOrNull() ?: row("", files(id, ""), 0, "legacy").takeIf { installed(id) != null }
                val next = row(token, candidate, System.currentTimeMillis(), fingerprint(profile))
                publish(id, listOfNotNull(next, previous), ::current)
                committed = true
                old.drop(1).forEach { files(id, version(it)).remove() }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (Thread.currentThread().isInterrupted) throw CancellationException()
            false
        } catch (_: IllegalArgumentException) {
            committed
        } finally {
            synchronized(this) { if (pending[id] == token) pending.remove(id) }
            if (!committed) candidate.remove()
        }
    }

    private fun row(token: String, pair: Files, date: Long, source: String) =
        "$token|$date|${pair.geoip.length()}|${pair.geosite.length()}|$source"

    private fun publish(id: Long, rows: List<String>, current: () -> Boolean = { true }) {
        val temp = File.createTempFile("geo_s$id", ".part", assetDir)
        try {
            temp.outputStream().use { it.write(rows.joinToString("\n").toByteArray()); it.fd.sync() }
            if (Thread.currentThread().isInterrupted) throw CancellationException()
            require(current())
            java.nio.file.Files.move(temp.toPath(), index(id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private fun Files.remove() { geoip.delete(); geosite.delete() }

    @Synchronized fun rollback(subscriptionId: Long): Boolean {
        val rows = versions(subscriptionId)
        val previous = rows.getOrNull(1) ?: return false
        val backup = files(subscriptionId, version(previous))
        val fields = previous.split('|')
        if (fields.size != 5 || fields[2].toLongOrNull() != backup.geoip.length() ||
            fields[3].toLongOrNull() != backup.geosite.length()) return false
        return try {
            if (backup.geoip.isFile) GeoDatabase.validate(backup.geoip, true, emptySet())
            if (backup.geosite.isFile) GeoDatabase.validate(backup.geosite, false, emptySet())
            publish(subscriptionId, listOf(previous))
            pending.remove(subscriptionId)
            files(subscriptionId, version(rows.first())).remove()
            true
        } catch (_: IOException) { false }
        catch (_: IllegalArgumentException) { false }
    }

    @Synchronized fun delete(subscriptionId: Long) {
        pending.remove(subscriptionId)
        versions(subscriptionId).forEach { files(subscriptionId, version(it)).remove() }
        files(subscriptionId, "").remove()
        index(subscriptionId).delete()
    }

    companion object {
        const val MAX_AGE_MS = 24L * 60 * 60 * 1000

        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }
    }
}

/** File names a config may reference through `ext:`; null = use the bundled lists. */
data class GeoNames(val geoip: String?, val geosite: String?) {

    /** `geoip:ru` → `ext:geoip_s7.dat:ru`; everything else is left alone. */
    fun rewrite(entry: String): String {
        val trimmed = entry.trim()
        return when {
            // `private` is a built-in range set that provider files often leave out.
            trimmed.equals("geoip:private", ignoreCase = true) -> entry

            geoip != null && trimmed.startsWith("geoip:", ignoreCase = true) ->
                "ext:$geoip:${trimmed.substringAfter(':')}"

            geosite != null && trimmed.startsWith("geosite:", ignoreCase = true) ->
                "ext:$geosite:${trimmed.substringAfter(':')}"

            else -> entry
        }
    }

    fun rewrite(rule: RoutingRuleDto): RoutingRuleDto = rule.copy(
        domains = rule.domains.map(::rewrite),
        ips = rule.ips.map(::rewrite)
    )
}
