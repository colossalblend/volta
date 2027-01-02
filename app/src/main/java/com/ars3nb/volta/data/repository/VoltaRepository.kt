package com.ars3nb.volta.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.room.withTransaction
import com.ars3nb.volta.core.gemini.GeminiAccess
import com.ars3nb.volta.core.gemini.GeminiChecks
import com.ars3nb.volta.R
import com.ars3nb.volta.core.HwidProvider
import com.ars3nb.volta.core.balancer.AutoBalancer
import com.ars3nb.volta.core.balancer.GuardPolicy
import com.ars3nb.volta.core.balancer.LastWins
import com.ars3nb.volta.core.balancer.SubscriptionScope
import com.ars3nb.volta.core.locale.UiText
import com.ars3nb.volta.core.locale.UiTextException
import com.ars3nb.volta.core.openflux.OpenFluxLink
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.parser.ConfigParser
import com.ars3nb.volta.core.server.ServerMarkup
import com.ars3nb.volta.core.ping.IpChecker
import com.ars3nb.volta.core.ping.NetworkProbe
import com.ars3nb.volta.core.ping.PingEngine
import com.ars3nb.volta.core.ping.SweepBoard
import com.ars3nb.volta.core.routing.GeoDataManager
import com.ars3nb.volta.core.routing.GeoNames
import com.ars3nb.volta.core.routing.HappRoutingParser
import com.ars3nb.volta.core.routing.RoutingEngine
import com.ars3nb.volta.core.routing.RoutingNames
import com.ars3nb.volta.core.routing.RoutingResolver
import com.ars3nb.volta.core.server.ServerClassifier
import com.ars3nb.volta.core.server.Countries
import com.ars3nb.volta.core.server.ServerNames
import com.ars3nb.volta.core.vpn.CertPins
import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.core.vpn.DeviceState
import com.ars3nb.volta.core.vpn.SwitchOrigin
import com.ars3nb.volta.core.vpn.VoltaVpnService
import com.ars3nb.volta.core.vpn.probeThroughTunnel
import com.ars3nb.volta.data.db.VoltaDatabase
import com.ars3nb.volta.data.model.AdBlockMode
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.HealthUpdate
import com.ars3nb.volta.data.model.SwitchTarget
import com.ars3nb.volta.data.model.IpInfo
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.PerAppMode
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.PingResult
import com.ars3nb.volta.data.model.PingType
import com.ars3nb.volta.data.model.RoutingProfileEntity
import com.ars3nb.volta.data.model.RoutingRuleDto
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerPool
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.ServersView
import com.ars3nb.volta.data.model.SiteProbeResult
import com.ars3nb.volta.data.model.SubscriptionEntity
import com.ars3nb.volta.data.model.TrafficDayEntity
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.data.model.matches
import com.ars3nb.volta.data.prefs.AppPreferences
import com.ars3nb.volta.data.prefs.DesignTheme
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class RepositoryRoute(val generation: Long, val key: String?)

internal fun RepositoryStamp.subscriptionProxy(current: RepositoryStamp, ready: Boolean): Proxy? = when {
    !ready || this != current || route.key == null -> null
    state == VpnConnectionState.CONNECTED && liveId > 0 && since > 0 ->
        Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", ConfigBuilder.EXIT_CHECK_PORT))
    // The service retains the last server id after disconnect.
    state == VpnConnectionState.DISCONNECTED && since == 0L -> Proxy.NO_PROXY
    else -> null
}

internal fun RepositoryStamp.canCompareDirect(busy: Boolean, unrestricted: Boolean) =
    state == VpnConnectionState.DISCONNECTED && since == 0L && route.key != null && !busy && unrestricted

internal data class RepositoryStamp(
    val attempt: Long,
    val route: RepositoryRoute,
    val state: VpnConnectionState,
    val liveId: Long,
    val since: Long
) {
    fun permits(current: RepositoryStamp, active: Boolean, online: Boolean): Boolean =
        active && online && route.key != null && this == current && state != VpnConnectionState.DISCONNECTING
}

internal data class RepositoryMemo(val route: RepositoryRoute, val outcome: NetworkProbe.Outcome) {
    fun read(current: RepositoryRoute, now: Long, maxAgeMs: Long): NetworkProbe.Outcome? {
        val at = outcome.measuredAtElapsedMs
        return outcome.takeIf {
            route.key != null && route == current && it.hasAnyNetwork && at >= 0 && now - at in 0L until maxAgeMs
        }
    }
}

/** Reserve places for both groups even when the previous network strongly favoured one. */
internal fun recoveryCandidates(servers: List<ServerEntity>, failed: Set<Long>): List<ServerEntity> {
    val available = AutoBalancer.poolFor(servers, BalancerScope.ALL)
        .filter { it.id !in failed && ConfigBuilder.canDial(it) }.sortedBy { it.score }
    val (home, lte) = available.partition { it.role == ServerRole.NORMAL }
    return (home.take(2) + lte.take(2) + available).distinctBy { it.id }.take(4)
}

internal class FastReserve(val primary: Long, val node: ServerEntity, val route: RepositoryRoute, val at: Long) {
    fun matches(failed: Long, actual: ServerEntity, path: RepositoryRoute, now: Long) =
        failed == primary && actual.id != failed && actual.id == node.id && path == route && route.key != null &&
            now - at in 0L until 180_000L && actual.subscriptionId == node.subscriptionId &&
            actual.role == node.role && ServerClassifier.stableKey(actual) == ServerClassifier.stableKey(node)
}

class VoltaRepository(private val context: Context) {

    /** Stops with a message the screen shows in its own language (see [UiTextException]). */
    private fun fail(@StringRes id: Int, vararg args: Any): Nothing =
        throw UiTextException(UiText.Res(id, args.toList()), context)

    private val db = VoltaDatabase.get(context)
    private val prefs = AppPreferences(context)
    private val subDao = db.subscriptionDao()
    private val serverDao = db.serverDao()
    private val routingDao = db.routingDao()
    private val geoData = GeoDataManager(context.filesDir)
    private val geoRequests = java.util.concurrent.ConcurrentHashMap<Long, Any>()
    private val verifiedGemini = MutableStateFlow<RepositoryStamp?>(null)
    @Volatile private var awaitingTunnelStart = false

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun subscriptionClient(proxy: Proxy, current: () -> Boolean) = http.newBuilder()
        .proxy(proxy)
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .retryOnConnectionFailure(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val origin = chain.call().request().url
            if (!current() || request.url.host != origin.host || request.url.port != origin.port ||
                request.url.scheme != origin.scheme) throw IOException("Subscription route changed")
            chain.proceed(request)
        }.build()

    /** Serialises connect requests from the button, the tiles, boot and Always-on. */
    private val connectMutex = kotlinx.coroutines.sync.Mutex()

    val subscriptions: Flow<List<SubscriptionEntity>> = subDao.observeAll()
    val servers: Flow<List<ServerEntity>> = serverDao.observeAll()
    val selectedServer: Flow<ServerEntity?> = serverDao.observeSelected()
    val routingProfiles: Flow<List<RoutingProfileEntity>> = routingDao.observeAll()
    val activeRouting: Flow<RoutingProfileEntity?> = routingDao.observeActive()

    val vpnState = VoltaVpnService.state

    /** The node the tunnel is actually running on (changes only once a switch is done). */
    val liveServerId: StateFlow<Long> = VoltaVpnService.serverId
    val checkingExit = VoltaVpnService.checkingExit
    val waitingForNetwork = VoltaVpnService.waitingForNetwork
    val vpnError = VoltaVpnService.error
    val traffic = VoltaVpnService.traffic
    val connectedSince = VoltaVpnService.connectedSince

    /** Always-on VPN and its lockdown, as the running tunnel last saw them. */
    val alwaysOn = VoltaVpnService.alwaysOn

    /** Bytes through the VPN server per day from [fromDay] on (see TrafficRecorder). */
    fun trafficSince(fromDay: Long): Flow<List<TrafficDayEntity>> = db.trafficDao().observeSince(fromDay)

    val designTheme = prefs.designTheme
    val liteMode = prefs.liteMode
    suspend fun setLiteMode(on: Boolean) = prefs.setLiteMode(on)
    val autoFailover = prefs.autoFailover
    val perAppMode = prefs.perAppMode
    val perAppPackages = prefs.perAppPackages
    val pingOnStart = prefs.pingOnStart
    val defaultPingType = prefs.defaultPingType
    val batterySaver = prefs.batterySaver
    val sendHwid = prefs.sendHwid
    val autoConnect = prefs.autoConnect
    val localDns = prefs.localDns
    val adBlock = prefs.adBlock
    val blockTorrents = prefs.blockTorrents
    val connectMode = prefs.connectMode
    val refreshOnLaunch = prefs.refreshOnLaunch
    val followNetwork = prefs.followNetwork
    val autoRecheck = prefs.autoRecheck
    val gaming = prefs.gaming
    val classic = prefs.classic
    suspend fun setClassic(value: Boolean) = prefs.setClassic(value)
    private var reserve: FastReserve? = null
    val hideBalancers = prefs.hideBalancers
    val simpleMode = prefs.simpleMode
    private val currentRegime = MutableStateFlow(NetworkRegime.UNKNOWN.name)
    val lastRegime: Flow<String> = currentRegime.asStateFlow()

    /**
     * Whether any LTE server is there to switch to. Without one, "Auto LTE" and
     * "Auto Home+LTE" run as Home (see [GuardPolicy.effectiveMode]) and no site is probed.
     */
    val hasLteServers: Flow<Boolean> = servers.map { list ->
        GuardPolicy.hasLte(list.filter(ServerClassifier::isAutoCandidate))
    }.distinctUntilChanged()

    /** A missing group must never widen a user-specified subscription. */
    private data class Policy(val mode: ConnectMode, val limit: Long?, val simple: Boolean, val country: String, val aiOnly: Boolean) {
        fun allows(server: ServerEntity, scope: BalancerScope? = mode.scope): Boolean =
            ServerClassifier.isAutoCandidate(server) && (limit == null || server.subscriptionId == limit) &&
                (mode == ConnectMode.MANUAL || server.isProxy == (mode == ConnectMode.AUTO_PROXY)) &&
                (country.isEmpty() || Countries.of(server.remark).code == country) &&
                (!aiOnly || ServerNames.display(server).ai) &&
                when (scope) {
                    BalancerScope.NORMAL -> server.role == ServerRole.NORMAL
                    BalancerScope.BYPASS -> server.role == ServerRole.BYPASS_WHITELIST
                    else -> true
                }
    }

    private suspend fun policy(): Policy {
        val simple = prefs.simpleMode.first()
        val mode = if (simple) ConnectMode.AUTO_HOME_LTE else prefs.connectMode.first()
        val country = if (simple || mode == ConnectMode.MANUAL) "" else prefs.autoCountry.first()
        return Policy(mode, autoLimit(mode), simple, country, !simple && mode != ConnectMode.MANUAL && prefs.aiOnly.first())
    }

    val autoBySubscription = prefs.autoBySubscription
    val autoSubscription = prefs.autoSubscription
    val autoCountry = prefs.autoCountry
    val aiOnly = prefs.aiOnly
    suspend fun setAutoOptions(mode: ConnectMode, subscription: Long, gaming: Boolean, aiOnly: Boolean) =
        changeSelection { prefs.setAutoOptions(mode, subscription, gaming, aiOnly) }
    suspend fun setAutoCountry(code: String, mode: ConnectMode) = changeSelection { prefs.setAutoCountry(code, mode) }

