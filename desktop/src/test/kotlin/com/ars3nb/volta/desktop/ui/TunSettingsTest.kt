package com.ars3nb.volta.desktop.ui

import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.desktop.ConnectPhase
import com.ars3nb.volta.desktop.RuntimeState
import com.ars3nb.volta.desktop.VoltaUiState
import com.ars3nb.volta.desktop.core.LocalPorts
import com.ars3nb.volta.desktop.data.AppSettings
import com.ars3nb.volta.desktop.data.SettingsBackup
import com.ars3nb.volta.desktop.data.Store
import com.ars3nb.volta.desktop.data.tunProcessName
import com.ars3nb.volta.desktop.i18n.Lang
import com.ars3nb.volta.desktop.ui.components.proxyStatus
import com.ars3nb.volta.desktop.ui.screens.canEditTun
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class TunSettingsTest {
    @Test fun onlyLocalOptInSurvivesRestart() {
        val dir = Files.createTempDirectory("volta-tun-settings").toFile()
        try {
            val file = dir.resolve("volta.json")
            file.writeText("""{"settings":{"systemProxy":false,"autoConnect":true}}""")
            val store = Store(file)
            assertFalse(store.value.settings.tunEnabled)
            val imported = SettingsBackup.fromBackup(store.value.settings, mapOf(
                "tunEnabled" to true, "windows_tun_enabled" to true, "tunBypassProcesses" to listOf("browser.exe")
            )).first
            assertFalse(imported.tunEnabled)
            assertTrue(imported.tunBypassProcesses.isEmpty())
            store.update { it.copy(settings = imported.copy(tunEnabled = true,
                tunBypassProcesses = listOf("Game.EXE", "game.exe", "*.exe", "../malformed.exe"))) }
            store.flush()
            val saved = Store(file).value.settings
            assertTrue(saved.tunEnabled)
            assertFalse(saved.systemProxy)
            assertEquals(listOf("game.exe"), saved.tunBypassProcesses)
            file.writeText("""{"settings":{"tunEnabled":"true","tunBypassProcesses":null}}""")
            assertFalse(Store(file).value.settings.tunEnabled)
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectsPathsPatternsAndCommands() {
        assertEquals("my app.exe", tunProcessName(" My App.EXE "))
        listOf(".exe", "..exe", "app", "*.exe", "a?.exe", "C:\\app.exe", "a/b.exe", "a\n.exe", "a.exe -x", "a|b.exe", "nul.exe", "XRAY.EXE")
            .forEach { assertNull(it, tunProcessName(it)) }
    }

    @Test fun onlyIdleDisconnectedStateAllowsEditsAndTunNeverShowsProxy() {
        assertTrue(VoltaUiState().canEditTun())
        assertFalse(VoltaUiState(runtime = RuntimeState(phase = ConnectPhase.PREPARING)).canEditTun())
        VpnConnectionState.entries.filterNot { it == VpnConnectionState.DISCONNECTED }.forEach {
            assertFalse(VoltaUiState(runtime = RuntimeState(vpnState = it)).canEditTun())
        }
        val state = VoltaUiState(settings = AppSettings(tunEnabled = true), runtime = RuntimeState(
            vpnState = VpnConnectionState.CONNECTED, ports = LocalPorts(1080, 8080, 8081, 8082)))
        assertNull(state.proxyStatus(Lang.EN.strings))
    }
}
