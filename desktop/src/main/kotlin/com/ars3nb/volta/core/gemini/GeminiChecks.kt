package com.ars3nb.volta.core.gemini

import com.ars3nb.volta.data.model.ServerEntity
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * The Gemini verdict of every server that was checked, kept between launches, and the
 * checks themselves, as on Android (core/gemini/GeminiChecks.kt). Runs in the
 * controller's scope, so closing the menu a check was started from doesn't stop it.
 * With «after connecting» on, the server the tunnel comes up on is checked once it is
 * up, unless a recent verdict for it is already there.
 *
 * What Android reads from its VPN service and its preferences comes in here as
 * functions: [live] is the server the tunnel runs on and its check port (null while
 * not connected), [load] and [save] the stored verdicts.
 */
class GeminiChecks(
    private val scope: CoroutineScope,
    private val probe: GeminiProbe,
    /** The server by its id, from the store. */
    private val serverById: (Long) -> ServerEntity?,
    private val live: () -> Live?,
    private val load: () -> String,
    private val save: (String) -> Unit
) {
    /** The tunnel's server and the SOCKS port that always leaves through it. */
    data class Live(val serverId: Long, val checkPort: Int)
    @Volatile internal var routeCurrent: (GeminiAccess) -> Boolean = { false }

    private val session = GeminiSession(scope, { serverById(it) }, { snapshot ->
        val now = live()
        routeCurrent(snapshot) && if (snapshot.serverId == null) now == null
        else now?.serverId == snapshot.serverId && now?.checkPort == snapshot.checkPort
    }, probe::request, { all ->
        try { save(encode(all)) } catch (_: IOException) { /* Session still has the result. */ }
    }, { System.nanoTime() / 1_000_000L })
    val access = session.access
    val results = session.results
    val directResult = session.directResult
    val running = session.running

    private var started = false

    /**
     * Reads the stored verdicts and follows [connectedWithCheck]: the server the tunnel
     * is up on while «after connecting» is on, else 0.
     */
    @Synchronized fun start(connectedWithCheck: Flow<Long>) {
        if (started) return
        started = true
        scope.launch {
            val saved = try { load() } catch (_: IOException) { "" }
            session.restore(decode(saved))
            session.follow(connectedWithCheck)
        }
    }

    /** How [server] can be checked right now. */
    fun routeFor(server: ServerEntity, coreAvailable: Boolean): GeminiProbe.Route {
        return GeminiProbe.routeFor(server, access.value?.serverId, coreAvailable)
    }

    fun updateAccess(access: GeminiAccess?) = session.updateAccess(access)
    fun check(serverId: Long) = session.check(serverId)
    fun checkDirect(confirmed: GeminiAccess) = session.checkDirect(confirmed)

    /** For the self-test's pictures: verdicts as if checked. */
    internal fun pretend(results: Map<Long, GeminiResult>) = session.pretend(results)

    /** Verdicts of servers that are gone are dropped with them. */
    fun forget(keep: Set<Long>) = session.forget(keep)

    companion object {
        /** A verdict the after-connect check trusts instead of asking again. */
        const val AUTO_FRESH_MS = 6 * 60 * 60_000L

        /** Kept no longer than this, and no more than [KEEP] of them. */
        private const val KEEP_MS = 30L * 24 * 60 * 60_000L
        private const val KEEP = 300

        internal fun encode(results: Map<Long, GeminiResult>, now: Long = System.currentTimeMillis()): String =
            JsonArray().apply {
                results.entries
                    .filter { (id, r) -> id > 0 && r.path != GeminiPath.DIRECT && r.checkedAt > 0 && now - r.checkedAt in 0..KEEP_MS }
                    .sortedByDescending { it.value.checkedAt }
                    .take(KEEP)
                    .forEach { (id, r) ->
                        add(JsonObject().apply {
                            addProperty("id", id)
                            addProperty("status", r.status.name)
                            addProperty("reason", r.reason.name)
                            r.region?.let { addProperty("region", it) }
                            addProperty("code", r.httpCode)
                            addProperty("at", r.checkedAt)
                            r.path?.let { addProperty("path", it.name) }
                        })
                    }
            }.toString()

        /** What [encode] wrote; anything unreadable is skipped, never an error. */
        internal fun decode(json: String): Map<Long, GeminiResult> {
            if (json.isBlank()) return emptyMap()
            val array = runCatching { JsonParser.parseString(json).asJsonArray }.getOrNull() ?: return emptyMap()
            return array.mapNotNull { element ->
                runCatching {
                    val o = element.asJsonObject
                    o.get("id").asLong to GeminiResult(
                        status = GeminiStatus.valueOf(o.get("status").asString),
                        reason = GeminiReason.valueOf(o.get("reason").asString),
                        region = o.get("region")?.takeIf { !it.isJsonNull }?.asString,
                        httpCode = o.get("code")?.asInt ?: 0,
                        checkedAt = o.get("at").asLong,
                        path = o.get("path")?.asString?.let(GeminiPath::valueOf)
                    )
                }.getOrNull()
            }
                // Verdicts made by the first rules (1.1.122), which read Gemini's other
                // feature strings and an off switch with no country as "doesn't work":
                // dropped, so the server is checked again with today's rules.
                .filterNot { (id, r) ->
                    id <= 0 || r.path == GeminiPath.DIRECT || r.checkedAt <= 0 ||
                    r.status == GeminiStatus.UNSUPPORTED_REGION &&
                        (r.reason == GeminiReason.FLAG_OFF ||
                            (r.reason == GeminiReason.NOT_AVAILABLE_TEXT && r.region == null && r.path == null))
                }
                .toMap()
        }
    }
}
