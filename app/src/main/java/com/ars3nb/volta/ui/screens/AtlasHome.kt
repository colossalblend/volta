package com.ars3nb.volta.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ars3nb.volta.R
import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.ui.ConnectPhase
import com.ars3nb.volta.ui.VoltaUiState
import com.ars3nb.volta.ui.components.ModeSelector
import com.ars3nb.volta.ui.components.ServerRow
import com.ars3nb.volta.ui.components.flagOf
import com.ars3nb.volta.ui.components.shownSubscriptionName
import com.ars3nb.volta.ui.theme.rememberReducedMotion

@Composable
internal fun atlasModeLabel(mode: ConnectMode) = stringResource(when (mode) {
    ConnectMode.AUTO_HOME_LTE -> R.string.home_mode_auto_home_lte
    ConnectMode.AUTO_HOME -> R.string.home_mode_auto_home
    ConnectMode.AUTO_LTE -> R.string.home_mode_auto_lte
    ConnectMode.MANUAL -> R.string.home_mode_manual_short
})

// Orthographic land mask derived from Natural Earth 1:110m (public domain).
// The globe is decorative; the flag is the provider's label, not a geolocation fix.
@Composable
internal fun AtlasGlobe(connected: Boolean, remark: String?, working: Boolean) {
    val still = rememberReducedMotion()
    val scale by animateFloatAsState(when {
        connected -> 1.65f
        working -> 1.32f
        else -> 1.12f
    }, if (still) snap() else tween(720), label = "globeZoom")
    val angle by animateFloatAsState(when {
        connected -> 0f
        working -> -10f
        else -> -24f
    }, if (still) snap() else tween(720), label = "globeTurn")
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).graphicsLayer {
            scaleX = scale; scaleY = scale; rotationZ = angle
        }.clip(CircleShape).background(Brush.radialGradient(listOf(
            colors.background, colors.background, colors.onBackground.copy(alpha = 0.075f)
        )))) {
            Image(painterResource(R.drawable.atlas_earth), null, Modifier.fillMaxSize(),
                colorFilter = ColorFilter.tint(colors.onBackground.copy(alpha = if (connected) 0.46f else 0.25f)))
        }
        if (connected && remark != null) {
            val flag = remember(remark) { flagOf(remark) }
            if (flag.isNotBlank()) Text(flag, Modifier.align(Alignment.CenterEnd).padding(end = 32.dp)
                .background(colors.surface, CircleShape).padding(10.dp), style = MaterialTheme.typography.titleLarge)
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            0f to colors.background, .3f to Color.Transparent, .63f to Color.Transparent, 1f to colors.background
        )))
    }
}

@Composable
internal fun AtlasPower(
    state: VpnConnectionState, working: Boolean, moving: Boolean, phase: ConnectPhase,
    enabled: Boolean, onToggle: () -> Unit, modifier: Modifier
) {
    val up = state == VpnConnectionState.CONNECTED
    val stopping = state == VpnConnectionState.DISCONNECTING
    val busy = working || state == VpnConnectionState.CONNECTING || stopping || moving
    val description = stringResource(when {
        stopping -> R.string.home_state_disconnecting
        moving || up -> R.string.home_disc_turn_off
        busy -> R.string.home_disc_busy
        else -> R.string.home_disc_turn_on
    })
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onToggle, enabled = enabled && !stopping, shape = CircleShape,
        color = if (up && !busy) colors.primaryContainer else colors.surface,
        modifier = modifier.size(if (up && !busy) 64.dp else 128.dp)
            .semantics { contentDescription = description }) {
        Box(contentAlignment = Alignment.Center) {
            if (busy) CircularProgressIndicator(Modifier.size(44.dp), strokeWidth = 3.dp)
            else Icon(Icons.Rounded.PowerSettingsNew, null, Modifier.size(if (up) 28.dp else 56.dp),
                tint = if (up) colors.onPrimaryContainer else colors.onSurface)
        }
    }
    Spacer(Modifier.height(16.dp))
    Surface(shape = CircleShape, color = colors.surface) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (up && !busy) {
                Box(Modifier.size(9.dp).background(Color(0xFF34BF7C), CircleShape))
                Spacer(Modifier.width(8.dp))
            }
            Text(stringResource(when {
                moving -> R.string.home_state_switching
                stopping -> R.string.home_state_disconnecting
                phase.caption != 0 -> phase.caption
                busy -> R.string.home_state_connecting
                up -> R.string.vpn_connected
                !enabled -> R.string.home_add_subscription_first
                state == VpnConnectionState.ERROR -> R.string.home_caption_try_again
                else -> R.string.action_connect
            }), style = MaterialTheme.typography.titleSmall)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AtlasPicker(
    state: VoltaUiState, mode: ConnectMode, home: Int, lte: Int, hideBalancers: Boolean,
    onDismiss: () -> Unit, onAll: () -> Unit, onMode: (ConnectMode) -> Unit,
    onServer: (Long) -> Unit, onLteMissing: () -> Unit, subscriptions: @Composable () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var pending by remember(mode) { mutableStateOf(mode) }
    var chosen by remember { mutableStateOf<Long?>(null) }
    val rows = remember(state.servers, hideBalancers, query) {
        val term = query.trim()
        state.servers.filter {
            (!hideBalancers || it.role != ServerRole.AUTO) &&
                (it.remark.contains(term, true) || it.address.contains(term, true))
        }.sortedBy { it.remark }
    }
    val names = state.subscriptions.associate { it.id to shownSubscriptionName(it) }
    val candidate = chosen?.takeIf { id -> rows.any { it.id == id } }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(horizontal = 16.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    ModeSelector(pending, home, lte, home + lte,
                        onSelect = { pending = it; chosen = null }, onLteMissing = onLteMissing)
                    subscriptions()
                }
                item {
                    OutlinedTextField(query, { query = it; chosen = null; pending = mode },
                        Modifier.fillMaxWidth(), singleLine = true, shape = CircleShape,
                        placeholder = { Text(stringResource(R.string.servers_search_hint)) })
                }
                if (rows.isEmpty()) item { Text(stringResource(R.string.servers_nothing_found_text)) }
                items(rows, key = { it.id }) { node ->
                    val supported = remember(node) { ConfigBuilder.canDial(node) }
                    ServerRow(server = node, selected = node.id == (candidate ?: state.selectedServer?.id),
                        subscriptionName = names[node.subscriptionId].orEmpty(), supported = supported,
                        onClick = { if (supported) { chosen = node.id; pending = ConnectMode.MANUAL } },
                        onLongClick = onAll, inGroup = true)
                }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onAll) { Text(stringResource(R.string.home_tab_servers)) }
                val changed = candidate != null || pending != mode && pending != ConnectMode.MANUAL
                Button(modifier = Modifier.weight(1f), onClick = {
                    when {
                        candidate != null -> onServer(candidate)
                        changed -> onMode(pending)
                        else -> onDismiss()
                    }
                }) { Text(stringResource(if (changed) R.string.routing_save else R.string.routing_close)) }
            }
        }
    }
}
