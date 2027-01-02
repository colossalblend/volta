package com.ars3nb.volta.ui.screens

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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ars3nb.volta.R
import com.ars3nb.volta.core.server.ServerNames
import com.ars3nb.volta.core.server.ServerPresentation
import com.ars3nb.volta.core.balancer.SubscriptionScope
import com.ars3nb.volta.core.locale.UiText
import com.ars3nb.volta.core.locale.asString
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.stats.TrafficSummary
import com.ars3nb.volta.core.update.UpdateState
import com.ars3nb.volta.core.vpn.InternetCheck
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.core.ping.LiveCheck
import com.ars3nb.volta.core.ping.displayPing
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.ars3nb.volta.data.model.SubscriptionEntity
import com.ars3nb.volta.data.model.SwitchTarget
import com.ars3nb.volta.data.model.TrafficStats
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.ui.ConnectPhase
import com.ars3nb.volta.ui.PickSummary
import com.ars3nb.volta.ui.SpeedHistory
import com.ars3nb.volta.ui.VoltaUiState
import com.ars3nb.volta.ui.GeminiViewModel
import com.ars3nb.volta.ui.VoltaViewModel
import com.ars3nb.volta.ui.collectQuietState
import com.ars3nb.volta.ui.components.AutoPickCard
import com.ars3nb.volta.ui.components.CardShape
import com.ars3nb.volta.ui.components.ConnectionHeadline
import com.ars3nb.volta.ui.components.LiveMeter
import com.ars3nb.volta.ui.components.ManualModeStrip
import com.ars3nb.volta.ui.components.ModeSelector
import com.ars3nb.volta.ui.components.NetworkStatusCard
import com.ars3nb.volta.ui.components.OpenFluxCaptchaBanner
import com.ars3nb.volta.ui.components.PowerButton
import com.ars3nb.volta.ui.components.SignalBars
import com.ars3nb.volta.ui.components.SpeedGraph
import com.ars3nb.volta.ui.components.TrafficCard
import com.ars3nb.volta.ui.components.UpdateBanner
import com.ars3nb.volta.ui.components.VoltaChip
import com.ars3nb.volta.ui.components.subscriptionColor
import com.ars3nb.volta.ui.components.GeminiHomeLine
import com.ars3nb.volta.ui.components.InternetBanner
import com.ars3nb.volta.ui.components.flagOf
import com.ars3nb.volta.ui.components.formatDuration
import com.ars3nb.volta.ui.components.formatLatency
import com.ars3nb.volta.ui.components.screenResources
import com.ars3nb.volta.ui.components.groupColor
import com.ars3nb.volta.ui.components.groupLabel
import com.ars3nb.volta.ui.components.offersInstall
import com.ars3nb.volta.ui.components.rememberInternetStatus
import com.ars3nb.volta.ui.components.trafficActivity
import com.ars3nb.volta.ui.components.transportLabel
import com.ars3nb.volta.ui.theme.Motion
import com.ars3nb.volta.ui.theme.TABULAR
import com.ars3nb.volta.ui.theme.VoltaTheme
import com.ars3nb.volta.ui.theme.rememberReducedMotion
import com.ars3nb.volta.ui.share.BleReceiveSheet
import com.ars3nb.volta.ui.share.rememberBleShareAvailable
import com.ars3nb.volta.ui.tv.LocalTv
import com.ars3nb.volta.ui.tv.StartFocus
import com.ars3nb.volta.ui.tv.focusRing
import kotlinx.coroutines.delay
import com.ars3nb.volta.ui.components.shownServerName
import com.ars3nb.volta.ui.components.shownProfileName
import com.ars3nb.volta.ui.components.shownSubscriptionName
import com.ars3nb.volta.ui.components.shownIpCountry

