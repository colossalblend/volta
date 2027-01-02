package com.ars3nb.volta.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.ui.graphics.vector.ImageVector
import com.ars3nb.volta.core.server.ServerNames
import com.ars3nb.volta.core.balancer.SubscriptionScope
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.ui.semantics.selected
import com.ars3nb.volta.data.model.ServerEntity
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.ars3nb.volta.core.server.Countries
import com.ars3nb.volta.core.server.ServerClassifier
import com.ars3nb.volta.ui.components.SignalBars
import com.ars3nb.volta.ui.components.serversCount
import java.text.Collator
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin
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
import com.ars3nb.volta.ui.components.ThreeGroupSelector
import com.ars3nb.volta.ui.components.ServerRow
import com.ars3nb.volta.ui.components.shownSubscriptionName
import com.ars3nb.volta.ui.theme.rememberReducedMotion

@Composable
internal fun atlasModeLabel(mode: ConnectMode) = stringResource(when (mode) {
    ConnectMode.AUTO_HOME_LTE -> R.string.home_mode_auto_home_lte
    ConnectMode.AUTO_HOME -> R.string.home_mode_auto_home
    ConnectMode.AUTO_LTE -> R.string.home_mode_auto_lte
    ConnectMode.AUTO_PROXY -> R.string.auto_proxy
    ConnectMode.MANUAL -> R.string.home_mode_manual_short
})

// Natural Earth (public domain): 1:110m land samples in centidegrees, 1:10m country labels.
internal class Earth(resources: android.content.res.Resources) {
    val labels = resources.openRawResource(R.raw.atlas_labels).bufferedReader().useLines { lines ->
        lines.associate { line ->
            val (code, lat, lon) = line.split(' ')
            code to Offset(lon.toFloat(), lat.toFloat())
        }
    }
    val points = resources.openRawResource(R.raw.atlas_land).use { coordinates(java.nio.ByteBuffer.wrap(it.readBytes())) }
    // Natural Earth 1:10m regional samples: ISO code, point count, signed lat/lon pairs.
    private val regions = resources.openRawResource(R.raw.atlas_regions).use { stream ->
        val data = java.nio.ByteBuffer.wrap(stream.readBytes())
        buildMap<String, java.nio.ByteBuffer> {
            while (data.hasRemaining()) {
                val code = "${data.get().toInt().toChar()}${data.get().toInt().toChar()}"
                val length = (data.short.toInt() and 0xffff) * 4
                val slice = data.slice()
                slice.limit(length)
                put(code, slice)
                data.position(data.position() + length)
            }
        }
    }

    fun region(code: String): FloatArray = regions[code]?.let { coordinates(it.duplicate()) } ?: FloatArray(0)

    private fun coordinates(data: java.nio.ByteBuffer): FloatArray {
        val xyz = FloatArray(data.remaining() / 4 * 3)
        for (i in xyz.indices step 3) {
            val lat = Math.toRadians(data.short / 100.0)
            val lon = Math.toRadians(data.short / 100.0)
            xyz[i] = (cos(lat) * cos(lon)).toFloat()
            xyz[i + 1] = (cos(lat) * sin(lon)).toFloat()
            xyz[i + 2] = sin(lat).toFloat()
        }
        return xyz
    }
}

