package com.ars3nb.volta.ui.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.R
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.ui.theme.VoltaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class ModeSelectorRepickTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val selected = mutableListOf<ConnectMode>()
    private var missing = 0

    private fun show(mode: ConnectMode, lte: Int) {
        compose.setContent {
            VoltaTheme {
                ModeSelector(
                    mode = mode, homeCount = 2, lteCount = lte, totalCount = 2 + lte,
                    onSelect = { selected += it }, onLteMissing = { missing++ }
                )
            }
        }
    }

    @Test
    fun selectedHomeAndLteStillSendsATap() {
        show(ConnectMode.AUTO_HOME_LTE, lte = 1)
        compose.onNodeWithText(compose.activity.getString(R.string.auto_all)).performClick()
        compose.runOnIdle { assertEquals(listOf(ConnectMode.AUTO_HOME_LTE), selected) }
    }

    @Test
    fun foldedSelectorRepeatsTheStoredModeAndExplainsMissingLteSeparately() {
        show(ConnectMode.AUTO_HOME, lte = 0)
        compose.onNodeWithText(compose.activity.getString(R.string.home_mode_auto_home)).performClick()
        compose.onNodeWithText("LTE").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ConnectMode.AUTO_HOME), selected)
            assertEquals(1, missing)
        }
    }

    @Test
    fun foldedHomeAndLteCanBeRechecked() {
        show(ConnectMode.AUTO_HOME_LTE, lte = 0)
        compose.onNodeWithText(compose.activity.getString(R.string.home_mode_auto_home)).performClick()
        compose.runOnIdle { assertEquals(listOf(ConnectMode.AUTO_HOME_LTE), selected) }
    }

    @Test
    fun foldedSelectorStillReturnsFromManualToHomeAndLte() {
        show(ConnectMode.MANUAL, lte = 0)
        compose.onNodeWithText(compose.activity.getString(R.string.home_mode_auto_home)).performClick()
        compose.runOnIdle { assertEquals(listOf(ConnectMode.AUTO_HOME_LTE), selected) }
    }
}
