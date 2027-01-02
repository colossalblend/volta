package com.ars3nb.volta.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ars3nb.volta.R
import com.ars3nb.volta.data.model.TrafficStats
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.ui.theme.Metals
import com.ars3nb.volta.ui.theme.Motion
import com.ars3nb.volta.ui.theme.TABULAR
import com.ars3nb.volta.ui.theme.VoltaTheme
import com.ars3nb.volta.ui.theme.rememberReducedMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.random.Random

/**
 * The home screen's one bold thing: a copper disc, like the plates of Volta's pile.
 *
 *  - off: bare copper, turned like a coin, with the power mark cut into it;
 *  - connecting: a spark runs round the rim and patina starts creeping out from where
 *    the finger touched;
 *  - on: the patina, the green that protects copper, has covered the disc, and faint
 *    rings leave it in time with the traffic going through the tunnel;
 *  - turning off scrapes the patina back; a failure flashes oxide red and shakes;
 *  - moving to another node ([switching]): the patina stays (the tunnel never goes
 *    down), a bright arc runs round the rim with the spark, and when the new node has
 *    answered one ring leaves the disc, as on connecting.
 *
 * [activity] is 0..1, how busy the tunnel is right now.
 */
@Composable
fun PowerButton(
    state: VpnConnectionState,
    working: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 260.dp,
    activity: Float = 0f,
    /** A live tunnel moving to another node: it stays up, so the disc stays green. */
    switching: Boolean = false
) {
    val connected = state == VpnConnectionState.CONNECTED
    val draining = state == VpnConnectionState.DISCONNECTING
    val moving = switching && (connected || state == VpnConnectionState.CONNECTING)
    val busy = !moving && (working || state == VpnConnectionState.CONNECTING || draining)
    val failed = state == VpnConnectionState.ERROR && !busy
    val up = (connected || moving) && !busy
    val haptics = LocalHapticFeedback.current
    val still = rememberReducedMotion()

    // Where the patina starts: the last touch, in the disc's own coordinates (0..1).
    var origin by remember { mutableStateOf(Offset(0.5f, 0.5f)) }

    // How much of the disc the patina covers, 0..1.
    val patina = remember { Animatable(if (up) 1f else 0f) }
    LaunchedEffect(up, busy, draining, still) {
        when {
            still -> patina.snapTo(if (up) 1f else 0f)
            up -> if (patina.value != 1f) patina.animateTo(1f, tween(900, easing = FastOutSlowInEasing))
            draining -> patina.animateTo(0f, tween(650, easing = FastOutSlowInEasing))
            // Creeps and never quite arrives: picking a server can take a while.
            busy -> patina.animateTo(0.42f, tween(7_000, easing = CubicBezierEasing(0.1f, 0.6f, 0.3f, 1f)))
            patina.value != 0f -> patina.animateTo(0f, tween(600, easing = FastOutSlowInEasing))
        }
    }

    val oxide = remember { Animatable(0f) }
    val shake = remember { Animatable(0f) }
    LaunchedEffect(failed, still) {
        // A retry can interrupt the shake between any two offsets.
        shake.snapTo(0f)
        if (!failed || still) {
            oxide.snapTo(if (failed) 0.3f else 0f)
        } else {
            oxide.snapTo(0.85f)
            for (x in floatArrayOf(10f, -8f, 6f, -4f, 2f, 0f)) shake.animateTo(x, tween(55))
            oxide.animateTo(0.3f, tween(700))
        }
    }

    // One owner for the ring. Returning to an already connected screen isn't a new connection.
    val burst = remember { Animatable(1f) }
    var wasUp by remember { mutableStateOf(up) }
    var wasMoving by remember { mutableStateOf(moving) }
    LaunchedEffect(up, moving, still) {
        val landed = wasMoving && !moving && up
        val started = !wasUp && up && !moving
        wasUp = up
        wasMoving = moving
        if (!landed && !started) {
            burst.snapTo(1f)
            return@LaunchedEffect
        }
        haptics.performHapticFeedback(if (landed) HapticFeedbackType.TextHandleMove else HapticFeedbackType.LongPress)
        if (!still) {
            burst.snapTo(0f)
            burst.animateTo(1f, tween(if (landed) 900 else 1_100, easing = FastOutSlowInEasing))
        }
    }

    val sparkAlpha by discFloat(still, if (busy || moving) 1f else 0f, tween(450), "spark")
    // The switching arc: in quickly, out with the landing ring.
    val arcAlpha by discFloat(
        still,
        if (moving) 1f else 0f,
        if (moving) tween(220) else tween(500),
        label = "switchArc"
    )
    val fieldAlpha by discFloat(
        still,
        targetValue = when {
            up -> 1f
            busy -> 0.45f
            else -> 0f
        },
        animationSpec = tween(800),
        label = "field"
    )
    val ringTarget = if (up) Metals.patina else Metals.copper
    val ringColor by if (still) rememberUpdatedState(ringTarget)
        else animateColorAsState(ringTarget, tween(700), label = "ringColor")

    // Two clocks: the spark's angle and the field rings' phase. Their speeds ease, so
    // nothing jumps when the state changes.
    val sparkSpeed by discFloat(still, if (busy || moving) 300f else 60f, tween(900), "sparkSpeed")
    val fieldSpeed by rememberUpdatedState(0.22f + 0.55f * activity.coerceIn(0f, 1f))
    var spark by remember { mutableFloatStateOf(-90f) }
    var field by remember { mutableFloatStateOf(0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (!still && (busy || moving || (up && activity > 0f))) {
        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var last = 0L
                while (true) {
                    withFrameNanos { now ->
                        if (last != 0L) {
                            val dt = (now - last) / 1_000_000_000f
                            if (sparkAlpha > 0f || arcAlpha > 0f) spark = (spark + sparkSpeed * dt) % 360f
                            field = (field + fieldSpeed * dt) % 1f
                        }
                        last = now
                    }
                }
            }
        }
    }

    val dim by discFloat(still, if (enabled) 1f else 0.5f, tween(300), "dim")
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by discFloat(still, if (pressed && !still) 0.94f else 1f, Motion.press(), "press")
    // The remote's focus (TV, keyboard): a ring round the disc. A tap never focuses it.
    val focused by interaction.collectIsFocusedAsState()
    val focusShown by discFloat(still, if (focused) 1f else 0f, tween(180), "focusRing")
    val focusColor = MaterialTheme.colorScheme.primary

    val description = when {
        draining -> stringResource(R.string.home_state_disconnecting)
        busy || working -> stringResource(R.string.home_disc_busy)
        moving -> stringResource(R.string.home_disc_turn_off)
        connected -> stringResource(R.string.home_disc_turn_off)
        else -> stringResource(R.string.home_disc_turn_on)
    }
    val specks = remember { speckles() }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .graphicsLayer { translationX = shake.value.dp.toPx() }
    ) {
        // Around the disc: its shadow, the field rings, the connect ring and the spark.
        Canvas(Modifier.fillMaxSize().drawWithCache {
            val disc = this.size.minDimension * DISC / 2
            val shadowCenter = Offset(this.size.width / 2, this.size.height / 2 + disc * 0.12f)
            val shadow = Brush.radialGradient(
                listOf(Color.Black.copy(alpha = 0.5f), Color.Transparent),
                center = shadowCenter, radius = disc * 1.25f
            )
            onDrawBehind { drawCircle(shadow, disc * 1.25f, shadowCenter) }
        }) {
            val c = center
            val outer = this.size.minDimension / 2
            val disc = outer * DISC

            if (fieldAlpha > 0f) {
                for (i in 0 until RINGS) {
                    val t = (field + i / RINGS.toFloat()) % 1f
                    val fade = (1f - t) * (1f - t)
                    drawCircle(
                        color = ringColor.copy(alpha = 0.32f * fade * fieldAlpha),
                        radius = disc + (outer - disc) * t,
                        center = c,
                        style = Stroke(width = 1.2.dp.toPx())
                    )
                }
            }

            if (burst.value < 1f) {
                val t = burst.value
                drawCircle(
                    color = Metals.patinaLight.copy(alpha = (1f - t) * 0.55f),
                    radius = disc + (outer - disc) * t,
                    center = c,
                    style = Stroke(width = (3f * (1f - t) + 1f).dp.toPx())
                )
            }

            if (arcAlpha > 0f) {
                // A bright arc trailing the spark round the rim, while the node changes.
                val orbit = disc + 7.dp.toPx()
                drawArc(
                    color = Metals.patinaLight.copy(alpha = 0.75f * arcAlpha),
                    startAngle = spark - ARC_SWEEP,
                    sweepAngle = ARC_SWEEP,
                    useCenter = false,
                    topLeft = Offset(c.x - orbit, c.y - orbit),
                    size = Size(orbit * 2, orbit * 2),
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            if (sparkAlpha > 0f) drawSpark(c, disc + 7.dp.toPx(), spark, sparkAlpha)

            if (focusShown > 0f) {
                drawCircle(
                    color = focusColor.copy(alpha = focusShown),
                    radius = disc + (14f + 4f * (1f - focusShown)).dp.toPx(),
                    center = c,
                    style = Stroke(width = 3.dp.toPx())
                )
            }
        }

        // The disc itself.
        Canvas(
            Modifier
                .size(size * DISC)
                .graphicsLayer {
                    scaleX = press
                    scaleY = press
                    alpha = dim
                }
                .clip(CircleShape)
                .semantics { contentDescription = description }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            event.changes.firstOrNull { it.pressed && !it.previousPressed }?.let {
                                origin = Offset(
                                    (it.position.x / this.size.width).coerceIn(0f, 1f),
                                    (it.position.y / this.size.height).coerceIn(0f, 1f)
                                )
                            }
                        }
                    }
                }
                .clickable(
                    // Tappable while connecting too: a second tap cancels the attempt.
                    enabled = enabled && !draining,
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button
                ) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                }
        ) {
            val r = this.size.minDimension / 2
            val c = Offset(r, r)
            val from = Offset(origin.x * this.size.width, origin.y * this.size.height)
            // At 1 the solid part of the patina reaches the far edge, wherever it started.
            val distance = hypot(from.x - c.x, from.y - c.y)
            val front = patina.value * (distance + r * (1f + EDGE))

            if (patina.value == 1f) {
                drawPatinaFill(c, r)
            } else {
                drawCopper(c, r)
                if (front > 1f) drawPatina(c, r, from, front)
            }
            drawSpecks(specks, c, r, from, front)
            drawBand(c, r)

            // The mark turns patina-dark once the green has passed the middle.
            val passed = ((front - distance) / (r * 0.35f)).coerceIn(0f, 1f)
            drawPowerMark(c, r, lerp(Metals.copperInk, Metals.patinaInk, passed))

            if (oxide.value > 0f) {
                drawCircle(Metals.oxide.copy(alpha = oxide.value * 0.55f), r, c, blendMode = BlendMode.SrcAtop)
            }
            drawRim(c, r)
        }
    }
}