@Composable
internal fun AtlasGlobe(connected: Boolean, remark: String?, working: Boolean) {
    val resources = LocalContext.current.resources
    val earth by produceState<Earth?>(null, resources) { value = withContext(Dispatchers.IO) { Earth(resources) } }
    val model = earth ?: return
    val code = remember(connected, remark) { if (connected && remark != null) Countries.of(remark).code else "" }
    val target = model.labels[code]
    val region = remember(model, code) { model.region(code) }
    val highlighted = remember(region) { FloatArray(region.size / 3 * 2) }
    val xy = remember(model) { FloatArray(model.points.size / 3 * 2) }
    val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = android.graphics.Paint.Cap.ROUND
    } }
    val still = rememberReducedMotion()
    val scale by animateFloatAsState(when {
        connected -> 1.65f
        working -> 1.32f
        else -> 1.12f
    }, if (still) snap() else tween(720), label = "globeZoom")
    val reveal = remember(code) { Animatable(if (still) 1f else 0f) }
    LaunchedEffect(code, still) {
        if (still) reveal.snapTo(1f) else if (target != null) reveal.animateTo(1f, tween(650, delayMillis = 340))
    }
    val longitude by animateFloatAsState(target?.let { it.x - 30f } ?: 22f, if (still) snap() else tween(720), label = "longitude")
    // Keep the destination above the central button, even for equatorial countries.
    val latitude by animateFloatAsState(target?.let { it.y - 37f } ?: 47f,
        if (still) snap() else tween(720), label = "latitude")
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.minDimension * scale / 2f
            val lon = Math.toRadians(longitude.toDouble()).toFloat()
            val lat = Math.toRadians(latitude.toDouble()).toFloat()
            val c = cos(lon); val s = sin(lon); val a = cos(lat); val b = sin(lat)
            drawCircle(Brush.radialGradient(listOf(Color.Transparent, colors.onBackground.copy(alpha = .09f)),
                center, radius), radius)
            fun project(xyz: FloatArray, output: FloatArray): Int {
                var count = 0
                for (i in xyz.indices step 3) {
                    val front = c * xyz[i] + s * xyz[i + 1]
                    if (a * front + b * xyz[i + 2] <= 0f) continue
                    output[count++] = center.x + radius * (c * xyz[i + 1] - s * xyz[i])
                    output[count++] = center.y - radius * (a * xyz[i + 2] - b * front)
                }
                return count
            }
            val count = project(model.points, xy)
            paint.color = colors.onBackground.copy(alpha = if (connected) .42f else .24f).toArgb()
            paint.strokeWidth = radius * .012f
            drawIntoCanvas { it.nativeCanvas.drawPoints(xy, 0, count, paint) }
            if (target != null) {
                val progress = reveal.value
                val accent = colors.primary
                val visible = project(region, highlighted)
                if (visible > 0) drawIntoCanvas {
                    paint.color = accent.copy(alpha = .8f * progress).toArgb()
                    paint.strokeWidth = radius * .008f
                    it.nativeCanvas.drawPoints(highlighted, 0, visible, paint)
                }
                val y = Math.toRadians(target.y.toDouble()).toFloat()
                val delta = Math.toRadians(target.x.toDouble()).toFloat() - lon
                val front = cos(y) * cos(delta)
                if (a * front + b * sin(y) > 0f) {
                    val pin = center + Offset(cos(y) * sin(delta), b * front - a * sin(y)) * radius
                    val halo = 32.dp.toPx()
                    drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = .48f * progress),
                        accent.copy(alpha = 0f)), pin, halo), halo, pin)
                    drawCircle(accent.copy(alpha = .85f - .28f * progress), (10 + 5 * progress).dp.toPx(),
                        pin, style = Stroke(1.dp.toPx()))
                    drawCircle(colors.onPrimary, 9.dp.toPx(), pin)
                    drawCircle(accent, 7.dp.toPx(), pin)
                    drawCircle(colors.onPrimary, 3.dp.toPx(), pin)
                }
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            0f to colors.background, .3f to Color.Transparent, .63f to Color.Transparent, 1f to colors.background
        )))
    }
}

@Composable
internal fun AtlasError(message: String, canRetry: Boolean, retry: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(top = 12.dp), shape = RoundedCornerShape(24.dp),
        color = colors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, colors.error.copy(alpha = .45f))) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.ErrorOutline, null, tint = colors.error)
                Text(stringResource(R.string.home_state_failed), style = MaterialTheme.typography.titleMedium)
            }
            Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            if (canRetry) FilledTonalButton(onClick = retry, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_connect))
            }
        }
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

internal fun pickerLatency(nodes: List<ServerEntity>): Long? = nodes.asSequence()
    .filter { it.latencyMs > 0 && ServerClassifier.isAutoCandidate(it) }.minOfOrNull { it.latencyMs }

