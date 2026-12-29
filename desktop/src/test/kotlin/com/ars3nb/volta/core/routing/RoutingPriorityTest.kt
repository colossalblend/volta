package com.ars3nb.volta.core.routing

import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.data.model.*
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class RoutingPriorityTest {
    @Test fun pastedHostsMatchTheNamesSeenByDns() {
        assertEquals(Presets.Entry.Domain("domain:xn--e1afmkfd.xn--p1ai"), Presets.parseEntry("https://Пример.РФ./cart"))
        assertEquals(Presets.Entry.Ip("2001:db8::1"), Presets.parseEntry("https://[2001:db8::1]:443/api"))
        listOf("a..example", "a b.example", "333.2.3.4", "2001:::1", "::1/129").forEach {
            assertNull(it, Presets.parseEntry(it))
        }
    }

    @Test fun emptyDraftNeverBecomesACatchAllAndDuplicateCriteriaCollapse() {
        val direct = RoutingRuleDto(outbound = RouteOutbound.DIRECT, domains = listOf("domain:shop.example"))
        val rules = RoutingEngine.mergeRules(listOf(
            RoutingRuleDto(outbound = RouteOutbound.DIRECT), direct.copy(domains = direct.domains + direct.domains), direct
        ), false, "", "")
        assertEquals(direct.domains, rules.single().domains)
    }

    private val host = "ads.vk.com"
    private val server = ServerEntity(remark = "Test", protocol = ProtocolType.VLESS, address = "node.example",
        port = 443, uuid = "11111111-1111-1111-1111-111111111111", security = "tls")

    private fun config(mode: AdBlockMode, vararg rules: RoutingRuleDto) = JsonParser.parseString(
        ConfigBuilder.build(server, RoutingProfileEntity(name = "p", rulesJson = RoutingEngine.serializeRules(rules.toList()),
            useProviderRules = true), adBlock = mode, blockTorrents = true, tunDns = "10.10.14.2")
    ).asJsonObject

    @Test fun exceptionStaysOnVpnBehindExitAndFamilyAndDoesNotLeakIntoFallbackDns() {
        val exception = RoutePolicy.exception(host)!!
        val config = config(AdBlockMode.FAMILY, exception,
            RoutingRuleDto(source = "provider", domains = listOf("domain:vk.com"), outbound = RouteOutbound.DIRECT))
        val rules = config.getAsJsonObject("routing").getAsJsonArray("rules").map { it.asJsonObject }
        val allow = rules.indexOfFirst { it["domain"]?.toString() == "[\"full:ads.vk.com\"]" }
        assertEquals("dns-out", rules.first()["outboundTag"].asString)
        for (marker in listOf("exit-check", "category-porn", "category-public-tracker")) {
            assertTrue(marker, rules.indexOfFirst { marker in it.toString() } in 0 until allow)
        }
        assertEquals("proxy", rules[allow]["outboundTag"].asString)
        assertTrue(rules.indexOfFirst { "category-ads-all" in it.toString() } > allow)
        val dns = config.getAsJsonObject("dns")
        assertFalse(dns.getAsJsonObject("hosts").has("domain:$host"))
        val scoped = dns.getAsJsonArray("servers").single { it.isJsonObject }.asJsonObject
        assertEquals("full:$host", scoped.getAsJsonArray("domains")[0].asString)
        assertTrue(scoped["skipFallback"].asBoolean)
        assertFalse(config(AdBlockMode.OFF, exception).toString().contains("full:$host"))
    }

    @Test fun explicitBlockSurvivesExceptionImportAndProviderCannotCreateOne() {
        val entry = RoutePolicy.exception(host)!!
        val imported = RoutingEngine.importRules(RoutingEngine.serializeRules(listOf(entry))).single()
        assertEquals(entry, imported)
        val block = RoutingRuleDto(domains = listOf("domain:vk.com"), outbound = RouteOutbound.BLOCK)
        val profile = listOf(imported, block)
        val result = RoutePolicy.preview(host, profile, true, AdBlockMode.STRICT)!!
        assertEquals(RouteOutbound.BLOCK, result.outbound)
        assertEquals("user", result.source)
        assertTrue(result.conflict)
        val cfg = config(AdBlockMode.STRICT, *profile.toTypedArray())
        assertTrue(cfg.getAsJsonObject("dns").getAsJsonObject("hosts").has("domain:$host"))
        assertTrue(config(AdBlockMode.STANDARD, entry.copy(source = "provider"))
            .getAsJsonObject("dns").getAsJsonObject("hosts").has("domain:$host"))
    }

    @Test fun previewIsLabelBoundedAndRespectsSourceAndMode() {
        val provider = RoutingRuleDto(source = "provider", outbound = RouteOutbound.DIRECT, domains = listOf("domain:shop.example"))
        val profile = listOf(provider, RoutePolicy.exception("login.shop.example")!!)
        fun result(s: String, on: Boolean = true) = RoutePolicy.preview(s, profile, on, AdBlockMode.STANDARD)!!
        assertEquals(RouteOutbound.PROXY, result("login.shop.example").outbound)
        assertEquals(RouteOutbound.DIRECT, result("cdn.login.shop.example").outbound)
        assertEquals(RouteOutbound.PROXY, result("notshop.example").outbound)
        assertEquals(RouteOutbound.PROXY, result("shop.example", false).outbound)
        listOf("buy.example", "updates.example", "redirector.googlevideo.com", "connect.facebook.net").forEach {
            assertEquals(it, RouteOutbound.PROXY, result(it).outbound)
        }
    }
}
