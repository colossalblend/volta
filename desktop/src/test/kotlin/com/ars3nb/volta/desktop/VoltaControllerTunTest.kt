package com.ars3nb.volta.desktop

import com.ars3nb.volta.core.vpn.InternetCheck
import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.desktop.core.Tunnel
import com.ars3nb.volta.desktop.data.AppSettings
import com.ars3nb.volta.desktop.platform.WindowsTun
import com.google.gson.JsonParser
import java.util.UUID
import java.net.InetAddress
import java.nio.file.Files
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoltaControllerTunTest {
    @Test fun onlyAnExplicitIdleChangeCanEnableTun() {
        val controller = VoltaController(AppPaths(Files.createTempDirectory("volta-tun-settings").toFile()))
        try {
            controller.setSystemProxy(false)
            controller.setTunEnabled(true)
            controller.setTunBypassProcesses(listOf(" app.exe ", "APP.exe", ""))
            controller.setSystemProxy(true)
            val saved = controller.store.value.settings
            controller.updateSettings { it.copy(tunEnabled = false, tunBypassProcesses = emptyList()) }
            assertEquals(saved, controller.store.value.settings)
            assertTrue(saved.tunEnabled)
            assertFalse(saved.systemProxy)
            assertFalse(saved.mayAutoConnect())
            assertEquals(listOf("app.exe"), saved.tunBypassProcesses)
            controller.debugRuntime { it.copy(vpnState = VpnConnectionState.CONNECTING) }
            controller.setTunEnabled(false)
            controller.setTunBypassProcesses(emptyList())
            assertEquals(saved, controller.store.value.settings)
        } finally {
            controller.scope.cancel()
            controller.store.flush()
        }
    }

    @Test fun aRestoredAutoConnectPreferenceCannotAuthorizeTun() {
        val original = AppSettings(autoConnect = true)
        assertTrue(original.mayAutoConnect())
        assertFalse(original.copy(tunEnabled = true).mayAutoConnect())
        assertFalse(original.copy(tunEnabled = true).useSystemProxy())
        assertTrue(original.useSystemProxy())
        assertNull(original.tunProcesses())
        assertEquals(emptyList<String>(), original.copy(tunEnabled = true).tunProcesses())
    }

    @Test fun emptyBypassStillRequiresTunAndPreparationFailureDoesNotReturnProxyConfig() {
        val config = "{\"inbounds\":[]}"
        assertEquals(config, Tunnel.prepareConfig(config, null) { _, _ -> error("unexpected TUN") })
        assertEquals("tun", Tunnel.prepareConfig(config, emptyList()) { json, apps ->
            assertEquals(config, json)
            assertTrue(apps.isEmpty())
            "tun"
        })
        assertTrue(runCatching { Tunnel.prepareConfig(config, listOf("app.exe")) { _, _ -> error("denied") } }.isFailure)
    }

    @Test fun aVoltaAdapterCannotKeepTheUnderlyingNetworkAlive() {
        val address = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val tun = InternetCheck.Adapter("tun0", "Volta TUN", true, false, false, listOf(address))
        assertTrue(InternetCheck.decide(listOf(tun)).blocksConnect)
        val generic = tun.copy(displayName = "Network Adapter")
        assertFalse(InternetCheck.underlying(generic.copy(addresses = listOf(InetAddress.getByName(WindowsTun.V4)))))
        assertFalse(InternetCheck.underlying(generic.copy(addresses = listOf(InetAddress.getByName(WindowsTun.V6)))))
        assertTrue(InternetCheck.underlying(generic))
        assertFalse(InternetCheck.decide(listOf(tun, tun.copy(name = "eth0", displayName = "Ethernet"))).blocksConnect)
    }

    @Test fun swappingNodesRebuildsTunAndRetainsExitCheckAndExplicitExclusions() {
        val settings = AppSettings(tunEnabled = true, tunBypassProcesses = listOf("sample.exe"))
        for (i in 1..2) {
            val server = ServerEntity(address = "node$i.invalid", port = 443, uuid = "00000000-0000-4000-8000-000000000001")
            val base = ConfigBuilder.build(server, null, exitCheckPort = 21000 + i)
            val config = Tunnel.prepareConfig(base, settings.tunProcesses()) { json, apps ->
                WindowsTun.configure(json, apps, UUID(0L, i.toLong()))
            }
            val root = JsonParser.parseString(config).asJsonObject
            val inputs = root.getAsJsonArray("inbounds").map { it.asJsonObject }
            assertEquals(1, inputs.count { it["protocol"].asString == "tun" })
            assertEquals(21000 + i, inputs.single { it["tag"].asString == "exit-check" }["port"].asInt)
            assertTrue(root.getAsJsonObject("routing").getAsJsonArray("rules").any {
                val rule = it.asJsonObject
                rule["outboundTag"]?.asString == "direct" && rule["process"]?.asJsonArray?.any { p -> p.asString == "sample.exe" } == true
            })
        }
    }
}