@Composable
private fun SelectionMark() {
    Icon(Icons.Rounded.CheckCircle, stringResource(R.string.servers_selected),
        Modifier.padding(horizontal = 8.dp).size(22.dp), tint = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun AtlasAutoBar(mode: ConnectMode, country: String, gaming: Boolean, ai: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val auto = mode != ConnectMode.MANUAL
    Surface(onClick = open, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.Autorenew, null)
            Text(if (auto) atlasModeLabel(mode) else stringResource(R.string.shortcut_auto),
                Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (country.isNotEmpty()) Text(Countries.byCode(country).flag)
            if (auto && gaming) Icon(Icons.Rounded.SportsEsports, stringResource(R.string.servers_filter_gaming))
            if (auto && ai) Text("AI", style = MaterialTheme.typography.labelLarge)
            Icon(Icons.Rounded.Tune, null, Modifier.size(20.dp))
        }
    }
}

@Composable
private fun AutoOption(modifier: Modifier, icon: ImageVector, label: String, enabled: Boolean, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = toggle, modifier = modifier.semantics { selected = enabled }, shape = RoundedCornerShape(20.dp),
        color = if (enabled) colors.primary else colors.surfaceVariant,
        contentColor = if (enabled) colors.onPrimary else colors.onSurfaceVariant) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Icon(icon, null)
                if (enabled) Icon(Icons.Rounded.CheckCircle, null, Modifier.size(20.dp))
            }
            Text(label, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AtlasAutoOptions(state: VoltaUiState, mode: ConnectMode, showLimit: Boolean, limit: Long?,
    gaming: Boolean, aiOnly: Boolean, onDismiss: () -> Unit, onApply: (ConnectMode, Long, Boolean, Boolean) -> Unit) {
    var pending by remember { mutableStateOf(mode) }
    var sub by remember(limit) { mutableStateOf(limit ?: 0L) }
    var games by remember { mutableStateOf(gaming) }
    var ai by remember { mutableStateOf(aiOnly) }
    val (home, lte, proxies) = remember(state.servers, sub, ai) {
        val nodes = SubscriptionScope.pool(state.servers, sub.takeIf { it > 0 }, null)
            .filter { !ai || ServerNames.display(it).ai }
        Triple(nodes.count { !it.isProxy && it.role == ServerRole.NORMAL },
            nodes.count { !it.isProxy && it.role == ServerRole.BYPASS_WHITELIST }, nodes.count { it.isProxy })
    }
    val count = when (pending) {
        ConnectMode.AUTO_HOME -> home
        ConnectMode.AUTO_LTE -> lte
        ConnectMode.AUTO_PROXY -> proxies
        else -> home + lte
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 18.dp, end = 18.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column {
                Text(stringResource(R.string.shortcut_auto), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.servers_auto_any_country), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ThreeGroupSelector(pending, home, lte, home + lte, onSelect = { pending = it })
            Text(stringResource(R.string.auto_groups_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val proxy = pending == ConnectMode.AUTO_PROXY
            Surface(onClick = { pending = ConnectMode.AUTO_PROXY }, shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().semantics { selected = proxy },
                color = if (proxy) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.proxy_label), style = MaterialTheme.typography.titleSmall)
                        Text("SOCKS5 · HTTP · HTTPS", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(serversCount(proxies), style = MaterialTheme.typography.labelMedium)
                    if (proxy) SelectionMark()
                }
            }
            if (showLimit) SubscriptionLimitRow(state.subscriptions, sub) { sub = it }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AutoOption(Modifier.weight(1f), Icons.Rounded.SportsEsports, stringResource(R.string.servers_filter_gaming), games) { games = !games }
                AutoOption(Modifier.weight(1f), Icons.Rounded.AutoAwesome, stringResource(R.string.servers_filter_ai), ai) { ai = !ai }
            }
            if (count == 0) Text(stringResource(R.string.home_err_no_servers_available), color = MaterialTheme.colorScheme.error)
            Button(onClick = { onApply(pending, sub, games, ai) }, enabled = count > 0,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                Text(stringResource(R.string.routing_apply) + "  ·  " + serversCount(count))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AtlasPicker(
    state: VoltaUiState, mode: ConnectMode, aiOnly: Boolean, hideBalancers: Boolean,
    limit: Long?, country: String, onCountry: (String, ConnectMode) -> Unit,
    onDismiss: () -> Unit, onAll: () -> Unit, onServer: (Long) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var chosen by remember(limit) { mutableStateOf<Long?>(null) }
    var expanded by remember(limit, query) { mutableStateOf<String?>(null) }
    val group = if (mode == ConnectMode.MANUAL) ConnectMode.AUTO_HOME_LTE else mode
    val resources = LocalContext.current.resources
    val locale = LocalConfiguration.current.locales[0]
    val countries = remember(state.servers, hideBalancers, limit, mode, locale, aiOnly) {
        val collator = Collator.getInstance(locale)
        state.servers.filter {
            (limit == null || it.subscriptionId == limit) && (!hideBalancers || it.role != ServerRole.AUTO) &&
                (mode == ConnectMode.MANUAL || it.isProxy == (group == ConnectMode.AUTO_PROXY)) &&
                (!aiOnly || ServerNames.display(it).ai) &&
                when (group) {
                    ConnectMode.AUTO_HOME -> it.role == ServerRole.NORMAL
                    ConnectMode.AUTO_LTE -> it.role == ServerRole.BYPASS_WHITELIST
                    else -> true
                }
        }.groupBy { Countries.of(it.remark) }.map { (place, nodes) ->
            Triple(place, Countries.name(resources, place.code), nodes.sortedBy { it.latencyMs.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE })
        }.sortedWith { a, b ->
            val last = (a.first == Countries.UNKNOWN).compareTo(b.first == Countries.UNKNOWN)
            if (last == 0) collator.compare(a.second, b.second) else last
        }
    }
    val rows = remember(countries, query) {
        val term = query.trim()
        countries.mapNotNull { (place, name, nodes) ->
            val matching = if (name.contains(term, true) || place.code.equals(term, true)) nodes else
                nodes.filter { it.remark.contains(term, true) || it.address.contains(term, true) }
            if (matching.isEmpty()) null else Triple(place, name, matching)
        }.map { row -> row to pickerLatency(row.third) }
            .sortedBy { it.second ?: Long.MAX_VALUE }.map { it.first }
    }
    val names = state.subscriptions.associate { it.id to shownSubscriptionName(it) }
    val candidate = chosen?.takeIf { id -> rows.any { row -> row.third.any { it.id == id } } }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(horizontal = 16.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    OutlinedTextField(query, { query = it; chosen = null },
                        Modifier.fillMaxWidth(), singleLine = true, shape = CircleShape,
                        placeholder = { Text(stringResource(R.string.servers_search_hint)) })
                }
                if (query.isBlank()) item(key = "auto-country") {
                    val active = country.isEmpty() && mode != ConnectMode.MANUAL && candidate == null
                    val colors = MaterialTheme.colorScheme
                    Surface(
                        onClick = { onCountry("", group) },
                        modifier = Modifier.fillMaxWidth().semantics { selected = active },
                        shape = RoundedCornerShape(22.dp),
                        color = if (active) colors.primaryContainer else colors.surfaceVariant,
                        contentColor = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        border = androidx.compose.foundation.BorderStroke(1.dp,
                            if (active) colors.primary else colors.outlineVariant)
                    ) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Rounded.Autorenew, null, Modifier.size(40.dp)
                                .background(colors.primary, CircleShape).padding(8.dp), tint = colors.onPrimary)
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.shortcut_auto), style = MaterialTheme.typography.titleMedium)
                                Text(stringResource(R.string.servers_auto_any_country), style = MaterialTheme.typography.bodySmall)
                            }
                            if (active) SelectionMark() else Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
                        }
                    }
                }
                if (rows.isEmpty()) item { Text(stringResource(R.string.servers_nothing_found_text)) }
                rows.forEach { (place, name, nodes) ->
                    val open = expanded == place.code
                    item(key = place.code) {
                        val eligible = remember(nodes) { nodes.filter(ServerClassifier::isAutoCandidate) }
                        val best = eligible.firstOrNull { it.latencyMs > 0 }?.latencyMs
                        val toggle = { expanded = if (open) null else place.code }
                        Row(Modifier.fillMaxWidth().clickable {
                            if (place == Countries.UNKNOWN || eligible.isEmpty()) toggle() else onCountry(place.code, group)
                        }.padding(start = 12.dp).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(place.flag, style = MaterialTheme.typography.headlineSmall)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(name, style = MaterialTheme.typography.titleMedium)
                                Text(serversCount(nodes.size), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (country == place.code) SelectionMark()
                            if (best != null) Column(horizontalAlignment = Alignment.End) {
                                SignalBars(best)
                                Text(stringResource(R.string.servers_from_ms, best), style = MaterialTheme.typography.labelSmall)
                            }
                            IconButton(onClick = toggle) {
                                Icon(Icons.Rounded.ExpandMore, stringResource(if (open) R.string.servers_collapse else R.string.servers_expand),
                                    Modifier.rotate(if (open) 180f else 0f))
                            }
                        }
                    }
                    if (open) items(nodes, key = { it.id }) { node ->
                        val supported = remember(node) { ConfigBuilder.canDial(node) }
                        ServerRow(server = node, selected = node.id == (candidate ?: state.selectedServer?.id),
                            subscriptionName = names[node.subscriptionId].orEmpty(), supported = supported,
                            onClick = { if (supported) chosen = node.id },
                            onLongClick = onAll, inGroup = true)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onAll) { Text(stringResource(R.string.home_tab_servers)) }
                val changed = candidate != null
                Button(modifier = Modifier.weight(1f), onClick = {
                    when {
                        candidate != null -> onServer(candidate)
                        else -> onDismiss()
                    }
                }) { Text(stringResource(if (changed) R.string.routing_save else R.string.routing_close)) }
            }
        }
    }
}
