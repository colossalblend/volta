package com.ars3nb.volta.ui

import android.app.Application
import android.net.Uri
import android.net.VpnService
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListState
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ars3nb.volta.BuildConfig
import com.ars3nb.volta.R
import com.ars3nb.volta.VoltaApp
import com.ars3nb.volta.core.link.VoltaLinks
import com.ars3nb.volta.core.locale.UiText
import com.ars3nb.volta.core.locale.UiTextException
import com.ars3nb.volta.core.locale.uiText
import com.ars3nb.volta.core.link.ImportDetector
import com.ars3nb.volta.core.openflux.OpenFluxLink
import com.ars3nb.volta.core.parser.AmneziaConfigs
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.routing.RoutingEngine
import com.ars3nb.volta.core.balancer.AutoBalancer
import com.ars3nb.volta.core.backup.BackupCodec
import com.ars3nb.volta.core.ping.SweepBoard
import com.ars3nb.volta.data.backup.BackupManager
import com.ars3nb.volta.core.stats.TrafficSummary
import com.ars3nb.volta.core.stats.TrafficTally
import com.ars3nb.volta.core.vpn.VoltaVpnService
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.IpInfo
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.AdBlockMode
import com.ars3nb.volta.data.model.PerAppMode
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.RoutingProfileEntity
import com.ars3nb.volta.data.model.RoutingRuleDto
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerPool
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.ServersView
import com.ars3nb.volta.data.model.SiteProbeResult
import com.ars3nb.volta.data.model.SubscriptionEntity
import com.ars3nb.volta.data.model.SwitchTarget
import com.ars3nb.volta.data.model.TrafficStats
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.data.prefs.DesignTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

data class ConnectionSlice(
    val vpnState: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    val selectedServer: ServerEntity? = null,
    val traffic: TrafficStats = TrafficStats(),
    val connectedSince: Long = 0,
    val error: UiText? = null
)

data class LocalSlice(
    val busy: Boolean = false,
    val message: UiText? = null,
    val probes: List<SiteProbeResult> = emptyList(),
    val regime: NetworkRegime = NetworkRegime.UNKNOWN,
    val ip: IpInfo? = null
)

data class VoltaUiState(
    val vpnState: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    val selectedServer: ServerEntity? = null,
    val traffic: TrafficStats = TrafficStats(),
    val connectedSince: Long = 0,
    val subscriptions: List<SubscriptionEntity> = emptyList(),
    val servers: List<ServerEntity> = emptyList(),
    val routingProfiles: List<RoutingProfileEntity> = emptyList(),
    val designTheme: DesignTheme = DesignTheme.VOLTA,
    val perAppMode: PerAppMode = PerAppMode.OFF,
    val networkRegime: NetworkRegime = NetworkRegime.UNKNOWN,
    val probes: List<SiteProbeResult> = emptyList(),
    val ipInfo: IpInfo? = null,
    val hwidShort: String = "",
    val busy: Boolean = false,
    /** A snackbar to show, read in the screen's language (see [UiText]). */
    val message: UiText? = null,
    /** Why the tunnel failed, read in the screen's language (see [UiText]). */
    val error: UiText? = null
) {
    val isConnected: Boolean get() = vpnState == VpnConnectionState.CONNECTED
    val isBusyConnecting: Boolean
        get() = vpnState == VpnConnectionState.CONNECTING ||
            vpnState == VpnConnectionState.DISCONNECTING
}

/** Main-thread owner of the whole request, including the settings write before a pick. */
internal class ConnectWork(private val scope: CoroutineScope, private val failed: (Exception) -> Unit) {
    val phase = MutableStateFlow(ConnectPhase.IDLE)
    private var job: Job? = null
    private var target: ConnectMode? = null

    fun cancel() {
        val old = job
        job = null
        target = null
        phase.value = ConnectPhase.IDLE
        old?.cancel()
    }

    fun start(mode: ConnectMode? = null, initial: ConnectPhase = ConnectPhase.PREPARING, run: suspend () -> Unit) {
        if (job?.isActive == true && mode == target) return
        cancel()
        target = mode
        phase.value = initial
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failed(e)
            } finally {
                if (job === coroutineContext[Job]) {
                    job = null
                    target = null
                    phase.value = ConnectPhase.IDLE
                }
            }
        }
        job = next
        next.start()
    }

    fun select(
        mode: ConnectMode, session: () -> Long?, read: suspend () -> ConnectMode,
        save: suspend (ConnectMode) -> Unit, forget: () -> Unit, pick: suspend () -> Unit,
        link: Boolean = false
    ) {
        val live = session()
        val recheck = !link && live != null && mode != ConnectMode.MANUAL
        start(mode, if (recheck) ConnectPhase.RECHECKING else ConnectPhase.IDLE) {
            val same = read() == mode
            currentCoroutineContext().ensureActive()
            if (!same) save(mode)
            currentCoroutineContext().ensureActive()
            if (session() != live || (!recheck && !link) || (link && same && live != null)) return@start
            if (link) phase.value = ConnectPhase.PREPARING
            if (recheck && same) forget()
            pick()
        }
    }
}

class VoltaViewModel(app: Application) : AndroidViewModel(app) {

    private val context: Application get() = getApplication()
    private val repo = (app as VoltaApp).repository
    private val updater = (app as VoltaApp).updater

    private val _busy = MutableStateFlow(false)
    private val _message = MutableStateFlow<UiText?>(null)
    private val _probes = MutableStateFlow<List<SiteProbeResult>>(emptyList())
    private val _regime = MutableStateFlow(NetworkRegime.UNKNOWN)
    private val _ip = MutableStateFlow<IpInfo?>(null)
    private val _needsVpnPermission = MutableStateFlow(false)
    private val _startupDone = MutableStateFlow(false)
    /** Null until read from the settings: the list never shows unfiltered first. */
    private val _serversView = MutableStateFlow<ServersView?>(null)
    private val _runningScope = MutableStateFlow<BalancerScope?>(null)
    private val work = ConnectWork(viewModelScope) { e ->
        _message.value = (e as? UiTextException)?.text ?: UiText.of(R.string.home_connect_failed)
    }
    private val _connectPhase = work.phase
    private val screenshots = !System.getProperty("volta.shots").isNullOrBlank()