@Composable
fun HomeScreen(
    vm: VoltaViewModel,
    onOpenServers: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenRouting: () -> Unit
) {
    val state by vm.collectQuietState()
    val selectedId = state.selectedServer?.id
    val livePing by androidx.compose.runtime.key(selectedId) {
        remember(vm, selectedId) {
            vm.sweep.map { board -> selectedId?.let { board.cell(it) } }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = selectedId?.let { vm.sweep.value.cell(it) })
    }
    val live = vm.uiState.collectAsStateWithLifecycle()
    val mode by vm.connectMode.collectAsStateWithLifecycle()
    val gaming by vm.gaming.collectAsStateWithLifecycle()
    val classic by vm.classic.collectAsStateWithLifecycle()
    val country by vm.autoCountry.collectAsStateWithLifecycle()
    val aiOnly by vm.aiOnly.collectAsStateWithLifecycle()
    val hideBalancers by vm.hideBalancers.collectAsStateWithLifecycle()
    val measured by vm.measuredDecision.collectAsStateWithLifecycle()
    val spread = remember(measured, selectedId) {
        measured?.ranked?.firstOrNull { it.server.id == selectedId && it.confirmed && it.successfulSamples >= 2 }?.jitterMs
    }
    val phase by vm.connectPhase.collectAsStateWithLifecycle()
    val speed = vm.speedHistory.collectAsStateWithLifecycle()
    val pick by vm.pickSummary.collectAsStateWithLifecycle()
    val update by vm.updateState.collectAsStateWithLifecycle()
    val openFlux by vm.openFluxStatus.collectAsStateWithLifecycle()
    val traffic by vm.trafficSummary.collectAsStateWithLifecycle()
    val switching by vm.switching.collectAsStateWithLifecycle()
    val bySubscription by vm.autoBySubscription.collectAsStateWithLifecycle()
    val autoSubscription by vm.autoSubscription.collectAsStateWithLifecycle()
    val internet by rememberInternetStatus()
    // On a TV with nothing set up yet, a phone nearby can send the subscription.
    val bluetooth = rememberBleShareAvailable()
    val receiveOnTv = LocalTv.current && bluetooth
    var receiving by remember { mutableStateOf(false) }
    val gemini = viewModel<GeminiViewModel>()

    HomeContent(
        atlas = !classic && !LocalTv.current,
        country = country,
        aiOnly = aiOnly,
        onAutoOptions = vm::applyAutoOptions,
        onCountry = vm::selectCountry,
        hideBalancers = hideBalancers,
        onServer = vm::selectServer,
        state = state,
        livePing = livePing,
        mode = mode,
        phase = phase,
        speed = remember(speed) { speed.value },
        liveSpeed = { speed.value },
        liveTraffic = { live.value.traffic },
        pick = pick,
        update = update,
        openFlux = openFlux,
        traffic = traffic,
        internet = internet,
        switching = switching,
        autoBySubscription = bySubscription,
        autoSubscription = autoSubscription,
        onAutoSubscription = vm::setAutoSubscription,
        gaming = gaming,
        onGaming = vm::setGaming,
        spreadMs = spread,
        onToggle = vm::toggleConnect,
        onSelectMode = vm::setConnectMode,
        onOpenServers = onOpenServers,
        onOpenImport = onOpenImport,
        onOpenRouting = onOpenRouting,
        onRecheckNetwork = vm::runStartupProbesForce,
        onInstallUpdate = vm::installUpdate,
        onLteMissing = {
            vm.showMessage(UiText.of(R.string.home_lte_missing))
        },
        onReceiveBluetooth = if (receiveOnTv) {
            { receiving = true }
        } else null,
        gemini = { GeminiHomeLine(gemini) }
    )
    if (receiving) {
        BleReceiveSheet(
            onAdd = { text -> vm.importLink(text) },
            onDismiss = { receiving = false }
        )
    }
}

/**
 * The home screen as a function of its state, so it can be drawn without a view model.
 *
 * The first screenful is the disc and what it needs: the state in a word, the server it
 * goes through and the auto mode. Everything else (speed, why this server, the network
 * check, routing) waits below; its top edge peeks out so it's clear there is more.
 */
