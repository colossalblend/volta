package com.ars3nb.volta.core.gemini

import android.content.Context
import android.os.SystemClock
import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.core.vpn.VoltaVpnService
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.data.prefs.AppPreferences
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The Gemini verdict of every server that was checked, kept between launches, and the
 * checks themselves. Runs in the app's scope, so closing the sheet a check was started
 * from doesn't stop it. With «after connecting» on, the server the tunnel comes up on is
 * checked once it is up, unless a recent verdict for it is already there.
 */
class GeminiChecks(
    context: Context,
    private val scope: CoroutineScope,
    /** The server by its id, from the database. */
    private val serverById: suspend (Long) -> ServerEntity?
) {
    private val prefs = AppPreferences(context)
    private val probe = GeminiProbe(context)
    @Volatile internal var routeCurrent: (GeminiAccess) -> Boolean = { false }

    private val session = GeminiSession(scope, serverById, ::current, probe::request, { all ->
        try { prefs.setGeminiResults(encode(all)) } catch (_: IOException) { /* Session still has the result. */ }
    }, SystemClock::elapsedRealtime)
    val access = session.access
    val results = session.results
    val directResult = session.directResult
    val running = session.running
    val afterConnect: Flow<Boolean> = prefs.geminiAfterConnect

    private var started = false

    @Synchronized fun start() {
        if (started) return
        started = true
        scope.launch {
            val saved = try { prefs.geminiResults.first() } catch (_: IOException) { "" }
            session.restore(decode(saved))
            session.follow(combine(VoltaVpnService.state, VoltaVpnService.serverId, VoltaVpnService.switching,
                afterConnect) { state, id, switching, enabled ->
                if (enabled && state == VpnConnectionState.CONNECTED && switching == null) id else 0L
            })
        }
    }

    fun setAfterConnect(enabled: Boolean) {
        scope.launch { prefs.setGeminiAfterConnect(enabled) }
    }

    fun updateAccess(access: GeminiAccess?) = session.updateAccess(access)
    fun check(serverId: Long) = session.check(serverId)
    fun checkDirect(confirmed: GeminiAccess) = session.checkDirect(confirmed)

    fun routeFor(server: ServerEntity): GeminiProbe.Route {
        val snapshot = access.value ?: return GeminiProbe.Route.ONLY_WHEN_CONNECTED
        return GeminiProbe.routeFor(server, snapshot.serverId)
    }

    private fun current(snapshot: GeminiAccess): Boolean {
        if (VoltaVpnService.state.value != snapshot.vpnState || VoltaVpnService.switching.value != null || !routeCurrent(snapshot)) return false
        return if (snapshot.serverId != null) {
            snapshot.serverId == VoltaVpnService.serverId.value && snapshot.checkPort == ConfigBuilder.EXIT_CHECK_PORT
        } else VoltaVpnService.connectedSince.value == 0L && VoltaVpnService.alwaysOn.value?.lockdown != true
    }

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
