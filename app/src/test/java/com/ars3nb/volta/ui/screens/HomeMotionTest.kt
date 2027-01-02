package com.ars3nb.volta.ui.screens

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import com.ars3nb.volta.ui.navigation.AtlasNotice
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import com.ars3nb.volta.ui.components.SubscriptionCard
import com.ars3nb.volta.data.model.SubscriptionEntity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsSelected
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.R
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.update.UpdateState
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.ui.ConnectPhase
import com.ars3nb.volta.ui.SpeedHistory
import com.ars3nb.volta.ui.VoltaUiState
import com.ars3nb.volta.ui.components.RollingText
import com.ars3nb.volta.ui.theme.LocalLiteMode
import com.ars3nb.volta.ui.theme.VoltaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w392dp-h850dp")
class HomeMotionTest {
    @Test fun pickerRanksOnlyMeasuredEligibleNodes() {
        val node = ServerEntity(id = 1, remark = "Italy", address = "test.invalid", port = 443)
        val groups = listOf(listOf(node.copy(latencyMs = -1)), listOf(node.copy(latencyMs = 320)),
            listOf(node.copy(latencyMs = 0), node.copy(latencyMs = 37)))
        assertEquals(listOf(37L, 320L, null), groups.sortedBy { pickerLatency(it) ?: Long.MAX_VALUE }.map(::pickerLatency))
    }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun switchNoticeCanBeDismissedWithoutInterruptingTheScreen() {
        val host = SnackbarHostState()
        compose.setContent {
            VoltaTheme {
                AtlasNotice(host, switching = true)
                LaunchedEffect(host) { host.showSnackbar("Sweden №2") }
            }
        }
        compose.onNodeWithText("Sweden №2").assertExists()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.routing_close)).performClick()
        compose.runOnIdle { assertEquals(null, host.currentSnackbarData) }
    }

    @Test fun subscriptionShowsEveryAnnouncementLine() {
        val note = "One\nTwo\nThree\nFour\nFive"
        compose.setContent {
            VoltaTheme {
                SubscriptionCard(SubscriptionEntity(name = "Demo", url = "https://test.invalid", announce = note),
                    0, 0, 0, "", false, {}, {})
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(note, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(5, layouts.single().lineCount)
        assertEquals(false, layouts.single().hasVisualOverflow)
    }

    @Test fun globeHasSwedishLandAndNoInventedUnknownRegion() {
        val earth = Earth(compose.activity.resources)
        assertEquals(true, earth.region("SE").size > 30)
        assertEquals(0, earth.region("ZZ").size)
    }

    @Test
    fun enablingLiteDuringARollReplacesTheDigitsWithOneReading() {
        var lite by mutableStateOf(false)
        var time by mutableStateOf("00:59")
        compose.setContent {
            VoltaTheme {
                CompositionLocalProvider(LocalLiteMode provides lite) {
                    RollingText(time, MaterialTheme.typography.titleSmall, MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { time = "01:00" }
        compose.mainClock.advanceTimeBy(64)
        compose.runOnIdle { lite = true }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("01:00").assertExists()
        compose.onNodeWithText("9").assertDoesNotExist()
    }

    @Test
    fun selectedServerKeepsTheFlagAndSeparatesTransportFromTheNumber() {
        val node = ServerEntity(id = 1, remark = "🇮🇹 🤖 ♾️ Italy | TCP-2 (AI)", address = "test.invalid", port = 443)
        home(VoltaUiState(selectedServer = node, servers = listOf(node)))
        compose.onNodeWithText("🇮🇹", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Italy №2", useUnmergedTree = true).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.servers_filter_gaming), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Δ", substring = true).assertDoesNotExist()
        compose.onNodeWithText("AI", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("VLESS · TCP", useUnmergedTree = true).assertExists()
    }

    @Test
    fun losingTheLastServerWhileConnectingDoesNotDisableCancellation() {
        var taps = 0
        home(VoltaUiState(vpnState = VpnConnectionState.CONNECTING)) { taps++ }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.home_disc_busy)).performClick()
        assertEquals(1, taps)
    }

    @Test fun atlasKeepsCancellationWhenTheListEmpties() {
        var taps = 0
        home(VoltaUiState(vpnState = VpnConnectionState.CONNECTING), atlas = true) { taps++ }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.home_disc_busy)).performClick()
        assertEquals(1, taps)
    }

    @Test fun atlasAutoOpensOptionsWithoutOpeningCountrySearch() {
        val node = ServerEntity(id = 1, remark = "Italy (AI)", address = "test.invalid", port = 443)
        home(VoltaUiState(selectedServer = node, servers = listOf(node)), atlas = true)
        compose.onNodeWithText(compose.activity.getString(R.string.home_mode_auto_home_lte)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.servers_search_hint)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.servers_filter_gaming)).performClick().assertIsSelected()
        compose.onNodeWithText(compose.activity.getString(R.string.servers_filter_ai)).performClick().assertIsSelected()
        compose.onNodeWithText(compose.activity.getString(R.string.servers_filter_gaming)).assertIsSelected()
    }

    @Test fun atlasOpensServerPickerFromTheCurrentServer() {
        val node = ServerEntity(id = 1, remark = "Italy", address = "test.invalid", port = 443)
        home(VoltaUiState(selectedServer = node, servers = listOf(node)), atlas = true)
        compose.onNodeWithText("Italy").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.servers_search_hint), useUnmergedTree = true).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.servers_auto_any_country))
            .assertHasClickAction().assertIsSelected()
        val expand = compose.activity.getString(R.string.servers_expand)
        compose.onNodeWithContentDescription(expand).performClick()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.servers_collapse)).assertExists()
    }

    private fun home(state: VoltaUiState, atlas: Boolean = false, toggle: () -> Unit = {}) {
        compose.setContent {
            VoltaTheme {
                CompositionLocalProvider(LocalLiteMode provides true) {
                    HomeContent(
                        atlas = atlas,
                        state = state, mode = ConnectMode.AUTO_HOME_LTE, phase = ConnectPhase.IDLE,
                        speed = SpeedHistory(), pick = null, update = UpdateState.Idle,
                        openFlux = OpenFluxRunner.Status.Idle, now = 0L,
                        onToggle = toggle, onSelectMode = {}, onOpenServers = {}, onOpenImport = {},
                        onOpenRouting = {}, onRecheckNetwork = {}, onInstallUpdate = {}
                    )
                }
            }
        }
    }
}