@Composable
fun HomeContent(
    state: VoltaUiState,
    mode: ConnectMode,
    phase: ConnectPhase,
    speed: SpeedHistory,
    pick: PickSummary?,
    update: UpdateState,
    openFlux: OpenFluxRunner.Status,
    traffic: TrafficSummary = TrafficSummary(),
    /** A fixed clock for screenshots; null ticks live, inside the uptime meter only. */
    now: Long? = null,
    internet: InternetCheck.Status = InternetCheck.Status.OK,
    onToggle: () -> Unit,
    onSelectMode: (ConnectMode) -> Unit,
    onOpenServers: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenRouting: () -> Unit,
    onRecheckNetwork: () -> Unit,
    onInstallUpdate: () -> Unit,
    onLteMissing: () -> Unit = {},
    /** «Получить по Bluetooth» under «add a subscription» (on a TV); null hides it. */
    onReceiveBluetooth: (() -> Unit)? = null,
    /** A live tunnel on its way to another node (see VoltaViewModel.switching). */
    switching: SwitchTarget? = null,
    /** «Авто по подпискам» is on: the auto modes may be limited to one subscription. */
    autoBySubscription: Boolean = false,
    /** The subscription the auto modes pick from; 0: all of them. */
    autoSubscription: Long = 0,
    onAutoSubscription: (Long) -> Unit = {},
    gaming: Boolean = false,
    onGaming: (Boolean) -> Unit = {},
    spreadMs: Long? = null,
    atlas: Boolean = false,
    country: String = "",
    aiOnly: Boolean = false,
    onAutoOptions: (ConnectMode, Long, Boolean, Boolean) -> Unit = { _, _, _, _ -> },
    onCountry: (String, ConnectMode) -> Unit = { _, _ -> },
    hideBalancers: Boolean = true,
    onServer: (Long) -> Unit = {},
    livePing: LiveCheck? = null,
    /** The Gemini line for the server in use (GeminiHomeLine); null leaves it out. */
    gemini: (@Composable () -> Unit)? = null,
    liveSpeed: () -> SpeedHistory = { speed },
    liveTraffic: () -> TrafficStats = { state.traffic }
) {
    val selected = state.selectedServer
    val presentation = selected?.let { rememberHomeServer(it) }
    val target = switching?.let { move ->
        if (selected?.id == move.serverId) presentation else remember(move, state.servers) {
            state.servers.firstOrNull { it.id == move.serverId }
        }?.let { rememberHomeServer(it) }
    }
    val subscriptionOf = remember(state.subscriptions) { state.subscriptions.associateBy { it.id } }
    // The choice is offered with two subscriptions or more, in an auto mode.
    val pickerMode = if (atlas && mode == ConnectMode.MANUAL) ConnectMode.AUTO_HOME_LTE else mode
    val limitShown = autoBySubscription && state.subscriptions.size >= 2 && pickerMode != ConnectMode.MANUAL
    val limit = remember(autoSubscription, autoBySubscription, pickerMode, subscriptionOf) {
        SubscriptionScope.effective(
            chosen = autoSubscription,
            enabled = autoBySubscription,
            mode = pickerMode,
            simpleMode = false,
            subscriptionIds = subscriptionOf.keys
        )
    }
    // SubscriptionScope already checks eligibility, including provider balancers.
    val (homeCount, lteCount, proxyCount) = remember(state.servers, limit) {
        val scoped = SubscriptionScope.pool(state.servers, limit, scope = null)
        val home = scoped.count { !it.isProxy && it.role == ServerRole.NORMAL }
        val proxies = scoped.count { it.isProxy }
        Triple(home, scoped.size - home - proxies, proxies)
    }
    val working = phase != ConnectPhase.IDLE
    // A live tunnel never looks off while it moves: a pick by hand, the guard, or the
    // auto pick choosing again after a mode change all show as "switching".
    val moving = state.isConnected && (switching != null || working) ||
        (switching != null && state.vpnState == VpnConnectionState.CONNECTING)
    val hasServers = state.servers.isNotEmpty()
    var picker by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    if (atlas && options && hasServers) {
        AtlasAutoOptions(state, pickerMode, limitShown, limit, gaming, aiOnly,
            onDismiss = { options = false }, onApply = { next, sub, games, ai ->
                options = false
                onAutoOptions(next, if (limitShown) sub else autoSubscription, games, ai)
            })
    }
    if (atlas && picker && hasServers) {
        AtlasPicker(state, mode, aiOnly, hideBalancers,
            limit = limit, country = country, onCountry = { code, group -> picker = false; onCountry(code, group) },
            onDismiss = { picker = false }, onAll = { picker = false; onOpenServers() },
            onServer = { picker = false; onServer(it) })
    }
    // Must stay tappable while connected, otherwise a server that vanished under the
    // tunnel leaves no way to turn the VPN off.
    val discEnabled = hasServers || state.isConnected || working || state.vpnState == VpnConnectionState.CONNECTING

    // On a TV the remote starts on the disc, or on "add a subscription" while there is
    // nothing to connect to. The servers load a moment after the screen opens.
    val startFocus = remember { FocusRequester() }
    StartFocus(startFocus, target = discEnabled, settled = discEnabled)

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val viewport = maxHeight
        if (atlas) AtlasGlobe(state.isConnected, selected?.remark, working)
        val discSize = min(min(maxWidth * 0.92f, viewport * 0.47f), 380.dp)

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "hero") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = if (atlas) viewport - 12.dp else viewport - PEEK)
                        .statusBarsPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        TopBar(
                            regime = state.networkRegime,
                            ip = state.ipInfo?.ip,
                            country = shownIpCountry(state.ipInfo),
                            onAdd = onOpenImport.takeIf { hasServers }
                        )
                        InternetBanner(internet)
                        (openFlux as? OpenFluxRunner.Status.Captcha)?.let { OpenFluxCaptchaBanner(it) }
                        if (update.offersInstall) UpdateBanner(update, onInstall = onInstallUpdate)
                    }

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(vertical = 8.dp)
                    ) {
                        if (atlas) AtlasPower(
                            state.vpnState, working, moving, phase, discEnabled, onToggle,
                            if (discEnabled) Modifier.focusRequester(startFocus) else Modifier
                        ) else {
                            PowerButton(
                                state = state.vpnState,
                                working = working,
                                enabled = discEnabled,
                                onClick = onToggle,
                                size = discSize,
                                activity = if (state.isConnected && !rememberReducedMotion()) trafficActivity(liveTraffic()) else 0f,
                                switching = moving,
                                modifier = if (discEnabled) Modifier.focusRequester(startFocus) else Modifier
                            )
                            ConnectionHeadline(
                                state = state.vpnState,
                                phaseCaption = if (phase.caption != 0) stringResource(phase.caption) else "",
                                serverName = presentation?.let { shownServerName(it) }.orEmpty(),
                                idleCaption = if (hasServers) {
                                    stringResource(R.string.home_tap_disc)
                                } else {
                                    stringResource(R.string.home_add_subscription_first)
                                },
                                switchingTo = if (moving) target?.let { shownServerName(it) }
                                    ?: switching?.let { shownServerName(it.name) }.orEmpty() else null
                            )
                        }
                        AnimatedVisibility(
                            // Up while it switches: the tunnel and its clock carry on.
                            visible = state.isConnected && (!working || moving),
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically()
                        ) {
                            UptimeMeter(
                                connectedSince = state.connectedSince,
                                fixedNow = now,
                                traffic = liveTraffic(),
                                tiles = atlas,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                        gemini?.invoke()
                        val still = rememberReducedMotion()
                        AnimatedVisibility(
                            visible = state.error != null && !state.isConnected && !working,
                            enter = if (still) EnterTransition.None else fadeIn() + slideInVertically { it / 3 },
                            exit = if (still) ExitTransition.None else fadeOut() + shrinkVertically()
                        ) {
                            if (atlas) AtlasError(state.error?.asString().orEmpty(), discEnabled, onToggle)
                            else Text(
                                state.error?.asString().orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = VoltaTheme.palette.poor,
                                textAlign = TextAlign.Center,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 10.dp, start = 12.dp, end = 12.dp)
                            )
                        }
                    }

                    if (hasServers) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (atlas) AtlasAutoBar(mode, country, gaming, aiOnly) { options = true }
                            ServerCapsule(
                                server = selected,
                                livePing = livePing,
                                spreadMs = spreadMs.takeIf { gaming && state.isConnected && mode != ConnectMode.MANUAL },
                                presentation = presentation,
                                subscription = selected?.subscriptionId?.let { subscriptionOf[it] },
                                manual = mode == ConnectMode.MANUAL,
                                onClick = if (atlas) ({ picker = true }) else onOpenServers,
                                switching = moving
                            )
                            if (!atlas) {
                                ModeSelector(
                                    mode = mode,
                                    homeCount = homeCount,
                                    lteCount = lteCount,
                                    totalCount = homeCount + lteCount,
                                    onSelect = onSelectMode,
                                    onLteMissing = onLteMissing
                                )
                                if (proxyCount > 0 || mode == ConnectMode.AUTO_PROXY) VoltaChip(
                                    text = stringResource(R.string.auto_proxy) + " · " + proxyCount,
                                    selected = mode == ConnectMode.AUTO_PROXY,
                                    onClick = { onSelectMode(ConnectMode.AUTO_PROXY) }
                                )
                                if (mode != ConnectMode.MANUAL) {
                                    VoltaChip(
                                        text = stringResource(R.string.servers_filter_gaming),
                                        selected = gaming,
                                        onClick = { onGaming(!gaming) }
                                    )
                                }
                                AnimatedVisibility(
                                    visible = limitShown,
                                    enter = fadeIn() + expandVertically(),
                                    exit = fadeOut() + shrinkVertically()
                                ) {
                                    SubscriptionLimitRow(
                                        subscriptions = state.subscriptions,
                                        chosen = limit ?: 0L,
                                        onChoose = onAutoSubscription
                                    )
                                }
                                AnimatedVisibility(visible = mode == ConnectMode.MANUAL) {
                                    // The capsule above already names the server.
                                    ManualModeStrip(
                                        serverName = "",
                                        onBackToAuto = { onSelectMode(ConnectMode.AUTO_HOME_LTE) }
                                    )
                                }
                            }
                        }
                    } else {
                        FirstSubscription(
                            onOpenImport,
                            if (discEnabled) Modifier else Modifier.focusRequester(startFocus),
                            onReceiveBluetooth
                        )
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
                        SpeedGraph(liveSpeed(), totals = liveTraffic())
                    }
                }

                // Shown once anything has gone through the VPN, connected or not.
                if (!traffic.isEmpty) {
                    item(key = "traffic") { TrafficCard(traffic) }
                }

                item(key = "pick") {
                    AnimatedVisibility(
                        visible = pick != null && mode != ConnectMode.MANUAL && !working,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        pick?.let { AutoPickCard(it) }
                    }
                }

                // The site check only chooses between Home and LTE; with no LTE server
                // there is nothing to choose, so neither the check nor its card.
                if (lteCount > 0) {
                    item(key = "network") {
                        NetworkStatusCard(
                            regime = state.networkRegime,
                            probes = state.probes,
                            onRecheck = onRecheckNetwork
                        )
                    }
                }

                item(key = "routing") {
                    RoutingRow(
                        name = selected?.subscriptionId
                            ?.let { subscriptionOf[it] }
                            ?.let { sub -> routingFor(sub, state.routingProfiles) }
                            ?.let { shownProfileName(it) }
                            ?: state.routingProfiles
                                .firstOrNull { it.isActive && it.sourceSubscriptionId == null }
                                ?.let { shownProfileName(it) }.orEmpty(),
                        onClick = onOpenRouting
                    )
                }
            }
        }
    }
}