    suspend fun setAutoBySubscription(v: Boolean) = changeSelection { prefs.setAutoBySubscription(v) }
    suspend fun setAutoSubscription(id: Long) = changeSelection { prefs.setAutoSubscription(id) }

    /** The server list as it was left: filters, order, search, open countries. */
    val serversView: Flow<ServersView> = prefs.serversView
    suspend fun setServersView(view: ServersView) = prefs.setServersView(view)

    /**
     * The subscription the auto modes pick from, or null for all of them (see
     * [SubscriptionScope.effective]: a gone subscription simply lifts the limit).
     */
    private suspend fun autoLimit(mode: ConnectMode? = null): Long? = SubscriptionScope.effective(
        chosen = prefs.autoSubscription.first(),
        enabled = prefs.autoBySubscription.first(),
        mode = mode ?: prefs.connectMode.first(),
        simpleMode = prefs.simpleMode.first(),
        subscriptionIds = subDao.getAll().map { it.id }
    )

    private val _autoPicking = MutableStateFlow(false)

    /** True while a connect is choosing its node, whoever asked (button, tile, boot). */
    val autoPicking: StateFlow<Boolean> = _autoPicking.asStateFlow()

    private val _pickPhase = MutableStateFlow<AutoBalancer.Phase?>(null)
    val pickPhase: StateFlow<AutoBalancer.Phase?> = _pickPhase.asStateFlow()

    private val _lastDecision = MutableStateFlow<AutoBalancer.Decision?>(null)

    /** The latest auto pick with its measurements, for the "why this node" card. */
    val lastDecision: StateFlow<AutoBalancer.Decision?> = _lastDecision.asStateFlow()