@Composable
private fun discFloat(still: Boolean, targetValue: Float, animationSpec: FiniteAnimationSpec<Float>, label: String) =
    if (still) rememberUpdatedState(targetValue) else animateFloatAsState(targetValue, animationSpec, label = label)

private const val DISC = 0.62f
private const val RINGS = 3

/** How much of the rim the switching arc covers, in degrees. */
private const val ARC_SWEEP = 110f

/** How wide the patina's soft front is, as a share of the disc's radius. */
private const val EDGE = 0.12f

/** Bare copper: lit from the top left, with the faint rings of a turned blank. */
private fun DrawScope.drawCopper(c: Offset, r: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            0f to Metals.copperLight,
            0.55f to Metals.copper,
            1f to Metals.copperDark,
            center = c + Offset(-r * 0.35f, -r * 0.42f),
            radius = r * 1.7f
        ),
        radius = r,
        center = c
    )
    val turns = 16
    for (k in 1..turns) {
        drawCircle(
            color = if (k % 2 == 0) Color.White.copy(alpha = 0.035f) else Color.Black.copy(alpha = 0.04f),
            radius = r * k / turns,
            center = c,
            style = Stroke(width = 0.8.dp.toPx())
        )
    }
    // A brushed sheen that sits across the disc like light on a coin.
    drawCircle(
        brush = Brush.sweepGradient(
            0f to Color.Transparent,
            0.12f to Color.White.copy(alpha = 0.10f),
            0.25f to Color.Transparent,
            0.62f to Color.Transparent,
            0.75f to Color.White.copy(alpha = 0.07f),
            0.88f to Color.Transparent,
            1f to Color.Transparent,
            center = c
        ),
        radius = r,
        center = c
    )
}