/** How much of the details shows under the first screenful. */
private val PEEK = 44.dp

/**
 * The live meter with its own once-a-second clock, so the tick redraws only this line and
 * not the whole home screen. It runs only while the meter is shown (the tunnel is up).
 */
@Composable
private fun UptimeMeter(connectedSince: Long, fixedNow: Long?, traffic: TrafficStats, modifier: Modifier, tiles: Boolean) {
    var ticking by remember { mutableLongStateOf(System.currentTimeMillis()) }
    if (fixedNow == null && connectedSince > 0) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle, connectedSince) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    ticking = System.currentTimeMillis()
                    delay(1000)
                }
            }
        }
    }
    val now = fixedNow ?: ticking
    LiveMeter(
        uptimeText = formatDuration(if (connectedSince > 0) now - connectedSince else 0),
        tiles = tiles,
        traffic = traffic,
        modifier = modifier
    )
}

@Composable
private fun TopBar(regime: NetworkRegime, ip: String?, country: String?, onAdd: (() -> Unit)?) {
    val palette = VoltaTheme.palette
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Volta", style = MaterialTheme.typography.headlineSmall, color = scheme.onBackground)
                val (label, color) = when (regime) {
                    NetworkRegime.OPEN -> "Standard" to palette.home
                    NetworkRegime.WHITELIST_ONLY -> "LTE" to palette.lte
                    NetworkRegime.BLOCKED -> stringResource(R.string.home_regime_no_network) to palette.poor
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
                targetState = listOfNotNull(country?.takeIf { it.isNotBlank() }, ip?.takeIf { it.isNotBlank() })
                    .joinToString(", "),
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
            Surface(
                onClick = onAdd,
                shape = CircleShape,
                color = scheme.surface,
                modifier = Modifier.size(44.dp).focusRing(CircleShape)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.home_add_description))
                }
            }
        }
    }
}

