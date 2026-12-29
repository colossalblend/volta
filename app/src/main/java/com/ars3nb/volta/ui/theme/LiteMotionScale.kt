package com.ars3nb.volta.ui.theme

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale

/**
 * Shared by the window Recomposer and custom animations. Snapshot reads also wake
 * paused transitions when Lite, battery saver or the system's zero scale is turned off.
 */
class LiteMotionScale(private val context: Context) : MotionDurationScale {

    var lite by mutableStateOf(false)
    private var system by mutableFloatStateOf(readSystem())

    override val scaleFactor: Float
        get() = if (lite) 0f else system

    /** Settings can change while the app is away: re-read on return. */
    fun refreshSystem() {
        system = readSystem()
    }

    private fun readSystem(): Float {
        if (context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true) return 0f
        return runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f).takeIf { it.isFinite() && it >= 0f } ?: 1f
    }
}
