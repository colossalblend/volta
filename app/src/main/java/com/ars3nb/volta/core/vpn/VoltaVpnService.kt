package com.ars3nb.volta.core.vpn

import com.ars3nb.volta.R
import com.ars3nb.volta.VoltaApp
import com.ars3nb.volta.core.helper.ProxyHelper
import com.ars3nb.volta.core.locale.AppLanguage
import com.ars3nb.volta.core.locale.UiText
import com.ars3nb.volta.core.locale.UiTextException
import com.ars3nb.volta.core.routing.PerAppPolicy
import com.ars3nb.volta.core.locale.uiText
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.stats.TrafficRecorder
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.ars3nb.volta.data.model.PerAppMode
import com.ars3nb.volta.data.model.TrafficStats
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.ui.notification.VpnNotificationHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

class VoltaVpnService : VpnService() {

    /** In the language picked in Settings (Android 12 and older; 13+ does it itself). */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLanguage.wrap(base))
    }

    companion object {
        private const val TAG = "VoltaVpnService"
        const val ACTION_CONNECT = "com.ars3nb.volta.CONNECT"
        const val ACTION_DISCONNECT = "com.ars3nb.volta.DISCONNECT"
        const val ACTION_TOGGLE = "com.ars3nb.volta.TOGGLE"
        const val ACTION_AUTO_CONNECT = "com.ars3nb.volta.AUTO_CONNECT"
        const val EXTRA_MODE = "mode"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_SERVER_NAME = "server_name"
        const val EXTRA_MTU = "mtu"
        const val EXTRA_SOCKS_PORT = "socks_port"
        const val EXTRA_PER_APP_MODE = "per_app_mode"
        const val EXTRA_PER_APP_PACKAGES = "per_app_packages"
        const val EXTRA_SERVER_ID = "server_id"
        const val EXTRA_OPENFLUX_LINK = "openflux_link"
        const val EXTRA_HELPER_KIND = "helper_kind"
        const val EXTRA_HELPER_CONFIG = "helper_config"
        const val EXTRA_ORIGIN = "origin"
        private const val EXTRA_SELECTION_REVISION = "selection_revision"

        private const val SOCKS_PORT_DEFAULT = 10808
        private const val HEALTH_ATTEMPTS = 3
        private const val STALL_ATTEMPTS = 2
        private const val MAX_FAILOVERS = 4

        /**
         * After a core swap the new node is checked at once, briefly: the core is
         * already up, so the first look comes after a moment, and a node that can't load
         * a page within a few seconds is no node to stay on while the user watches.
         */
        private const val HANDOVER_ATTEMPTS = 2
        private const val SWITCH_ATTEMPTS = 3
        private const val SWITCH_RETRY_PAUSE_MS = 700L

        /** One retry of a core that refused to start in a swap (its port still closing). */
        private const val SWAP_RETRY_PAUSE_MS = 400L

        private val _state = MutableStateFlow(VpnConnectionState.DISCONNECTED)
        val state: StateFlow<VpnConnectionState> = _state.asStateFlow()
        private val _checkingExit = MutableStateFlow(false)
        val checkingExit = _checkingExit.asStateFlow()
        private val _waitingForNetwork = MutableStateFlow(false)
        val waitingForNetwork = _waitingForNetwork.asStateFlow()

        private val _serverName = MutableStateFlow("")
        val serverName: StateFlow<String> = _serverName.asStateFlow()

        private val _serverId = MutableStateFlow(0L)
        val serverId: StateFlow<Long> = _serverId.asStateFlow()

        /** Why the last attempt failed, read in the screen's language when it is shown. */
        private val _error = MutableStateFlow<UiText?>(null)
        val error: StateFlow<UiText?> = _error.asStateFlow()

        private val _traffic = MutableStateFlow(TrafficStats())
        val traffic: StateFlow<TrafficStats> = _traffic.asStateFlow()

        private val _connectedSince = MutableStateFlow(0L)
        val connectedSince: StateFlow<Long> = _connectedSince.asStateFlow()

        private val _switching = MutableStateFlow<Switching?>(null)

        /**
         * A live tunnel moving to another node, from the moment it is asked for until the
         * new node has carried a page (or the move was given up). The tunnel stays up the
         * whole time: the screen shows "switching", never "off".
         */
        val switching: StateFlow<Switching?> = _switching.asStateFlow()

        private val _notices = MutableSharedFlow<UiText>(extraBufferCapacity = 8)

        /** What the tunnel did by itself that the user should hear about (a way back). */
        val notices: SharedFlow<UiText> = _notices.asSharedFlow()

        private val _alwaysOn = MutableStateFlow<AlwaysOn?>(null)

        /**
         * Android's Always-on VPN for Volta, as the running service last saw it. Null
         * until a tunnel has run in this process, and on Android 9 and older, which
         * does not tell an app.
         */
        val alwaysOn: StateFlow<AlwaysOn?> = _alwaysOn.asStateFlow()

        /**
         * Set by the repository so the service can rebuild a config after a node dies
         * without waiting for the UI process to be alive.
         */
        @Volatile
        var failoverProvider: (suspend (failedServerId: Long) -> ConnectionPlan?)? = null

        /**
         * Set by the repository: raises the tunnel in the current connect mode. Used when
         * Android itself starts the service — Always-on VPN, or a restart after the
         * system killed the process — and no plan arrived with the intent.
         */
        @Volatile
        var autoStartProvider: (suspend (modeName: String?) -> Unit)? = null

        /** Told which node just proved it carries traffic, so auto-pick can start there. */
        @Volatile
        var healthyListener: (suspend (serverId: Long) -> Unit)? = null

        /**
         * Set by the repository: the node picked by hand ([failedId]) didn't carry
         * traffic, and the tunnel goes back to [backId]. Notes the failure, selects
         * [backId] again and builds its plan with today's settings; null vetoes the rollback.
         */
        @Volatile
        var revertProvider: (suspend (failedId: Long, backId: Long) -> ConnectionPlan?)? = null

        /** The repository invalidates in-flight results when mode or subscription scope changes. */
        private val selectionRevision = AtomicInteger()
        internal fun invalidateTunnelChecks() { selectionRevision.incrementAndGet() }

        /** A periodic guard can defer while the service is already testing or replacing the exit. */
        private val activeChecks = AtomicInteger()
        internal val tunnelCheckInProgress: Boolean get() = activeChecks.get() > 0

        fun connect(context: Context, plan: ConnectionPlan) {
            val i = Intent(context, VoltaVpnService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_CONFIG, plan.configJson)
                putExtra(EXTRA_SERVER_NAME, plan.serverName)
                putExtra(EXTRA_SERVER_ID, plan.serverId)
                putExtra(EXTRA_MTU, plan.mtu)
                putExtra(EXTRA_SOCKS_PORT, plan.socksPort)
                putExtra(EXTRA_PER_APP_MODE, plan.perAppMode.name)
                putExtra(EXTRA_PER_APP_PACKAGES, plan.perAppPackages.toTypedArray())
                putExtra(EXTRA_OPENFLUX_LINK, plan.openFluxLink)
                putExtra(EXTRA_HELPER_KIND, plan.helper?.kind)
                putExtra(EXTRA_HELPER_CONFIG, plan.helper?.config)
                putExtra(EXTRA_ORIGIN, plan.origin.name)
                putExtra(EXTRA_SELECTION_REVISION, selectionRevision.get())
            }
            startInForeground(context, i)
        }

        /**
         * Raises the tunnel in a connect mode (or the saved one), with the service in the
         * foreground from the first moment. Tiles and boot use this: the pick takes
         * seconds, and Android only lets a background app start a foreground service
         * right after the tap or broadcast, not once the measuring is done.
         */
        /**
         * False when Android refused the start: a background app may start a foreground
         * service only right after a tap, a boot or a similar exemption (Android 12+).
         */
        fun autoConnect(context: Context, modeName: String? = null): Boolean = runCatching {
            val i = Intent(context, VoltaVpnService::class.java)
                .setAction(ACTION_AUTO_CONNECT)
                .putExtra(EXTRA_MODE, modeName)
            startInForeground(context, i)
        }.onFailure { Log.w(TAG, "automatic start refused", it) }.isSuccess

        /**
         * Never throws: with the service already gone (an error ended it) there is
         * nothing to stop, and Android refuses a plain start from the background.
         */
        fun disconnect(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, VoltaVpnService::class.java).setAction(ACTION_DISCONNECT)
                )
            }.onFailure { Log.w(TAG, "disconnect not delivered", it) }
        }

        fun toggle(context: Context): Boolean = runCatching {
            startInForeground(context, Intent(context, VoltaVpnService::class.java).setAction(ACTION_TOGGLE))
        }.onFailure { Log.w(TAG, "toggle refused", it) }.isSuccess

        private fun startInForeground(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /**
         * One lock for every instance of the service. The helpers (OpenFlux, voltaproxy)
         * and the TUN bridge exist once per process, so a stopped service's cleanup must
         * be done before the next instance raises its tunnel, and never run into it.
         */
        private val connectionMutex = Mutex()

        /** Outlives an instance: the cleanup after onDestroy runs here, off the main thread. */
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile private var previousCleanup: Job? = null
    }

    /** Always-on VPN is set to Volta; [lockdown]: no internet at all without the VPN. */
    data class AlwaysOn(val on: Boolean, val lockdown: Boolean)

    /** A live tunnel on its way from one node to another. */
    data class Switching(val fromId: Long, val fromName: String, val toId: Long, val toName: String)

    /** Everything the service needs to raise a tunnel, built by the repository. */
    data class ConnectionPlan(
        val serverId: Long,
        val serverName: String,
        val configJson: String,
        val mtu: Int = 1420,
        val socksPort: Int = SOCKS_PORT_DEFAULT,
        /** Split tunnelling, applied to the VpnService.Builder. */
        val perAppMode: PerAppMode = PerAppMode.OFF,
        val perAppPackages: Set<String> = emptySet(),
        /** An OpenFlux server: the helper is started on this link before the core. */
        val openFluxLink: String = "",
        /** AmneziaWG or Hysteria v1: the voltaproxy helper runs this before the core. */
        val helper: ProxyHelper.Spec? = null,
        /** Who asked for this node; decides where a failed switch goes ([TunnelRequests.fallbackFor]). */
        val origin: SwitchOrigin = SwitchOrigin.AUTO
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunFd: ParcelFileDescriptor? = null
    private var xray: XrayCore? = null
    private var tun2Socks: Tun2Socks? = null
    private val tunnelActive = AtomicBoolean(false)
    private val pending = PendingJobs()
    private var watchdogJob: Job? = null
    private var initialExitJob: Job? = null

    /**
     * The tunnel asked for last: by the user (a connect intent) or by a failover. Set on
     * the main thread when a request is accepted, so the next one is compared with it.
     */
    @Volatile
    private var wanted: ConnectionPlan? = null

    /** What the VPN interface that is up right now was built from; null while down. */
    @Volatile
    private var runningTun: TunSpec? = null

    /**
     * The last plan that proved it carries traffic (passed its check) in this run of the
     * tunnel: where a failed manual switch goes back to. Forgotten when the tunnel goes.
     */
    @Volatile
    private var lastGoodPlan: ConnectionPlan? = null

    /**
     * Bumped by every connect and disconnect the user asks for. A queued connect that is
     * no longer the latest request is skipped: the newer one does the work, so tapping
     * through five servers does not raise five tunnels one after another.
     */
    @Volatile
    private var requestSeq = 0

    /** The latest start id Android delivered; stopping with it never drops a newer start. */
    @Volatile
    private var lastStartId = 0

    @Volatile
    private var destroyed = false

    @Volatile
    private var failoverAttempts = 0
    @Volatile
    private var healthJob: Job? = null
    @Volatile
    private var recoveryJob: Job? = null
    private var autoStartJob: Job? = null
    @Volatile
    private var runningPlan: ConnectionPlan? = null
    @Volatile
    private var switchPending: ConnectionPlan? = null
    @Volatile private var pausedStart: Attempt? = null
    @Volatile private var lastUnderlying: Network? = null
    private var callbackRegistered = false
    @Volatile
    private var networkRevision = 0
    private val pathAvailable = MutableStateFlow(0)
    @Volatile
    private var usablePath: Network? = null

    /**
     * Bumped whenever a core takes over the tunnel. A check that started under an older
     * core and reports it broken is about a node the tunnel already left.
     */
    @Volatile
    private var generation = 0

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }

    private val serverLabel: String get() = wanted?.serverName.orEmpty()

    /**
     * Follows the physical network under the tunnel (this app is excluded from its own
     * VPN, so its default network *is* the underlying one). Like v2rayNG we hand it to
     * setUnderlyingNetworks(): Android then reports the right metered/validated state
     * and keeps the VPN usable across Wi-Fi ↔ LTE hand-overs. After a hand-over the old
     * sockets to the server may be dead. Only a usable default path starts a new check.
     */
    private val underlyingCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network != lastUnderlying) changePath(null)
            lastUnderlying = network
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network == lastUnderlying) changePath(network.takeIf { caps.usable() })
        }

        override fun onLost(network: Network) {
            if (network != lastUnderlying) return
            lastUnderlying = null
            changePath(null)
        }
    }

    private fun NetworkCapabilities.usable(): Boolean =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
            !hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    /** A default callback may be delayed or coalesced while Android creates the VPN. */
    private fun refreshDefaultPath() {
        val revision = networkRevision
        val cm = connectivity ?: return
        val active = cm.activeNetwork ?: return
        if (cm.getNetworkCapabilities(active)?.usable() != true) return
        synchronized(this) {
            if (destroyed || revision != networkRevision || active != cm.activeNetwork) return
            lastUnderlying = active
            changePath(active)
        }
    }

    @Synchronized
    private fun changePath(network: Network?) {
        if (destroyed || network == usablePath) return
        usablePath = network
        networkRevision++
        if (network != null) pathAvailable.value = networkRevision
        if (runningPlan != null || pausedStart != null) _waitingForNetwork.value = network == null
        cancelChecks()
        runningPlan?.takeIf { it === wanted }?.let { publishExit(it, verified = false) }
        runCatching { setUnderlyingNetworks(network?.let { arrayOf(it) }) }
        if (network == null) runningPlan?.let { finishSwitch(it) }
        if (network != null && pausedStart != null) {
            resumeStart()
        } else if (network != null && runningPlan != null) {
            initialExitJob?.cancel()
            startHealthCheck(UiText.of(R.string.home_vpn_network_changed), handover = 0)
        }
    }

    @Synchronized
    private fun cancelChecks() {
        healthJob?.cancel()
        recoveryJob?.cancel()
    }

    private val probeClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** The check right after a switch: short, since the user is watching it. */
    private val switchProbeClient by lazy {
        probeClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3_500, TimeUnit.MILLISECONDS)
            .build()
    }

    private val stallProbeClient by lazy {
        switchProbeClient.newBuilder().callTimeout(2_000, TimeUnit.MILLISECONDS).build()
    }

    override fun onCreate() {
        super.onCreate()
        tun2Socks = Tun2Socks(this)
        TrafficRecorder.init(this)
        VpnNotificationHelper.ensureChannel(this)
        callbackRegistered = runCatching { checkNotNull(connectivity).registerDefaultNetworkCallback(underlyingCallback) }
            .onFailure { Log.w(TAG, "Default network callback unavailable", it) }
            .isSuccess
        scope.launch { refreshDefaultPath() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // Turning Always-on or its lockdown on in Android's settings starts the service.
        noteAlwaysOn()
        when (intent?.action) {
            ACTION_CONNECT -> {
                val plan = planOf(intent)
                val revision = intent.getIntExtra(EXTRA_SELECTION_REVISION, selectionRevision.get())
                // Foreground must be entered synchronously or Android kills the start.
                enterForeground(plan.serverName, connecting = true)
                if (revision != selectionRevision.get()) {
                    val staleSeq = requestSeq
                    enqueue {
                        if (staleSeq != requestSeq) return@enqueue
                        if (wanted == null && !tunnelActive.get()) doDisconnect()
                        else if (tunnelActive.get()) enterForeground(serverLabel, connecting = false)
                    }
                } else if (TunnelRequests.isRepeat(_state.value, plan, wanted)) {
                    enterForeground(serverLabel, connecting = false)
                    Log.d(TAG, "Ignoring duplicate connect while state=${_state.value}")
                } else {
                    val seq = acceptRequest(plan)
                    _error.value = null
                    if (_state.value != VpnConnectionState.CONNECTED) {
                        _state.value = VpnConnectionState.CONNECTING
                        _serverName.value = plan.serverName
                        _serverId.value = plan.serverId
                    } else {
                        // Shown at once, before the queue gets to it: the tunnel stays up.
                        _switching.value = TunnelRequests.switchingFor(
                            _serverId.value, _serverName.value, _switching.value, plan
                        )
                    }
                    enqueue {
                        // A newer connect or a disconnect came in meanwhile: theirs stands.
                        if (seq != requestSeq) return@enqueue
                        failoverAttempts = 0
                        moveTo(plan, seq, revision = revision)
                    }
                }
            }

            ACTION_DISCONNECT -> requestDisconnect()

            ACTION_TOGGLE -> {
                // Started with startForegroundService (the notification, a shortcut):
                // the foreground promise is kept on every branch.
                enterForeground(serverLabel, connecting = _state.value != VpnConnectionState.CONNECTED)
                when (_state.value) {
                    VpnConnectionState.CONNECTED, VpnConnectionState.CONNECTING -> requestDisconnect()
                    VpnConnectionState.DISCONNECTING -> Unit
                    VpnConnectionState.DISCONNECTED, VpnConnectionState.ERROR -> {
                        val plan = wanted
                        if (plan == null) {
                            // A fresh service knows no config; connect in the saved mode.
                            startOnItsOwn()
                        } else {
                            val seq = acceptRequest(plan)
                            _state.value = VpnConnectionState.CONNECTING
                            _error.value = null
                            enqueue {
                                if (seq != requestSeq) return@enqueue
                                failoverAttempts = 0
                                moveTo(plan, seq)
                            }
                        }
                    }
                }
            }

            ACTION_AUTO_CONNECT -> startOnItsOwn(intent.getStringExtra(EXTRA_MODE))

            // Always-on VPN (android.net.VpnService) or a sticky restart (null intent).
            SERVICE_INTERFACE, null -> startOnItsOwn()

            else -> if (tunnelActive.get()) enterForeground(serverLabel, connecting = false)
        }
        // Sticky while a tunnel is wanted: if Android kills the process, it brings the
        // service back and startOnItsOwn() reconnects in the same mode.
        // A notification stop is final even if Android kills us before the queued cleanup runs.
        if (_state.value == VpnConnectionState.DISCONNECTING) return START_NOT_STICKY
        return if (tunnelActive.get() || _state.value == VpnConnectionState.CONNECTING) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    private fun planOf(intent: Intent): ConnectionPlan = ConnectionPlan(
        serverId = intent.getLongExtra(EXTRA_SERVER_ID, 0),
        serverName = intent.getStringExtra(EXTRA_SERVER_NAME).orEmpty(),
        configJson = intent.getStringExtra(EXTRA_CONFIG).orEmpty(),
        mtu = intent.getIntExtra(EXTRA_MTU, 1420),
        socksPort = intent.getIntExtra(EXTRA_SOCKS_PORT, SOCKS_PORT_DEFAULT),
        perAppMode = runCatching {
            PerAppMode.valueOf(intent.getStringExtra(EXTRA_PER_APP_MODE).orEmpty())
        }.getOrDefault(PerAppMode.OFF),
        perAppPackages = intent.getStringArrayExtra(EXTRA_PER_APP_PACKAGES)?.toSet().orEmpty(),
        openFluxLink = intent.getStringExtra(EXTRA_OPENFLUX_LINK).orEmpty(),
        helper = helperOf(intent),
        origin = runCatching { SwitchOrigin.valueOf(intent.getStringExtra(EXTRA_ORIGIN).orEmpty()) }
            .getOrDefault(SwitchOrigin.AUTO)
    )

    /**
     * Runs [block] under the connect lock, after the jobs already waiting. Counted, so a
     * job that would stop the service sees whether another one waits behind it.
     */
    private fun enqueue(block: suspend () -> Unit): Job {
        pending.enter()
        val predecessor = previousCleanup
        return scope.launch {
            predecessor?.join()
            connectionMutex.withLock {
                block()
                // A failed job may have left stopping to the last job in the queue.
                if (!tunnelActive.get() &&
                    (_state.value == VpnConnectionState.ERROR || _state.value == VpnConnectionState.DISCONNECTED)
                ) {
                    stopUnlessMoreQueued()
                }
            }
        }.also { job -> job.invokeOnCompletion { pending.leave() } }
    }

    @Synchronized
    private fun acceptRequest(plan: ConnectionPlan?): Int {
        ++requestSeq
        _waitingForNetwork.value = false
        initialExitJob?.cancel()
        _checkingExit.value = false
        wanted = plan
        pausedStart = null
        cancelChecks()
        autoStartJob?.cancel()
        return requestSeq
    }

    /**
     * The user turns the VPN off. A connect asked for after this (a quick off-and-on) is
     * a new request, never dropped as a repeat of the old one.
     */
    private fun requestDisconnect() {
        // The notification and quick settings tile bypass the screen's cancellation path.
        (application as? VoltaApp)?.repository?.cancelPick()
        val seq = acceptRequest(null)
        abandonStart()
        _state.value = VpnConnectionState.DISCONNECTING
        watchdogJob?.cancel()
        enqueue { if (seq == requestSeq) doDisconnect() }
    }

    /**
     * Turning off while an OpenFlux helper still waits for its exit (or for a captcha)
     * must not wait those seconds or minutes for the connect to give up: the helper is
     * let go at once, and the waiting connect ends without moving to another node.
     */
    private fun abandonStart() {
        if (_state.value == VpnConnectionState.CONNECTING) {
            // Stopping waits for the helper to exit: not on the main thread.
            scope.launch { runCatching { OpenFluxRunner.stop() } }
        }
    }

    /**
     * The OpenFlux helper for the node, before the core hands it anything: it waits
     * until a carrier reaches the exit, or a captcha is passed. Not reaching the exit is
     * the node's failure ([NodeStartException]), and the tunnel moves to another node
     * as it does for a node that stops answering.
     */
    private suspend fun startOpenFlux(link: String) {
        OpenFluxRunner.start(this, link).onFailure { e ->
            if (e is CancellationException) throw e
            throw NodeStartException(e.message ?: getString(R.string.home_vpn_openflux_failed), e)
        }
    }

    /** The node itself did not come up (its OpenFlux exit didn't answer). */
    private class NodeStartException(message: String, cause: Throwable?) : Exception(message, cause)

    private fun startOnItsOwn(modeName: String? = null) {
        if (_state.value == VpnConnectionState.DISCONNECTING) {
            enterForeground(serverLabel, connecting = true)
            val seq = requestSeq
            enqueue {
                if (seq == requestSeq && _state.value == VpnConnectionState.DISCONNECTED) {
                    startOnItsOwn(modeName)
                }
            }
            return
        }
        if (tunnelActive.get() || _state.value == VpnConnectionState.CONNECTING) {
            enterForeground(serverLabel, connecting = !tunnelActive.get())
            return
        }
        enterForeground(serverLabel, connecting = true)
        _state.value = VpnConnectionState.CONNECTING
        _error.value = null
        // The provider's connect may carry the very plan this instance last used;
        // it must not be dropped as a duplicate of a connect that is not running.
        val seq = acceptRequest(null)
        val provider = autoStartProvider
        autoStartJob = scope.launch {
            if (provider == null) {
                enqueue { if (seq == requestSeq) fail(UiText.of(R.string.home_vpn_auto_start_failed)) }
                return@launch
            }
            // The provider ends in connect(), which arrives here as ACTION_CONNECT.
            try {
                var observed = pathAvailable.value
                retryOfflineStart(wait = { pause ->
                    synchronized(this@VoltaVpnService) {
                        if (seq != requestSeq) throw CancellationException()
                        _waitingForNetwork.value = true
                    }
                    withTimeoutOrNull(pause) { pathAvailable.first { it != observed } }
                }) {
                    synchronized(this@VoltaVpnService) {
                        if (seq != requestSeq) throw CancellationException()
                        _waitingForNetwork.value = false
                    }
                    observed = pathAvailable.value
                    try {
                        provider(modeName)
                        true
                    } catch (e: UiTextException) {
                        if ((e.text as? UiText.Res)?.id != R.string.servers_balancer_offline) throw e
                        false
                    }
                }
            } catch (e: CancellationException) {
                // The service itself is going away.
                if (!isActive) throw e
                // The pick was stopped (a second tap on the disc): leave quietly.
                enqueue { if (seq == requestSeq) doDisconnect() }
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (seq != requestSeq) return@launch
                Log.w(TAG, "automatic start failed", e)
                val message = e.uiText(UiText.of(R.string.home_connect_failed))
                // Started from a tile or at boot, there is no screen to show the error on.
                // Posted to the main looper: it must outlive this service's scope.
                val app = applicationContext
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Toast.makeText(app, "Volta: ${message.resolve(app)}", Toast.LENGTH_LONG).show()
                }
                // Only if nothing else took over meanwhile (the user's own connect).
                enqueue { if (seq == requestSeq) fail(message) }
            }
        }
    }

    /** A → B → A or a new request for the same server still invalidates the first A. */
    private inner class Attempt(val plan: ConnectionPlan) {
        val seq = requestSeq
        val gen = generation
        val path = networkRevision
        val selection = selectionRevision.get()

        fun selected() = !destroyed && wanted === plan && seq == requestSeq && gen == generation
        fun current() = selected() && path == networkRevision && selection == selectionRevision.get() &&
            hasUnderlyingNetwork()
    }

    /** The bridge may already be carrying packets while the new exit is still unverified. */
    @Synchronized
    private fun publishExit(plan: ConnectionPlan, verified: Boolean) {
        val state = exitState(verified, !destroyed && wanted === plan) ?: return
        if (!verified) {
            _state.value = state
            _connectedSince.value = 0L
        } else {
            initialExitJob?.cancel()
            _checkingExit.value = false
            _waitingForNetwork.value = false
            if (_connectedSince.value == 0L) _connectedSince.value = System.currentTimeMillis()
            _state.value = state
        }
        enterForeground(plan.serverName, connecting = !verified)
    }

    private suspend fun Attempt.selectionValid(): Boolean {
        if (!selected() || selection != selectionRevision.get()) return false
        val id = try {
            (application as? VoltaApp)?.repository?.selectedServer?.first()?.id
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not verify selected exit", e)
            null
        }
        currentCoroutineContext().ensureActive()
        return selected() && selectionMatches(plan.serverId, id, selection, selectionRevision.get())
    }

    private fun discardObsolete(check: Attempt) = enqueue {
        if (check.selected() && runningPlan === check.plan && _state.value == VpnConnectionState.CONNECTING) {
            fail(UiText.of(R.string.home_server_none))
        }
    }

    /** Starting, switching, changing networks and a traffic stall share one cancellable check. */
    @Synchronized
    private fun startHealthCheck(
        reason: UiText,
        stall: TunnelStallPolicy.Signal? = null,
        handover: Int? = null
    ) {
        val plan = runningPlan ?: return
        if (wanted !== plan || !tunnelActive.get() || destroyed) return
        if (stall != null && (healthJob?.isActive == true || recoveryJob?.isActive == true)) return
        healthJob?.cancel()
        val check = Attempt(plan)
        val switched = switchPending === plan
        val starting = _state.value == VpnConnectionState.CONNECTING && lastGoodPlan == null
        val client = when {
            stall != null -> stallProbeClient
            switched || starting || handover != null -> switchProbeClient
            else -> probeClient
        }
        val attempts = when {
            stall != null -> STALL_ATTEMPTS
            handover != null -> HANDOVER_ATTEMPTS
            switched -> SWITCH_ATTEMPTS
            else -> HEALTH_ATTEMPTS
        }
        activeChecks.incrementAndGet()
        healthJob = scope.launch {
            if (handover != null) delay(handoverDelayMs(handover))
            if (!check.selectionValid()) {
                if (check.selected()) discardObsolete(check)
                return@launch
            }
            val ok = verifyTunnel(
                attempts, when {
                    handover != null -> 350L
                    switched || starting || stall != null -> SWITCH_RETRY_PAUSE_MS
                    else -> 2_500L
                },
                { tunnelActive.get() && check.current() && stall?.current != false }
            ) { probeThroughTunnel(client) } ?: run {
                if (isActive && check.selected() && check.selection != selectionRevision.get()) {
                    discardObsolete(check)
                } else if (switched && isActive && check.selected()) finishSwitch(plan)
                return@launch
            }
            if (!check.selectionValid()) {
                if (check.selected()) discardObsolete(check)
                return@launch
            }
            if (!ok) {
                if (isActive) reportBroken(reason, check, switched, stall, fromProbe = true, handover = handover)
                return@launch
            }
            synchronized(this@VoltaVpnService) {
                if (!isActive || !tunnelActive.get() || !check.current()) return@launch
                failoverAttempts = 0
                lastGoodPlan = plan
                switchPending = null
                finishSwitch(plan)
                publishExit(plan, verified = true)
            }
            currentCoroutineContext().ensureActive()
            if (!check.current()) return@launch
            try {
                healthyListener?.invoke(plan.serverId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not remember the verified exit", e)
            }
        }
        healthJob?.invokeOnCompletion { activeChecks.decrementAndGet() }
    }

    @Synchronized
    private fun finishSwitch(plan: ConnectionPlan) {
        if (wanted !== plan || runningPlan !== plan) return
        val moving = _switching.value ?: return
        _switching.compareAndSet(moving, pendingSwitch(moving, plan.serverId))
    }

    /**
     * Brings the tunnel to [plan]: when the VPN interface that is up fits it, only the
     * core (and its helpers) is replaced; otherwise the whole tunnel is rebuilt. Decided
     * here, under the lock, against what really runs.
     */
    private suspend fun moveTo(
        plan: ConnectionPlan, seq: Int, previous: Attempt? = null,
        revision: Int = previous?.selection ?: selectionRevision.get()
    ) {
        currentCoroutineContext().ensureActive()
        val attempt = synchronized(this) {
            if (destroyed || seq != requestSeq || previous?.current() == false) return
            generation++
            initialExitJob?.cancel()
            _checkingExit.value = false
            wanted = plan
            pausedStart = null
            runningPlan = null
            switchPending = null
            recoveryJob = null
            publishExit(plan, verified = false)
            Attempt(plan)
        }
        if (attempt.selection != revision || !attempt.selectionValid()) {
            if (attempt.selected()) fail(UiText.of(R.string.home_server_none))
            return
        }
        val next = TunnelRequests.tunOf(plan)
        // The interface and its bridge are what apps see; the core behind them may be
        // missing for a moment (a swap whose node failed to start), and is replaced anyway.
        val tunUp = tunnelActive.get() && tunFd != null && tun2Socks?.isRunning() == true
        if (TunnelRequests.canSwapCore(runningTun, tunUp, next)) {
            Log.i(TAG, "Swapping the core onto a new node")
            swapCore(attempt)
        } else {
            if (tunUp) Log.i(TAG, "Reconnecting onto a new config")
            doConnect(attempt)
        }
    }

    private fun Attempt.canStart(): Boolean {
        if (!selected()) return false
        if (selection == selectionRevision.get()) return true
        fail(UiText.of(R.string.home_server_none))
        return false
    }

    /** A handover during native startup needs a fresh probe on the new path, never an old verdict. */
    @Synchronized
    private fun monitorCore(attempt: Attempt, switching: Boolean) {
        if (!attempt.canStart()) return
        refreshDefaultPath()
        runningPlan = attempt.plan
        tunnelActive.set(true)
        _checkingExit.value = true
        if (lastGoodPlan == null) watchInitialExit(attempt)
        watchdogJob?.cancel()
        watchdogJob = scope.launch { watchdog(attempt) }
        if (switching) switchPending = attempt.plan
        if (usablePath == null) {
            _waitingForNetwork.value = true
            finishSwitch(attempt.plan)
            return
        }
        startHealthCheck(UiText.of(R.string.home_server_not_responding))
    }

    private fun watchInitialExit(attempt: Attempt, paused: Boolean = false) {
        fun pending() = attempt.selected() && if (paused) pausedStart === attempt else runningPlan === attempt.plan
        var started = SystemClock.elapsedRealtime()
        initialExitJob = scope.launch {
            while (pending() && (paused || lastGoodPlan == null)) {
                delay(1_000)
                if (!pending()) return@launch
                if (!hasUnderlyingNetwork()) refreshDefaultPath()
                if (!hasUnderlyingNetwork()) {
                    started = SystemClock.elapsedRealtime()
                    synchronized(this@VoltaVpnService) {
                        if (pending() && !hasUnderlyingNetwork()) _waitingForNetwork.value = true
                    }
                    continue
                }
                if (SystemClock.elapsedRealtime() - started < INITIAL_EXIT_LIMIT_MS) continue
                val timedPath = networkRevision
                enqueue {
                    synchronized(this@VoltaVpnService) {
                        if (timedPath != networkRevision && !paused) return@enqueue
                        if (!hasUnderlyingNetwork()) {
                            if (pending()) watchInitialExit(attempt, paused)
                            return@enqueue
                        }
                        if (!initialExitExpired(SystemClock.elapsedRealtime() - started,
                                pending(), _state.value == VpnConnectionState.CONNECTING,
                                !paused && lastGoodPlan != null)) return@enqueue
                        healthJob?.cancel()
                        recoveryJob?.cancel()
                        generation++
                    }
                    fail(UiText.of(if (hasUnderlyingNetwork()) R.string.home_server_not_responding
                        else R.string.home_vpn_network_changed))
                }
                return@launch
            }
        }
    }

    private suspend fun doConnect(attempt: Attempt) {
        val plan = attempt.plan
        if (!attempt.canStart()) return
        val name = plan.serverName
        if (plan.configJson.isBlank()) {
            fail(UiText.of(R.string.home_server_none))
            return
        }
        _state.value = VpnConnectionState.CONNECTING
        _serverName.value = name
        _serverId.value = plan.serverId
        _error.value = null

        try {
            cleanup()
            if (!attempt.canStart()) return

            // An OpenFlux server: its helper must carry traffic before the core hands
            // anything to it. Waits for the carriers to reach the exit, or a captcha.
            if (plan.openFluxLink.isNotBlank()) {
                enterForeground(name, connecting = true)
                startOpenFlux(plan.openFluxLink)
            }
            currentCoroutineContext().ensureActive()
            if (!attempt.canStart()) return
            // AmneziaWG / Hysteria v1: the helper's proxy must listen before the core.
            plan.helper?.let { ProxyHelper.start(this, it).getOrThrow() }
            currentCoroutineContext().ensureActive()
            if (!attempt.canStart()) return

            // The core comes up first. Raising the TUN before it would black-hole every
            // packet on the device while geodata is unpacked and the core boots.
            startCore(attempt)
            currentCoroutineContext().ensureActive()
            if (!attempt.canStart()) return

            val tun = TunnelRequests.tunOf(plan)
            val useIpv6 = hasGlobalIpv6()
            val builder = Builder()
                .setSession("Volta · $name")
                .setMtu(tun.mtu)
                .addAddress("10.10.14.1", 30)
                .addRoute("0.0.0.0", 0)
                .setBlocking(false)
            // When the core answers DNS: 10.10.14.2, the other address of this /30.
            tun.dns.forEach { builder.addDnsServer(it) }

            applyPerAppRules(builder, plan.perAppMode, plan.perAppPackages)

            // Claiming ::/0 on an IPv4-only network makes apps prefer a route that
            // cannot carry traffic, which reads as "VPN connected but nothing loads".
            if (useIpv6) {
                builder.addAddress("fd00:10:10::1", 126)
                builder.addRoute("::", 0)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            if (!attempt.canStart()) return
            val fd = builder.establish()
                ?: throw UiTextException(UiText.of(R.string.home_vpn_no_interface), this)
            tunFd = fd
            noteAlwaysOn()

            val bridge = tun2Socks ?: Tun2Socks(this).also { tun2Socks = it }
            bridge.start(fd.fd, tun.mtu, tun.socksPort).getOrThrow()
            if (!bridge.isRunning()) throw UiTextException(UiText.of(R.string.home_vpn_not_started), this)

            currentCoroutineContext().ensureActive()
            if (!attempt.selected()) return
            if (!attempt.selectionValid()) {
                if (attempt.selected()) fail(UiText.of(R.string.home_server_none))
                return
            }
            runningTun = tun
            _traffic.value = TrafficStats()
            monitorCore(attempt, switching = false)
        } catch (e: CancellationException) {
            // The service is going away; its own cleanup takes what was started.
            throw e
        } catch (e: NodeStartException) {
            // Turned off meanwhile: the disconnect queued behind this finishes the job.
            if (!attempt.selected()) return
            Log.w(TAG, "node did not come up", e)
            recoverStartFailure(attempt, e.uiText(UiText.of(R.string.home_connect_failed)), switching = false)
        } catch (e: Exception) {
            if (!attempt.selected()) return
            Log.e(TAG, "connect failed", e)
            fail(e.uiText(UiText.of(R.string.home_connect_failed)))
        }
    }

    /**
     * Moves a live tunnel to another node by replacing only the core. The VPN interface
     * and the TUN bridge stay up (the new core listens on the same local port), so the
     * switch costs the open connections a moment, not the whole tunnel.
     */
    private suspend fun swapCore(attempt: Attempt) {
        val plan = attempt.plan
        if (!attempt.canStart()) return
        val name = plan.serverName
        // From the node that carries the tunnel now, or back onto it when a move away
        // never got as far as starting its core.
        _switching.value = TunnelRequests.switchingFor(_serverId.value, _serverName.value, _switching.value, plan)
        _serverName.value = name
        _serverId.value = plan.serverId
        watchdogJob?.cancel()
        synchronized(this) { healthJob?.cancel() }
        runCatching { xray?.stop() }
        xray = null
        try {
            // The new node may need an OpenFlux helper (another link replaces the one
            // running: only one runs at a time), or none: then a running one stops. Its
            // exit can take seconds to answer; the VPN interface stays up meanwhile, so
            // apps wait instead of leaking past the tunnel.
            val openFluxLink = plan.openFluxLink
            if (openFluxLink.isNotBlank()) {
                startOpenFlux(openFluxLink)
            } else {
                OpenFluxRunner.stop()
            }
            currentCoroutineContext().ensureActive()
            if (!attempt.canStart()) return
            // The same for the voltaproxy helper: needed, a different one, or none.
            val helper = plan.helper
            if (helper != null) ProxyHelper.start(this, helper).getOrThrow() else ProxyHelper.stop()
            currentCoroutineContext().ensureActive()
            if (!attempt.canStart()) return
            startCore(attempt)
            currentCoroutineContext().ensureActive()
            if (!attempt.selected()) return
            if (!attempt.selectionValid()) {
                if (attempt.selected()) fail(UiText.of(R.string.home_server_none))
                return
            }
            monitorCore(attempt, switching = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Turned off meanwhile: the disconnect queued behind this finishes the job.
            if (!attempt.selected()) return
            Log.w(TAG, "node did not come up in a swap", e)
            recoverStartFailure(attempt, e.uiText(UiText.of(R.string.home_connect_failed)), switching = true)
        }
    }

    /**
     * A rapid off/on can encounter the same closing listeners as a server swap.
     */
    private suspend fun startCore(attempt: Attempt) {
        val configJson = attempt.plan.configJson
        val first = newCore().also { xray = it }
        val started = first.start(configJson, tunFd = 0)
        if (started.isSuccess) return
        Log.w(TAG, "core refused to start, once more", started.exceptionOrNull())
        runCatching { first.stop() }
        xray = null
        delay(SWAP_RETRY_PAUSE_MS)
        currentCoroutineContext().ensureActive()
        if (!attempt.canStart()) return
        val second = newCore().also { xray = it }
        second.start(configJson, tunFd = 0).getOrThrow()
    }

    private suspend fun recoverStartFailure(attempt: Attempt, reason: UiText, switching: Boolean) {
        currentCoroutineContext().ensureActive()
        if (!attempt.selected()) return
        try {
            if (attempt.current()) {
                if (switching) switchFailed(attempt, reason) else failOver(reason, attempt)
            }
        } finally {
            // A handover can also interrupt the backoff or the repository lookup. No
            // watchdog exists until the core starts, so retain the request for onAvailable.
            if (currentCoroutineContext().isActive && attempt.selected() && runningPlan == null &&
                _state.value == VpnConnectionState.CONNECTING
            ) {
                if (!callbackRegistered || attempt.selection != selectionRevision.get() || attempt.current()) {
                    fail(reason)
                } else synchronized(this) {
                    if (attempt.selected()) {
                        pausedStart = attempt
                        watchInitialExit(attempt, paused = true)
                        if (hasUnderlyingNetwork()) resumeStart()
                    }
                }
            }
        }
    }

    private fun resumeStart() {
        val paused = pausedStart ?: return
        enqueue {
            val fresh = synchronized(this) {
                if (pausedStart !== paused || !paused.selected() || !hasUnderlyingNetwork()) return@enqueue
                Attempt(paused.plan)
            }
            if (paused.selection != fresh.selection) return@enqueue fail(UiText.of(R.string.home_connect_failed))
            moveTo(paused.plan, paused.seq, fresh)
        }
    }

    /**
     * Holding the connect lock: the node the tunnel was just moved to didn't come up or
     * doesn't carry traffic. A pick by hand goes back to the node that worked before
     * (and says so); anything else moves on to the next best node.
     */
    private suspend fun switchFailed(check: Attempt, reason: UiText) {
        currentCoroutineContext().ensureActive()
        if (!check.current()) return
        val plan = check.plan
        val back = lastGoodPlan
        when (TunnelRequests.fallbackFor(plan.origin, plan.serverId, back?.serverId)) {
            Fallback.BACK -> {
                val home = back ?: return failOver(reason, check)
                val target = try {
                    rollbackTarget(plan.serverId, home, revertProvider)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "no fresh plan for the way back", e)
                    null
                }
                currentCoroutineContext().ensureActive()
                if (!check.current()) return
                if (target == null) return fail(reason)
                Log.i(TAG, "switch to ${plan.serverName} failed, back to ${target.serverName}")
                _notices.tryEmit(UiText.of(R.string.home_switch_back, plan.serverName, target.serverName))
                moveTo(target, check.seq, check)
            }

            Fallback.NEXT -> failOver(reason, check)
        }
    }

    private fun helperOf(intent: Intent): ProxyHelper.Spec? {
        val kind = intent.getStringExtra(EXTRA_HELPER_KIND).orEmpty()
        val config = intent.getStringExtra(EXTRA_HELPER_CONFIG).orEmpty()
        return if (kind.isBlank() || config.isBlank()) null else ProxyHelper.Spec(kind, config)
    }

    /** A core whose own shutdown counts only while it still carries the tunnel. */
    private fun newCore(): XrayCore {
        lateinit var core: XrayCore
        core = XrayCore(this) { if (xray === core) onCoreStoppedItself() }
        return core
    }

    /** One sampler, also while the display is off. The check never blocks traffic accounting. */
    private suspend fun watchdog(attempt: Attempt) {
        val plan = attempt.plan
        val stalls = TunnelStallPolicy()
        var path = networkRevision
        var selection = attempt.selection
        var uplinkTotal = 0L
        var downlinkTotal = 0L
        var notificationTick = 0

        while (tunnelActive.get()) {
            delay(2_000)
            if (!tunnelActive.get() || !attempt.selected()) break
            if (!callbackRegistered || (_state.value == VpnConnectionState.CONNECTING && !hasUnderlyingNetwork())) {
                refreshDefaultPath()
            }

            val openFluxDown = plan.openFluxLink.isNotBlank() && !OpenFluxRunner.isRunning()
            val helperDown = plan.helper != null && !ProxyHelper.isRunning()
            if (xray?.isRunning() != true || tun2Socks?.isRunning() != true || openFluxDown || helperDown) {
                if (!hasUnderlyingNetwork() || recoveryJob?.isActive == true) continue
                Log.w(
                    TAG,
                    "component died — core=${xray?.isRunning()} tun=${tun2Socks?.isRunning()} " +
                        "openflux=${!openFluxDown} helper=${!helperDown}"
                )
                // Its own job: recovery restarts the tunnel, which cancels this one.
                reportBroken(UiText.of(R.string.home_vpn_connection_dropped), Attempt(plan))
                continue
            }

            // Xray resets a counter when it is read, so these are deltas.
            val (upDelta, downDelta) = xray?.trafficDelta(ConfigBuilder.PROXY_TAG) ?: (0L to 0L)
            currentCoroutineContext().ensureActive()
            if (!attempt.selected()) return
            uplinkTotal += upDelta
            downlinkTotal += downDelta
            TrafficRecorder.count(upDelta, downDelta)
            _traffic.value = TrafficStats(
                uplinkBytes = uplinkTotal,
                downlinkBytes = downlinkTotal,
                uplinkSpeed = upDelta / 2,
                downlinkSpeed = downDelta / 2
            )

            if (++notificationTick >= 5) {
                notificationTick = 0
                enterForeground(serverLabel, connecting = _state.value != VpnConnectionState.CONNECTED)
            }

            if (_state.value == VpnConnectionState.CONNECTING) {
                if (recoveryJob?.isActive == true) {
                    // A late reply or a quiet sample still vetoes a pending stall replacement.
                    stalls.sample(SystemClock.elapsedRealtime(), upDelta, downDelta)
                    continue
                }
                stalls.reset()
                if (selection != selectionRevision.get()) {
                    discardObsolete(attempt)
                    return
                }
                if (usablePath != null && healthJob?.isActive != true &&
                    hasUnderlyingNetwork() && attempt.selected()
                ) {
                    synchronized(this) {
                        if (_state.value == VpnConnectionState.CONNECTING && attempt.selected() &&
                            healthJob?.isActive != true && recoveryJob?.isActive != true
                        ) startHealthCheck(UiText.of(R.string.home_server_not_responding))
                    }
                }
                continue
            }
            if (path != networkRevision || selection != selectionRevision.get() || usablePath == null) {
                path = networkRevision
                selection = selectionRevision.get()
                stalls.reset()
                continue
            }
            val signal = stalls.sample(SystemClock.elapsedRealtime(), upDelta, downDelta) ?: continue
            if (healthJob?.isActive == true || recoveryJob?.isActive == true || !hasUnderlyingNetwork()) {
                stalls.reset()
                continue
            }
            if (path == networkRevision && selection == selectionRevision.get() && attempt.selected()) {
                startHealthCheck(UiText.of(R.string.home_vpn_server_stopped_answering), stall = signal)
            }
        }
    }

    private fun onCoreStoppedItself() {
        val plan = runningPlan ?: return
        reportBroken(UiText.of(R.string.home_vpn_core_stopped), Attempt(plan))
    }

    /** A single queued recovery per live core, cancellable before the provider returns. */
    @Synchronized
    private fun reportBroken(
        reason: UiText,
        check: Attempt,
        switched: Boolean = false,
        stall: TunnelStallPolicy.Signal? = null,
        fromProbe: Boolean = false,
        handover: Int? = null
    ) {
        if (!check.selected() || !tunnelActive.get() || recoveryJob?.isActive == true || usablePath == null ||
            check.path != networkRevision || check.selection != selectionRevision.get()
        ) return
        if (!fromProbe) healthJob?.cancel()
        activeChecks.incrementAndGet()
        recoveryJob = enqueue {
            if (!check.current() || !tunnelActive.get() || stall?.current == false) return@enqueue
            publishExit(check.plan, verified = false)
            if (switched || switchPending === check.plan) switchFailed(check, reason)
            else failOver(reason, check, stall, handover)
        }
        recoveryJob?.invokeOnCompletion { activeChecks.decrementAndGet() }
    }

    /**
     * Holding the connect lock: the next node the repository picks in place of the one
     * in use (it stays in the group the mode asks for), or the error when there is none.
     */
    private suspend fun failOver(reason: UiText, check: Attempt, stall: TunnelStallPolicy.Signal? = null, handover: Int? = null) {
        currentCoroutineContext().ensureActive()
        if (!check.current() || stall?.current == false) return
        fun noReplacement() {
            if (stall != null || !check.current()) return
            if (handover == null) return fail(reason)
            synchronized(this) {
                if (!check.current() || runningPlan !== check.plan) return
                // Keep the existing TUN while the new route settles. A new request cancels this job.
                _waitingForNetwork.value = true
                startHealthCheck(reason, handover = (handover + 1).coerceAtMost(5))
            }
        }
        val provider = failoverProvider
        if (provider != null && failoverAttempts < MAX_FAILOVERS) {
            val failedId = check.plan.serverId
            val failedName = check.plan.serverName
            return withCurrentReplacement(
                if (handover != null) 0L else 700L * (failoverAttempts + 1),
                { check.current() && stall?.current != false },
                {
                    try {
                        provider(failedId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not choose a replacement", e)
                        null
                    }
                }
            ) { plan ->
                if (plan == null) {
                    noReplacement()
                    return@withCurrentReplacement
                }
                failoverAttempts++
                Log.i(TAG, "failover #$failoverAttempts -> ${plan.serverName}")
                if (tunnelActive.get() && plan.serverId != failedId) {
                    _notices.tryEmit(UiText.of(R.string.home_switch_moved, failedName, plan.serverName))
                }
                moveTo(plan.copy(origin = SwitchOrigin.AUTO), check.seq, check)
            }
        }
        noReplacement()
    }

    private fun fail(message: UiText) {
        _error.value = message
        _state.value = VpnConnectionState.ERROR
        lastGoodPlan = null
        cleanup()
        stopUnlessMoreQueued()
    }

    private fun doDisconnect() {
        _state.value = VpnConnectionState.DISCONNECTING
        lastGoodPlan = null
        cleanup()
        _state.value = VpnConnectionState.DISCONNECTED
        stopUnlessMoreQueued()
    }

    /**
     * Ends the service, unless another request is already on its way: one queued here,
     * or a start Android has not delivered yet (stopping with the latest start id
     * refuses then). Either one carries on in this service.
     */
    private fun stopUnlessMoreQueued() {
        if (!pending.alone()) return
        if (stopSelfResult(lastStartId)) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun cleanup() {
        _waitingForNetwork.value = false
        initialExitJob?.cancel()
        initialExitJob = null
        _checkingExit.value = false
        runningPlan = null
        switchPending = null
        pausedStart = null
        watchdogJob?.cancel()
        watchdogJob = null
        synchronized(this) {
            healthJob?.cancel()
            healthJob = null
        }
        // The bytes of the last half minute, before the counters are gone.
        TrafficRecorder.flush()
        tunnelActive.set(false)
        runningTun = null
        _switching.value = null
        _connectedSince.value = 0
        _traffic.value = TrafficStats()
        runCatching { tun2Socks?.stop() }
        runCatching { xray?.stop() }
        xray = null
        runCatching { OpenFluxRunner.stop() }
        runCatching { ProxyHelper.stop() }
        runCatching { tunFd?.close() }
        tunFd = null
    }

    /**
     * Into the foreground with the status notification. Never throws: Android 12+ may
     * refuse a service it restarted itself (sticky) or one Always-on started; the tunnel
     * still comes up then, since the system holds on to an established VPN.
     */
    private fun enterForeground(serverName: String, connecting: Boolean) {
        if (destroyed) return
        try {
            val pending = connecting || _state.value != VpnConnectionState.CONNECTED
            startForeground(VpnNotificationHelper.NOTIFICATION_ID, buildNotification(serverName, pending))
        } catch (e: Exception) {
            Log.w(TAG, "foreground refused", e)
        }
    }

    private fun buildNotification(serverName: String, connecting: Boolean): Notification =
        VpnNotificationHelper.build(
            // The app's context: on Android 12 and older it follows a language switch made
            // while the tunnel runs (VoltaApp.getResources); this service's own does not.
            context = applicationContext,
            serverName = serverName,
            connecting = connecting,
            connected = !connecting && tunnelActive.get() && _state.value == VpnConnectionState.CONNECTED,
            traffic = _traffic.value
        )

    override fun onDestroy() {
        destroyed = true
        runCatching { connectivity?.unregisterNetworkCallback(underlyingCallback) }
        scope.cancel()
        // Stopping the helpers and the bridge can take seconds (each waits for its
        // process or thread to finish): never on the main thread, where it would freeze
        // the app. Under the shared lock, after a connect that is still finishing, and
        // before the next instance's first connect.
        val predecessor = previousCleanup
        previousCleanup = cleanupScope.launch {
            predecessor?.join()
            connectionMutex.withLock {
                cleanup()
            }
        }
        if (_state.value != VpnConnectionState.DISCONNECTED &&
            _state.value != VpnConnectionState.ERROR
        ) {
            _state.value = VpnConnectionState.DISCONNECTED
        }
        super.onDestroy()
    }

    override fun onRevoke() {
        // Another VPN took over. Tear down under the same lock a connect would hold.
        requestDisconnect()
        super.onRevoke()
    }

    /**
     * Split tunnelling.
     *
     * This app is always excluded: the core runs in this process and its sockets must not
     * re-enter the tunnel (this libv2ray build has no protect() callback). In INCLUDE mode
     * that means adding only the chosen packages — Android forbids mixing allowed and
     * disallowed lists, so the app is simply never in the allowed set.
     */
    private fun applyPerAppRules(builder: Builder, perAppMode: PerAppMode, perAppPackages: Set<String>) {
        fun installed(action: () -> Unit): Boolean = try {
            action()
            true
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }
        val applied = PerAppPolicy.apply(perAppMode, perAppPackages, packageName,
            allow = { pkg -> installed { builder.addAllowedApplication(pkg) } },
            disallow = { pkg -> installed { builder.addDisallowedApplication(pkg) } })
        if (!applied) {
            val message = if (perAppMode == PerAppMode.INCLUDE) R.string.routing_include_empty else R.string.home_vpn_no_interface
            throw UiTextException(UiText.of(message), this)
        }
    }

    private fun noteAlwaysOn() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching { _alwaysOn.value = AlwaysOn(on = isAlwaysOn(), lockdown = isLockdownEnabled()) }
    }

    /** Re-read on the worker as a path may disappear before the callback arrives. */
    private fun hasUnderlyingNetwork(): Boolean = runCatching {
        val cm = connectivity ?: return false
        val path = cm.activeNetwork ?: return false
        path == usablePath && cm.getNetworkCapabilities(path)?.usable() == true
    }.getOrDefault(false)

    /**
     * True when the underlying network actually has a routable IPv6 address. Tunnel
     * interfaces (ours or another VPN's) and ULA fd00::/8 addresses do not count: a
     * router handing out only ULA has no IPv6 internet behind it.
     */
    private fun hasGlobalIpv6(): Boolean = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().asSequence().any { nif ->
            nif.isUp && !nif.isLoopback && !nif.isVirtual &&
                !nif.name.startsWith("tun") &&
                nif.inetAddresses.asSequence().any { addr ->
                    addr is java.net.Inet6Address &&
                        !addr.isLinkLocalAddress &&
                        !addr.isLoopbackAddress &&
                        !addr.isAnyLocalAddress &&
                        !addr.isSiteLocalAddress &&
                        (addr.address[0].toInt() and 0xfe) != 0xfc
                }
        }
    }.getOrDefault(false)
}

private const val INITIAL_EXIT_LIMIT_MS = 15_000L

internal fun handoverDelayMs(retries: Int): Long = when {
    retries <= 0 -> 0L
    retries >= 5 -> 15_000L
    else -> 1_000L shl (retries - 1)
}

internal suspend fun retryOfflineStart(wait: suspend (Long) -> Unit, start: suspend () -> Boolean) {
    var pause = 1_000L
    while (true) {
        currentCoroutineContext().ensureActive()
        if (start()) return
        wait(pause)
        pause = (pause * 2).coerceAtMost(15_000L)
    }
}

internal fun initialExitExpired(elapsed: Long, current: Boolean, connecting: Boolean, verified: Boolean) =
    elapsed >= INITIAL_EXIT_LIMIT_MS && current && connecting && !verified

private val PROBE_URLS = listOf(
    "https://www.gstatic.com/generate_204",
    "https://cp.cloudflare.com/generate_204"
)

internal fun exitState(verified: Boolean, current: Boolean): VpnConnectionState? = when {
    !current -> null
    verified -> VpnConnectionState.CONNECTED
    else -> VpnConnectionState.CONNECTING
}

internal fun selectionMatches(id: Long, selected: Long?, revision: Int, latest: Int): Boolean =
    id > 0 && id == selected && revision == latest

/** Ordinary SOCKS is subject to direct routing. Never reuse a previous core's socket. */
internal fun exitProbeClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
    .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", ConfigBuilder.EXIT_CHECK_PORT)))
    .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
    .followRedirects(false)
    .build()

/** One expected HTTPS response wins. A redirect, error page or TCP handshake proves nothing. */
internal suspend fun probeThroughTunnel(base: OkHttpClient): Boolean = suspendCancellableCoroutine { cont ->
    val client = exitProbeClient(base)
    val calls = PROBE_URLS.map { client.newCall(Request.Builder().url(it).get().build()) }
    val failures = AtomicInteger(0)
    val settled = AtomicBoolean(false)
    fun answer(ok: Boolean) {
        if (!ok && failures.incrementAndGet() != calls.size) return
        if (!settled.compareAndSet(false, true)) return
        calls.forEach { it.cancel() }
        cont.resume(ok)
    }
    cont.invokeOnCancellation {
        settled.set(true)
        calls.forEach { it.cancel() }
    }
    for (call in calls) {
        if (settled.get()) break
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) = answer(response.use { it.code == 204 })
            override fun onFailure(call: Call, e: IOException) = answer(false)
        })
    }
}

