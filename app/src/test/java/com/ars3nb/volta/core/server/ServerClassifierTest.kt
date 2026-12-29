package com.ars3nb.volta.core.server

import com.ars3nb.volta.core.openflux.OpenFluxLinkTest.Companion.DIRECT
import com.ars3nb.volta.core.openflux.OpenFluxLinkTest.Companion.DOCS_A
import com.ars3nb.volta.core.openflux.OpenFluxLinkTest.Companion.DOCS_B
import com.ars3nb.volta.core.openflux.OpenFluxLinkTest.Companion.NODE
import com.ars3nb.volta.core.parser.ConfigParser
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerClassifierTest {
    @Test
    fun positionCanExcludeAnAutoNodeWithoutOverridingItsExplicitGroup() {
        val source = server(remark = "[H] East")
        val row = ServerClassifier.mergeProviderUpdate(emptyList(), listOf(source), 1, "auto:1").single()
        assertEquals(ServerRole.NORMAL, row.role)
        assertFalse(ServerClassifier.isAutoCandidate(row))
    }

    @Test
    fun singleJsonOutboundKeepsItsIdWhenUpgradingToAFullConfig() {
        val outbound = """{"protocol":"trojan","tag":"proxy"}"""
        val old = server(id = 9, remark = "West", roleManual = true).copy(rawJson = outbound)
        val fresh = server(remark = "New").copy(rawJson = """{"remarks":"New","outbounds":[$outbound]}""")
        val updated = ServerClassifier.mergeProviderUpdate(listOf(old), listOf(fresh), 1).single()
        assertEquals(9L, updated.id)
        assertTrue(updated.roleManual)
        assertEquals(fresh.rawJson, updated.rawJson)
    }

    @Test
    fun manualGroupingCannotTurnAProviderBalancerIntoAnAutoCandidate() {
        val stored = server(id = 9, remark = "West", roleManual = true).copy(tags = "mine")
        val marked = server(remark = "West", role = ServerRole.AUTO).copy(roleFromProvider = true)
        val row = ServerClassifier.mergeProviderUpdate(listOf(stored), listOf(marked), 1).single()
        assertEquals(ServerRole.NORMAL, row.role)
        assertTrue(row.roleManual)
        assertTrue(row.tags.contains("mine"))
        assertFalse(ServerClassifier.isAutoCandidate(row))
        assertFalse(ServerClassifier.isAutoCandidate(server(remark = "AUTO LTE")))
        val unmarked = ServerClassifier.mergeProviderUpdate(listOf(row), listOf(server(remark = "West")), 1).single()
        assertTrue(ServerClassifier.isAutoCandidate(unmarked))
        assertEquals("mine", unmarked.tags)
    }

    @Test
    fun incompleteProviderMarkupNeverPromotesAnotherBalancerToHome() {
        val rows = listOf("[A] First", "AUTO LTE", "URL‑Test", "Автовыбор", "Fallback")
            .mapIndexed { i, name -> server(remark = name).copy(address = "node$i.example") }
        val merged = ServerClassifier.mergeProviderUpdate(emptyList(), rows, 7, "auto:1")
        assertTrue(merged.all { it.role == ServerRole.AUTO })
        assertTrue(merged.first().roleFromProvider)
        assertFalse(merged.last().roleFromProvider)
    }

    @Test
    fun markersAreWordsAndNegationAppliesOnlyToTheFollowingMarker() {
        listOf("без LTE", "не для 4G", "No Auto", "not for mobile", "без белых списков",
            "Automotive", "Автобус", "Imbalance", "Mobilex", "БС", "♾️ 🤖 не для ИИ", "unknown")
            .forEach { assertEquals(it, ServerRole.NORMAL, ServerClassifier.classify(it)) }
        listOf("бел.\u00a0списки", "Анти‑глуш", "антиглушилка", "(LТЕ)", "[5G]", "не AUTO • LTE")
            .forEach { assertEquals(it, ServerRole.BYPASS_WHITELIST, ServerClassifier.classify(it)) }
        assertEquals(ServerRole.AUTO, ServerClassifier.classify("без LTE • Аutо"))
    }

    @Test
    fun reclassificationPreservesTheManualRoleAndSource() {
        val row = server(remark = "[L] North", roleManual = true).copy(rawLink = "vless://id@n.example:443#[L] North")
        val result = ServerClassifier.classify(row, ServerMarkup.parseServerTypes("auto:1"), 0)
        assertTrue(result.roleManual)
        assertEquals(ServerRole.NORMAL, result.role)
        assertEquals(row.rawLink, result.rawLink)
    }

    @Test
    fun refreshMatchesRepeatedEndpointsByNameAndCannotReuseChangedTransportHealth() {
        val first = server(id = 1, remark = "One", roleManual = true, favorite = true, latency = 23)
        val second = server(id = 2, remark = "Two", selected = true, latency = 56)
        val third = server(id = 3, remark = "Three", latency = 11).copy(host = "old.example")
        val merged = ServerClassifier.mergeProviderUpdate(listOf(first, second, third), listOf(
            server(remark = "Two"), server(remark = "One"), server(remark = "Three").copy(host = "new.example")
        ), 7)
        assertEquals(listOf(2L, 1L, 0L), merged.map { it.id })
        assertTrue(merged[0].isSelected)
        assertTrue(merged[1].roleManual && merged[1].isFavorite)
        assertEquals(listOf(56L, 23L, -1L), merged.map { it.latencyMs })
    }

    @Test
    fun autoWordsHavePriorityOverBypassWords() {
        assertEquals(ServerRole.AUTO, ServerClassifier.classify("AUTO анти-глушилка"))
        assertEquals(ServerRole.AUTO, ServerClassifier.classify("Автоподбор · обход"))
    }

    @Test
    fun providerBalancersAreTheirOwnGroupEvenWithLteMarkers() {
        listOf(
            "🇷🇺 Автовыбор",
            "Авто",
            "Автобалансер LTE",
            "Балансер | обход белых списков",
            "Load Balance 4G",
            "URL-Test",
            "Fallback"
        ).forEach { name ->
            assertEquals(name, ServerRole.AUTO, ServerClassifier.classify(name))
        }
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify("🇩🇪 Германия LTE"))
        assertEquals(ServerRole.NORMAL, ServerClassifier.classify("🇳🇱 Нидерланды"))
    }

    @Test
    fun bypassAndNormalWordsAreClassified() {
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify("Белые списки Москва"))
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify("Анти-глушилка"))
        assertEquals(ServerRole.NORMAL, ServerClassifier.classify("Germany 01"))
    }

    @Test
    fun providerRefreshPreservesLocalServerState() {
        val old = server(
            id = 42,
            remark = "Старое имя",
            role = ServerRole.NORMAL,
            roleManual = true,
            favorite = true,
            selected = true,
            latency = 73
        )
        val incoming = server(remark = "AUTO · новое имя")

        val merged = ServerClassifier.mergeProviderUpdate(listOf(old), listOf(incoming), 9).single()

        assertEquals(42, merged.id)
        assertEquals(9L, merged.subscriptionId)
        assertEquals(ServerRole.NORMAL, merged.role)
        assertTrue(merged.roleManual)
        assertTrue(merged.isFavorite)
        assertTrue(merged.isSelected)
        assertEquals(73, merged.latencyMs)
    }

    @Test
    fun automaticRoleIsReclassifiedWhenProviderRenamesServer() {
        val old = server(remark = "Обычный", role = ServerRole.NORMAL, roleManual = false)
        val incoming = server(remark = "AUTO обход")

        val merged = ServerClassifier.mergeProviderUpdate(listOf(old), listOf(incoming), 2).single()

        assertEquals(ServerRole.AUTO, merged.role)
        assertFalse(merged.roleManual)
    }

    @Test
    fun measuredHealthSurvivesARefresh() {
        val old = server(id = 7, remark = "NL").copy(ewmaMs = 132, failStreak = 2, lastPingAt = 99)
        val incoming = server(remark = "NL · updated")

        val merged = ServerClassifier.mergeProviderUpdate(listOf(old), listOf(incoming), 1).single()

        assertEquals(132L, merged.ewmaMs)
        assertEquals(2, merged.failStreak)
        assertEquals(99L, merged.lastPingAt)
    }

    @Test
    fun nodesSharingAnAddressButNotATransportStayDistinct() {
        val ws = server(id = 1, remark = "WS").copy(network = "ws", path = "/ws")
        val grpc = server(id = 2, remark = "gRPC").copy(network = "grpc", serviceName = "gun")

        // Same host, port and uuid — only the transport differs.
        assertTrue(ServerClassifier.stableKey(ws) != ServerClassifier.stableKey(grpc))

        val merged = ServerClassifier.mergeProviderUpdate(
            previous = listOf(ws, grpc),
            incoming = listOf(ws.copy(id = 0), grpc.copy(id = 0)),
            subscriptionId = 1
        )
        assertEquals(2, merged.size)
        assertEquals(listOf(1L, 2L), merged.map { it.id })
    }

    @Test
    fun twoIdenticalIncomingRowsNeverClaimTheSameStoredId() {
        val stored = server(id = 5, remark = "Dup")
        val duplicated = listOf(server(remark = "Dup"), server(remark = "Dup"))

        val merged = ServerClassifier.mergeProviderUpdate(listOf(stored), duplicated, 3)

        assertEquals(2, merged.size)
        // The second copy is inserted fresh instead of overwriting the first.
        assertEquals(listOf(5L, 0L), merged.map { it.id })
    }

    private fun server(
        id: Long = 0,
        remark: String,
        role: ServerRole = ServerRole.NORMAL,
        roleManual: Boolean = false,
        favorite: Boolean = false,
        selected: Boolean = false,
        latency: Long = -1
    ) = ServerEntity(
        id = id,
        remark = remark,
        protocol = ProtocolType.VLESS,
        address = "node.example",
        port = 443,
        uuid = "test-id",
        role = role,
        roleManual = roleManual,
        isFavorite = favorite,
        isSelected = selected,
        latencyMs = latency
    )

    // ------------------------------------------------------------------ OpenFlux

    private fun openFlux(link: String, name: String = "") =
        ConfigParser.parseShareLink(if (name.isBlank()) link else "$link#$name")!!

    @Test
    fun openFluxTakesProviderMarkupLikeAnyServer() {
        // A [L]/[H] prefix, a name and server-type positions work as for every protocol.
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify(openFlux(DIRECT, "[L] Нидерланды")).role)
        assertEquals("Нидерланды", ServerClassifier.classify(openFlux(DIRECT, "[L] Нидерланды")).remark)
        assertEquals(ServerRole.NORMAL, ServerClassifier.classify(openFlux(DOCS_A, "[H] Документы")).role)
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify(openFlux(NODE, "Германия LTE")).role)
        assertEquals(ServerRole.AUTO, ServerClassifier.classify(openFlux(NODE, "Автовыбор")).role)

        val types = ServerMarkup.parseServerTypes("lte:1;home:2")
        assertEquals(
            listOf(ServerRole.BYPASS_WHITELIST, ServerRole.NORMAL),
            listOf(openFlux(DIRECT), openFlux(DOCS_A)).mapIndexed { i, s ->
                ServerClassifier.classify(s, types, i).role
            }
        )
    }

    @Test
    fun unmarkedOpenFluxGoesWhereItsCarriersWork() {
        // Only documents (they pass mobile white lists): LTE. A direct road to the exit,
        // alone or as a backup: Home, like any VPN server.
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify(openFlux(DOCS_A)).role)
        assertEquals(ServerRole.NORMAL, ServerClassifier.classify(openFlux(DIRECT)).role)
        assertEquals(ServerRole.NORMAL, ServerClassifier.classify(openFlux(NODE)).role)
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.autoRole(openFlux(DOCS_B)))

        // A provider that listed its LTE servers keeps the group as it made it.
        val merged = ServerClassifier.mergeProviderUpdate(
            emptyList(),
            listOf(openFlux(DIRECT, "[L] Нидерланды"), openFlux(DOCS_A)),
            1
        )
        assertEquals(listOf(ServerRole.BYPASS_WHITELIST, ServerRole.NORMAL), merged.map { it.role })
    }

    @Test
    fun openFluxExitsKeepTheirStateAcrossRefreshes() {
        val stored = openFlux(DOCS_A, "Москва").copy(
            id = 7, subscriptionId = 1, isSelected = true, ewmaMs = 900, latencyMs = 950,
            role = ServerRole.NORMAL, roleManual = true
        )
        // Same exit renamed, plus another exit over the same document service.
        val merged = ServerClassifier.mergeProviderUpdate(
            listOf(stored),
            listOf(openFlux(DOCS_B, "Питер"), openFlux(DOCS_A, "Москва, новое имя")),
            1
        )
        assertEquals(0L, merged[0].id)
        assertFalse(merged[0].isSelected)
        assertEquals(7L, merged[1].id)
        assertTrue(merged[1].isSelected)
        assertEquals(900L, merged[1].ewmaMs)
        assertEquals(ServerRole.NORMAL, merged[1].role)
        assertEquals("Москва, новое имя", merged[1].remark)
    }

    @Test
    fun lteMarkedNodesGoToTheLteGroup() {
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify("🇷🇺 LTE обход моб. интернет"))
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify("Москва | LTE"))
        assertEquals(ServerRole.BYPASS_WHITELIST, ServerClassifier.classify("Для мобильного интернета"))
        // Letters inside a word are not a marker.
        assertEquals(ServerRole.NORMAL, ServerClassifier.classify("Deltexa 01"))
        assertEquals(ServerRole.NORMAL, ServerClassifier.classify("🇩🇪 Germany"))
    }
}