private fun DrawScope.drawPatinaFill(c: Offset, r: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            0f to Metals.patinaLight,
            0.5f to Metals.patina,
            1f to Metals.patinaDark,
            center = c + Offset(-r * 0.35f, -r * 0.42f),
            radius = r * 1.7f
        ),
        radius = r,
        center = c
    )
}

/** Patina out to [front] px from [from], with a soft, uneven edge. */
private fun DrawScope.drawPatina(c: Offset, r: Float, from: Offset, front: Float) {
    drawIntoCanvas { canvas ->
        canvas.saveLayer(Rect(Offset.Zero, size), Paint())
        drawPatinaFill(c, r)
        val soft = (r * EDGE / front).coerceIn(0f, 0.9f)
        drawRect(
            brush = Brush.radialGradient(
                0f to Color.White,
                (1f - soft) to Color.White,
                1f to Color.Transparent,
                center = from,
                radius = front
            ),
            blendMode = BlendMode.DstIn
        )
        canvas.restore()
    }
}

private class Speck(val x: Float, val y: Float, val radius: Float, val alpha: Float, val light: Boolean)

/** Oxidation spots: a few run ahead of the patina's edge, the rest texture it. */
private fun speckles(): List<Speck> {
    val random = Random(7)
    return List(46) {
        val a = random.nextFloat() * 2f * PI.toFloat()
        val d = kotlin.math.sqrt(random.nextFloat()) * 0.86f
        Speck(
            x = cos(a) * d,
            y = sin(a) * d,
            radius = 0.005f + random.nextFloat() * 0.011f,
            alpha = 0.12f + random.nextFloat() * 0.22f,
            light = random.nextFloat() < 0.6f
        )
    }
}