@Composable
internal fun rememberHomeServer(server: ServerEntity): ServerPresentation {
    val locale = LocalConfiguration.current.locales[0] ?: java.util.Locale.getDefault()
    return remember(server.remark, server.protocol, server.network, server.security, locale) {
        ServerNames.display(server, locale)
    }
}

/** The server the tunnel goes through. Tapping it opens the list. */
@Composable
private fun ServerCapsule(
    server: ServerEntity?,
    livePing: LiveCheck?,
    spreadMs: Long?,
    presentation: ServerPresentation?,
    subscription: SubscriptionEntity?,
    manual: Boolean,
    onClick: () -> Unit,
    switching: Boolean = false
) {
    val palette = VoltaTheme.palette
    val scheme = MaterialTheme.colorScheme
    val still = rememberReducedMotion()
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(28.dp),
        color = scheme.surface,
        modifier = Modifier.fillMaxWidth().focusRing(RoundedCornerShape(28.dp))
    ) {
        Row(
            Modifier.padding(start = 8.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // A new node rolls in from below, so an automatic switch is noticed.
            AnimatedContent(
                targetState = remember(server?.id, server?.remark, presentation, server?.role, subscription, manual) {
                    CapsuleIdentity(server, presentation, subscription, manual)
                },
                contentKey = { it.server?.id },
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
                ServerIdentity(shown.server, shown.presentation, shown.subscription, shown.manual)
            }
            val ms = server?.displayPing(livePing) ?: -1L
            // While the tunnel moves, a small ring stands where the figure will be.
            AnimatedContent(
                targetState = if (switching) -2L else ms,
                contentKey = { it.coerceAtMost(0L) },
                transitionSpec = {
                    if (still) EnterTransition.None togetherWith ExitTransition.None
                    else fadeIn(Motion.settle()) togetherWith fadeOut(Motion.settle())
                },
                label = "capsuleFigure"
            ) { figure ->
                when {
                    figure == -2L && still -> Text("…", color = scheme.primary)
                    figure == -2L -> CircularProgressIndicator(
                        Modifier.padding(horizontal = 6.dp).size(18.dp),
                        strokeWidth = 2.dp,
                        color = scheme.primary
                    )
                    figure >= 0 -> Column(horizontalAlignment = Alignment.End) {
                        SignalBars(figure)
                        Text(
                            formatLatency(screenResources(), figure),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR),
                            color = palette.latency(figure)
                        )
                        if (spreadMs != null) Text("Δ ${formatLatency(screenResources(), spreadMs)}",
                            style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                    else -> Spacer(Modifier.size(0.dp))
                }
            }
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                null,
                tint = scheme.onSurfaceVariant
            )
        }
    }
}