    init {
        // Lets the service recover from a dead exit without the UI process being alive.
        VoltaVpnService.failoverProvider = { failedId -> planAfterFailure(failedId) }
        // Always-on VPN and sticky restarts reconnect in the user's current mode.
        VoltaVpnService.autoStartProvider = { modeName ->
            modeName?.let { name -> runCatching { ConnectMode.valueOf(name) }.getOrNull() }
                ?.let { setConnectMode(it) }
            val path = generation
            try {
                connectWithMode()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!stopping && (generation != path || !online())) fail(R.string.servers_balancer_offline)
                throw cancelled
            }
        }
        // A node that passed the post-connect check is remembered for its group.
        VoltaVpnService.healthyListener = { id ->
            val checked = stamp()
            if (checked.state == VpnConnectionState.CONNECTED && checked.liveId == id && checked.since > 0) {
                verifiedGemini.value = checked
            }
            try {
                rememberHealthy(id)
            } finally {
                if (checked == stamp()) geminiRevision.update { it + 1 }
            }
        }
        // A node picked by hand that didn't carry traffic: back to the one before it.
        VoltaVpnService.revertProvider = { failedId, backId -> planForRevert(failedId, backId) }
    }

    fun hwid(): String = HwidProvider.getHwid(context)
    fun shortHwid(): String = HwidProvider.getShortHwid(context)
    fun isCoreAvailable(): Boolean = com.ars3nb.volta.core.vpn.XrayCore.isCoreAvailable

    private val seedMutex = kotlinx.coroutines.sync.Mutex()

    /** Idempotent: the app and the ViewModel both call this on startup. */
    suspend fun ensureSeeded() = seedMutex.withLock {
        withContext(Dispatchers.IO) {
            if (routingDao.count() == 0) {
                RoutingEngine.builtInProfiles().forEach { routingDao.insert(it) }
            }
            retireOldBuiltIns()
            if (routingDao.getActive() == null) {
                routingDao.getAll().firstOrNull { it.isBuiltIn }
                    ?.let { routingDao.setActive(it.id) }
            }
            // Group rules change between versions (provider balancers became their own
            // group): re-sort stored nodes now instead of waiting for the next refresh.
            // A role the provider gave is left alone, and a group it marked stays complete.
            val typesBySub = subDao.getAll().associate { it.id to ServerMarkup.parseServerTypes(it.serverTypes) }
            serverDao.getAll().groupBy { it.subscriptionId }.forEach { (subId, group) ->
                val explicit = ServerClassifier.explicitGroups(
                    group, typesBySub[subId] ?: ServerMarkup.TypeMap.EMPTY
                )
                group.forEach { server ->
                    if (server.roleManual || server.roleFromProvider) return@forEach
                    val role = ServerClassifier.autoRole(server, explicit)
                    if (role != server.role) changeSelection { serverDao.updateAutoRole(server.id, role) }
                }
            }
        }
    }

    /**
     * "Без рекламы" and "Максимальная маскировка" became the AdGuard and torrent filters.
     * Their users keep what they had: the filter goes on, the set itself goes away.
     */
    private suspend fun retireOldBuiltIns() {
        val retired = routingDao.getAll().filter {
            it.isBuiltIn && it.name in setOf(RoutingEngine.RETIRED_NO_ADS, RoutingEngine.RETIRED_STEALTH)
        }
        if (retired.isEmpty()) return
        val boundIds = subDao.getAll().map { it.routingProfileId }.toSet()
        retired.forEach { profile ->
            if (profile.isActive || profile.id in boundIds) {
                when (profile.name) {
                    RoutingEngine.RETIRED_NO_ADS -> prefs.setAdBlock(AdBlockMode.STANDARD)
                    RoutingEngine.RETIRED_STEALTH -> prefs.setBlockTorrents(true)
                }
            }
            subDao.unbindRoutingProfile(profile.id)
            routingDao.delete(profile)
        }
        if (routingDao.getActive() == null) {
            routingDao.getAll().firstOrNull { it.isBuiltIn }?.let { routingDao.setActive(it.id) }
        }
    }

    // ------------------------------------------------------------ subscriptions

    /**
     * Adds a subscription, or updates the one already holding this address (an import
     * link opened twice must not double every server).
     *
     * @param hidden the provider keeps the link private (`visible_subs=false` or an
     *   encrypted link): the app will never show or edit it.
     * @param reveal the link said `visible_subs=true` outright, so a stored hidden one
     *   with the same address may become visible again.
     * @param serverTypes `server-type` markup from the link; empty keeps what was stored.
     */
    suspend fun addSubscription(
        name: String,
        url: String,
        hidden: Boolean = false,
        serverTypes: String = "",
        reveal: Boolean = false
    ): Long = withContext(Dispatchers.IO) {
        val normalized = normalizeSubscriptionUrl(url)
        if (normalized.isBlank()) fail(R.string.home_err_paste_link)
        if (normalized.startsWith("http://", ignoreCase = true)) fail(R.string.home_err_https_only)
        val types = ServerMarkup.normalize(serverTypes)
        subDao.getAll().firstOrNull { it.url == normalized }?.let { existing ->
            val updated = existing.copy(
                name = name.trim().ifBlank { existing.name },
                nameLocked = existing.nameLocked || name.isNotBlank(),
                urlHidden = when {
                    hidden -> true
                    reveal -> false
                    else -> existing.urlHidden
                },
                serverTypes = types.ifBlank { existing.serverTypes },
                isEnabled = true
            )
            subDao.update(updated)
            try {
                refreshSubscription(existing.id)
            } catch (e: Exception) {
                subDao.update(existing)
                throw e
            }
            return@withContext existing.id
        }
        val id = subDao.insert(
            SubscriptionEntity(
                // Stored: the default name is written in the language it was added in.
                name = name.trim().ifBlank { context.getString(R.string.home_default_subscription_name) },
                nameLocked = name.trim().isNotBlank(),
                url = normalized,
                colorHex = SUBSCRIPTION_COLORS[(subDao.getAll().size) % SUBSCRIPTION_COLORS.size],
                urlHidden = hidden,
                serverTypes = types
            )
        )
        try {
            refreshSubscription(id)
        } catch (e: Exception) {
            subDao.deleteById(id)
            throw e
        }
        id
    }

    suspend fun refreshSubscription(id: Long) = refreshSubscription(id, stamp())

    private suspend fun refreshSubscription(id: Long, start: RepositoryStamp) = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        val token = Any()
        geoRequests[id] = token
        val sub = subDao.getById(id) ?: return@withContext
        fun current() = job?.isActive == true && geoRequests[id] === token && start == stamp() &&
            idleForGemini() && online() && when (start.state) {
                VpnConnectionState.DISCONNECTED -> unrestrictedNetwork()
                VpnConnectionState.CONNECTED -> !stopping
                else -> false
            } && start == stamp()
        val fetched = try {
            fetchSubscription(sub.url, sub.userAgent, sub.hwidEnabled, start, ::current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is UiTextException) throw e
            fail(R.string.home_err_subscription_download)
        }
        val body = fetched.body
        val parsed = ConfigParser.parseSubscriptionBody(body, subscriptionId = id)

        val serverName = parsed.title.trim()
        val displayName = if (sub.nameLocked) sub.name else serverName.ifBlank {
            parsed.servers.firstOrNull()?.remark?.takeIf { it.isNotBlank() }
        }.orEmpty().ifBlank { sub.name }

        if (parsed.servers.isEmpty()) {
            fail(if (parsed.skipped.isNotEmpty()) R.string.home_err_only_unsupported else R.string.home_err_no_servers_in_subscription)
        }

        // Routing shipped by the provider (routing header, happ://, Happ JSON).
        // A JSON subscription keeps its routing inside every config: that is used as-is
        // at connect time and is deliberately NOT turned into a separate profile.
        // Grouped JSON ({"wifi": […], "lte": […]}) may hold whole configs, yet its routing
        // is the top-level "routing" field, like any other subscription's.
        val jsonConfigs = looksLikeXrayConfigs(body) && parsed.servers.none { it.roleFromProvider }
        val routing = HappRoutingParser.parseRoutingLink(fetched.routingHeader)
            ?: if (jsonConfigs) {
                null
            } else {
                HappRoutingParser.extractFromBodyAndHeaders(body = body, routingHeader = "")
                    ?: parsed.routingJson.takeIf { it.isNotBlank() }?.let {
                        HappRoutingParser.extractFromBodyAndHeaders(it, "")
                    }
            }

        val providerRoutingJson = when {
            routing != null -> routing.rawJson.ifBlank { RoutingEngine.serializeRules(routing.rules) }
            jsonConfigs -> ""
            else -> parsed.routingJson
        }

        if (subDao.getById(id) != sub || geoRequests[id] !== token) return@withContext
        if (fetched.remote && !current()) throw CancellationException("Subscription route changed")
        var boundProfileId = sub.routingProfileId
        if (routing != null && routing.rules.isNotEmpty()) {
            val profileId = applySubscriptionRouting(id, displayName, routing, token, start) {
                !fetched.remote || current()
            } ?: return@withContext
            // Auto-bind only when the user has not chosen something else for this
            // subscription; an explicit choice is never overwritten by a refresh.
            if (boundProfileId == 0L) boundProfileId = profileId
        } else if (providerRoutingJson.isBlank()) {
            routingDao.getBySubscription(id)?.let { stale ->
                routingDao.delete(stale)
                if (boundProfileId == stale.id) boundProfileId = 0L
            }
            geoData.delete(id)
        }

        // Merge against the latest selection, not the one before the HTTP request.
        if (fetched.remote && !current()) throw CancellationException("Subscription route changed")
        changeSelection {
            val rules = policy()
            db.withTransaction {
                if (subDao.getById(id)?.url != sub.url || geoRequests[id] !== token) return@withTransaction
                val old = serverDao.getSelected()
                val incoming = ServerClassifier.mergeProviderUpdate(
                    serverDao.getBySubscription(id), parsed.servers, id, sub.serverTypes
                )
                serverDao.replaceSubscription(id, incoming)
                val selected = serverDao.getSelected()
                val manual = rules.mode == ConnectMode.MANUAL && old != null && old.id == selected?.id &&
                    !ServerClassifier.isAutoCandidate(old)
                if (selected == null || (selected.subscriptionId == id && !manual && !rules.allows(selected))) {
                    serverDao.clearSelection()
                    replacementFor(old, rules)?.let { serverDao.selectServer(it.id) }
                }
                subDao.update(sub.copy(
                    name = displayName,
                    lastUpdated = System.currentTimeMillis(),
                    rawBody = "",
                    expireAt = parsed.expireAt,
                    trafficUsed = parsed.trafficUsed,
                    trafficTotal = parsed.trafficTotal,
                    announce = parsed.announce,
                    supportUrl = parsed.supportUrl,
                    profileWebPageUrl = parsed.webPageUrl,
                    providerRoutingJson = providerRoutingJson,
                    updateIntervalHours = parsed.updateIntervalHours,
                    routingProfileId = boundProfileId
                ))
            }
        }
        reconcileTunnel()
    }

    /**
     * Stores (or refreshes) the routing set a subscription shipped.
     * The profile is stamped with [RoutingProfileEntity.sourceSubscriptionId], which is
     * what makes it invisible to — and unusable by — every other subscription.
     */
    private suspend fun applySubscriptionRouting(
        subscriptionId: Long,
        displayName: String,
        routing: HappRoutingParser.ParsedRouting,
        token: Any,
        start: RepositoryStamp,
        subscriptionCurrent: () -> Boolean
    ): Long? {
        // Name and description are stored with the set, in the language it was made in.
        val profileName = routing.name.ifBlank { context.getString(R.string.home_routing_rules_name, displayName) }
        val existing = routingDao.getBySubscription(subscriptionId)
        val job = currentCoroutineContext()[Job]
        fun current() = job?.isActive == true && geoRequests[subscriptionId] === token && subscriptionCurrent()
        fun routeCurrent() = current() && start == stamp() && online() && idleForGemini() &&
            when (start.state) {
                VpnConnectionState.CONNECTED -> verifiedGemini.value == start && !stopping
                VpnConnectionState.DISCONNECTED -> start.since == 0L && unrestrictedNetwork()
                else -> false
            }
        if (!current()) return null

        // A refresh replaces the provider's rules but must not erase what the user added
        // or edited on top of them — those are kept and stay first in the list.
        val userRules = existing
            ?.let { RoutingEngine.parseRules(it.rulesJson) }
            ?.filter { it.source == "user" }
            .orEmpty()
        val mergedRules = (userRules + routing.rules).mapIndexed { i, r -> r.copy(sortOrder = i) }

        val entity = RoutingProfileEntity(
            id = existing?.id ?: 0,
            name = profileName,
            description = context.getString(R.string.home_routing_from_subscription, displayName),
            isActive = false,
            isBuiltIn = false,
            sourceSubscriptionId = subscriptionId,
            useProviderRules = existing?.useProviderRules ?: true,
            rulesJson = RoutingEngine.serializeRules(mergedRules),
            domainStrategy = routing.domainStrategy.ifBlank { "AsIs" },
            remoteDns = routing.remoteDns.ifBlank {
                existing?.remoteDns ?: "https://1.1.1.1/dns-query"
            },
            domesticDns = routing.domesticDns.ifBlank {
                existing?.domesticDns ?: "https://dns.google/dns-query"
            },
            updatedAt = System.currentTimeMillis(),
            geoipUrl = routing.geoipUrl,
            geositeUrl = routing.geositeUrl,
            geoVersion = routing.geoVersion,
            geoUpdatedAt = existing?.geoUpdatedAt ?: 0,
            dnsHostsJson = routing.dnsHostsJson
        )

        // Happ behaviour: the provider's own geoip/geosite follow the profile and are
        // fetched again whenever it says the lists changed. A failed download keeps the
        // previous files; the next refresh tries again.
        val withGeo = when {
            entity.geoipUrl.isBlank() && entity.geositeUrl.isBlank() -> {
                geoData.delete(subscriptionId)
                entity.copy(geoUpdatedAt = 0)
            }

            geoData.isStale(subscriptionId, entity, existing) && start.subscriptionProxy(stamp(), routeCurrent())?.let { proxy ->
                geoData.download(subscriptionId, entity,
                    client = subscriptionClient(proxy, ::routeCurrent), isCurrent = ::routeCurrent)
            } == true ->
                entity.copy(geoUpdatedAt = System.currentTimeMillis())

            else -> entity
        }

        return db.withTransaction {
            if (routingDao.getBySubscription(subscriptionId) != existing || !current()) return@withTransaction null
            if (existing != null) {
                routingDao.update(withGeo)
                existing.id
            } else routingDao.insert(withGeo)
        }
    }

    suspend fun rollback(subscriptionId: Long): Boolean = withContext(Dispatchers.IO) {
        if (routingDao.getBySubscription(subscriptionId) == null) return@withContext false
        geoRequests.remove(subscriptionId)
        geoData.rollback(subscriptionId).also { if (it) revokeGemini() }
    }

    /** A body made of full Xray configs (v2rayNG-style JSON subscription). */
    private fun looksLikeXrayConfigs(body: String): Boolean {
        val payload = body.lineSequence()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n")
            .trim()
        return (payload.startsWith("[") || payload.startsWith("{")) &&
            payload.contains("\"outbounds\"")
    }

    suspend fun deleteSubscription(id: Long) = withContext(Dispatchers.IO) {
        geoRequests.remove(id)
        changeSelection {
            db.withTransaction {
                routingDao.getBySubscription(id)?.let { subDao.unbindRoutingProfile(it.id) }
                serverDao.deleteBySubscription(id)
                routingDao.deleteBySubscription(id)
                subDao.deleteById(id)
                if (serverDao.getSelected() == null) {
                    replacementFor(null, policy())?.let { serverDao.selectServer(it.id) }
                }
            }
            geoData.delete(id)
            if (prefs.autoSubscription.first() == id) prefs.setAutoSubscription(0)
        }
        reconcileTunnel()
    }

    suspend fun updateSubscription(id: Long, name: String, url: String) =
        withContext(Dispatchers.IO) {
            val current = subDao.getById(id) ?: fail(R.string.home_err_subscription_not_found)
            // A hidden link is never shown, so it can't be edited either: only the name.
            val normalized = if (current.urlHidden) current.url else normalizeSubscriptionUrl(url)
            if (normalized.isBlank()) fail(R.string.home_err_paste_link)
            if (normalized.startsWith("http://", ignoreCase = true)) fail(R.string.home_err_https_only)
            val updated = current.copy(
                name = name.trim().ifBlank { current.name },
                nameLocked = name.trim().isNotBlank(),
                url = normalized
            )
            geoRequests.remove(id)
            subDao.update(updated)
            if (updated.url != current.url) {
                try {
                    refreshSubscription(id)
                } catch (e: Exception) {
                    subDao.update(current)
                    throw e
                }
            }
        }

    suspend fun setSubscriptionEnabled(id: Long, enabled: Boolean) =
        changeSelection { subDao.setEnabled(id, enabled) }

    suspend fun refreshAllSubscriptions(): Int = withContext(Dispatchers.IO) {
        val subs = subDao.getAll().filter { it.isEnabled && it.url.startsWith("http") }
        var ok = 0
        for (sub in subs) {
            if (cancellableResult { refreshSubscription(sub.id) }.isSuccess) ok++
        }
        ok
    }

    private suspend fun prepareProxyImport(onlyProxies: Boolean) {
        if (onlyProxies && serverDao.getAll().isEmpty() && !prefs.simpleMode.first() && !isConnected()) {
            prefs.setAutoOptions(ConnectMode.AUTO_PROXY, 0L, prefs.gaming.first(), false)
        }
    }

    suspend fun importProxies(input: String): Int = withContext(Dispatchers.IO) {
        val servers = ConfigParser.proxyList(input) ?: return@withContext 0
        changeSelection {
            prepareProxyImport(true)
            serverDao.insertAll(servers)
            if (serverDao.getSelected() == null) replacementFor(null, policy())?.let { serverDao.selectServer(it.id) }
        }
        servers.size
    }

    suspend fun importShareLink(link: String): ServerEntity? = withContext(Dispatchers.IO) {
        val parsed = ConfigParser.parseShareLink(link.trim()) ?: return@withContext null
        val server = ServerClassifier.classify(parsed)
        val id = changeSelection {
            prepareProxyImport(server.isProxy)
            val added = serverDao.insert(server)
            if (serverDao.getSelected() == null && policy().allows(server)) serverDao.selectServer(added)
            added
        }
        server.copy(id = id)
    }

    suspend fun importJson(json: String): Int = withContext(Dispatchers.IO) {
        val parsed = ConfigParser.parseSubscriptionBody(json)
        changeSelection {
            prepareProxyImport(parsed.servers.isNotEmpty() && parsed.servers.all { it.isProxy })
            serverDao.insertAll(parsed.servers.map(ServerClassifier::classify))
            if (serverDao.getSelected() == null) {
                replacementFor(null, policy())?.let { serverDao.selectServer(it.id) }
            }
        }
        parsed.servers.size
    }

    // ----------------------------------------------------------------- servers

    suspend fun toggleFavorite(id: Long) {
        val s = serverDao.getById(id) ?: return
        serverDao.setFavorite(id, !s.isFavorite)
    }

    /**
     * The user picks a server. The list marks it at once; a live tunnel follows it once
     * the taps settle ([switcher]: tapping through five servers moves the tunnel once, to
     * the last one), and the screen says "switching to …" from the first tap on.
     */
    suspend fun selectServer(id: Long): Unit = changeSelection {
        val server = serverDao.getById(id) ?: return@changeSelection
        serverDao.selectServer(id)
        if (isConnected() && (VoltaVpnService.serverId.value != id || VoltaVpnService.switching.value != null)) {
            _pendingSwitch.value = SwitchTarget(server.id, OpenFluxLink.shownRemark(context, server.remark))
            switcher.submit(id)
        } else {
            switcher.cancel()
            _pendingSwitch.value = null
        }
    }

    /**
     * Moves a live tunnel to [id] by hand, the taps having settled. A node that can't be
     * dialled leaves the tunnel where it is, and the list goes back to the node in use.
     */
    private suspend fun switchByHand(id: Long) = withContext(Dispatchers.IO) {
        var sent = false
        try {
            connectMutex.withLock {
                if (!isConnected() || serverDao.getSelected()?.id != id) return@withLock
                val liveId = VoltaVpnService.serverId.value
                if (liveId == id && VoltaVpnService.switching.value == null) return@withLock
                try {
                    val attempt = capture()
                    if (attempt.policy.mode != ConnectMode.MANUAL || attempt.selected?.id != id) return@withLock
                    connectSelectedLocked(attempt, SwitchOrigin.MANUAL)
                    sent = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val wantedName = serverDao.getById(id)?.remark.orEmpty()
                    val live = serverDao.getById(liveId)
                    currentCoroutineContext().ensureActive()
                    if (live != null && ServerClassifier.isAutoCandidate(live)) serverDao.selectServer(live.id)
                    else serverDao.clearSelection()
                    _notices.tryEmit(
                        UiText.of(
                            R.string.home_switch_kept,
                            OpenFluxLink.shownRemark(context, wantedName),
                            OpenFluxLink.shownRemark(context, live?.remark.orEmpty())
                        )
                    )
                }
            }
        } finally {
            if (!sent) {
                clearPending(id)
            } else {
                // The service shows the move as soon as the request reaches it (and
                // the watcher in init hands over); this only makes sure the mark never
                // outlives a move that was over before anyone looked.
                background.launch {
                    delay(PENDING_HANDOVER_MS)
                    clearPending(id)
                }
            }
        }
    }

    private fun clearPending(id: Long) {
        _pendingSwitch.value?.takeIf { it.serverId == id }?.let { _pendingSwitch.compareAndSet(it, null) }
    }

    /** A rollback is automatic, even when the failed switch was manual. */
    private suspend fun planForRevert(failedId: Long, backId: Long): VoltaVpnService.ConnectionPlan? =
        serviceRecovery(failedId) { attempt ->
            val back = serverDao.getById(backId)?.takeIf { it.id != failedId && attempt.policy.allows(it) }
                ?: return@serviceRecovery null
            val plan = planFor(back, SwitchOrigin.FALLBACK)
            attempt.commit(back)
            plan
        }

    /** Keeps the tunnel honest after the library changed under it. */
    private suspend fun reconcileTunnel() = connectMutex.withLock {
        if (!isConnected() || liveServerId.value == 0L || stopping) return@withLock
        val live = serverDao.getById(liveServerId.value)
        if (live != null && (policy().mode == ConnectMode.MANUAL || ServerClassifier.isAutoCandidate(live))) {
            return@withLock
        }
        if (!online()) return@withLock
        val attempt = capture()
        cancellableResult { connectSelectedLocked(attempt, SwitchOrigin.AUTO) }.onFailure {
            checkCurrent(attempt.stamp)
            disconnect()
        }
        Unit
    }

    suspend fun deleteServer(id: Long) = withContext(Dispatchers.IO) {
        changeSelection {
            val rules = policy()
            db.withTransaction {
                val server = serverDao.getById(id) ?: return@withTransaction
                serverDao.deleteById(id)
                if (server.isSelected) replacementFor(server, rules)?.let { serverDao.selectServer(it.id) }
            }
        }
        reconcileTunnel()
    }

    private suspend fun replacementFor(gone: ServerEntity?, rules: Policy): ServerEntity? {
        val regular = serverDao.getAll().filter { rules.allows(it) && ConfigBuilder.canDial(it) }
        return regular.filter { it.role == gone?.role }.ifEmpty { regular }.minByOrNull { it.score }
    }

    suspend fun updateServerRole(id: Long, role: ServerRole) = changeSelection { serverDao.updateRole(id, role) }

    suspend fun pingServer(id: Long): PingResult = withContext(Dispatchers.IO) {
        val start = stamp()
        if (!online()) fail(R.string.servers_balancer_offline)
        val server = serverDao.getById(id) ?: fail(R.string.home_err_server_not_found)
        val engine = PingEngine(context, batterySaver = prefs.batterySaver.first())
        val result = engine.pingServer(server, prefs.defaultPingType.first())
        db.withTransaction {
            checkCurrent(start)
            persist(server, result)
            checkCurrent(start)
        }
        result
    }

    private val _sweep = MutableStateFlow(SweepBoard.IDLE)

    /** "Check all" as it goes; each row reads its own entry (see [SweepBoard]). */
    val sweep: StateFlow<SweepBoard> = _sweep.asStateFlow()

    /**
     * Checks every server of [pool]. Results land in [sweep] as they come, so the list
     * fills in row by row; the database gets them all at once at the end (one write,
     * one new list), so a list sorted by speed is re-sorted once, not with every
     * answer, and nothing jumps under the finger. Cancelled sweeps are discarded.
     */
    suspend fun pingAll(type: PingType? = null, pool: ServerPool = ServerPool.ALL): Int =
        withContext(Dispatchers.IO) {
            val start = stamp()
            if (!online()) return@withContext 0
            val job = currentCoroutineContext()[Job] ?: return@withContext 0
            val battery = prefs.batterySaver.first()
            val engine = PingEngine(context, batterySaver = battery, sweep = true)
            val pingType = type ?: prefs.defaultPingType.first()
            val all = serverDao.getAll().filter { pool.matches(it.role) }
            if (all.isEmpty()) return@withContext 0
            val byId = all.associateBy { it.id }
            val landed = java.util.concurrent.ConcurrentHashMap<Long, PingResult>()
            publish(start) {
                sweepJob?.cancel()
                sweepJob = job
                _sweep.value = SweepBoard.IDLE.start(all.map { it.id })
            }
            var completed = false
            try {
                // A handful at a time: more only queue in the radio and spoil each
                // other's figures. Real round trips each start a small core: fewer.
                engine.pingServers(
                    servers = all,
                    type = pingType,
                    maxParallel = PingEngine.SWEEP_PARALLEL,
                    heavyParallel = if (battery) PingEngine.HEAVY_PARALLEL - 2 else PingEngine.HEAVY_PARALLEL,
                    realDelayTimeoutMs = PingEngine.SWEEP_TIMEOUT_MS
                ) { id, r ->
                    synchronized(gate) {
                        if (sweepJob === job && job.isActive && revision == start.attempt) {
                            landed[id] = r
                            _sweep.update { it.record(id, r) }
                        }
                    }
                }
                db.withTransaction {
                    checkCurrent(start)
                    // A silent sweep provides no control sample for charging individual failures.
                    if (landed.values.any { it.success }) {
                        landed.forEach { (id, result) -> byId[id]?.let { persist(it, result) } }
                    }
                    checkCurrent(start)
                }
                completed = true
                landed.count { it.value.success }
            } finally {
                synchronized(gate) {
                    if (sweepJob === job) {
                        sweepJob = null
                        _sweep.value = if (completed) _sweep.value.finish() else SweepBoard.IDLE
                    }
                }
            }
        }

    /**
     * Writes a measurement back: raw value, smoothed value and the failure streak. An
     * estimate (an OpenFlux node judged from outside) leaves the smoothed value to real
     * round trips.
     */
    private suspend fun persist(server: ServerEntity, result: PingResult) {
        val row = healthOf(server, result)
        serverDao.updateHealth(row.id, row.latency, row.ewma, row.failStreak, result.timestamp)
    }

    private fun healthOf(server: ServerEntity, result: PingResult): HealthUpdate {
        val ok = result.success && result.latencyMs >= 0
        return HealthUpdate(
            id = server.id,
            latency = if (ok) result.latencyMs else -1,
            ewma = if (ok && !result.estimate) {
                AutoBalancer.blendEwma(server.ewmaMs, result.latencyMs)
            } else {
                server.ewmaMs
            },
            failStreak = when {
                result.estimate -> server.failStreak
                ok -> 0
                else -> (server.failStreak + 1).coerceAtMost(9)
            }
        )
    }

    // ---------------------------------------------------------------- routing

    /**
     * Resolves which routing profile a server must run with.
     *
     * Isolation rules, in order:
     *  1. a subscription may bind any app-level profile, or its own provider profile;
     *  2. a profile owned by subscription A is never handed to subscription B,
     *     even if a stale binding points at it;
     *  3. provider rule JSON is only ever read from the server's own subscription,
     *     and only when the active profile is that subscription's provider profile.
     */
    private data class RoutingChoice(
        val profile: RoutingProfileEntity?,
        val providerJson: String,
        val geo: GeoNames?,
        val preferServerRouting: Boolean
    )

    private suspend fun routingFor(server: ServerEntity): RoutingChoice {
        val sub = server.subscriptionId?.let { subDao.getById(it) }
        val profiles = routingDao.getAll()
        val profile = RoutingResolver.resolve(sub, profiles)
        // Geodata is private to its subscription: only that subscription's own profile
        // may point its rules at the downloaded files.
        val geo = if (sub != null && profile?.sourceSubscriptionId == sub.id) {
            geoData.installed(sub.id)
        } else null
        val explicitAppProfile = sub != null && sub.routingProfileId > 0 &&
            profiles.firstOrNull { it.id == sub.routingProfileId }?.sourceSubscriptionId == null
        return RoutingChoice(
            profile = profile,
            providerJson = RoutingResolver.providerJsonFor(sub, profile),
            geo = geo,
            preferServerRouting = sub != null && !explicitAppProfile
        )
    }

    /** The profile that would actually be used for this subscription right now. */
    suspend fun effectiveRoutingProfile(subscriptionId: Long?): RoutingProfileEntity? =
        withContext(Dispatchers.IO) {
            RoutingResolver.resolve(subscriptionId?.let { subDao.getById(it) }, routingDao.getAll())
        }

    /** Binds a routing profile to one subscription; rejects another subscription's profile. */
    suspend fun bindSubscriptionRouting(subscriptionId: Long, profileId: Long) =
        withContext(Dispatchers.IO) {
            geoRequests.remove(subscriptionId)
            if (profileId == 0L) {
                subDao.bindRoutingProfile(subscriptionId, 0)
                return@withContext
            }
            val profile = routingDao.getById(profileId) ?: fail(R.string.home_err_rules_not_found)
            if (profile.sourceSubscriptionId != null && profile.sourceSubscriptionId != subscriptionId) {
                fail(R.string.home_err_rules_of_other_subscription)
            }
            subDao.bindRoutingProfile(subscriptionId, profileId)
        }

    suspend fun setActiveRouting(id: Long) = routingDao.setActive(id)

    suspend fun saveRoutingProfile(profile: RoutingProfileEntity): Long =
        if (profile.id == 0L) routingDao.insert(profile)
        else {
            profile.sourceSubscriptionId?.let { geoRequests.remove(it) }
            routingDao.update(profile)
            profile.id
        }

    suspend fun updateRoutingRules(profileId: Long, rules: List<RoutingRuleDto>) {
        val p = routingDao.getById(profileId) ?: return
        p.sourceSubscriptionId?.let { geoRequests.remove(it) }
        routingDao.update(
            p.copy(
                rulesJson = RoutingEngine.serializeRules(rules),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun renameRoutingProfile(profileId: Long, name: String) {
        val profile = routingDao.getById(profileId) ?: return
        if (profile.isBuiltIn || name.isBlank()) return
        profile.sourceSubscriptionId?.let { geoRequests.remove(it) }
        routingDao.update(profile.copy(name = name.trim(), updatedAt = System.currentTimeMillis()))
    }

    suspend fun setRoutingProviderRules(profileId: Long, enabled: Boolean) {
        val profile = routingDao.getById(profileId) ?: return
        profile.sourceSubscriptionId?.let { geoRequests.remove(it) }
        routingDao.update(
            profile.copy(useProviderRules = enabled, updatedAt = System.currentTimeMillis())
        )
    }

    suspend fun setRoutingDns(profileId: Long, remote: String, domestic: String) {
        val profile = routingDao.getById(profileId) ?: return
        profile.sourceSubscriptionId?.let { geoRequests.remove(it) }
        routingDao.update(
            profile.copy(
                remoteDns = remote.trim(),
                domesticDns = domestic.trim(),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deleteRoutingProfile(profile: RoutingProfileEntity) = withContext(Dispatchers.IO) {
        if (profile.isBuiltIn) return@withContext
        profile.sourceSubscriptionId?.let { geoRequests.remove(it) }
        subDao.unbindRoutingProfile(profile.id)
        routingDao.delete(profile)
        if (routingDao.getActive() == null) {
            routingDao.getAll().firstOrNull { it.isBuiltIn }?.let { routingDao.setActive(it.id) }
        }
    }

    /** Detaches a copy from its subscription so the user can edit it freely. */
    suspend fun copyRoutingProfile(profileId: Long): Long = withContext(Dispatchers.IO) {
        val source = routingDao.getById(profileId) ?: fail(R.string.home_err_rules_not_found)
        routingDao.insert(
            source.copy(
                id = 0,
                name = context.getString(R.string.home_routing_copy_name, RoutingNames.profileName(source, context)),
                description = context.getString(
                    R.string.home_routing_copy_description,
                    RoutingNames.profileName(source, context)
                ),
                isActive = false,
                isBuiltIn = false,
                sourceSubscriptionId = null,
                useProviderRules = false,
                rulesJson = RoutingEngine.serializeRules(
                    RoutingEngine.parseRules(source.rulesJson).map { it.copy(source = "user") }
                ),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    // --------------------------------------------------------------- network

    suspend fun probeNetwork(): Pair<NetworkRegime, List<SiteProbeResult>> =
        withContext(Dispatchers.IO) {
            val stamp = stamp()
            if (!online()) fail(R.string.servers_balancer_offline)
            val outcome = NetworkProbe(prefs.batterySaver.first()).run()
            publish(stamp) { rememberNetwork(stamp.route, outcome) }
            outcome.regime to outcome.probes
        }

    // The short monitor also orders synchronous stop/invalidate against the final service
    // command. Never suspend under it. The coroutine mutex protects DB/plan preparation.
    private val gate = Any()
    private val geminiRevision = MutableStateFlow(0L)
    @Volatile private var geminiChecks: GeminiChecks? = null
    @Volatile private var geminiPath: RepositoryStamp? = null
    @Volatile private var geminiConfig = 0L

    private fun revokeGemini() {
        geminiPath = null
        geminiChecks?.updateAccess(null)
        geminiRevision.update { it + 1 }
    }

    @Suppress("DEPRECATION")
    private fun unrestrictedNetwork(): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        val networks = cm?.allNetworks.orEmpty()
        val always = alwaysOn.value
        cm != null && active != null && active in networks && cm.defaultProxy == null &&
            always?.on != true && always?.lockdown != true &&
            cm.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true &&
            networks.all { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@all false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } && active == cm.activeNetwork
    } catch (_: RuntimeException) { false }

    private fun idleForGemini() = !awaitingTunnelStart && !autoPicking.value && _pendingSwitch.value == null &&
        VoltaVpnService.switching.value == null && !VoltaVpnService.tunnelCheckInProgress

    internal fun observeGemini(scope: CoroutineScope, checks: GeminiChecks) {
        geminiChecks = checks
        checks.routeCurrent = { access ->
            val now = stamp()
            geminiPath == now && access.attemptId == revision && access.configurationGeneration == geminiConfig &&
                idleForGemini() && online() && if (access.serverId == null) {
                    now.canCompareDirect(false, unrestrictedNetwork())
                } else verifiedGemini.value == now && !stopping
        }
        val connection = combine(vpnState, liveServerId, connectedSince, switching, autoPicking) { state, id, since, move, picking ->
            listOf(state, id, since, move, picking)
        }
        val selection = combine(connectMode, simpleMode, autoSubscription, autoBySubscription, alwaysOn) { mode, simple, sub, limit, always ->
            listOf(mode, simple, sub, limit, always)
        }.distinctUntilChanged()
        val config = combine(subscriptions, routingProfiles, servers.map { rows ->
            rows.map { it.copy(lastPingAt = 0, latencyMs = -1, ewmaMs = -1, failStreak = 0, isFavorite = false) }
        }.distinctUntilChanged(), combine(adBlock, blockTorrents, localDns, perAppMode, perAppPackages) { a, b, d, m, p ->
            listOf(a, b, d, m, p)
        }) { subs, profiles, nodes, options -> listOf(subs, profiles, nodes, options) }.distinctUntilChanged()
        scope.launch(Dispatchers.IO) {
            val changes = combine(connection, config, verifiedGemini, geminiRevision, selection) { _, _, _, tick, _ -> tick }
            changes.collectLatest { tick ->
                checks.updateAccess(null)
                val version = ++geminiConfig
                delay(400)
                val now = stamp()
                if (!idleForGemini() || !online() || now.route.key == null) return@collectLatest
                val policy = policy()
                val up = now.state == VpnConnectionState.CONNECTED && !stopping && verifiedGemini.value == now
                val off = !up && now.canCompareDirect(false, unrestrictedNetwork())
                if (!up && !off) return@collectLatest
                synchronized(gate) {
                    if (geminiRevision.value != tick || now != stamp() || !idleForGemini()) return@synchronized
                    geminiPath = now
                    checks.updateAccess(GeminiAccess(now.route.generation, now.attempt, policy.mode, policy.limit,
                        version, now.state, now.liveId.takeIf { up }, ConfigBuilder.EXIT_CHECK_PORT.takeIf { up }, off))
                }
            }
        }
    }
    @Volatile private var generation = 0L
    @Volatile private var revision = 0L
    @Volatile private var stopping = false
    @Volatile private var networkMemo: RepositoryMemo? = null
    private var networkMeasuredAt = -1L
    private var freshRequested = false
    private var pickJob: Deferred<AutoBalancer.Decision?>? = null
    private var waitingForPath: Long? = null
    private var backgroundPick: Job? = null
    private var refineJob: Job? = null
    private var sweepJob: Job? = null
    private val failedIds = mutableSetOf<Long>()

    /**
     * Identity of the physical network this app sees (it is outside its own VPN).
     * Android gives every new Wi-Fi association or mobile session a fresh id, so a
     * changed network never inherits an old answer.
     */
    private fun networkKey(): String? = runCatching {
        context.getSystemService(android.net.ConnectivityManager::class.java)
            ?.activeNetwork?.toString()
    }.getOrNull()

    private fun online() = DeviceState.underlying(context) == DeviceState.Underlying.OK

    private fun stamp() = RepositoryStamp(
        revision, RepositoryRoute(generation, networkKey()), vpnState.value, liveServerId.value, connectedSince.value
    )

    private suspend fun checkCurrent(expected: RepositoryStamp) {
        val job = currentCoroutineContext()[Job]
        if (!expected.permits(stamp(), job?.isActive == true, online()) || expected.attempt != revision) {
            throw CancellationException("Superseded network operation")
        }
    }

    private suspend fun publish(expected: RepositoryStamp, block: () -> Unit) {
        val job = currentCoroutineContext()[Job]
        checkCurrent(expected)
        synchronized(gate) {
            if (job?.isActive != true || expected.attempt != revision || expected.liveId != liveServerId.value ||
                expected.since != connectedSince.value || expected.state != vpnState.value
            ) throw CancellationException("Superseded result")
            block()
        }
    }

    private inner class Attempt(val stamp: RepositoryStamp, val policy: Policy, val selected: ServerEntity?) {
        suspend fun validate(expectedId: Long? = selected?.id) {
            if ((stopping && stamp.state != VpnConnectionState.DISCONNECTED) ||
                policy != this@VoltaRepository.policy() || serverDao.getSelected()?.id != expectedId
            ) {
                throw CancellationException("Selection changed")
            }
            checkCurrent(stamp)
        }

        /** Selection and statistics use a single transaction; cancellation rolls both back. */
        suspend fun commit(
            next: ServerEntity?,
            scope: BalancerScope? = policy.mode.scope,
            manual: Boolean = false,
            measurement: Measurement? = null,
            guard: Boolean = false
        ) {
            validate()
            db.withTransaction {
                if (guard && serviceBusy()) throw CancellationException("Service is checking the exit")
                if (next != null) {
                    val actual = serverDao.getById(next.id)
                    val byHand = manual && policy.mode == ConnectMode.MANUAL && next.id == selected?.id
                    if (actual == null || (!byHand && !policy.allows(actual, scope)) ||
                        ServerClassifier.stableKey(actual) != ServerClassifier.stableKey(next)
                    ) throw CancellationException("Target changed")
                    checkCurrent(stamp)
                    if (next.id != selected?.id) serverDao.selectServer(next.id)
                }
                if (measurement != null && !measurement.decision.retryLater) {
                    val ranked = measurement.decision.ranked
                    val hasConfirmed = ranked.any { it.confirmed }
                    for (row in ranked) {
                        if (!policy.allows(row.server, scope) || (row.ok && !row.confirmed)) continue
                        if (!row.ok && (row.server.id == stamp.liveId || !hasConfirmed)) continue
                        currentCoroutineContext().ensureActive()
                        if (stamp.attempt != revision) throw CancellationException("Obsolete measurements")
                        serverDao.updateHealth(
                            row.server.id, row.latencyMs, row.ewmaMs,
                            if (row.ok) 0 else (row.server.failStreak + 1).coerceAtMost(9), measurement.at
                        )
                    }
                }
                checkCurrent(stamp)
                if (guard && serviceBusy()) throw CancellationException("Service took over")
            }
            validate(next?.id ?: selected?.id)
            if (measurement != null) publish(stamp) {
                measurement.network?.let { rememberNetwork(stamp.route, it) }
                _lastDecision.value = measurement.decision
            }
        }
    }

    private suspend fun capture(expected: RepositoryStamp = stamp()): Attempt {
        if (!online() || expected.route.key == null) fail(R.string.servers_balancer_offline)
        val attempt = Attempt(expected, policy(), serverDao.getSelected())
        attempt.validate()
        return attempt
    }

    private fun rememberNetwork(route: RepositoryRoute, outcome: NetworkProbe.Outcome) {
        if (outcome.measuredAtElapsedMs < networkMeasuredAt) return
        networkMeasuredAt = outcome.measuredAtElapsedMs
        currentRegime.value = outcome.regime.name
        networkMemo = if (outcome.hasAnyNetwork) RepositoryMemo(route, outcome) else null
    }

    private fun clearNetwork() {
        networkMemo = null
        networkMeasuredAt = -1L
        currentRegime.value = NetworkRegime.UNKNOWN.name
        _lastDecision.value = null
    }

    /** Called under gate. Cancellation is synchronous even when a native probe is still unwinding. */
    private fun invalidate(clearRoute: Boolean = false) {
        reserve = null
        revision++
        revokeGemini()
        pickJob?.cancel()
        pickJob = null
        backgroundPick?.cancel()
        backgroundPick = null
        refineJob?.cancel()
        refineJob = null
        sweepJob?.cancel()
        sweepJob = null
        _sweep.value = SweepBoard.IDLE
        _autoPicking.value = false
        _pickPhase.value = null
        _pendingSwitch.value = null
        switcher.cancel()
        freshRequested = false
        failedIds.clear()
        if (clearRoute) {
            generation++
            clearNetwork()
        }
    }

    private suspend fun <T> changeSelection(block: suspend () -> T): T {
        synchronized(gate) {
            invalidate()
            VoltaVpnService.invalidateTunnelChecks()
            _lastDecision.value = null
        }
        return connectMutex.withLock { withContext(Dispatchers.IO) { block() } }
    }

    private inline fun <T> cancellableResult(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Repeated taps during the same fresh request join the measurement already in flight. */
    fun forgetNetwork() = synchronized(gate) {
        if (waitingForPath == revision && pickJob != null) {
            // No measurement has started yet. The arriving path is what this pick needs.
            generation++
            clearNetwork()
            return@synchronized
        }
        if (!freshRequested) {
            invalidate(clearRoute = true)
            freshRequested = true
        }
    }

    /**
     * Runs one of the three user-facing autobalancers.
     *
     * [BalancerScope.ALL] probes the network first and refuses to measure anything when
     * there is no connectivity at all — the caller is told to retry later instead of
     * every server being marked dead.
     */
    suspend fun runAutobalancer(
        scope: BalancerScope = BalancerScope.ALL,
        onPhase: (AutoBalancer.Phase) -> Unit = {},
        quick: Boolean = false,
        instant: Boolean = true,
        /** A node that just failed: not a candidate, and replaced only by one that answered. */
        exclude: Long? = null,
        /**
         * Reuse a site check of this same network no older than this instead of probing
         * again; 0 always probes afresh.
         */
        reuseNetworkMs: Long = 0,
        /**
         * Off means a read-only measurement, including statistics and UI state.
         */
        select: Boolean = true
    ): AutoBalancer.Decision = withContext(Dispatchers.IO) {
        val start = stamp()
        connectMutex.withLock {
            val attempt = capture(start)
            val measured = measure(attempt, scope, quick, instant, exclude, reuseNetworkMs, onPhase)
            if (select) applyPick(attempt, measured, connect = isConnected())
            measured.decision
        }
    }

    private data class Measurement(val decision: AutoBalancer.Decision, val network: NetworkProbe.Outcome?, val at: Long)

    private suspend fun measure(
        attempt: Attempt, scope: BalancerScope, quick: Boolean, instant: Boolean = false,
        exclude: Long? = null, reuseNetworkMs: Long = 0, onPhase: (AutoBalancer.Phase) -> Unit = {},
        network: NetworkProbe.Outcome? = null, confirmedId: Long? = null,
        startupPool: List<ServerEntity>? = null
    ): Measurement {
        val battery = prefs.batterySaver.first()
        val probe = NetworkProbe(battery)
        val balancer = AutoBalancer(PingEngine(context, batterySaver = battery), probe)
        val pool = (startupPool ?: serverDao.getAll()).filter { attempt.policy.allows(it, scope) && it.id != exclude }
        val candidates = if (exclude == null) pool else recoveryCandidates(pool, synchronized(gate) { failedIds.toSet() })
        val current = attempt.selected?.takeIf { node -> candidates.any { it.id == node.id } }
        val job = currentCoroutineContext()[Job]
        val phase: (AutoBalancer.Phase) -> Unit = { value ->
            synchronized(gate) {
                if (job?.isActive == true && revision == attempt.stamp.attempt) onPhase(value)
            }
        }
        val outcome = network ?: if (scope == BalancerScope.ALL && candidates.isNotEmpty()) {
            networkMemo?.read(attempt.stamp.route, SystemClock.elapsedRealtime(), reuseNetworkMs)
        } else null
        val remembered = buildMap {
            prefs.lastGoodHome.first().takeIf { it > 0 }?.let { put(BalancerScope.NORMAL, it) }
            prefs.lastGoodLte.first().takeIf { it > 0 }?.let { put(BalancerScope.BYPASS, it) }
        }
        attempt.validate()
        val at = System.currentTimeMillis()
        val decision = balancer.choose(
            servers = candidates,
            scope = scope,
            current = current,
            pingType = if (exclude != null || !instant) PingType.REAL_DELAY else prefs.defaultPingType.first(),
            onPhase = phase,
            remembered = remembered,
            quick = quick,
            knownNetwork = if (exclude != null) outcome?.copy(regime = NetworkRegime.UNKNOWN) else outcome,
            instant = instant && exclude == null,
            startingOnActivePath = startupPool != null && online() && !isConnected(),
            gaming = prefs.gaming.first(),
            confirmedId = confirmedId
        )
        attempt.validate()
        val target = decision.selected?.takeIf { next ->
            !decision.retryLater && candidates.any { it.id == next.id } &&
                (next.id == confirmedId || (instant && exclude == null && decision.quick && decision.ranked.isEmpty()) ||
                    decision.ranked.any { it.ok && it.server.id == next.id && (exclude == null || it.confirmed) })
        }
        val measuredNetwork = outcome ?: decision.network
        return Measurement(decision.copy(selected = target, switched = target != null && decision.switched,
            network = measuredNetwork, regime = measuredNetwork?.regime ?: decision.regime), measuredNetwork, at)
    }

    private suspend fun applyPick(attempt: Attempt, measured: Measurement, connect: Boolean, guard: Boolean = false) {
        val decision = measured.decision
        val next = decision.selected
        val plan = if (connect && next != null && (!isConnected() || liveServerId.value != next.id)) {
            planFor(next, SwitchOrigin.AUTO)
        } else null
        if (guard && serviceBusy()) return
        attempt.commit(next, decision.scope, measurement = measured, guard = guard)
        if (connect && next != null) publish(attempt.stamp) {
            val backup = decision.ranked.firstOrNull { row ->
                row.ok && row.server.id != next.id && row.server.role == next.role &&
                    attempt.policy.allows(row.server, decision.scope) && row.server.id !in failedIds
            }
            if (backup != null || decision.switched) {
                reserve = backup?.let { FastReserve(next.id, it.server, attempt.stamp.route, SystemClock.elapsedRealtime()) }
            }
        }
        if (plan != null) publish(attempt.stamp) {
            if (!guard || !serviceBusy()) requestTunnel(plan)
        }
    }

    /**
     * While connected the lookup goes through the tunnel's own check port, which always
     * leaves through the exit node, so it shows the exit IP whatever the routing says.
     */
    suspend fun fetchIp(): IpInfo =
        IpChecker.fetch(socksPort = if (isConnected()) ConfigBuilder.EXIT_CHECK_PORT else null)

    // ------------------------------------------------------------ connection

    /**
     * Everything needed to raise the tunnel for the currently selected server.
     * @param excludeServerId node that has just failed and must not be chosen again.
     */
    suspend fun buildConnectionPlan(
        excludeServerId: Long? = null,
        origin: SwitchOrigin = SwitchOrigin.AUTO
    ): VoltaVpnService.ConnectionPlan = withContext(Dispatchers.IO) {
        val start = stamp()
        connectMutex.withLock { selectedPlan(capture(start), origin, excludeServerId) }
    }

    private suspend fun selectedPlan(
        attempt: Attempt, origin: SwitchOrigin, exclude: Long? = null
    ): VoltaVpnService.ConnectionPlan {
        val manual = origin == SwitchOrigin.MANUAL && attempt.policy.mode == ConnectMode.MANUAL && exclude == null
        val server = attempt.selected?.takeIf { it.id != exclude && (manual || attempt.policy.allows(it)) }
            ?: serverDao.getAll().filter { it.id != exclude && attempt.policy.allows(it) && ConfigBuilder.canDial(it) }
                .minByOrNull { it.score } ?: fail(R.string.home_err_no_servers_available)
        val plan = planFor(server, origin)
        attempt.commit(server, manual = manual)
        return plan
    }

    private suspend fun planFor(server: ServerEntity, origin: SwitchOrigin): VoltaVpnService.ConnectionPlan {
        // Without the native core a "connection" would be a lie: the TUN would come up
        // with nothing behind it and the app would claim CONNECTED.
        if (!isCoreAvailable()) fail(R.string.home_err_build_cannot_connect)
        ConfigBuilder.dialProblem(server)?.let { error(it) }

        val routing = routingFor(server)
        val config = ConfigBuilder.build(
            server = CertPins.apply(server),
            profile = routing.profile,
            providerRoutingJson = routing.providerJson,
            batterySaver = prefs.batterySaver.first(),
            localDns = prefs.localDns.first(),
            geo = routing.geo,
            preferServerRouting = routing.preferServerRouting,
            adBlock = prefs.adBlock.first(),
            blockTorrents = prefs.blockTorrents.first()
        )

        return VoltaVpnService.ConnectionPlan(
            serverId = server.id,
            serverName = OpenFluxLink.shownRemark(context, server.remark),
            configJson = config,
            mtu = prefs.mtu.first(),
            perAppMode = prefs.perAppMode.first(),
            perAppPackages = prefs.perAppPackages.first(),
            openFluxLink = if (server.protocol == ProtocolType.OPENFLUX) server.rawLink else "",
            helper = ConfigBuilder.helperSpec(server),
            origin = origin
        )
    }

    private suspend fun serviceRecovery(
        failedId: Long, block: suspend (Attempt) -> VoltaVpnService.ConnectionPlan?
    ): VoltaVpnService.ConnectionPlan? = withContext(Dispatchers.IO) {
        val start = stamp()
        connectMutex.withLock {
            if (stopping || !online() || (!isConnected() && vpnState.value != VpnConnectionState.CONNECTING)) {
                return@withLock null
            }
            val attempt = capture(start)
            if (attempt.selected?.id != failedId) return@withLock null
            block(attempt)
        }
    }

    private suspend fun planAfterFailure(failedServerId: Long): VoltaVpnService.ConnectionPlan? =
        serviceRecovery(failedServerId) { attempt -> recover(attempt, failedServerId) }

    private suspend fun recover(attempt: Attempt, failedId: Long, guard: Boolean = false): VoltaVpnService.ConnectionPlan? {
        if (attempt.policy.mode == ConnectMode.MANUAL) return null
        if (!prefs.autoFailover.first()) return null
        if (guard && serviceBusy()) return null
        val saved = synchronized(gate) { reserve.also { reserve = null } }
        if (saved != null) {
            val actual = serverDao.getById(saved.node.id)
            if (actual != null && saved.matches(failedId, actual, attempt.stamp.route, SystemClock.elapsedRealtime()) &&
                attempt.policy.allows(actual) && ConfigBuilder.canDial(actual)) {
                attempt.validate()
                val checked = PingEngine(context, batterySaver = prefs.batterySaver.first())
                    .raceRanked(listOf(actual), deadlineMs = 1_500L, type = PingType.REAL_DELAY)
                attempt.validate()
                if (checked.confirmed && checked.winner?.id == actual.id && prefs.autoFailover.first()) {
                    val plan = planFor(actual, SwitchOrigin.AUTO)
                    attempt.commit(actual, guard = guard)
                    publish(attempt.stamp) { failedIds += failedId; clearNetwork() }
                    return plan
                }
            }
        }
        publish(attempt.stamp) { clearNetwork() }
        val network = NetworkProbe(prefs.batterySaver.first()).runFast()
        if (!network.hasAnyNetwork || (guard && serviceBusy())) return null
        attempt.validate()
        val scope = attempt.policy.mode.scope ?: BalancerScope.ALL
        val result = measure(attempt, scope, quick = true, exclude = failedId, network = network)
        val next = result.decision.selected ?: return null
        if (guard && serviceBusy()) return null
        val plan = planFor(next, SwitchOrigin.AUTO)
        if (!prefs.autoFailover.first()) return null
        if (guard && serviceBusy()) return null
        attempt.commit(next, scope, measurement = result, guard = guard)
        publish(attempt.stamp) { failedIds += failedId }
        return plan
    }

    suspend fun connectSelected(origin: SwitchOrigin = SwitchOrigin.AUTO) = withContext(Dispatchers.IO) {
        val start = stamp()
        connectMutex.withLock { connectSelectedLocked(capture(start), origin) }
    }

    private suspend fun connectSelectedLocked(attempt: Attempt, origin: SwitchOrigin) {
        val plan = selectedPlan(attempt, origin)
        publish(attempt.stamp) { requestTunnel(plan) }
    }

    private fun requestTunnel(plan: VoltaVpnService.ConnectionPlan) {
        awaitingTunnelStart = vpnState.value == VpnConnectionState.DISCONNECTED
        verifiedGemini.value = null
        revokeGemini()
        try {
            VoltaVpnService.connect(context, plan)
        } catch (e: Exception) {
            awaitingTunnelStart = false
            throw e
        }
    }

    /**
     * Brings changed settings (routing, ad blocking, split tunnelling, DNS) to the live
     * tunnel on the node it runs on. A connect in the current mode would not: it keeps a
     * tunnel that is already on its chosen node as it is.
     */
    suspend fun reapplyTunnel() = withContext(Dispatchers.IO) {
        connectMutex.withLock {
            if (isConnected()) {
                val attempt = capture()
                if (attempt.selected?.id != liveServerId.value) return@withLock
                connectSelectedLocked(attempt, if (attempt.policy.mode == ConnectMode.MANUAL) SwitchOrigin.MANUAL else SwitchOrigin.AUTO)
            }
        }
    }

    /**
     * The big button. Auto modes first pick the best node of their group (Home+LTE
     * probes the network to learn which group that is), then raise the tunnel on it.
     */
    suspend fun connectWithMode(
        onPhase: (AutoBalancer.Phase) -> Unit = {}
    ): AutoBalancer.Decision? = coroutineScope {
        val work = synchronized(gate) {
            pickJob?.takeUnless { it.isCompleted || it.isCancelled } ?: run {
                val fresh = freshRequested
                invalidate()
                stopping = false
                freshRequested = fresh
                _autoPicking.value = true
                val ticket = revision
                waitingForPath = ticket
                async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    // The default path can briefly disappear while Android removes the old VPN.
                    withTimeoutOrNull(1_500L) {
                        while (vpnState.value == VpnConnectionState.DISCONNECTING) delay(100)
                    }
                    connectMutex.withLock {
                        currentCoroutineContext().ensureActive()
                        synchronized(gate) {
                            if (ticket != revision) throw CancellationException()
                            waitingForPath = null
                        }
                        val attempt = capture()
                        if (ticket != attempt.stamp.attempt) throw CancellationException()
                        connectWithModeLocked(attempt, fresh) { phase ->
                            _pickPhase.value = phase
                            onPhase(phase)
                        }
                    }
                }.also { job ->
                    pickJob = job
                    job.invokeOnCompletion {
                        synchronized(gate) {
                            if (pickJob === job) {
                                pickJob = null
                                freshRequested = false
                                _autoPicking.value = false
                                _pickPhase.value = null
                            }
                        }
                    }
                }
            }
        }
        work.await()
    }

    /**
     * Stops a connect that is still choosing a server, whoever started it: the button,
     * a tile or Always-on. A tunnel that is already up is left as it is.
     */
    fun cancelPick() = synchronized(gate) { invalidate() }

    /**
     * The tunnel on [serverId] answered its first health check: clear its failure
     * streak and remember it as the node to start from next time in its group.
     */
    private suspend fun rememberHealthy(serverId: Long) = withContext(Dispatchers.IO) {
        val start = stamp()
        connectMutex.withLock {
            if (!online() || !isConnected() || start.liveId != serverId || stopping) return@withLock
            val attempt = capture(start)
            val server = attempt.selected?.takeIf { it.id == serverId && attempt.policy.allows(it) } ?: return@withLock
            if (server.failStreak != 0) db.withTransaction {
                checkCurrent(start)
                serverDao.updateHealth(server.id, server.latencyMs, server.ewmaMs, 0, server.lastPingAt)
                checkCurrent(start)
            }
            attempt.validate()
            prefs.setLastGood(home = server.role == ServerRole.NORMAL, serverId = server.id)
            publish(start) { failedIds.clear() }
        }
    }

    private suspend fun connectWithModeLocked(
        attempt: Attempt, fresh: Boolean,
        onPhase: (AutoBalancer.Phase) -> Unit
    ): AutoBalancer.Decision? {
        // The simple screen can't show another mode, so a tile or shortcut that left one
        // behind is put back to Home+LTE.
        if (prefs.simpleMode.first() && prefs.connectMode.first() != ConnectMode.AUTO_HOME_LTE) {
            prefs.setConnectMode(ConnectMode.AUTO_HOME_LTE)
        }
        val mode = attempt.policy.mode
        if (mode == ConnectMode.MANUAL) {
            if (!isConnected() || liveServerId.value != attempt.selected?.id) connectSelectedLocked(attempt, SwitchOrigin.MANUAL)
            return null
        }
        val allowed = serverDao.getAll().filter { attempt.policy.allows(it, BalancerScope.ALL) }
        val scope = GuardPolicy.effectiveMode(mode, GuardPolicy.hasLte(allowed)).scope ?: return null
        if (mode != ConnectMode.AUTO_HOME && scope == BalancerScope.NORMAL) {
            publish(attempt.stamp) { _notices.tryEmit(UiText.of(R.string.home_lte_missing)) }
        }
        val live = attempt.selected?.takeIf { isConnected() && it.id == liveServerId.value && attempt.policy.allows(it, scope) }
        if (live != null) {
            publish(attempt.stamp) { onPhase(AutoBalancer.Phase.PROBING_NETWORK) }
            val result = checkLive(attempt, live, fresh = true)
            if (prefs.gaming.first() && result?.selected?.id == live.id) scheduleRefine(attempt.stamp, live.id)
            return result
        }
        val result = measure(attempt, scope, quick = true, instant = !fresh, startupPool = allowed,
            reuseNetworkMs = if (fresh) 0 else CONNECT_MEMO_TTL_MS, onPhase = onPhase)
        if (result.decision.selected == null && result.network?.hasAnyNetwork == false &&
            (result.decision.retryLater || result.decision.ranked.isNotEmpty())) {
            fail(R.string.servers_balancer_offline)
        }
        val next = result.decision.selected ?: throw UiTextException(result.decision.reason, context)
        applyPick(attempt, result, connect = true)
        if (result.decision.quick || prefs.gaming.first()) scheduleRefine(attempt.stamp, next.id)
        return result.decision
    }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Manual picks on a live tunnel, settled: the last tap wins (see [selectServer]). */
    private val switcher = LastWins<Long>(background, SWITCH_SETTLE_MS) { id -> switchByHand(id) }

    /** A pick by hand still settling, before the service takes the move over. */
    private val _pendingSwitch = MutableStateFlow<SwitchTarget?>(null)

    /**
     * The node a live tunnel is on its way to, from the tap until the new node carried a
     * page (or the move was given up): the screen shows "switching", not "off".
     */
    val switching: StateFlow<SwitchTarget?> = combine(_pendingSwitch, VoltaVpnService.switching) { pending, moving ->
        // The latest tap first: the service may still be on its way to an earlier one.
        pending ?: moving?.let { SwitchTarget(it.toId, it.toName) }
    }.distinctUntilChanged().stateIn(background, SharingStarted.Eagerly, null)

    private val _notices = MutableSharedFlow<UiText>(extraBufferCapacity = 8)

    /** Things the user should hear about that no button press answers: a way back, a move. */
    val notices: Flow<UiText> = merge(_notices, VoltaVpnService.notices)

    init {
        background.launch {
            // The service took the move over: its own mark says where it goes.
            launch {
                VoltaVpnService.switching.collect { moving ->
                    if (moving != null) clearPending(moving.toId)
                }
            }
            // The tunnel went down meanwhile: nothing is moving any more.
            vpnState.collect { state ->
                if (state != VpnConnectionState.DISCONNECTED) awaitingTunnelStart = false
                if (state != VpnConnectionState.CONNECTED && state != VpnConnectionState.CONNECTING) {
                    _pendingSwitch.value = null
                }
            }
        }
    }

    private fun scheduleRefine(parent: RepositoryStamp, serverId: Long): Unit = synchronized(gate) {
        if (parent.attempt != revision) return@synchronized
        refineJob?.cancel()
        refineJob = background.launch {
            withTimeoutOrNull(REFINE_WAIT_FOR_TUNNEL_MS) {
                combine(vpnState, liveServerId) { state, id ->
                    state == VpnConnectionState.CONNECTED && id == serverId
                }.first { it }
            } ?: return@launch
            val start = stamp()
            if (start.route != parent.route || start.attempt != parent.attempt || start.liveId != serverId) return@launch
            delay(REFINE_AFTER_CONNECT_MS)
            if (prefs.autoRecheck.first() || prefs.gaming.first()) cancellableResult { checkBackground(start, full = true) }
        }
    }

    private fun serviceBusy() = VoltaVpnService.tunnelCheckInProgress || VoltaVpnService.switching.value != null

    private suspend fun checkBackground(
        start: RepositoryStamp, full: Boolean = false, fresh: Boolean = false
    ): AutoBalancer.Decision? = coroutineScope {
        val job = currentCoroutineContext()[Job] ?: return@coroutineScope null
        synchronized(gate) {
            if (revision != start.attempt || stopping || !isConnected() || pickJob != null ||
                backgroundPick != null || serviceBusy() || _pendingSwitch.value != null
            ) return@coroutineScope null
            backgroundPick = job
        }
        try {
            connectMutex.withLock {
                if (!online() || serviceBusy()) return@withLock null
                val attempt = capture(start)
                val live = attempt.selected?.takeIf { it.id == start.liveId } ?: return@withLock null
                if (fresh && attempt.policy.mode == ConnectMode.MANUAL) return@withLock null
                if (attempt.policy.mode != ConnectMode.MANUAL && !attempt.policy.allows(live)) return@withLock null
                if (live.protocol == ProtocolType.OPENFLUX && OpenFluxRunner.waitsForCheck(live.rawLink)) return@withLock null
                if (fresh) publish(start) { clearNetwork() }
                checkLive(attempt, live, fresh, full)
            }
        } finally {
            synchronized(gate) { if (backgroundPick === job) backgroundPick = null }
        }
    }

    /** The notification asks for fresh evidence. Concurrent requests share one check. */
    suspend fun reevaluateAuto(): AutoBalancer.Decision? = withContext(Dispatchers.IO) {
        checkBackground(stamp(), fresh = true)
    }

    // ------------------------------------------------------------ guard

    /** Optional switches (slow node, faster one found) — never more than 3 in 10 minutes. */
    private val switchLimiter = GuardPolicy.SwitchLimiter()

    private val exitProbeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private suspend fun tunnelProbe(): Boolean = probeThroughTunnel(exitProbeClient)

    suspend fun guardCheck(full: Boolean): Unit = withContext(Dispatchers.IO) {
        if (!serviceBusy()) checkBackground(stamp(), full = full)
    }

    private suspend fun checkLive(
        attempt: Attempt, live: ServerEntity, fresh: Boolean, full: Boolean = false
    ): AutoBalancer.Decision? {
        if (serviceBusy()) return null
        val start = attempt.stamp
        val down = traffic.value.downlinkBytes
        val healthy = tunnelProbe()
        attempt.validate()
        if (serviceBusy()) return null
        if (!healthy) {
            if (GuardPolicy.trafficProvesAlive(traffic.value.downlinkBytes - down)) return null
            if (!tunnelProbe()) {
                attempt.validate()
                if (serviceBusy() || GuardPolicy.trafficProvesAlive(traffic.value.downlinkBytes - down)) return null
                val plan = recover(attempt, live.id, guard = true) ?: return null
                publish(start) { if (!serviceBusy()) requestTunnel(plan) }
                return _lastDecision.value
            }
        }
        val scope = attempt.policy.mode.scope ?: return null
        if (fresh) {
            val network = if (scope == BalancerScope.ALL) NetworkProbe(prefs.batterySaver.first()).runFast() else null
            attempt.validate()
            if (serviceBusy()) return null
            val kept = AutoBalancer.Decision(
                scope = scope, regime = network?.regime ?: NetworkRegime.UNKNOWN,
                selected = live, previous = live, switched = false, ranked = emptyList(),
                probes = network?.probes.orEmpty(), reason = UiText.of(R.string.servers_balancer_kept, live.remark),
                network = network
            )
            publish(start) {
                if (network != null) rememberNetwork(start.route, network)
                _lastDecision.value = kept
                failedIds.clear()
            }
            return kept
        }
        val gaming = prefs.gaming.first()
        if (!full || (!prefs.autoRecheck.first() && !gaming)) return null
        val power = DeviceState.power(context)
        val now = SystemClock.elapsedRealtime()
        if (!GuardPolicy.fullAllowed(power.batteryLow, power.charging) || !switchLimiter.allow(now)) return null
        val result = measure(attempt, scope, quick = false, confirmedId = live.id)
        if (serviceBusy() || gaming != prefs.gaming.first()) return null
        val decision = result.decision
        val challenger = decision.ranked.firstOrNull { it.ok && it.server.id == decision.selected?.id }
        val holder = decision.ranked.firstOrNull { it.ok && it.server.id == live.id }
        if (gaming && decision.switched && (holder == null || holder.successfulSamples < 2)) return null
        if (decision.switched && (challenger?.confirmed != true || holder?.confirmed != true || !AutoBalancer.beats(challenger, holder))) return null
        applyPick(attempt, result, connect = true, guard = true)
        if (decision.switched) switchLimiter.record(now)
        return decision
    }

    suspend fun onNetworkChanged() {
        synchronized(gate) {
            // The immediate callback already revoked the old attempt. Keep a request
            // started on the new path during the settle delay.
            if (_autoPicking.value) return
            // NetworkWatcher already revoked the old path. A service health check can
            // finish on the new one before the watcher's settle delay expires.
            val verified = verifiedGemini.value?.takeIf { it == stamp() && freshRequested }
            invalidate(clearRoute = true)
            if (verified != null) {
                val settled = stamp()
                if (verified.copy(attempt = settled.attempt, route = verified.route.copy(generation = settled.route.generation)) == settled)
                    verifiedGemini.value = settled
            }
        }
        withContext(Dispatchers.IO) {
            if (online() && isConnected()) checkBackground(stamp(), fresh = prefs.followNetwork.first())
        }
    }

    suspend fun setConnectMode(mode: ConnectMode) {
        if (prefs.connectMode.first() != mode) changeSelection { prefs.setConnectMode(mode) }
    }
    suspend fun setRefreshOnLaunch(v: Boolean) = prefs.setRefreshOnLaunch(v)
    suspend fun setFollowNetwork(v: Boolean) = prefs.setFollowNetwork(v)
    suspend fun setAutoRecheck(v: Boolean) = prefs.setAutoRecheck(v)
    suspend fun setGaming(v: Boolean) {
        prefs.setGaming(v)
        if (v && isConnected()) scheduleRefine(stamp(), liveServerId.value)
    }
    suspend fun setHideBalancers(v: Boolean) = prefs.setHideBalancers(v)

    /** The simple screen has no mode picker, so it always runs in Home+LTE. */
    suspend fun setSimpleMode(v: Boolean) = changeSelection {
        if (v) prefs.setConnectMode(ConnectMode.AUTO_HOME_LTE)
        prefs.setSimpleMode(v)
    }


    fun disconnect() = synchronized(gate) {
        stopping = true
        invalidate(clearRoute = true)
        VoltaVpnService.invalidateTunnelChecks()
        VoltaVpnService.disconnect(context)
    }

    // ------------------------------------------------------------- fetching

    private data class FetchedSubscription(val body: String, val routingHeader: String = "", val remote: Boolean = true)

    private fun normalizeSubscriptionUrl(url: String): String {
        var value = url.trim().removePrefix("\uFEFF")
        if (value.startsWith("<") && value.endsWith(">") && value.length > 2) {
            value = value.substring(1, value.lastIndex).trim()
        }
        return value
    }

    private suspend fun fetchSubscription(
        url: String,
        userAgent: String,
        hwidEnabled: Boolean,
        start: RepositoryStamp,
        current: () -> Boolean
    ): FetchedSubscription {
        val normalizedUrl = normalizeSubscriptionUrl(url)
        // Pasted content rather than a URL.
        if (normalizedUrl.startsWith("data:") ||
            normalizedUrl.contains(
                Regex("(?i)(vless|vmess|trojan|ss|socks5?|hysteria2|hy2|wireguard)://")
            ) ||
            normalizedUrl.startsWith("{") || normalizedUrl.startsWith("[") ||
            normalizedUrl.contains("\n")
        ) {
            return FetchedSubscription(normalizedUrl.removePrefix("data:"), remote = false)
        }

        val proxy = start.subscriptionProxy(stamp(), current()) ?: fail(R.string.servers_balancer_offline)
        val client = subscriptionClient(proxy, current)
        if (!normalizedUrl.startsWith("https://", true)) fail(R.string.home_err_https_only)
        val builder = Request.Builder()
            .url(normalizedUrl)
            .header("User-Agent", userAgent.trim().ifBlank { "Volta/1.0 (Android)" })
            .header("x-device-os", "Android")
            .header("x-ver-os", android.os.Build.VERSION.RELEASE)
            .header("x-device-model", android.os.Build.MODEL)
            .header("x-app-version", "1.0.0")
            .get()

        if (hwidEnabled && prefs.sendHwid.first()) {
            builder.header("x-hwid", HwidProvider.getHwid(context))
        }

        if (!current()) throw CancellationException("Subscription route changed")
        val resp = try {
            client.newCall(builder.build()).execute()
        } catch (e: UnknownHostException) {
            fail(R.string.home_err_subscription_unreachable)
        } catch (e: SocketTimeoutException) {
            fail(R.string.home_err_subscription_timeout)
        } catch (e: SSLException) {
            fail(R.string.home_err_subscription_tls)
        } catch (e: IOException) {
            if (!current()) throw CancellationException("Subscription route changed")
            fail(R.string.home_err_subscription_download)
        }

        resp.use {
            if (!it.isSuccessful) fail(R.string.home_err_subscription_http, "${it.code}")
            val body = it.body?.string().orEmpty().removePrefix("\uFEFF")
            if (!current()) throw CancellationException("Subscription route changed")
            if (body.isBlank()) fail(R.string.home_err_subscription_empty)

            val title = headerIgnoreCase(it, "profile-title")
                .ifBlank {
                    headerIgnoreCase(it, "content-disposition").let(::titleFromContentDisposition)
                }
            val headerInfo = headerIgnoreCase(it, "subscription-userinfo")
            val routingHeader = headerIgnoreCase(it, "routing")
            val extra = buildString {
                if (title.isNotBlank()) appendLine("#profile-title: $title")
                if (headerInfo.isNotBlank()) appendLine("#subscription-userinfo: $headerInfo")
                if (routingHeader.isNotBlank()) appendLine("#routing-link: $routingHeader")
                headerIgnoreCase(it, "support-url").takeIf { v -> v.isNotBlank() }?.let { v ->
                    appendLine("#support-url: $v")
                }
                headerIgnoreCase(it, "announce").takeIf { v -> v.isNotBlank() }?.let { v ->
                    appendLine("#announce: $v")
                }
                headerIgnoreCase(it, "profile-update-interval").takeIf { v -> v.isNotBlank() }
                    ?.let { v -> appendLine("#profile-update-interval: $v") }
                headerIgnoreCase(it, "profile-web-page-url").takeIf { v -> v.isNotBlank() }
                    ?.let { v -> appendLine("#profile-web-page-url: $v") }
            }
            return FetchedSubscription(body = extra + body, routingHeader = routingHeader)
        }
    }

    private fun headerIgnoreCase(resp: Response, name: String): String {
        resp.headers.names().forEach { n ->
            if (n.equals(name, ignoreCase = true)) return resp.header(n).orEmpty()
        }
        return ""
    }

    private fun titleFromContentDisposition(cd: String): String {
        if (cd.isBlank()) return ""
        val m = Regex("""filename\*?=(?:UTF-8''|")?([^";]+)""", RegexOption.IGNORE_CASE)
            .find(cd) ?: return ""
        return ConfigParser.decodeProfileTitle(m.groupValues[1].trim().trim('"'))
    }

    // ------------------------------------------------------------ preferences

    suspend fun setDesignTheme(t: DesignTheme) = prefs.setDesignTheme(t)
    suspend fun setPerAppMode(mode: PerAppMode) = prefs.setPerAppMode(mode)
    suspend fun setPerAppPackages(packages: Set<String>) = prefs.setPerAppPackages(packages)
    suspend fun setAutoFailover(v: Boolean) = changeSelection { prefs.setAutoFailover(v) }
    suspend fun setPingOnStart(v: Boolean) = prefs.setPingOnStart(v)
    suspend fun setDefaultPingType(t: PingType) = prefs.setDefaultPingType(t)
    suspend fun setBatterySaver(v: Boolean) = prefs.setBatterySaver(v)
    suspend fun setSendHwid(v: Boolean) = prefs.setSendHwid(v)
    suspend fun setAutoConnect(v: Boolean) = prefs.setAutoConnect(v)
    suspend fun setLocalDns(v: Boolean) = prefs.setLocalDns(v)
    suspend fun setAdBlock(mode: AdBlockMode) = prefs.setAdBlock(mode)
    suspend fun setBlockTorrents(v: Boolean) = prefs.setBlockTorrents(v)
    suspend fun setMtu(v: Int) = prefs.setMtu(v)

    fun isConnected(): Boolean = vpnState.value == VpnConnectionState.CONNECTED

    companion object {
        /** A connect trusts a network check this recent instead of probing again. */
        private const val CONNECT_MEMO_TTL_MS = 3 * 60_000L

        /** After a quick connect: right past the first health check. */
        private const val REFINE_AFTER_CONNECT_MS = 4_000L

        /** A tunnel not up by then failed; the comparison is not needed. */
        private const val REFINE_WAIT_FOR_TUNNEL_MS = 30_000L

        /** Taps on servers closer together than this move a live tunnel once, to the last. */
        const val SWITCH_SETTLE_MS = 350L

        /** A tap's "switching" mark gives way to the service's within this long at most. */
        private const val PENDING_HANDOVER_MS = 5_000L

        val SUBSCRIPTION_COLORS = listOf(
            "#C4784A", "#4A8FC4", "#5FB07A", "#B05FA8", "#C4A24A", "#4AC4B8"
        )
    }
}
