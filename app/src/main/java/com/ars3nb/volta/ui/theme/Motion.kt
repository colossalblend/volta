package com.ars3nb.volta.ui.theme

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * How things move. Answers to a touch are springs, so they keep the finger's energy and
 * settle by themselves; nothing moves on its own except the power disc, and only while
 * there is something to show (connecting, traffic).
 */
object Motion {
    /** A press: quick to give, a little bounce back. */
    fun <T> press(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.5f, stiffness = 520f)

    /** A thumb or indicator sliding to where the finger went. */
    fun <T> slide(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.74f, stiffness = Spring.StiffnessMediumLow)

    /** Something arriving: settles without overshoot. */
    fun <T> settle(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)
}

/** «Lite-оформление» in Settings: fewer animations, for slower phones. */
val LocalLiteMode = staticCompositionLocalOf { false }

internal val LocalWindowMotionScale = staticCompositionLocalOf<LiteMotionScale?> { null }

/** One observer per theme, even when a list contains hundreds of animated values. */
@Composable
internal fun rememberWindowMotionScale(): LiteMotionScale {
    val context = LocalContext.current.applicationContext
    val window = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val scale = window as? LiteMotionScale ?: remember(context) { LiteMotionScale(context) }
    DisposableEffect(context, scale) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = scale.refreshSystem()
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = scale.refreshSystem()
        }
        val resolver = context.contentResolver
        val observing = runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        }.isSuccess
        val listening = runCatching {
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.isSuccess
        onDispose {
            if (observing) resolver.unregisterContentObserver(observer)
            if (listening) context.unregisterReceiver(receiver)
        }
    }
    return scale
}

@Composable
fun rememberReducedMotion(): Boolean = LocalLiteMode.current ||
    (LocalWindowMotionScale.current ?: rememberWindowMotionScale()).scaleFactor == 0f
