package com.ars3nb.volta.ui.components

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.R
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.prefs.DesignTheme
import com.ars3nb.volta.ui.theme.VoltaTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class, qualifiers = "ru-w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerRowPresentationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun narrowDarkRow() = checkRow(DesignTheme.VOLTA, grouped = false)
    @Test fun narrowLightGroup() = checkRow(DesignTheme.LIGHT, grouped = true)

    private fun checkRow(theme: DesignTheme, grouped: Boolean) {
        val server = ServerEntity(id = 1, remark = "🇮🇹 🤖 🎮 Italy | TCP-2 (AI)",
            address = "test.invalid", port = 443, latencyMs = 101)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.4f)) {
                VoltaTheme(design = theme) {
                    ServerRow(server, selected = true, subscriptionName = "Example subscription with a long title",
                        supported = true, onClick = {}, onLongClick = {}, inGroup = grouped)
                }
            }
        }
        for (text in listOf("🇮🇹", "Italy", "№2", "AI", "VLESS · TCP", "Standard")) {
            compose.onNodeWithText(text, substring = true, useUnmergedTree = true).assertIsDisplayed()
        }
        for (id in listOf(R.string.servers_filter_ai, R.string.servers_filter_gaming)) {
            compose.onNodeWithContentDescription(compose.activity.getString(id), useUnmergedTree = true)
                .assertIsDisplayed()
        }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.gemini_available))
            .assertDoesNotExist()
        System.getProperty("volta.shots")?.let { dir ->
            val image = compose.onRoot().captureToImage().asAndroidBitmap()
            File(File(dir).apply { mkdirs() }, "server-row-${theme.name}.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}
