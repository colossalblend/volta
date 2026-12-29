package com.ars3nb.volta.core.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.net.InetAddress

/**
 * Volta is excluded from its VPN. Follow Android's default for this UID, including
 * handovers between two networks with the same transport. No active probes here.
 */
class NetworkWatcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onUnderlyingChanged: suspend (kind: String) -> Unit
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private data class Link(
        val device: String?,
        val routes: Set<RouteInfo>,
        val dns: Set<InetAddress>,
        val privateDns: Boolean,
        val nat64: IpPrefix?
    )

    private data class Path(val network: Network, val kind: String, val validated: Boolean, val link: Link?)

    fun start() = start {}

    internal fun start(onInvalidated: () -> Unit) {
        val manager = cm ?: return
        val callback = DefaultCallback(onInvalidated)
        try {
            manager.registerDefaultNetworkCallback(callback)
        } catch (_: RuntimeException) {
            return // The periodic guard remains available if registration is refused.
        }
        scope.coroutineContext[Job]?.invokeOnCompletion {
            runCatching { manager.unregisterNetworkCallback(callback) }
        }
    }

    // These fields are confined to ConnectivityManager's serial callback thread.
    private inner class DefaultCallback(private val onInvalidated: () -> Unit) : ConnectivityManager.NetworkCallback() {
        private val startedAt = SystemClock.elapsedRealtime()
        private var selected: Network? = null
        private var caps: NetworkCapabilities? = null
        private var properties: LinkProperties? = null
        private var initialized = false
        private var previous: Path? = null
        private var pending: Job? = null

        override fun onAvailable(network: Network) {
            if (selected == network) return
            selected = network
            caps = null
            properties = null
            // Wait for the ordered capability/link callbacks, never query Android here.
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network != selected || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
            this.caps = caps
            update(network, caps)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (network != selected) return
            properties = linkProperties
            caps?.let { update(network, it) }
        }

        override fun onLost(network: Network) {
            if (network != selected) return
            selected = null
            if (caps != null) changed(null)
            caps = null
            properties = null
        }

        private fun update(network: Network, caps: NetworkCapabilities) {
            if (DeviceState.classify(caps, properties) != DeviceState.Underlying.OK) {
                changed(null)
                return
            }
            val link = properties?.let {
                Link(
                    it.interfaceName,
                    it.routes.filter { route -> route.isDefaultRoute }.toSet(),
                    it.dnsServers.toSet(),
                    Build.VERSION.SDK_INT >= 28 && it.isPrivateDnsActive,
                    if (Build.VERSION.SDK_INT >= 30) it.nat64Prefix else null
                )
            } ?: previous?.takeIf { it.network == network }?.link
            changed(Path(network, kindOf(caps), caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), link))
        }

        private fun changed(path: Path?) {
            val old = previous
            previous = path
            if (!initialized) {
                initialized = true
                // An offline start gets no initial callback. A later arrival must wake recovery.
                if (SystemClock.elapsedRealtime() - startedAt < SETTLE_MS) return
            }
            if (old == path) return
            // The first link callback completes onAvailable's snapshot.
            if (old != null && path != null && old.link == null && old.copy(link = path.link) == path) return
            pending?.cancel()
            onInvalidated()
            if (path == null) return
            pending = scope.launch {
                delay(SETTLE_MS)
                try {
                    if (cm?.activeNetwork != path.network) return@launch
                    if (DeviceState.underlying(context) != DeviceState.Underlying.OK) return@launch
                    ensureActive()
                    onUnderlyingChanged(path.kind)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed refresh must not stop future callbacks or the application.
                }
            }
        }
    }

    private fun kindOf(caps: NetworkCapabilities): String = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        else -> "other"
    }

    private companion object {
        const val SETTLE_MS = 4_000L
    }
}
