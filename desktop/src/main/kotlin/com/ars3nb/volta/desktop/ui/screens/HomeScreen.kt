package com.ars3nb.volta.desktop.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import com.ars3nb.volta.core.balancer.AutoBalancer
import com.ars3nb.volta.core.balancer.SubscriptionScope
import com.ars3nb.volta.core.gemini.GeminiChecks
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.desktop.i18n.R
import com.ars3nb.volta.desktop.i18n.stringResource
import com.ars3nb.volta.desktop.ui.components.GeminiHomeLine
import com.ars3nb.volta.desktop.ui.components.VoltaChip
import com.ars3nb.volta.desktop.ui.components.subscriptionColor
import com.ars3nb.volta.desktop.ui.theme.Motion
import com.ars3nb.volta.desktop.ui.theme.rememberReducedMotion
import com.ars3nb.volta.core.server.Countries
import com.ars3nb.volta.core.server.ServerNames
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.SubscriptionEntity
import com.ars3nb.volta.desktop.ConnectPhase
import com.ars3nb.volta.desktop.VoltaUiState
import com.ars3nb.volta.desktop.ui.LocalLang
import com.ars3nb.volta.desktop.ui.LocalStrings
import com.ars3nb.volta.desktop.ui.components.AutoPickCard
import com.ars3nb.volta.desktop.ui.components.ContentMaxWidth
import com.ars3nb.volta.desktop.ui.components.ConnectionHeadline
import com.ars3nb.volta.desktop.ui.components.CountryBadge
import com.ars3nb.volta.desktop.ui.components.LiveMeter
import com.ars3nb.volta.desktop.ui.components.ManualModeStrip
import com.ars3nb.volta.desktop.ui.components.ModeSelector
import com.ars3nb.volta.desktop.ui.components.NetworkStatusCard
import com.ars3nb.volta.desktop.ui.components.PowerButton
import com.ars3nb.volta.desktop.ui.components.ProxyStatus
import com.ars3nb.volta.desktop.ui.components.ScrollPage
import com.ars3nb.volta.desktop.ui.components.SignalBars
import com.ars3nb.volta.desktop.ui.components.SpeedGraph
import com.ars3nb.volta.desktop.ui.components.VoltaCard
import com.ars3nb.volta.desktop.ui.components.countryName
import com.ars3nb.volta.desktop.ui.components.focusOutline
import com.ars3nb.volta.desktop.ui.components.formatDuration
import com.ars3nb.volta.desktop.ui.components.formatExpiry
import com.ars3nb.volta.desktop.ui.components.groupColor
import com.ars3nb.volta.desktop.ui.components.groupLabel
import com.ars3nb.volta.desktop.ui.components.proxyStatus
import com.ars3nb.volta.desktop.ui.components.trafficActivity
import com.ars3nb.volta.desktop.ui.theme.TABULAR
import com.ars3nb.volta.desktop.ui.theme.VoltaTheme
import kotlinx.coroutines.delay
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.stats.TrafficTally
import com.ars3nb.volta.desktop.ui.components.InternetBanner
import com.ars3nb.volta.desktop.ui.components.OpenFluxCaptchaBanner
import com.ars3nb.volta.desktop.ui.components.TrafficCard
import com.ars3nb.volta.desktop.ui.components.UpdateBanner
import com.ars3nb.volta.desktop.ui.components.offersInstall
import com.ars3nb.volta.desktop.update.UpdateState

/** What the home screen can ask for. */
class HomeActions(
    val onToggle: () -> Unit,
    val onSelectMode: (ConnectMode) -> Unit,
    val onOpenServers: () -> Unit,
    val onOpenImport: () -> Unit,
    val onRecheckNetwork: () -> Unit,
    val onLteMissing: () -> Unit,
    val onInstallUpdate: () -> Unit = {},
    val onOpenCaptcha: (String) -> Unit = {},
    val onCaptchaDone: () -> Unit = {},
    /** «Авто по подписке»: the subscription the auto modes pick from; 0: all of them. */
    val onAutoSubscription: (Long) -> Unit = {}
)

