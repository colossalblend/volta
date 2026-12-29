package com.ars3nb.volta.desktop.platform

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class WindowsTunTest {
    private val id = UUID.fromString("bca34203-356c-4006-8a2e-60c95a93dafe")
    @Test fun unknownWintunCannotPassEvenWithTheRightFilename() {
        assertFalse(WindowsTunHost.trustedWintun("wintun.dll".toByteArray()))
    }
    @Test fun rejectsAnExecutableContainingOnlyTheExpectedDigest() {
        assertFalse(WindowsTunHost.trustedXray("ae822a90c80378365c4656b6606b3f226d36aa7cd4c1255c37fb8f031fcab3eb".toByteArray()))
    }

    private val base = """{"inbounds":[{"tag":"http","listen":"127.0.0.1","protocol":"http"}],
        "outbounds":[{"tag":"proxy","protocol":"vless"},{"tag":"direct","protocol":"freedom"},
        {"tag":"block","protocol":"blackhole"}],"routing":{"rules":[
        {"domain":["blocked.test"],"outboundTag":"block"},
        {"network":["tcp","udp"],"outboundTag":"proxy"}]}}"""

    @Test fun dualStackInboundAndExplicitExclusionsAreScopedToTun() {
        val json = WindowsTun.configure(base, listOf("C:\\Apps\\Demo.exe", "Demo.exe"), id)
        val root = JsonParser.parseString(json).asJsonObject
        val inputs = root.getAsJsonArray("inbounds")
        assertEquals(2, inputs.size())
        val tun = inputs[1].asJsonObject
        assertEquals("tun", tun["protocol"].asString)
        assertFalse(tun.has("port"))
        val options = tun.getAsJsonObject("settings")
        assertEquals(id.toString(), options["guid"].asString)
        assertEquals("auto", options["autoOutboundsInterface"].asString)
        assertEquals(listOf("0.0.0.0/0", "::/0"), options.getAsJsonArray("autoSystemRoutingTable").map { it.asString })
        assertEquals("allexceptlan", options.getAsJsonArray("autoSystemWfpBlockLeak")[0].asString)
        val rules = root.getAsJsonObject("routing").getAsJsonArray("rules").map { it.asJsonObject }
        val bypass = rules.single { it.has("process") && it["outboundTag"].asString == "direct" }
        assertEquals(tun["tag"], bypass.getAsJsonArray("inboundTag")[0])
        assertEquals(listOf("C:/Apps/Demo.exe", "Demo.exe"), bypass.getAsJsonArray("process").map { it.asString })
        assertTrue(rules.indexOfFirst { it.has("port") && it["port"].asString == "53" } in 0 until rules.indexOf(bypass))
        assertEquals("blocked.test", rules.first { it.has("domain") }.getAsJsonArray("domain")[0].asString)
        assertEquals("proxy", rules.last()["outboundTag"].asString)
        assertThrows(IllegalArgumentException::class.java) { WindowsTun.configure(json, emptyList(), id) }
    }

    @Test fun noSilentFallbackForMalformedExclusionsOrDirectDefault() {
        for (invalid in listOf("", "self/", "*.exe", "../app.exe", "C:/../a.exe", "xray.exe", "a.exe\nfoo.exe")) {
            assertThrows(IllegalArgumentException::class.java) { WindowsTun.configure(base, listOf(invalid), id) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsTun.configure(base.replace("\"outboundTag\":\"proxy\"", "\"outboundTag\":\"direct\""), emptyList(), id)
        }
    }

    @Test fun dnsPolicyKeepsHostsButCannotFallBackToWindows() {
        val config = base.replaceFirst("{", """{"dns":{"hosts":{"blocked.test":"0.0.0.0"},
            "servers":["https://1.1.1.1/dns-query","localhost"]},""")
            .replaceFirst("\"outbounds\":[", "\"outbounds\":[" +
                """{"tag":"dns-out","protocol":"dns","settings":{"nonIPQuery":"skip"}},""")
        val json = WindowsTun.configure(config, emptyList(), id)
        val root = JsonParser.parseString(json).asJsonObject
        val dns = root.getAsJsonObject("dns")
        assertFalse(dns.toString().contains("localhost"))
        assertTrue(dns.getAsJsonObject("hosts").has("blocked.test"))
        assertFalse(json.contains("\"skip\""))
        assertThrows(IllegalArgumentException::class.java) {
            WindowsTun.configure(config.replace("https://", "https+local://"), emptyList(), id)
        }
    }
}
