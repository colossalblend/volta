package com.ars3nb.volta.desktop.ui

import androidx.compose.ui.input.key.Key
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.SwitchTarget
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.desktop.RuntimeState
import com.ars3nb.volta.desktop.VoltaUiState
import com.ars3nb.volta.desktop.core.LocalPorts
import com.ars3nb.volta.desktop.data.AppSettings
import com.ars3nb.volta.desktop.i18n.Lang
import com.ars3nb.volta.desktop.i18n.R
import com.ars3nb.volta.desktop.i18n.Res
import com.ars3nb.volta.desktop.ui.components.proxyStatus
import com.ars3nb.volta.desktop.ui.screens.homeServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopWindowTest {
    @Test
    fun trayNamesTheConnectionWithoutClaimingDeviceProtection() {
        Lang.entries.forEach { lang ->
            val tip = lang.strings.trayTooltipOn("Italy №2")
            assertTrue(lang.tag, tip.contains(Res.string(R.string.vpn_connected, tag = lang.tag)))
            assertTrue(lang.tag, tip.contains("Italy №2"))
        }
    }

    @Test
    fun shortcutsWrapAndKeepTheImportDraftAndListPosition() {
        val view = AppViewState()
        view.import.input = "draft"
        val list = view.servers.flatList
        assertTrue(view.shortcut(Key.Tab, ctrl = true, shift = true))
        assertEquals(Page.SETTINGS, view.page)
        assertTrue(view.shortcut(Key.Tab, ctrl = true))
        assertEquals(Page.HOME, view.page)
        assertTrue(view.shortcut(Key.Two, ctrl = true))
        assertEquals(Page.SERVERS, view.page)
        assertEquals("draft", view.import.input)
        assertTrue(view.servers.flatList === list)
    }

    @Test
    fun plainTabTextEditingAndAltGrAreLeftToTheFocusedControl() {
        val view = AppViewState().apply { page = Page.ADD }
        assertFalse(view.shortcut(Key.Tab, ctrl = false))
        assertFalse(view.shortcut(Key.Two, ctrl = true, alt = true))
        assertFalse(view.shortcut(Key.One, ctrl = true, shift = true))
        assertFalse(view.shortcut(Key.A, ctrl = true))
        assertEquals(Page.ADD, view.page)
    }

    @Test
    fun zoomIsBoundedAndResetReturnsToSystemScale() {
        val view = AppViewState()
        repeat(30) { view.shortcut(Key.Minus, ctrl = true) }
        assertEquals(80, view.zoom)
        repeat(30) { view.shortcut(Key.Equals, ctrl = true, shift = true) }
        assertEquals(150, view.zoom)
        view.shortcut(Key.Zero, ctrl = true)
        assertEquals(100, view.zoom)
    }

    private val connected = RuntimeState(
        vpnState = VpnConnectionState.CONNECTED, connectedServerId = 2,
        ports = LocalPorts(socks = 20111, http = 20112, exitCheck = 20113, metrics = 20114)
    )

    @Test
    fun pendingSelectionNeverReplacesTheRunningServer() {
        val chosen = ServerEntity(id = 1, isSelected = true, remark = "Italy")
        val live = ServerEntity(id = 2, remark = "Sweden")
        val state = VoltaUiState(servers = listOf(chosen, live), runtime = connected)
        assertEquals(live, state.homeServer())
        assertNull(state.copy(servers = listOf(chosen)).homeServer())
        assertEquals(chosen, state.copy(runtime = RuntimeState()).homeServer())
    }

    @Test
    fun proxyShowsAppliedModeAndLivePortsEvenWhenTheSettingDisagrees() {
        val s = Lang.EN.strings
        val state = VoltaUiState(settings = AppSettings(systemProxy = true), runtime = connected)
        val local = requireNotNull(state.proxyStatus(s))
        assertEquals(s.proxyLocalTitle, local.title)
        assertEquals(s.proxyPorts(20112, 20111), local.ports)
        assertTrue(local.mismatch)
        val expected = state.copy(settings = AppSettings(systemProxy = false))
        assertFalse(requireNotNull(expected.proxyStatus(s)).mismatch)
        val system = requireNotNull(expected.copy(runtime = connected.copy(proxyActive = true)).proxyStatus(s))
        assertEquals(s.proxyOnTitle, system.title)
        assertTrue(system.mismatch)
    }

    @Test
    fun stoppedSwitchingOrMissingListenersNeverAdvertiseProxyPorts() {
        val s = Lang.EN.strings
        listOf(
            RuntimeState(), connected.copy(vpnState = VpnConnectionState.DISCONNECTING),
            connected.copy(switching = SwitchTarget(3, "Italy")), connected.copy(ports = null)
        ).forEach { assertNull(VoltaUiState(runtime = it).proxyStatus(s)) }
    }
}