    /**
     * The device id, read once off the main thread: the first read asks MediaDrm, which
     * takes seconds on some phones and would freeze the first frame.
     */
    private val _hwid = MutableStateFlow("")
    val hwid: StateFlow<String> = _hwid.asStateFlow()
    private var retryJob: Job? = null
    private var startupJob: Job? = null
    private var stopped = false

    val needsVpnPermission = _needsVpnPermission.asStateFlow()
    /** The server list as it was left (filters, order, search, open countries). */
    val serversView: StateFlow<ServersView?> = _serversView.asStateFlow()
    val serverPool: StateFlow<ServerPool> = _serversView.map { it?.pool ?: ServerPool.ALL }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ServerPool.ALL)
    val query: StateFlow<String> = _serversView.map { it?.query.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /**
     * Where the server list was scrolled to, one per layout (by country, flat). Held
     * here, so a trip to another tab and back finds the list where it was left.
     */
    val serversByCountryList = LazyListState()
    val serversFlatList = LazyListState()

    /** «Авто по подпискам» is on (Settings): the choice under the mode selector shows. */
    val autoBySubscription = repo.autoBySubscription
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** The subscription the auto modes pick from; 0: all of them. */
    val autoSubscription = repo.autoSubscription
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    /** Which balancer button is currently working, for the spinner in the UI. */
    val runningScope = _runningScope.asStateFlow()

    /**
     * What the big button is doing before the service takes over. Also lights up when
     * a tile or Always-on started the pick, not only the button.
     */
    val connectPhase = combine(_connectPhase, repo.autoPicking, repo.pickPhase, repo.checkingExit, repo.waitingForNetwork) { own, picking, phase, checking, waiting ->
        when {
            waiting -> ConnectPhase.WAITING_NETWORK
            checking -> ConnectPhase.RECHECKING
            picking && phase != null -> ConnectPhase.of(phase)
            own != ConnectPhase.IDLE -> own
            picking -> ConnectPhase.PREPARING
            else -> ConnectPhase.IDLE
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ConnectPhase.IDLE)

    val connectMode = repo.connectMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ConnectMode.AUTO_HOME_LTE)
    val refreshOnLaunch = repo.refreshOnLaunch
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val followNetwork = repo.followNetwork
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val autoRecheck = repo.autoRecheck
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val gaming = repo.gaming.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val classic = repo.classic.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val autoCountry = repo.autoCountry.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val aiOnly = repo.aiOnly.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    fun setClassic(value: Boolean) = viewModelScope.launch { repo.setClassic(value) }
    val measuredDecision = repo.lastDecision
    fun setGaming(enabled: Boolean) = viewModelScope.launch { repo.setGaming(enabled) }
    val hideBalancers = repo.hideBalancers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Null until the stored value is read, so the app never flashes the wrong screen. */
    val simpleMode = repo.simpleMode.map<Boolean, Boolean?> { it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Live speed for the graph, sampled every 2 s while connected. Sampled on a timer
     * rather than per traffic update: an idle tunnel emits nothing, yet the graph must
     * still scroll to show the quiet.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val speedHistory: StateFlow<SpeedHistory> = repo.vpnState
        .map { it == VpnConnectionState.CONNECTED }
        .distinctUntilChanged()
        .flatMapLatest { connected ->
            if (!connected) {
                flowOf(SpeedHistory())
            } else {
                flow {
                    var history = SpeedHistory()
                    while (true) {
                        val t = repo.traffic.value
                        history = history.push(t.downlinkSpeed, t.uplinkSpeed)
                        emit(history)
                        delay(2_000)
                    }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SpeedHistory())

    /**
     * Traffic through the VPN: today, this month, last month and the last two weeks.
     * The date is looked at once a minute, so "today" moves on at midnight on its own.
     */
    val trafficSummary: StateFlow<TrafficSummary> = combine(
        repo.trafficSince(LocalDate.now().minusDays(TrafficTally.WINDOW_DAYS).toEpochDay()),
        flow {
            while (true) {
                emit(LocalDate.now())
                delay(60_000)
            }
        }.distinctUntilChanged()
    ) { days, today -> TrafficTally.summarize(days, today) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TrafficSummary())

    /**
     * A live tunnel on its way to another node: from the tap (or the guard's decision)
     * until the new node carried a page. The tunnel stays up meanwhile.
     */
    val switching: StateFlow<SwitchTarget?> = repo.switching

    /** "Check all" as it goes; rows read their own entry ([SweepBoard.cell]). */
    val sweep: StateFlow<SweepBoard> = repo.sweep

    /** Only whether a sweep runs, for the buttons: changes twice per sweep, not per row. */
    val sweepRunning: StateFlow<Boolean> = repo.sweep.map { it.running }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _serverCheck = MutableStateFlow<ServerCheck?>(null)

    /** The one-server check started from its actions sheet, while the sheet shows it. */
    val serverCheck: StateFlow<ServerCheck?> = _serverCheck.asStateFlow()

    /** Why the auto mode picked what it picked: the best few with their numbers. */
    val pickSummary: StateFlow<PickSummary?> = repo.lastDecision
        .map { decision -> decision?.let(PickSummary::of) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val connection = combine(
        repo.vpnState, repo.selectedServer, repo.traffic, repo.connectedSince, repo.vpnError
    ) { state, server, traffic, since, error ->
        ConnectionSlice(state, server, traffic, since, error)
    }

    private val busy = combine(_busy, _connectPhase, _runningScope) { other, phase, running ->
        other || phase != ConnectPhase.IDLE || running != null
    }
    private val local = combine(busy, _message, _probes, _regime, _ip) { busy, msg, probes, regime, ip ->
        LocalSlice(busy, msg, probes, regime, ip)
    }

    private val library = combine(
        repo.subscriptions, repo.servers, repo.routingProfiles
    ) { subs, servers, profiles -> Triple(subs, servers, profiles) }

    private val settings = combine(repo.designTheme, repo.perAppMode, _hwid) { theme, perApp, id ->
        Triple(theme, perApp, id.take(8))
    }

    val uiState: StateFlow<VoltaUiState> = combine(
        connection, library, settings, local, repo.liveServerId
    ) { conn, lib, prefs, loc, liveId ->
        val shownId = if (conn.vpnState == VpnConnectionState.CONNECTED && liveId > 0) liveId else conn.selectedServer?.id
        VoltaUiState(
            vpnState = conn.vpnState,
            selectedServer = lib.second.firstOrNull { it.id == shownId } ?: conn.selectedServer?.takeIf { it.id == shownId },
            traffic = conn.traffic,
            connectedSince = conn.connectedSince,
            subscriptions = lib.first,
            servers = lib.second,
            routingProfiles = lib.third,
            designTheme = prefs.first,
            perAppMode = prefs.second,
            networkRegime = loc.regime,
            probes = loc.probes,
            ipInfo = loc.ip,
            hwidShort = prefs.third,
            busy = loc.busy,
            message = loc.message,
            error = conn.error
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        VoltaUiState()
    )

    val routingProfiles = repo.routingProfiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val designTheme = repo.designTheme
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DesignTheme.VOLTA)
    val liteMode = repo.liteMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    fun setLiteMode(on: Boolean) = viewModelScope.launch { repo.setLiteMode(on) }
    val perAppMode = repo.perAppMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PerAppMode.OFF)
    val perAppPackages = repo.perAppPackages
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    val autoFailover = repo.autoFailover
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val pingOnStart = repo.pingOnStart
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val batterySaver = repo.batterySaver
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val localDns = repo.localDns
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val adBlock = repo.adBlock
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AdBlockMode.OFF)
    val blockTorrents = repo.blockTorrents
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Routing changed while the tunnel is up; it takes effect on the next connect. */
    private val _routingDirty = MutableStateFlow(false)
    val routingDirty = _routingDirty.asStateFlow()
    val sendHwid = repo.sendHwid
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val autoConnect = repo.autoConnect
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val defaultPingType = repo.defaultPingType
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PingType.REAL_DELAY)

    /** Whether Android keeps Volta on and blocks the internet without it (API 29+). */
    val alwaysOn = repo.alwaysOn

    /** The OpenFlux helper, for its captcha banner. */
    val openFluxStatus = OpenFluxRunner.status

    /** A newer build on GitHub: found, downloading, ready to install. */
    val updateState = updater.state
    val updateAutoCheck = updater.autoCheck
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    /** This build can update itself at all: the GitHub one, not the Google Play one. */
    val updaterBuilt: Boolean get() = BuildConfig.OTA

    fun checkForUpdate() = viewModelScope.launch { updater.check() }
    fun installUpdate() = updater.downloadAndInstall()
    fun setUpdateAutoCheck(v: Boolean) = viewModelScope.launch { updater.setAutoCheck(v) }

    val updateBeta = updater.beta
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    fun setUpdateBeta(v: Boolean) = viewModelScope.launch { updater.setBeta(v) }

    init {
        if (!screenshots) viewModelScope.launch(Dispatchers.IO) { _hwid.value = repo.hwid() }
        viewModelScope.launch {
            var previous = repo.vpnState.value
            repo.vpnState.collect { state ->
                // A notification can stop the service without calling this ViewModel.
                if (state == VpnConnectionState.DISCONNECTING ||
                    (state == VpnConnectionState.DISCONNECTED && previous != state &&
                        previous != VpnConnectionState.DISCONNECTING)
                ) {
                    stopped = true
                    cancelPending()
                }
                previous = state
            }
        }
        viewModelScope.launch {
            _serversView.value = repo.serversView.first()
            // Written a moment after the last change: typing a search is one write.
            _serversView.filterNotNull().drop(1).collectLatest { view ->
                delay(VIEW_SAVE_DELAY_MS)
                repo.setServersView(view)
            }
        }
        viewModelScope.launch {
            repo.ensureSeeded()
            // Last verdict first, so the home screen is not blank while the probe runs,
            // then every later one, including those of the background check.
            launch {
                repo.lastRegime.collect { name ->
                    _regime.value = runCatching { NetworkRegime.valueOf(name) }
                        .getOrDefault(NetworkRegime.UNKNOWN)
                }
            }
            if (screenshots) return@launch
            launch { runCatching { updater.checkOnLaunch() } }
            launch { followExitAddress() }
            // A failed switch went back, the guard moved on: said in a line.
            launch { repo.notices.collect { _message.value = it } }
            if (repo.pingOnStart.first()) runStartupProbes()
            // Happ-style: subscriptions and their routing are pulled on every launch.
            if (repo.refreshOnLaunch.first()) {
                launch { runCatching { repo.refreshAllSubscriptions() } }
            }
            // The setting says "connect on launch", so honour it here too — the boot
            // receiver alone only covered a reboot.
            if (repo.autoConnect.first() &&
                repo.servers.first().isNotEmpty() && !stopped &&
                repo.vpnState.value == VpnConnectionState.DISCONNECTED && !picking()
            ) {
                connect()
            }
        }
    }

    /**
     * The address on top follows the tunnel: the exit while connected, looked up again
     * after every switch to another server, and the real one once it is off.
     */
    private suspend fun followExitAddress() {
        combine(repo.vpnState, repo.liveServerId, repo.connectedSince) { state, liveId, since ->
            Triple(state, liveId, since)
        }
            .distinctUntilChanged()
            .collectLatest { (state, id, since) ->
                _ip.value = null
                val waits = when (state) {
                    VpnConnectionState.CONNECTED -> longArrayOf(500, 1_500, 3_000, 6_000, 12_000, 30_000)
                    VpnConnectionState.DISCONNECTED -> longArrayOf(500)
                    else -> return@collectLatest
                }
                fun current() = state == repo.vpnState.value && id == repo.liveServerId.value &&
                    since == repo.connectedSince.value
                for (wait in waits) {
                    delay(wait)
                    if (!current()) return@collectLatest
                    val info = try {
                        repo.fetchIp()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        continue
                    }
                    currentCoroutineContext().ensureActive()
                    if (!current()) return@collectLatest
                    if (info.ip.isNotBlank()) {
                        _ip.value = info
                        break
                    }
                }
            }
    }

    fun runStartupProbes() {
        if (_startupDone.value) return
        runStartupProbesForce()
    }

    fun runStartupProbesForce() {
        if (screenshots || picking() || startupJob?.isActive == true) return
        startupJob = viewModelScope.launch {
            try {
                // Probing while the tunnel is up would describe the exit, not this network.
                // Without LTE servers there is no Home-or-LTE choice to make: no probe.
                if (com.ars3nb.volta.core.balancer.GuardPolicy.hasLte(repo.servers.first()) &&
                    repo.vpnState.value == VpnConnectionState.DISCONNECTED
                ) {
                    val (regime, probes) = repo.probeNetwork()
                    currentCoroutineContext().ensureActive()
                    if (repo.vpnState.value != VpnConnectionState.DISCONNECTED) return@launch
                    _regime.value = regime
                    _probes.value = probes
                }
                _startupDone.value = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _message.value = UiText.of(R.string.home_check_failed)
            }
        }
    }

    // ------------------------------------------------------------- connection

    fun toggleConnect() {
        if (repo.vpnState.value == VpnConnectionState.CONNECTING) {
            disconnect()
            return
        }
        // A tap while the server is still being chosen stops the attempt.
        if (picking() || _needsVpnPermission.value) {
            cancelConnect()
            return
        }
        when (repo.vpnState.value) {
            VpnConnectionState.CONNECTED, VpnConnectionState.CONNECTING -> disconnect()
            else -> connect()
        }
    }

    /**
     * Stops a connect that is still probing the network or measuring servers. A tunnel
     * that was already up stays on its server; one that was off stays off.
     */
    fun cancelConnect() {
        stopped = true
        cancelPending()
        _message.value = UiText.of(R.string.home_connect_cancelled)
    }

    private fun picking() = _connectPhase.value != ConnectPhase.IDLE || repo.autoPicking.value

    private fun cancelChecks() {
        retryJob?.cancel()
        retryJob = null
        _runningScope.value = null
        startupJob?.cancel()
    }

    private fun cancelPending() {
        selectSeq++
        cancelChecks()
        work.cancel()
        _needsVpnPermission.value = false
        if (repo.autoPicking.value) repo.cancelPick()
    }

    fun connect() {
        if (picking() || _needsVpnPermission.value) return
        cancelChecks()
        work.start { prepareConnect() }
    }

    private suspend fun prepareConnect() {
        if (VpnService.prepare(getApplication()) != null) {
            _needsVpnPermission.value = true
            return
        }
        pick()
    }

    /** A launcher shortcut: switch to [mode] and bring the tunnel up there. */
    fun connectIn(mode: ConnectMode) {
        selectMode(mode, link = true)
    }

    fun onVpnPermissionResult(granted: Boolean) {
        if (!_needsVpnPermission.value) return
        _needsVpnPermission.value = false
        if (granted) doConnect() else _message.value = UiText.of(R.string.home_vpn_permission_needed)
    }

    private fun doConnect() {
        cancelChecks()
        work.start { pick() }
    }

    private suspend fun pick() {
        _routingDirty.value = false
        if (!repo.isConnected()) {
            _message.value = null
            if (!VoltaVpnService.autoConnect(context)) _message.value = UiText.of(R.string.home_vpn_auto_start_failed)
            return
        }
        val decision = repo.connectWithMode() ?: return
        currentCoroutineContext().ensureActive()
        if (decision.probes.isNotEmpty()) {
            _regime.value = decision.regime
            _probes.value = decision.probes
        }
    }

    /** Picking a mode while connected moves the tunnel to that group right away. */
    fun setConnectMode(mode: ConnectMode) {
        selectMode(mode, link = false)
    }

    fun applyAutoOptions(mode: ConnectMode, subscription: Long, gaming: Boolean, ai: Boolean) {
        cancelPending()
        work.start(mode, ConnectPhase.IDLE) {
            selectLock.withLock { repo.setAutoOptions(mode, subscription, gaming, ai) }
            currentCoroutineContext().ensureActive()
            if (repo.isConnected()) pick()
        }
    }

    fun selectCountry(code: String, mode: ConnectMode) {
        cancelPending()
        work.start {
            selectLock.withLock { repo.setAutoCountry(code, mode) }
            currentCoroutineContext().ensureActive()
            if (repo.isConnected()) pick() else prepareConnect()
        }
    }

    private fun selectMode(mode: ConnectMode, link: Boolean) {
        cancelChecks()
        selectSeq++
        work.select(mode, session = { if (repo.isConnected()) repo.connectedSince.value else null },
            read = { repo.connectMode.first() }, save = { repo.setConnectMode(it) },
            forget = { repo.forgetNetwork() }, pick = { if (link) prepareConnect() else pick() }, link = link)
    }

    fun setRefreshOnLaunch(v: Boolean) = viewModelScope.launch { repo.setRefreshOnLaunch(v) }
    fun setFollowNetwork(v: Boolean) = viewModelScope.launch { repo.setFollowNetwork(v) }
    fun setAutoRecheck(v: Boolean) = viewModelScope.launch { repo.setAutoRecheck(v) }
    fun setHideBalancers(v: Boolean) = viewModelScope.launch { repo.setHideBalancers(v) }

    fun setSimpleMode(v: Boolean) = viewModelScope.launch {
        cancelPending()
        val mine = ++selectSeq
        val wasElsewhere = repo.isConnected() &&
            repo.connectMode.first() != ConnectMode.AUTO_HOME_LTE
        repo.setSimpleMode(v)
        // Switching on while connected in another mode moves the tunnel to Home+LTE.
        if (v && wasElsewhere && mine == selectSeq && repo.isConnected() && !picking()) doConnect()
    }


    fun disconnect() {
        stopped = true
        cancelPending()
        repo.disconnect()
    }

    // ---------------------------------------------------------------- servers

    /** Taps on servers, in the order they came; a newer one makes older ones moot. */
    private val selectLock = Mutex()
    private var selectSeq = 0L

    /**
     * Choosing a server by hand switches the button to "Your server" (manual mode). Taps
     * are taken in order and only the last one counts: the repository then moves a live
     * tunnel once the taps settle.
     */
    fun selectServer(id: Long) {
        cancelPending()
        val mine = ++selectSeq
        viewModelScope.launch {
            selectLock.withLock {
                if (mine != selectSeq) return@withLock
                repo.setConnectMode(ConnectMode.MANUAL)
                if (mine != selectSeq) return@withLock
                repo.selectServer(id)
            }
        }
    }
    fun toggleFavorite(id: Long) = viewModelScope.launch { repo.toggleFavorite(id) }
    fun setServerRole(id: Long, role: ServerRole) =
        viewModelScope.launch { repo.updateServerRole(id, role) }

    fun deleteServer(id: Long) = viewModelScope.launch { repo.deleteServer(id) }

    fun setServerPool(pool: ServerPool) = updateServersView { it.copy(pool = pool) }

    fun setQuery(value: String) = updateServersView { it.copy(query = value) }

    /** Changes how the server list is looked at; kept for the next visit and restart. */
    fun updateServersView(change: (ServersView) -> ServersView) {
        val current = _serversView.value ?: return
        _serversView.value = change(current)
    }

    fun setAutoBySubscription(v: Boolean) = viewModelScope.launch {
        cancelPending()
        val mine = ++selectSeq
        repo.setAutoBySubscription(v)
        // Switching it off lifts a limit the tunnel was picked under.
        if (!v && repo.autoSubscription.first() > 0) moveIfAuto(mine)
    }

    /**
     * «Авто по подписке»: the auto modes pick only from [subscriptionId]'s servers (0:
     * from all). A live tunnel moves into that subscription right away.
     */
    fun setAutoSubscription(subscriptionId: Long) = viewModelScope.launch {
        val before = selectSeq
        if (repo.autoSubscription.first() == subscriptionId) return@launch
        if (before != selectSeq) return@launch
        cancelPending()
        val mine = selectSeq
        repo.setAutoSubscription(subscriptionId)
        moveIfAuto(mine)
    }

    private suspend fun moveIfAuto(mine: Long) {
        if (repo.connectMode.first() != ConnectMode.MANUAL && mine == selectSeq &&
            repo.isConnected() && !picking()
        ) {
            doConnect()
        }
    }

    /**
     * Checks one server. The actions sheet that asked shows the answer in place
     * ([serverCheck]); closed meanwhile, the answer comes as a message instead.
     */
    fun pingServer(id: Long) {
        viewModelScope.launch {
            _serverCheck.value = ServerCheck(id, running = true)
            val done = try {
                val result = repo.pingServer(id)
                val text = if (result.success && result.estimate) {
                    // OpenFlux judged from outside: its carrier answered, the exit is
                    // measured for real once traffic goes through it.
                    val channel = result.message.takeIf { it.isNotBlank() }
                    if (channel != null) {
                        UiText.of(R.string.home_ping_estimate_channel, "${result.latencyMs}", channel)
                    } else {
                        UiText.of(R.string.home_ping_estimate, "${result.latencyMs}")
                    }
                } else if (result.success) {
                    UiText.of(R.string.home_ping_result, "${result.latencyMs}")
                } else {
                    result.message.takeIf { it.isNotBlank() }?.let(UiText::Raw)
                        ?: UiText.of(R.string.home_server_not_responding)
                }
                ServerCheck(id, running = false, text = text, ok = result.success, latencyMs = result.latencyMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ServerCheck(id, running = false, text = e.uiText(UiText.of(R.string.home_ping_failed)))
            }
            if (_serverCheck.value?.serverId == id) {
                _serverCheck.value = done
            } else {
                done.text?.let { _message.value = it }
            }
        }
    }

    /** The sheet showing a check closed: a late answer goes to a message. */
    fun clearServerCheck() {
        _serverCheck.value = null
    }

    private var sweepJob: Job? = null

    /**
     * Checks every server in [pool]. Results stream into [sweep]; the list re-sorts once
     * at the end. [cancelPingAll] stops it and keeps what was measured.
     */
    fun pingAll(type: PingType? = null, pool: ServerPool = serverPool.value) {
        if (sweepJob?.isActive == true) return
        sweepJob = viewModelScope.launch {
            try {
                val ok = repo.pingAll(type, pool)
                _message.value = UiText.plural(R.plurals.home_servers_answered, ok)
            } catch (e: CancellationException) {
                val board = repo.sweep.value
                if (board.total > 0) {
                    _message.value = UiText.of(R.string.servers_check_stopped, board.done, board.total)
                }
                throw e
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_check_failed))
            }
        }
    }

    fun cancelPingAll() {
        sweepJob?.cancel()
        sweepJob = null
    }

    /**
     * One of the three user-facing autobalancers. When the network itself is down the
     * run measures nothing and schedules a single retry, so the user is not left with a
     * list of servers all falsely marked dead.
     */
    fun runBalancer(scope: BalancerScope) {
        if (picking() || _runningScope.value == scope) return
        cancelChecks()
        val state = repo.vpnState.value
        val since = repo.connectedSince.value
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val mode = repo.connectMode.first()
                val subscription = repo.autoSubscription.first()
                val scoped = repo.autoBySubscription.first()
                if (!runBalancerOnce(scope)) return@launch
                _runningScope.value = null
                delay(RETRY_DELAY_MS)
                if (repo.connectMode.first() != mode || repo.autoSubscription.first() != subscription ||
                    repo.autoBySubscription.first() != scoped || repo.vpnState.value != state ||
                    repo.connectedSince.value != since || picking()
                ) return@launch
                runBalancerOnce(scope)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _message.value = (e as? UiTextException)?.text ?: UiText.of(R.string.home_pick_failed)
            } finally {
                if (retryJob === coroutineContext[Job]) _runningScope.value = null
            }
        }
        retryJob = job
        _runningScope.value = scope
        job.start()
    }

    private suspend fun runBalancerOnce(scope: BalancerScope): Boolean {
        currentCoroutineContext().ensureActive()
        _runningScope.value = scope
        val decision = repo.runAutobalancer(scope)
        currentCoroutineContext().ensureActive()
        if (decision.probes.isNotEmpty()) {
            _regime.value = decision.regime
            _probes.value = decision.probes
        }
        _message.value = decision.reason
        return decision.retryLater
    }

    // ---------------------------------------------------------- subscriptions

    fun addSubscription(name: String, url: String, onComplete: (Boolean) -> Unit = {}) {
        // An import or encrypted link pasted into the address field.
        if (url.trim().startsWith("volta://", ignoreCase = true) || VoltaLinks.external(url.trim())) {
            handleDeepLink(url, onComplete, nameOverride = name)
            return
        }
        viewModelScope.launch {
            _message.value = null
            _busy.value = true
            try {
                val id = repo.addSubscription(name, url)
                val count = repo.servers.first().count { it.subscriptionId == id }
                _message.value = if (count > 0) UiText.of(R.string.home_servers_added, count)
                else UiText.of(R.string.home_subscription_added)
                onComplete(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_subscription_add_failed))
                onComplete(false)
            } finally {
                _busy.value = false
            }
        }
    }

    fun refreshSubscription(id: Long) {
        viewModelScope.launch {
            _busy.value = true
            try {
                repo.refreshSubscription(id)
                val count = repo.servers.first().count { it.subscriptionId == id }
                _message.value = if (count > 0) {
                    UiText.of(R.string.home_updated_servers, UiText.plural(R.plurals.home_servers_count, count))
                } else {
                    UiText.of(R.string.home_subscription_updated)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_update_failed))
            } finally {
                _busy.value = false
            }
        }
    }

    fun updateSubscription(id: Long, name: String, url: String, onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            _busy.value = true
            try {
                repo.updateSubscription(id, name, url)
                _message.value = UiText.of(R.string.home_subscription_updated)
                onComplete(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_subscription_edit_failed))
                onComplete(false)
            } finally {
                _busy.value = false
            }
        }
    }

    fun deleteSubscription(id: Long) = viewModelScope.launch { repo.deleteSubscription(id) }

    fun refreshAllSubscriptions() {
        viewModelScope.launch {
            _busy.value = true
            try {
                _message.value = UiText.of(R.string.home_subscriptions_updated, repo.refreshAllSubscriptions())
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_subscriptions_update_failed))
            } finally {
                _busy.value = false
            }
        }
    }

    // ------------------------------------------------------------- deep links

    /**
     * Every `volta://` link that reaches the app (see [VoltaLinks]): adding a plain,
     * hidden or encrypted subscription, switching the tunnel on or off, or content for
     * the ordinary importer.
     */
    fun handleDeepLink(raw: String, onComplete: (Boolean) -> Unit = {}, nameOverride: String = "") {
        fun named(a: VoltaLinks.AddSubscription) =
            if (nameOverride.isBlank()) a else a.copy(name = nameOverride.trim())
        when (val action = VoltaLinks.parse(raw)) {
            is VoltaLinks.AddSubscription -> addFromLink(named(action), onComplete)
            is VoltaLinks.AddEncrypted -> viewModelScope.launch {
                // ECDH + AES: a millisecond, but not on the main thread.
                val opened = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    VoltaLinks.openEncrypted(action)
                }
                when (opened) {
                    is VoltaLinks.AddSubscription -> addFromLink(named(opened), onComplete)
                    is VoltaLinks.Invalid -> {
                        _message.value = UiText.of(opened.message)
                        onComplete(false)
                    }
                    else -> onComplete(false)
                }
            }
            // Strictly shorter than the link it came from, so this always ends.
            is VoltaLinks.ImportContent -> importLink(action.value, onComplete)
            is VoltaLinks.Connect -> {
                val mode = action.mode
                if (mode != null) {
                    connectIn(mode)
                } else if (repo.vpnState.value in listOf(VpnConnectionState.DISCONNECTED, VpnConnectionState.ERROR) &&
                    !picking()
                ) {
                    connect()
                }
                onComplete(true)
            }
            VoltaLinks.Disconnect -> {
                if (repo.isConnected() || repo.vpnState.value == VpnConnectionState.CONNECTING) disconnect()
                else {
                    stopped = true
                    cancelPending()
                }
                onComplete(true)
            }
            VoltaLinks.Toggle -> {
                toggleConnect()
                onComplete(true)
            }
            is VoltaLinks.Invalid -> {
                _message.value = UiText.of(action.message)
                onComplete(false)
            }
        }
    }

    private fun addFromLink(link: VoltaLinks.AddSubscription, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val id = repo.addSubscription(
                    name = link.name,
                    url = link.url,
                    hidden = link.hidden,
                    serverTypes = link.serverTypes,
                    reveal = link.visible == true
                )
                val count = repo.servers.first().count { it.subscriptionId == id }
                val hidden = repo.subscriptions.first().firstOrNull { it.id == id }?.urlHidden == true
                val servers = UiText.plural(R.plurals.home_servers_count, count)
                _message.value = UiText.of(
                    if (hidden) R.string.home_subscription_added_hidden else R.string.home_subscription_added_count,
                    servers
                )
                onComplete(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The repository already took a hidden address out of the error text.
                _message.value = e.uiText(UiText.of(R.string.home_subscription_add_failed))
                onComplete(false)
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * A `.conf` or a file of links the user picked. Read off the main thread: a file on
     * a cloud drive comes over the network, and reading it on the main thread froze the
     * app until it did.
     */
    fun importFile(uri: Uri, onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { stream ->
                        String(stream.readAtMost(MAX_IMPORT_FILE_BYTES), Charsets.UTF_8)
                    }
                }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                _message.value = UiText.of(R.string.home_import_failed)
                onComplete(false)
            } else {
                importLink(text.trim(), onComplete)
            }
        }
    }

    fun importLink(link: String, onComplete: (Boolean) -> Unit = {}) {
        // A volta:// link pasted or shared into the app works like one that was opened.
        if (link.trim().startsWith("volta://", ignoreCase = true) || VoltaLinks.external(link.trim())) {
            handleDeepLink(link, onComplete)
            return
        }
        importContent(link, onComplete)
    }

    fun importProxies(input: String, onComplete: (Boolean) -> Unit) = importContent(input, onComplete, proxies = true)

    private fun importContent(link: String, onComplete: (Boolean) -> Unit, proxies: Boolean = false) {
        viewModelScope.launch {
            _busy.value = true
            try {
                val value = link.trim().let { OpenFluxLink.unwrap(it) ?: it }
                when {
                    proxies -> {
                        val n = repo.importProxies(link)
                        if (n == 0) throw UiTextException(UiText.of(R.string.home_link_unsupported), context)
                        _message.value = UiText.of(R.string.home_servers_imported, n)
                    }
                    value.startsWith("http://", true) || value.startsWith("https://", true) -> {
                        val id = repo.addSubscription("", value)
                        val count = repo.servers.first().count { it.subscriptionId == id }
                        _message.value = UiText.of(
                            R.string.home_subscription_added_count,
                            UiText.plural(R.plurals.home_servers_count, count)
                        )
                    }

                    // A WireGuard / AmneziaWG .conf, or an AmneziaVPN key with several protocols.
                    AmneziaConfigs.looksLikeConf(value) || value.startsWith("vpn://", true) -> {
                        val n = repo.importJson(value)
                        if (n <= 0) throw UiTextException(UiText.of(R.string.home_import_no_server_data), context)
                        _message.value = if (n == 1) UiText.of(R.string.home_server_added)
                        else UiText.of(R.string.home_servers_imported, n)
                    }

                    value.trimStart().startsWith("{") || value.trimStart().startsWith("[") -> {
                        val n = repo.importJson(value)
                        if (n <= 0) throw UiTextException(UiText.of(R.string.home_import_nothing_usable), context)
                        _message.value = UiText.of(R.string.home_servers_imported, n)
                    }

                    // Several links pasted at once (a few OpenFlux exits, a server list, a
                    // base64 body): every one of them, as the screen promised.
                    ImportDetector.detect(value) is ImportDetector.Kind.Servers -> {
                        val n = repo.importJson(value)
                        if (n <= 0) throw UiTextException(UiText.of(R.string.home_import_nothing_usable), context)
                        _message.value = UiText.of(R.string.home_servers_imported, n)
                    }

                    else -> {
                        val s = repo.importShareLink(value)
                            ?: throw UiTextException(UiText.of(R.string.home_link_unsupported), context)
                        _message.value = UiText.of(R.string.home_server_added_named, OpenFluxLink.shownRemark(context, s.remark))
                    }
                }
                onComplete(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_import_failed))
                onComplete(false)
            } finally {
                _busy.value = false
            }
        }
    }

    // ---------------------------------------------------------------- routing

    private fun touchRouting() {
        if (uiState.value.isConnected) _routingDirty.value = true
    }

    suspend fun rollbackGeo(subscriptionId: Long): Boolean =
        repo.rollback(subscriptionId).also { restored -> if (restored) touchRouting() }

    /**
     * Pending routing changes reach the running tunnel, on the node it runs on. (A
     * connect in the current mode would keep a tunnel that is already on its chosen
     * node untouched, and the changes with it.)
     */
    fun applyRoutingNow() {
        _routingDirty.value = false
        if (!uiState.value.isConnected || connectPhase.value != ConnectPhase.IDLE) return
        viewModelScope.launch {
            try {
                repo.reapplyTunnel()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_connect_failed))
            }
        }
    }

    fun setActiveRouting(id: Long) = viewModelScope.launch {
        repo.setActiveRouting(id)
        touchRouting()
    }

    fun setAdBlock(mode: AdBlockMode) = viewModelScope.launch {
        repo.setAdBlock(mode)
        touchRouting()
    }

    fun setBlockTorrents(v: Boolean) = viewModelScope.launch {
        repo.setBlockTorrents(v)
        touchRouting()
    }

    fun renameRoutingProfile(id: Long, name: String) = viewModelScope.launch {
        repo.renameRoutingProfile(id, name)
    }

    fun bindSubscriptionRouting(subscriptionId: Long, profileId: Long) {
        viewModelScope.launch {
            try {
                repo.bindSubscriptionRouting(subscriptionId, profileId)
                touchRouting()
                _message.value = UiText.of(R.string.home_rules_applied)
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_rules_apply_failed))
            }
        }
    }

    fun saveRules(profileId: Long, rules: List<RoutingRuleDto>) {
        viewModelScope.launch {
            repo.updateRoutingRules(profileId, rules)
            touchRouting()
        }
    }

    fun setRoutingProviderRules(profileId: Long, enabled: Boolean) =
        viewModelScope.launch {
            repo.setRoutingProviderRules(profileId, enabled)
            touchRouting()
        }

    fun setRoutingDns(profileId: Long, remote: String, domestic: String) =
        viewModelScope.launch { repo.setRoutingDns(profileId, remote, domestic) }

    fun createRoutingProfile(name: String) {
        viewModelScope.launch {
            repo.saveRoutingProfile(
                RoutingProfileEntity(
                    name = name,
                    // Stored with the set: written in the language it was made in.
                    description = context.getString(R.string.home_routing_own_description),
                    rulesJson = RoutingEngine.serializeRules(emptyList()),
                    updatedAt = System.currentTimeMillis()
                )
            )
            _message.value = UiText.of(R.string.home_routing_created)
        }
    }

    fun copyRoutingProfile(id: Long) {
        viewModelScope.launch {
            repo.copyRoutingProfile(id)
            _message.value = UiText.of(R.string.home_routing_copy_created)
        }
    }

    fun deleteRoutingProfile(profile: RoutingProfileEntity) =
        viewModelScope.launch { repo.deleteRoutingProfile(profile) }

    fun parseRules(json: String) = RoutingEngine.parseRules(json)
    fun importRules(json: String) = RoutingEngine.importRules(json)
    fun serializeRules(rules: List<RoutingRuleDto>) = RoutingEngine.serializeRules(rules)

    // --------------------------------------------------------------- settings

    fun setDesignTheme(t: DesignTheme) = viewModelScope.launch { repo.setDesignTheme(t) }
    fun setPerAppMode(mode: PerAppMode) = viewModelScope.launch {
        repo.setPerAppMode(mode)
        touchRouting()
    }
    fun setPerAppPackages(packages: Set<String>) =
        viewModelScope.launch {
            repo.setPerAppPackages(packages)
            touchRouting()
        }
    fun setAutoFailover(v: Boolean) = viewModelScope.launch { repo.setAutoFailover(v) }
    fun setPingOnStart(v: Boolean) = viewModelScope.launch { repo.setPingOnStart(v) }
    fun setDefaultPingType(t: PingType) = viewModelScope.launch { repo.setDefaultPingType(t) }
    fun setBatterySaver(v: Boolean) = viewModelScope.launch { repo.setBatterySaver(v) }
    fun setLocalDns(v: Boolean) = viewModelScope.launch { repo.setLocalDns(v) }
    fun setSendHwid(v: Boolean) = viewModelScope.launch { repo.setSendHwid(v) }
    fun setAutoConnect(v: Boolean) = viewModelScope.launch { repo.setAutoConnect(v) }

    fun clearMessage() {
        _message.value = null
    }

    fun showMessage(text: UiText) {
        _message.value = text
    }

    // ----------------------------------------------------------------- backup

    private val backup by lazy { BackupManager(getApplication<Application>(), repo) }
    private val _restoreOffer = MutableStateFlow<BackupCodec.Contents?>(null)
    private val _backupWorking = MutableStateFlow(false)

    /** A backup file that was read and waits for "Restore". */
    val restoreOffer: StateFlow<BackupCodec.Contents?> = _restoreOffer.asStateFlow()

    /** Saving or restoring is under way (a restore loads every subscription). */
    val backupWorking: StateFlow<Boolean> = _backupWorking.asStateFlow()

    /** The name offered in the save dialog. */
    fun backupFileName(): String = BackupCodec.fileName(LocalDate.now())

    /** Writes everything into the file the user just created. */
    fun exportBackup(uri: Uri) {
        if (_backupWorking.value) return
        viewModelScope.launch {
            _backupWorking.value = true
            try {
                val text = backup.export()
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    // "wt" empties a file that was there; not every storage app knows it.
                    val stream = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: resolver.openOutputStream(uri)
                        ?: error("no stream")
                    stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }
                _message.value = UiText.of(R.string.home_backup_saved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = UiText.of(R.string.home_backup_save_failed)
            } finally {
                _backupWorking.value = false
            }
        }
    }

    /** Reads a chosen file and, if it is a Volta backup, asks before restoring it. */
    fun readBackup(uri: Uri) {
        if (_backupWorking.value) return
        viewModelScope.launch {
            try {
                val contents = withContext(Dispatchers.IO) {
                    val bytes = getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            if (out.size() > BackupCodec.MAX_BYTES) {
                                throw BackupCodec.BackupException(com.ars3nb.volta.R.string.settings_backup_error_too_big)
                            }
                        }
                        out.toByteArray()
                    } ?: error("no stream")
                    backup.read(String(bytes, Charsets.UTF_8))
                }
                if (contents.isEmpty) {
                    _message.value = UiText.of(R.string.home_backup_nothing)
                } else {
                    _restoreOffer.value = contents
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackupCodec.BackupException) {
                _message.value = UiText.of(e.reason)
            } catch (e: Exception) {
                _message.value = UiText.of(R.string.home_backup_open_failed)
            }
        }
    }

    fun dismissRestore() {
        _restoreOffer.value = null
    }

    fun confirmRestore() {
        val contents = _restoreOffer.value ?: return
        _restoreOffer.value = null
        if (_backupWorking.value) return
        viewModelScope.launch {
            _backupWorking.value = true
            try {
                val report = backup.restore(contents)
                _message.value = report.text()
                // Rules and split tunnelling reach a running tunnel on its next start.
                touchRouting()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.uiText(UiText.of(R.string.home_backup_restore_failed))
            } finally {
                _backupWorking.value = false
            }
        }
    }
}

