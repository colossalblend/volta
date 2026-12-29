package com.ars3nb.volta.desktop.ui.screens

import com.ars3nb.volta.core.gemini.GeminiChecks
import com.ars3nb.volta.core.gemini.GeminiPath
import com.ars3nb.volta.core.gemini.GeminiReason
import com.ars3nb.volta.core.gemini.GeminiResult
import com.ars3nb.volta.core.gemini.GeminiStatus
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerPool
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.ServersView
import org.junit.Assert.assertEquals
import org.junit.Test

class ServerListFiltersTest {
    private val ai = ServerEntity(id = 7, remark = "🇮🇹 🤖 Italy | TCP-2 (AI)", address = "test.invalid",
        port = 443, subscriptionId = 3, isFavorite = true, role = ServerRole.BYPASS_WHITELIST)
    private val game = ai.copy(id = 2, remark = "🇮🇹 🎮 Italy | XHTTP-2", network = "splithttp", isFavorite = false)
    private val auto = ai.copy(id = 6, role = ServerRole.AUTO)
    private val servers = listOf(game, auto, ai)

    private fun ids(filters: ServerFilters, view: ServersView = ServersView(), rows: List<ServerEntity> = servers) =
        ServerIndex(rows) { true }.visible(rows, view, filters, hideBalancers = true,
            countryNames = mapOf("IT" to "Italia"), subNames = mapOf(3L to "Example"),
            gemini = mapOf(2L to GeminiFilter.CONFIRMED), now = 4_000_000L).map { it.id }

    @Test fun filtersIntersectWithoutChangingManualAutoOrTheSearchableOriginal() {
        val filters = ServerFilters(ai = true, protocol = ProtocolType.VLESS, transport = "TCP", country = "IT")
        val view = ServersView(pool = ServerPool.BYPASS_WHITELIST, favoritesOnly = true, subscriptionId = 3)
        for (q in listOf("TCP-2 (AI)", "italY №2", "Italia", "Example", "test.invalid")) {
            assertEquals(listOf(7L), ids(filters, view.copy(query = q)))
        }
        assertEquals(emptyList<Long>(), ids(filters, view.copy(subscriptionId = 9)))
        assertEquals(emptyList<Long>(), ids(filters.copy(country = "DE"), view))
        assertEquals(listOf(6L), ids(filters, view.copy(pool = ServerPool.AUTO)))
        assertEquals(listOf(2L), ids(ServerFilters(ai = false, gaming = true, transport = "XHTTP")))
        assertEquals(emptyList<Long>(), ids(filters.copy(gaming = true)))
        assertEquals(emptyList<Long>(), ids(filters.copy(protocol = ProtocolType.TROJAN)))
        assertEquals(emptyList<Long>(), ids(ServerFilters(transport = "TCP"), rows = listOf(
            ai.copy(protocol = ProtocolType.HYSTERIA2), game.copy(protocol = ProtocolType.WIREGUARD, network = "tcp"))))
    }

    @Test fun aProviderTagNeitherGrantsNorDeniesGemini() {
        assertEquals(listOf(2L), ids(ServerFilters(gemini = GeminiFilter.CONFIRMED)))
        assertEquals(listOf(7L), ids(ServerFilters(gemini = GeminiFilter.UNCHECKED)))
        assertEquals(emptyList<Long>(), ids(ServerFilters(ai = true, gemini = GeminiFilter.CONFIRMED)))
    }

    @Test fun onlyCurrentChecksThroughTheServerCanBeConfirmed() {
        val ok = GeminiResult(GeminiStatus.AVAILABLE, GeminiReason.FLAG_ON, httpCode = 200,
            path = GeminiPath.TUNNEL, measuredAtMs = 100L)
        assertEquals(GeminiFilter.CONFIRMED, geminiFilter(ok, 100))
        assertEquals(GeminiFilter.CONFIRMED, geminiFilter(ok.copy(path = GeminiPath.OWN_CORE), 101))
        assertEquals(GeminiFilter.UNCHECKED, geminiFilter(null, 101))
        for (other in listOf(ok.copy(path = null), ok.copy(path = GeminiPath.DIRECT),
            ok.copy(measuredAtMs = null), ok.copy(reason = GeminiReason.SUPPORTED_REGION),
            ok.copy(status = GeminiStatus.BLOCKED_OR_ERROR), ok.copy(httpCode = 403))) {
            assertEquals(GeminiFilter.UNCONFIRMED, geminiFilter(other, 101))
        }
        assertEquals(GeminiFilter.UNCONFIRMED, geminiFilter(ok, 99))
        assertEquals(GeminiFilter.UNCONFIRMED, geminiFilter(ok, 100 + GeminiChecks.AUTO_FRESH_MS))
    }

    @Test fun freshSuccessBeatsOldUnknownAndFailuresWithDeterministicTies() {
        val slow = ai.copy(latencyMs = 180, ewmaMs = 175, lastPingAt = 3_999_900)
        val failed = game.copy(latencyMs = 10, failStreak = 3, lastPingAt = 3_999_900)
        val rows = listOf(failed, slow, slow.copy(id = 5), game.copy(id = 4), slow.copy(id = 8, lastPingAt = 1))
        val stable = ServerFilters(order = ListOrder.STABILITY)
        assertEquals(listOf(5L, 7L, 8L, 4L, 2L), ids(stable, rows = rows))
        assertEquals(ids(stable, rows = rows), ids(stable, rows = rows.reversed()))
        assertEquals(listOf(7L, 2L), ids(ServerFilters(order = ListOrder.AI)))
    }
}