private data class CapsuleIdentity(
    val server: ServerEntity?, val presentation: ServerPresentation?,
    val subscription: SubscriptionEntity?, val manual: Boolean
)

@Composable
private fun ServerIdentity(server: ServerEntity?, presentation: ServerPresentation?, subscription: SubscriptionEntity?, manual: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(scheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Text(remember(server?.remark) { server?.let { flagOf(it.remark) } ?: "🌐" }, fontSize = 22.sp)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                when {
                    presentation != null -> shownServerName(presentation)
                    manual -> stringResource(R.string.home_server_none)
                    else -> stringResource(R.string.home_server_fastest)
                },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis
            )
            if (server != null && presentation != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (presentation.ai) Text("AI", style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold, color = scheme.primary)
                    if (presentation.gaming) Icon(Icons.Rounded.SportsEsports, stringResource(R.string.servers_filter_gaming),
                        Modifier.size(16.dp), tint = scheme.tertiary)
                    Text(transportLabel(server, presentation), style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (label, home) = groupLabel(server.role)
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium,
                        color = groupColor(home)
                    )
                    subscription?.name?.takeIf { it.isNotBlank() }?.let { shownSubscriptionName(it) }?.let { name ->
                        Spacer(Modifier.width(8.dp))
                        Text(
                            name,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Text(
                    stringResource(if (manual) R.string.home_server_open_list else R.string.home_server_on_connect),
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
internal fun SubscriptionLimitRow(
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
                text = shownSubscriptionName(sub),
                selected = chosen == sub.id,
                onClick = { onChoose(if (chosen == sub.id) 0L else sub.id) },
                accent = subscriptionColor(sub)
            )
        }
    }
}

/** No servers yet: the one thing to do. */
@Composable
private fun FirstSubscription(
    onOpenImport: () -> Unit,
    buttonModifier: Modifier = Modifier,
    onReceiveBluetooth: (() -> Unit)? = null
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            stringResource(R.string.home_first_subscription),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onOpenImport,
            modifier = buttonModifier
                .fillMaxWidth()
                .height(52.dp)
                // Cream, not copper: the button itself is copper.
                .focusRing(CircleShape, color = MaterialTheme.colorScheme.onBackground)
        ) {
            Text(stringResource(R.string.home_add_subscription), style = MaterialTheme.typography.titleSmall)
        }
        if (onReceiveBluetooth != null) {
            Spacer(Modifier.height(8.dp))
            FilledTonalButton(
                onClick = onReceiveBluetooth,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .focusRing(CircleShape)
            ) {
                Icon(Icons.Rounded.Bluetooth, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.share_receive_action), style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

@Composable
private fun RoutingRow(name: String, onClick: () -> Unit) {
    Surface(
        shape = CardShape,
        color = Color.Transparent,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().focusRing(CardShape)
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.Dns,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.home_routing, name.ifBlank { stringResource(R.string.home_routing_builtin) }),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

internal fun routingFor(
    sub: SubscriptionEntity,
    profiles: List<com.ars3nb.volta.data.model.RoutingProfileEntity>
): com.ars3nb.volta.data.model.RoutingProfileEntity? = com.ars3nb.volta.core.routing.RoutingResolver.resolve(sub, profiles)