private fun DrawScope.drawSpecks(specks: List<Speck>, c: Offset, r: Float, from: Offset, front: Float) {
    if (front <= 1f) return
    val reach = front + r * 0.16f
    specks.forEach { s ->
        val p = Offset(c.x + s.x * r, c.y + s.y * r)
        val d = hypot(p.x - from.x, p.y - from.y)
        val shown = ((reach - d) / (r * 0.16f)).coerceIn(0f, 1f)
        if (shown > 0f) {
            drawCircle(
                color = (if (s.light) Metals.patinaLight else Metals.patinaDark).copy(alpha = s.alpha * shown),
                radius = s.radius * r,
                center = p
            )
        }
    }
}

/** The power mark, cut into the metal: a dark stroke with a lit lower lip. */
private fun DrawScope.drawPowerMark(c: Offset, r: Float, ink: Color) {
    val radius = r * 0.30f
    val stroke = r * 0.085f
    val lip = Offset(0f, 1.2.dp.toPx())
    fun mark(offset: Offset, color: Color) {
        drawArc(
            color = color,
            startAngle = -58f,
            sweepAngle = 296f,
            useCenter = false,
            topLeft = Offset(c.x - radius, c.y - radius) + offset,
            size = Size(radius * 2, radius * 2),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        drawLine(
            color = color,
            start = Offset(c.x, c.y - radius * 1.18f) + offset,
            end = Offset(c.x, c.y - radius * 0.28f) + offset,
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
    mark(lip, Color.White.copy(alpha = 0.22f))
    mark(Offset.Zero, ink.copy(alpha = 0.88f))
}

/** The disc's turned edge stays bare copper, so the patina sits inside a rim. */
private fun DrawScope.drawBand(c: Offset, r: Float) {
    val width = r * 0.06f
    drawCircle(
        brush = Brush.linearGradient(
            listOf(Metals.copperLight, Metals.copper, Metals.copperDark),
            start = Offset(c.x - r, c.y - r),
            end = Offset(c.x + r, c.y + r)
        ),
        radius = r - width / 2,
        center = c,
        style = Stroke(width = width)
    )
}

/** A thin bevel: light on the top left edge, shade on the bottom right. */
private fun DrawScope.drawRim(c: Offset, r: Float) {
    drawCircle(
        brush = Brush.linearGradient(
            listOf(Color.White.copy(alpha = 0.35f), Color.Transparent, Color.Black.copy(alpha = 0.35f)),
            start = Offset(c.x - r, c.y - r),
            end = Offset(c.x + r, c.y + r)
        ),
        radius = r - 0.75.dp.toPx(),
        center = c,
        style = Stroke(width = 1.5.dp.toPx())
    )
}

/** The spark on the rim, trailing a tail that fades behind it. */
private fun DrawScope.drawSpark(c: Offset, orbit: Float, angle: Float, alpha: Float) {
    val steps = 28
    val span = 120f
    val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
    for (i in 0 until steps) {
        val a = angle - 90f - span * (i + 1) / steps
        drawArc(
            color = Metals.copperLight.copy(alpha = alpha * 0.85f * (1f - i / steps.toFloat())),
            startAngle = a,
            sweepAngle = span / steps + 0.6f,
            useCenter = false,
            topLeft = Offset(c.x - orbit, c.y - orbit),
            size = Size(orbit * 2, orbit * 2),
            style = stroke
        )
    }
    val rad = ((angle - 90f) * PI / 180f).toFloat()
    val dot = Offset(c.x + cos(rad) * orbit, c.y + sin(rad) * orbit)
    drawCircle(
        brush = Brush.radialGradient(
            listOf(Metals.spark.copy(alpha = 0.55f * alpha), Color.Transparent),
            center = dot,
            radius = 14.dp.toPx()
        ),
        radius = 14.dp.toPx(),
        center = dot
    )
    drawCircle(Metals.spark.copy(alpha = alpha), 3.5.dp.toPx(), dot)
}

/** How busy the tunnel is, 0..1, from the download speed on a log scale. */
fun trafficActivity(traffic: TrafficStats): Float {
    val bps = (traffic.downlinkSpeed + traffic.uplinkSpeed).coerceAtLeast(0L)
    if (bps < 1024) return 0f
    // 1 KB/s -> 0, ~10 MB/s -> 1.
    return (ln(bps / 1024.0) / ln(10_000.0)).toFloat().coerceIn(0f, 1f)
}

/** The state in one word, big, and a line under it saying what happens next. */
@Composable
fun ConnectionHeadline(
    state: VpnConnectionState,
    phaseCaption: String,
    serverName: String,
    modifier: Modifier = Modifier,
    idleCaption: String = stringResource(R.string.home_tap_disc),
    /**
     * A live tunnel moving to another node: the node's name, or blank while the auto
     * pick still chooses it ([phaseCaption] says what it does). Null: nothing moves.
     */
    switchingTo: String? = null
) {
    val palette = VoltaTheme.palette
    val scheme = MaterialTheme.colorScheme
    val moving = switchingTo != null &&
        (state == VpnConnectionState.CONNECTED || state == VpnConnectionState.CONNECTING)
    val title = when {
        moving -> stringResource(R.string.home_state_switching)
        phaseCaption.isNotBlank() -> stringResource(R.string.home_state_connecting)
        state == VpnConnectionState.CONNECTED -> stringResource(R.string.home_state_protected)
        state == VpnConnectionState.CONNECTING -> stringResource(R.string.home_state_connecting)
        state == VpnConnectionState.DISCONNECTING -> stringResource(R.string.home_state_disconnecting)
        state == VpnConnectionState.ERROR -> stringResource(R.string.home_state_failed)
        else -> stringResource(R.string.home_state_off)
    }
    val caption = when {
        moving && !switchingTo.isNullOrBlank() -> stringResource(R.string.home_caption_switching_to, switchingTo)
        phaseCaption.isNotBlank() -> phaseCaption
        state == VpnConnectionState.CONNECTED -> serverName
        state == VpnConnectionState.CONNECTING ->
            serverName.ifBlank { stringResource(R.string.home_caption_opening_tunnel) }
        state == VpnConnectionState.DISCONNECTING -> stringResource(R.string.home_caption_closing_tunnel)
        state == VpnConnectionState.ERROR -> stringResource(R.string.home_caption_try_again)
        else -> idleCaption
    }
    val instant = rememberReducedMotion() || state == VpnConnectionState.ERROR ||
        (state == VpnConnectionState.DISCONNECTED && phaseCaption.isBlank())
    val titleTarget = when {
        moving -> scheme.primary
        state == VpnConnectionState.CONNECTED -> palette.good
        state == VpnConnectionState.ERROR -> palette.poor
        else -> scheme.onBackground
    }
    val titleColor by if (instant) rememberUpdatedState(titleTarget)
        else animateColorAsState(titleTarget, tween(600), label = "titleColor")
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (instant) {
            Text(title, style = MaterialTheme.typography.headlineMedium, color = titleColor)
        } else AnimatedContent(
            targetState = title,
            transitionSpec = {
                (slideInVertically { it / 2 } + fadeIn()) togetherWith
                    (slideOutVertically { -it / 2 } + fadeOut()) using SizeTransform(clip = false)
            },
            label = "title"
        ) { text ->
            Text(text, style = MaterialTheme.typography.headlineMedium, color = titleColor)
        }
        Spacer(Modifier.height(6.dp))
        val captionText: @Composable (String) -> Unit = { text ->
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                textAlign = TextAlign.Center
            )
        }
        if (instant) captionText(caption) else AnimatedContent(
            targetState = caption,
            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
            label = "caption"
        ) { captionText(it) }
        val cancellable = phaseCaption.isNotBlank() || (state == VpnConnectionState.CONNECTING && !moving)
        val cancelHint: @Composable () -> Unit = {
            Text(
                stringResource(R.string.home_caption_tap_cancels),
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        if (instant) {
            if (cancellable) cancelHint()
        } else AnimatedVisibility(
            visible = cancellable,
            enter = fadeIn(tween(400, delayMillis = 600)) + expandVertically(),
            exit = fadeOut(tween(160)) + shrinkVertically()
        ) { cancelHint() }
    }
}

/** Time on and live speeds, with figures that roll instead of flicker. */
@Composable
fun LiveMeter(
    uptimeText: String,
    traffic: TrafficStats,
    modifier: Modifier = Modifier,
    tiles: Boolean = false
) {
    val palette = VoltaTheme.palette
    val scheme = MaterialTheme.colorScheme
    val figures = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = TABULAR)
    if (tiles) {
        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RollingText(uptimeText, figures, scheme.onBackground)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (down in listOf(true, false)) {
                    Surface(modifier = Modifier.weight(1f), shape = RoundedCornerShape(20.dp), color = scheme.surface) {
                        Box(Modifier.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                            SpeedLabel(if (down) Icons.Rounded.ArrowDownward else Icons.Rounded.ArrowUpward,
                                if (down) traffic.downlinkSpeed else traffic.uplinkSpeed,
                                if (down) palette.good else scheme.primary, figures)
                        }
                    }
                }
            }
        }
        return
    }
    Row(
        modifier = modifier.height(26.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        RollingText(uptimeText, figures, scheme.onBackground)
        SpeedLabel(Icons.Rounded.ArrowDownward, traffic.downlinkSpeed, palette.good, figures)
        SpeedLabel(Icons.Rounded.ArrowUpward, traffic.uplinkSpeed, scheme.primary, figures)
    }
}

@Composable
private fun SpeedLabel(icon: ImageVector, speed: Long, color: Color, style: TextStyle) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = color, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(3.dp))
        RollingText(formatSpeed(screenResources(), speed), style, MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Text whose digits roll like an odometer when they change; everything else just
 * swaps. Positions count from the end, so "59:59" -> "1:00:00" lines up.
 */
@Composable
fun RollingText(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    if (rememberReducedMotion()) {
        Text(text, modifier = modifier, style = style, color = color, maxLines = 1)
        return
    }
    Row(modifier) {
        text.forEachIndexed { index, char ->
            key(text.length - index) {
                AnimatedContent(
                    targetState = char,
                    transitionSpec = {
                        if (targetState.isDigit() && initialState.isDigit()) {
                            (slideInVertically(tween(260)) { it } + fadeIn(tween(260))) togetherWith
                                (slideOutVertically(tween(260)) { -it } + fadeOut(tween(200))) using
                                SizeTransform(clip = true)
                        } else {
                            fadeIn(tween(120)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = true)
                        }
                    },
                    label = "digit"
                ) { c ->
                    Text(c.toString(), style = style, color = color)
                }
            }
        }
    }
}