/** A pending selection or a refreshed subscription may not match the live connection. */
internal fun VoltaUiState.homeServer(): ServerEntity? = if (isConnected) {
    servers.firstOrNull { it.id == runtime.connectedServerId }
} else selectedServer

/**
 * The home screen, as on Android: the disc and what it needs first (the state in a word,
 * the server it goes through, the auto mode), then the speed, why this server, the
 * network and, new on Windows, what the system proxy is doing.
 */
@Composable
fun HomeScreen(
    state: VoltaUiState,
    actions: HomeActions,
    update: UpdateState = UpdateState.Idle,
    openFlux: OpenFluxRunner.Status = OpenFluxRunner.Status.Idle,
    /** The Gemini checks, for the line under the server in use; null leaves it out. */
    gemini: GeminiChecks? = null
) {
    val s = LocalStrings.current
    val rt = state.runtime
    val mode = state.settings.connectMode
    val phase = rt.phase
    val selected = remember(state.servers, state.isConnected, rt.connectedServerId) { state.homeServer() }
    val lang = LocalLang.current
    val name = remember(selected, lang) { selected?.let { ServerNames.display(it, lang.locale).title } }
    val proxy = state.proxyStatus(s)
    val subscriptionOf = remember(state.subscriptions) { state.subscriptions.associateBy { it.id } }
    // «Авто по подписке»: offered with two subscriptions or more, in an auto mode.
    val limitShown = state.settings.autoBySubscription && state.subscriptions.size >= 2 && mode != ConnectMode.MANUAL
    val limit = SubscriptionScope.effective(
        chosen = state.settings.autoSubscription,
        enabled = state.settings.autoBySubscription,
        mode = mode,
        simpleMode = false,
        subscriptionIds = state.subscriptions.map { it.id }
    )
    // The counts on the mode selector are of the servers the auto pick may use.
    val scoped = remember(state.servers, limit) { SubscriptionScope.pool(state.servers, limit, scope = null) }
    val homeCount = remember(scoped) { AutoBalancer.poolFor(scoped, BalancerScope.NORMAL).size }
    val lteCount = remember(scoped) { AutoBalancer.poolFor(scoped, BalancerScope.BYPASS).size }
    val autoCount = remember(scoped) { AutoBalancer.poolFor(scoped, BalancerScope.ALL).size }
    val working = phase != ConnectPhase.IDLE
    val switching = rt.switching
    // A live tunnel never looks off while it moves: a pick by hand, the guard, or the
    // auto pick choosing again after a mode change all show as "switching".
    val moving = state.isConnected && (switching != null || working) ||
        (switching != null && state.vpnState == VpnConnectionState.CONNECTING)
    val targetName = remember(switching, state.servers, lang) {
        switching?.let { target ->
            state.servers.firstOrNull { it.id == target.serverId }?.let { ServerNames.display(it, lang.locale).title }
                ?: Countries.withoutLeadingFlag(target.name)
        }
    }
    val hasServers = state.servers.isNotEmpty()
    val traffic = remember(state.trafficDays, state.isConnected) {
        TrafficTally.summarize(state.trafficDays, java.time.LocalDate.now())
    }

    // Ticks only while the tunnel is up, so an idle screen costs nothing.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.isConnected) {
        while (state.isConnected) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val viewport = maxHeight
        val gutter = if (maxWidth < 560.dp) 12.dp else 24.dp
        val available = min((maxWidth - gutter * 2).coerceAtLeast(0.dp), ContentMaxWidth)
        val discSize = min(min(available, (viewport * 0.39f).coerceAtLeast(152.dp)), 320.dp)

        ScrollPage(spacing = 12.dp, contentPadding = PaddingValues(start = gutter, end = gutter, bottom = 32.dp)) {
            item(key = "hero") {
                Column(
                    Modifier.fillMaxWidth().heightIn(min = (viewport - PEEK).coerceAtLeast(0.dp)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val address = rt.ipInfo.takeUnless { moving || rt.internet.blocksConnect }
                        TopBar(
                            regime = state.networkRegime,
                            ip = address?.ip,
                            country = address?.let { info ->
                                if (info.countryCode.isNotBlank()) countryName(info.countryCode, LocalLang.current, s)
                                else info.country
                            },
                            onAdd = actions.onOpenImport.takeIf { hasServers }
                        )
                        // As on Android: no network, a check OpenFlux waits for, a newer build.
                        if (state.settings.tunEnabled) {
                            Text(stringResource(R.string.desktop_tun), style = MaterialTheme.typography.labelLarge)
                            if (state.settings.tunBypassProcesses.isNotEmpty()) {
                                Text(stringResource(R.string.desktop_tun_bypass), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        InternetBanner(rt.internet)
                        (openFlux as? OpenFluxRunner.Status.Captcha)?.let { captcha ->
                            OpenFluxCaptchaBanner(
                                captcha,
                                onOpen = { actions.onOpenCaptcha(captcha.url) },
                                onDone = actions.onCaptchaDone
                            )
                        }
                        if (update.offersInstall) UpdateBanner(update, onInstall = actions.onInstallUpdate)
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(vertical = 8.dp)) {
                        PowerButton(
                            state = state.vpnState,
                            working = working && !moving,
                            enabled = hasServers || state.isConnected,
                            onClick = actions.onToggle,
                            modifier = Modifier.focusOutline(CircleShape),
                            size = discSize,
                            activity = trafficActivity(rt.traffic),
                            switching = moving
                        )
                        if (!state.isConnected || !rt.internet.blocksConnect) ConnectionHeadline(
                            state = state.vpnState,
                            phaseCaption = phase.caption(s),
                            serverName = name ?: if (state.isConnected) stringResource(R.string.home_err_server_not_found) else "",
                            idleCaption = if (hasServers) s.tapToConnect else s.addSubscriptionFirst,
                            switchingTo = if (moving) targetName.orEmpty() else null
                        )
                        AnimatedVisibility(
                            // Up while it switches: the tunnel and its clock carry on.
                            visible = state.isConnected && (!working || moving),
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            LiveMeter(
                                uptimeText = formatDuration(if (rt.connectedSince > 0) now - rt.connectedSince else 0),
                                traffic = rt.traffic,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                        if (gemini != null) {
                            GeminiHomeLine(gemini, liveId = rt.connectedServerId.takeIf { state.isConnected && switching == null })
                        }
                        AnimatedVisibility(
                            visible = rt.error != null && !state.isConnected && !working,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            Text(
                                rt.error.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = VoltaTheme.palette.poor,
                                textAlign = TextAlign.Center,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 10.dp, start = 12.dp, end = 12.dp)
                            )
                        }
                    }

                    if (hasServers || state.isConnected) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (proxy != null) ProxyCard(proxy)
                            ServerCapsule(
                                server = selected,
                                subscription = selected?.subscriptionId?.let { subscriptionOf[it] },
                                manual = mode == ConnectMode.MANUAL,
                                missing = state.isConnected && selected == null,
                                onClick = actions.onOpenServers,
                                switching = moving
                            )
                            ModeSelector(
                                mode = mode,
                                homeCount = homeCount,
                                lteCount = lteCount,
                                totalCount = autoCount,
                                onSelect = actions.onSelectMode,
                                onLteMissing = actions.onLteMissing
                            )
                            AnimatedVisibility(
                                visible = limitShown,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically()
                            ) {
                                SubscriptionLimitRow(
                                    subscriptions = state.subscriptions,
                                    chosen = limit ?: 0L,
                                    onChoose = actions.onAutoSubscription
                                )
                            }
                            AnimatedVisibility(visible = mode == ConnectMode.MANUAL) {
                                ManualModeStrip(serverName = "", onBackToAuto = { actions.onSelectMode(ConnectMode.AUTO_HOME_LTE) })
                            }
                        }
                    } else {
                        FirstSubscription(actions.onOpenImport)
                    }
                }
            }

            if (hasServers) {
                item(key = "speed") {
                    AnimatedVisibility(
                        visible = state.isConnected,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        SpeedGraph(rt.speed, totals = rt.traffic)
                    }
                }
                // Shown once anything has gone through the VPN, connected or not.
                if (!traffic.isEmpty) {
                    item(key = "traffic") { TrafficCard(traffic) }
                }
                item(key = "pick") {
                    val pick = rt.pick
                    AnimatedVisibility(
                        visible = pick != null && mode != ConnectMode.MANUAL && !working && !moving,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        pick?.let { AutoPickCard(it) }
                    }
                }
                if (lteCount > 0) {
                    item(key = "network") {
                        NetworkStatusCard(regime = state.networkRegime, onRecheck = actions.onRecheckNetwork)
                    }
                }
            }
        }
    }
}

/** How much of the details shows under the first screenful. */
private val PEEK = 44.dp

@Composable
private fun TopBar(regime: NetworkRegime, ip: String?, country: String?, onAdd: (() -> Unit)?) {
    val palette = VoltaTheme.palette
    val scheme = MaterialTheme.colorScheme
    val s = LocalStrings.current
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Volta", style = MaterialTheme.typography.headlineSmall, color = scheme.onBackground)
                val (label, color) = when (regime) {
                    NetworkRegime.OPEN -> s.modeHome to palette.home
                    NetworkRegime.WHITELIST_ONLY -> s.modeLte to palette.lte
                    NetworkRegime.BLOCKED -> s.regimeNoNetwork to palette.poor
                    NetworkRegime.UNKNOWN -> "" to Color.Transparent
                }
                AnimatedVisibility(visible = label.isNotBlank(), enter = fadeIn(), exit = fadeOut()) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium,
                        color = color,
                        modifier = Modifier
                            .padding(start = 10.dp)
                            .clip(CircleShape)
                            .background(color.copy(alpha = 0.15f))
                            .padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }
            // The address the internet sees right now: the server's while connected.
            AnimatedContent(
                targetState = listOfNotNull(country?.takeIf { it.isNotBlank() }, ip?.takeIf { it.isNotBlank() }).joinToString(", "),
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "exit"
            ) { line ->
                Text(
                    line,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TABULAR),
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (onAdd != null) {
            Surface(onClick = onAdd, shape = CircleShape, color = scheme.surface, modifier = Modifier.size(44.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Add, contentDescription = s.addSubscriptionOrServer)
                }
            }
        }
    }
}

