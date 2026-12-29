package com.ars3nb.volta.core.server

import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerNamesTest {
    @Test
    fun subscriptionExamplesDoNotInferAProtocolFromTheTransport() {
        fun check(remark: String, title: String, details: String, number: String?, ai: Boolean = false) {
            val shown = ServerNames.display(remark)
            assertEquals(remark, title, shown.title)
            assertEquals(remark, details, shown.details)
            assertEquals(remark, number, shown.number)
            assertEquals(remark, ai, shown.ai)
            assertFalse(remark, shown.gaming)
            assertTrue(shown.search.contains(remark.lowercase()))
        }
        check("♾️ Switzerland | XHTTP-1", "Switzerland №1", "XHTTP", "1")
        check("🤖 ♾️ Finland | XHTTP (AI)", "Finland", "XHTTP", null, ai = true)
        check("🤖 ♾️ Poland | XHTTP-2 (AI)", "Poland №2", "XHTTP", "2", ai = true)
        check("🤖 ♾️ Poland | TROJAN (AI)", "Poland", "Trojan", null, ai = true)
        check("♾️ Estonia | XHTTP-1", "Estonia №1", "XHTTP", "1")
        check("🤖 ♾️ Italy | TCP-2 (AI)", "Italy №2", "TCP", "2", ai = true)
        check("♾️ Turkey | TCP-2", "Turkey №2", "TCP", "2")
        check("♾️ Sweden | XHTTP", "Sweden", "XHTTP", null)
        check("♾️ USA | Shadowsocks-1", "USA №1", "Shadowsocks", "1")
        check("🤖 ♾️ Sweden | TCP-1 (AI)", "Sweden №1", "TCP", "1", ai = true)
        check("🤖 ♾️ Sweden | TCP-2 (AI)", "Sweden №2", "TCP", "2", ai = true)
        check("♾️ Sweden | gRPC-1", "Sweden №1", "gRPC", "1")
        assertEquals("TCP", ServerNames.display("Sweden", network = "tcp").details)
        assertEquals("TCP", ServerNames.display("Sweden | WS", network = "tcp").details)
    }

    @Test
    fun clippedProtocolUsesTheConfigurationOnlyWhenAvailable() {
        val name = "🎮 ♾️ United Kingdom | Hyste…"
        val shown = ServerNames.display(name, ProtocolType.HYSTERIA2, "hysteria", "tls")
        assertEquals("United Kingdom", shown.title)
        assertEquals("Hysteria2 · TLS", shown.details)
        assertNull(shown.number)
        assertTrue(shown.gaming)
        assertFalse(shown.ai)
        assertTrue(ServerNames.display(name).title.contains("Hyste…"))
    }

    @Test
    fun sameTitleCanHaveDifferentTransportsAndConflictingRemarksStaySearchable() {
        val server = ServerEntity(remark = "🇮🇹 Italy | VLESS TCP-2 (AI)", address = "node.example", port = 443)
        val first = ServerNames.display(server)
        val second = ServerNames.display(server.copy(network = "grpc", security = "reality"))
        assertEquals("Italy №2", first.title)
        assertEquals(first.title, second.title)
        assertEquals("VLESS · TCP", first.details)
        assertEquals("VLESS · gRPC · Reality", second.details)
        for (term in listOf("italy №2", "tcp-2", "italy vless tcp 2", "grpc", "reality", "ии")) {
            assertTrue(term, term in second.search)
        }
    }

    @Test
    fun purposeTagsCanCoexistAndDoNotChangeTheRoleOrExposePrivateFields() {
        val server = ServerEntity(
            id = 42, remark = "🤖️ 🇸🇪 ♾ Sweden | gRPC‑03 [ИИ] (Gaming)", address = "hidden.example",
            port = 443, network = "grpc", uuid = "hidden-id", rawLink = "hidden-link", rawJson = "hidden-json",
            extraJson = "hidden-extra", sni = "hidden-sni", tags = "hidden-tag", isFavorite = true,
            latencyMs = 71, ewmaMs = 73, lastPingAt = 123456, failStreak = 2
        )
        val before = server.copy()
        val shown = ServerNames.display(server)
        assertEquals("Sweden №03", shown.title)
        assertEquals("03", shown.number)
        assertTrue(shown.ai && shown.gaming)
        assertTrue("игры" in shown.search)
        assertFalse("hidden" in shown.toString())
        assertEquals(before, server)
    }

    @Test
    fun wholeWordsAndNegationMatter() {
        for (name in listOf("Dubai", "Spain 5G IPv6", "GameServer", "в Финляндии", "не для ИИ", "без игр",
            "No AI", "Not for gaming", "без LTE", "Gemini", "АI", "AI2", "west.ai", "ai.example")) {
            val shown = ServerNames.display(name)
            assertFalse(name, shown.ai || shown.gaming)
            assertEquals(name, shown.title)
            assertNull(name, shown.number)
        }
        assertTrue(ServerNames.display("Riga [ai]").ai)
        assertTrue(ServerNames.display("Рига (для игр)").gaming)
        assertFalse(ServerNames.display("🤖 Рига (не для ИИ)").ai)
        assertFalse(ServerNames.display("🎮 Riga (no gaming)").gaming)
    }

    @Test
    fun numbersRequireAnExplicitMarkerOrATechnicalSuffix() {
        for (name in listOf("Tokyo | Hysteria2", "IPv6", "5G", "Studio-54", "Node 2025", "TCP-2 East")) {
            assertNull(name, ServerNames.display(name).number)
        }
        assertEquals("East Wing №07", ServerNames.display("East Wing #07").title)
        assertEquals("East Wing №4", ServerNames.display("East Wing № 4").title)
        assertEquals("Studio-54", ServerNames.display("Studio-54").title)
        assertEquals("Stockholm | West", ServerNames.display("Stockholm | West | WS").title)
        assertEquals("C++", ServerNames.display("C++ | VLESS+TCP").title)
    }

    @Test
    fun repeatedLabelsDoNotDuplicateDetailsOrAnExistingNumber() {
        val shown = ServerNames.display("Riga №3 | VLESS · TCP · TCP-3")
        assertEquals("Riga №3", shown.title)
        assertEquals("3", shown.number)
        assertEquals("VLESS · TCP", shown.details)
        assertEquals("3", ServerNames.display("Riga #3 | TCP").number)
        assertEquals("VMess · WS", ServerNames.display("Riga — VMess — WS").details)
    }

    @Test
    fun defaultTcpDoesNotLeakIntoIndependentProtocols() {
        val expected = mapOf(
            ProtocolType.VLESS to "VLESS · TCP", ProtocolType.VMESS to "VMess · TCP",
            ProtocolType.TROJAN to "Trojan · TCP", ProtocolType.SHADOWSOCKS to "Shadowsocks · TCP",
            ProtocolType.SOCKS to "SOCKS5 · TCP", ProtocolType.HTTP to "HTTP · TCP",
            ProtocolType.WIREGUARD to "WireGuard", ProtocolType.AMNEZIAWG to "AmneziaWG",
            ProtocolType.HYSTERIA to "Hysteria", ProtocolType.HYSTERIA2 to "Hysteria2",
            ProtocolType.OPENFLUX to "OpenFlux", ProtocolType.RAW_JSON to "JSON", ProtocolType.UNKNOWN to "—"
        )
        for ((protocol, details) in expected) {
            val server = ServerEntity(remark = "Node", protocol = protocol, address = "node.example", port = 443)
            assertEquals(protocol.name, details, ServerNames.display(server).details)
        }
    }

    @Test
    fun canonicalNetworkNamesAndGenerations() {
        for ((key, label) in mapOf("raw" to "TCP", "xhttp" to "XHTTP", "splithttp" to "XHTTP",
            "ws" to "WS", "gRPC" to "gRPC", "httpupgrade" to "HTTPUpgrade", "kcp" to "mKCP", "mkcp" to "mKCP")) {
            assertEquals("VMess · $label · TLS", ServerNames.display("Node", ProtocolType.VMESS, key, "tls").details)
        }
        assertEquals("WireGuard", ServerNames.display("Node", ProtocolType.AMNEZIAWG, "wg").details)
        assertEquals("AmneziaWG 1.5", ServerNames.display("Node", ProtocolType.AMNEZIAWG, "awg1.5").details)
        assertEquals("OpenFlux · yandex + direct", ServerNames.display("Node", ProtocolType.OPENFLUX, "yandex+direct").details)
        val carriers = ServerNames.display("Node", ProtocolType.OPENFLUX, "direct+hidden.example+direct")
        assertEquals("OpenFlux · direct", carriers.details)
        assertFalse("hidden" in carriers.search)
    }

    @Test
    fun labelsAloneNeverLeaveAnEmptyTitleOrDuplicateAFlag() {
        assertEquals("Germany", ServerNames.display("🇩🇪 ♾️ (AI)", locale = Locale.ENGLISH).title)
        assertEquals("Германия", ServerNames.display("🇩🇪", locale = Locale("ru")).title)
        assertTrue(ServerNames.display("🤖 ♾️ 🎮").title.isNotBlank())
        assertTrue(ServerNames.display("").title.isNotBlank())
    }
}