private const val RETRY_DELAY_MS = 20_000L

/** The list's look is saved this long after the last change to it. */
private const val VIEW_SAVE_DELAY_MS = 400L

/** Bigger than any server list or `.conf`; a wrong file is not read whole into memory. */
private const val MAX_IMPORT_FILE_BYTES = 512 * 1024

private fun java.io.InputStream.readAtMost(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buf, 0, minOf(buf.size, limit - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/** The last [CAPACITY] speed samples, oldest first. [version] grows with each sample. */
data class SpeedHistory(
    val down: List<Long> = emptyList(),
    val up: List<Long> = emptyList(),
    val version: Long = 0
) {
    fun push(downSpeed: Long, upSpeed: Long) = SpeedHistory(
        down = (down + downSpeed.coerceAtLeast(0)).takeLast(CAPACITY),
        up = (up + upSpeed.coerceAtLeast(0)).takeLast(CAPACITY),
        version = version + 1
    )

    companion object {
        const val CAPACITY = 40
    }
}

/** A one-server check from the actions sheet: running, then its answer in words. */
data class ServerCheck(
    val serverId: Long,
    val running: Boolean,
    val text: UiText? = null,
    val ok: Boolean = false,
    val latencyMs: Long = -1
)

/** One finalist of an auto pick, as the "why this node" card shows it. */
data class PickRow(
    val serverId: Long,
    val name: String,
    val medianMs: Long,
    val jitterMs: Long,
    val samples: Int,
    val chosen: Boolean
)

data class PickSummary(
    val reason: UiText,
    val rows: List<PickRow>,
    val measured: Int,
    val alive: Int,
    val at: Long
) {
    companion object {
        fun of(decision: AutoBalancer.Decision): PickSummary? {
            val alive = decision.ranked.filter { it.ok }
            if (alive.isEmpty()) {
                // A quick pick has no table yet, only its reason: which node and why.
                if (!decision.quick || decision.selected == null) return null
                return PickSummary(
                    reason = decision.reason,
                    rows = emptyList(),
                    measured = 0,
                    alive = 0,
                    at = System.currentTimeMillis()
                )
            }
            val chosenId = decision.selected?.id
            val top = alive.take(3).toMutableList()
            alive.firstOrNull { it.server.id == chosenId }
                ?.takeIf { c -> top.none { it.server.id == c.server.id } }
                ?.let { top[top.lastIndex] = it }
            return PickSummary(
                reason = decision.reason,
                rows = top.map {
                    PickRow(
                        serverId = it.server.id,
                        name = it.server.remark,
                        medianMs = it.latencyMs,
                        jitterMs = it.jitterMs,
                        samples = it.samples,
                        chosen = it.server.id == chosenId
                    )
                },
                measured = decision.ranked.size,
                alive = alive.size,
                at = System.currentTimeMillis()
            )
        }
    }
}

/** [caption]: what the screen says meanwhile; 0 while idle. */
enum class ConnectPhase(@StringRes val caption: Int) {
    IDLE(0),
    PREPARING(R.string.home_phase_preparing),
    WAITING_NETWORK(R.string.home_phase_waiting_network),
    RECHECKING(R.string.home_phase_rechecking),
    PROBING(R.string.home_phase_probing),
    MEASURING(R.string.home_phase_measuring),
    REFINING(R.string.home_phase_refining);

    companion object {
        fun of(phase: AutoBalancer.Phase): ConnectPhase = when (phase) {
            AutoBalancer.Phase.PROBING_NETWORK -> PROBING
            AutoBalancer.Phase.MEASURING -> MEASURING
            AutoBalancer.Phase.REFINING -> REFINING
        }
    }
}