/** Null discards a stale result without charging a failed attempt. */
internal suspend fun verifyTunnel(
    attempts: Int,
    pauseMs: Long,
    current: () -> Boolean,
    timeoutMs: Long = 6_500L,
    probe: suspend () -> Boolean
): Boolean? {
    repeat(attempts) { index ->
        if (index > 0) delay(pauseMs)
        currentCoroutineContext().ensureActive()
        if (!current()) return null
        val ok = withTimeoutOrNull(timeoutMs) { probe() } ?: false
        currentCoroutineContext().ensureActive()
        if (!current()) return null
        if (ok) return true
    }
    return false
}

internal suspend fun rollbackTarget(
    failedId: Long,
    saved: VoltaVpnService.ConnectionPlan,
    provider: (suspend (Long, Long) -> VoltaVpnService.ConnectionPlan?)?
): VoltaVpnService.ConnectionPlan? {
    val fresh = if (provider == null) saved else provider(failedId, saved.serverId)
    return fresh?.takeIf { it.serverId == saved.serverId }?.copy(origin = SwitchOrigin.FALLBACK)
}

internal suspend fun withCurrentReplacement(
    backoffMs: Long,
    current: () -> Boolean,
    provider: suspend () -> VoltaVpnService.ConnectionPlan?,
    apply: suspend (VoltaVpnService.ConnectionPlan?) -> Unit
) {
    delay(backoffMs)
    currentCoroutineContext().ensureActive()
    if (!current()) return
    val plan = provider()
    currentCoroutineContext().ensureActive()
    if (current()) apply(plan)
}

internal fun pendingSwitch(moving: VoltaVpnService.Switching?, verifiedId: Long): VoltaVpnService.Switching? =
    moving?.takeUnless { it.toId == verifiedId }