/** The server the tunnel goes through. Clicking it opens the list. */
@Composable
private fun ServerCapsule(
    server: ServerEntity?,
    subscription: SubscriptionEntity?,
    manual: Boolean,
    missing: Boolean,
    onClick: () -> Unit,
    switching: Boolean = false
) {
    val palette = VoltaTheme.palette
    val scheme = MaterialTheme.colorScheme
    val s = LocalStrings.current
    val still = rememberReducedMotion()
    val shape = RoundedCornerShape(28.dp)
    Surface(onClick = onClick, shape = shape, color = scheme.surface, modifier = Modifier.fillMaxWidth().focusOutline(shape)) {
        Row(Modifier.padding(start = 8.dp, end = 10.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            AnimatedContent(
                targetState = server,
                contentKey = { it?.id },
                transitionSpec = {
                    if (still) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else {
                        (slideInVertically(Motion.settle()) { it } + fadeIn(Motion.settle())) togetherWith
                            (slideOutVertically(Motion.settle()) { -it } + fadeOut(Motion.settle()))
                    }
                },
                modifier = Modifier.weight(1f),
                label = "server"
            ) { shown ->
                ServerIdentity(shown, subscription?.takeIf { it.id == shown?.subscriptionId }, manual, missing)
            }
            val ms = server?.let { it.ewmaMs.takeIf { v -> v >= 0 } ?: it.latencyMs } ?: -1
            // While the tunnel moves, a small ring stands where the figure will be.
            AnimatedContent(
                targetState = if (switching) -2L else ms,
                transitionSpec = {
                    if (still) EnterTransition.None togetherWith ExitTransition.None
                    else fadeIn(Motion.settle()) togetherWith fadeOut(Motion.settle())
                },
                label = "capsuleFigure"
            ) { figure ->
                when {
                    figure == -2L -> CircularProgressIndicator(
                        Modifier.padding(horizontal = 6.dp).size(18.dp),
                        strokeWidth = 2.dp,
                        color = scheme.primary
                    )
                    figure >= 0 -> Column(horizontalAlignment = Alignment.End) {
                        SignalBars(figure)
                        Text(
                            s.ms(figure),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR),
                            color = palette.latency(figure)
                        )
                    }
                    else -> Spacer(Modifier.size(0.dp))
                }
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = scheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ServerIdentity(server: ServerEntity?, subscription: SubscriptionEntity?, manual: Boolean, missing: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val s = LocalStrings.current
    val lang = LocalLang.current
    val display = remember(server, lang) { server?.let { ServerNames.display(it, lang.locale) } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        CountryBadge(server?.let { Countries.of(it.remark).code } ?: Countries.UNKNOWN_CODE, size = 44.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            if (server != null && display != null) {
                // Reserve the suffix and purpose marks before ellipsizing a long name.
                val suffix = display.number?.let { " №$it" }.orEmpty()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        display.title.removeSuffix(suffix), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                    )
                    if (suffix.isNotEmpty()) Text(suffix, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    if (display.ai) Text(
                        stringResource(R.string.routing_app_set_ai), style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary, modifier = Modifier.padding(start = 6.dp)
                    )
                    if (display.gaming) Icon(
                        Icons.Rounded.SportsEsports, stringResource(R.string.servers_filter_gaming), tint = scheme.primary,
                        modifier = Modifier.padding(start = 6.dp).size(18.dp)
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val (label, home) = groupLabel(server.role, s)
                    Text(label, style = MaterialTheme.typography.labelMedium, color = groupColor(home))
                    Text(display.details, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                subscription?.let { sub ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (sub.name.isNotBlank()) Text(
                            sub.name, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        if (sub.expireAt > 0) Text(
                            formatExpiry(sub.expireAt), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                Text(
                    when {
                        missing -> stringResource(R.string.home_err_server_not_found)
                        manual -> s.serverNotChosen
                        else -> s.fastestServer
                    },
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    if (manual || missing) s.openListToChoose else s.willFindOnConnect,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * «Авто по подписке»: which subscriptions the auto mode picks from. One compact row of
 * chips under the mode selector, all of them first; scrolls sideways when long.
 */
@Composable
private fun SubscriptionLimitRow(
    subscriptions: List<SubscriptionEntity>,
    chosen: Long,
    onChoose: (Long) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            stringResource(R.string.home_auto_scope_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp)
        )
        VoltaChip(
            text = stringResource(R.string.servers_all_subscriptions),
            selected = chosen == 0L,
            onClick = { onChoose(0L) }
        )
        subscriptions.forEach { sub ->
            VoltaChip(
                text = sub.name,
                selected = chosen == sub.id,
                onClick = { onChoose(if (chosen == sub.id) 0L else sub.id) },
                accent = subscriptionColor(sub)
            )
        }
    }
}

/** No servers yet: the one thing to do. */
@Composable
private fun FirstSubscription(onOpenImport: () -> Unit) {
    val s = LocalStrings.current
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            s.firstSubscriptionText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        Spacer(Modifier.height(14.dp))
        Button(onClick = onOpenImport, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(s.addSubscription, style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** Windows only: where the traffic goes in, for apps that don't follow the system proxy. */
@Composable
private fun ProxyCard(proxy: ProxyStatus) {
    val scheme = MaterialTheme.colorScheme
    VoltaCard(contentPadding = 12, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Rounded.SettingsEthernet,
                null,
                tint = if (proxy.mismatch) VoltaTheme.palette.fair else scheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(proxy.title, style = MaterialTheme.typography.titleSmall)
                Text(
                    proxy.ports,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = TABULAR),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (proxy.mismatch) Text(stringResource(R.string.desktop_proxy_mismatch), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
