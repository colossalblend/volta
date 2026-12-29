package com.ars3nb.volta.core.vpn

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.RouteInfo
import android.os.Looper
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Suppress("DEPRECATION")
class NetworkWatcherRouteTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val checks = mutableListOf<String>()
    private val completed = mutableListOf<String>()
    private lateinit var callback: ConnectivityManager.NetworkCallback

    @Before
    fun start() {
        val existing = shadowOf(cm).networkCallbacks.toSet()
        NetworkWatcher(app, scope) {
            checks += it
            delay(3_000)
            completed += it
        }.start()
        callback = (shadowOf(cm).networkCallbacks - existing).single()
    }

    @After
    fun stop() = scope.cancel()

    private fun advance(ms: Long = 5_000) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun caps(transport: Int = NetworkCapabilities.TRANSPORT_WIFI, captive: Boolean = false, kbps: Int = 0) =
        ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).apply {
                addTransportType(transport)
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (captive) addCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                setLinkDownstreamBandwidthKbps(kbps)
            }
        }

    private fun select(id: Int, caps: NetworkCapabilities = caps()): Network {
        shadowOf(cm).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED, id, 0, true, NetworkInfo.State.CONNECTED
        ))
        val network = checkNotNull(cm.activeNetwork)
        shadowOf(cm).setNetworkCapabilities(network, caps)
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, caps)
        return network
    }

    @Test
    fun sameTransportChangesOnceDespiteLateLossAndBandwidthNoise() {
        val a = select(101)
        advance()
        val b = select(102)
        callback.onLost(a)
        repeat(10) {
            advance(900)
            callback.onCapabilitiesChanged(b, caps(kbps = 100 + it))
        }
        assertEquals(listOf("wifi"), checks)
        assertEquals(checks, completed)
    }

    @Test
    fun standbyWifiAndVpnCannotReplaceMobileOrMaskItsWeakSignal() {
        select(101, caps(NetworkCapabilities.TRANSPORT_CELLULAR, kbps = 60))
        advance()
        callback.onCapabilitiesChanged(ShadowNetwork.newInstance(102), caps())
        callback.onCapabilitiesChanged(ShadowNetwork.newInstance(103), caps(NetworkCapabilities.TRANSPORT_VPN))
        advance()
        assertTrue(checks.isEmpty())
        assertEquals(InternetCheck.Status.WEAK_MOBILE, InternetCheck.status(app))
    }

    @Test
    fun portalBlocksUntilLoginEvenWithoutSystemValidation() {
        val hotel = select(101, caps(captive = true))
        advance()
        assertTrue(InternetCheck.status(app).blocksConnect)
        assertEquals("CAPTIVE", InternetCheck.status(app).name)
        assertEquals(DeviceState.Underlying.CAPTIVE, DeviceState.underlying(app))
        assertTrue(checks.isEmpty())
        val open = caps()
        shadowOf(cm).setNetworkCapabilities(hotel, open)
        callback.onCapabilitiesChanged(hotel, open)
        advance()
        assertEquals(listOf("wifi"), checks)
        assertEquals(InternetCheck.Status.OK, InternetCheck.status(app))
    }

    @Test
    fun lateFirstRouteWakesAnOfflineStart() {
        advance()
        select(101)
        advance()
        assertEquals(listOf("wifi"), checks)
    }

    @Test
    fun routeLossPausesWorkAndCancelsALateReply() {
        select(101)
        advance()
        val b = select(102)
        advance()
        val absent = LinkProperties()
        shadowOf(cm).setLinkProperties(b, absent)
        callback.onLinkPropertiesChanged(b, absent)
        advance()
        assertEquals(DeviceState.Underlying.NONE, DeviceState.underlying(app))
        assertEquals(listOf("wifi"), checks)
        assertTrue(completed.isEmpty())
    }

    @Test
    fun gatewayAndDnsChangesRecheckOnceButReorderingDoesNot() {
        val wifi = select(101)
        fun link(gateway: Int, vararg dns: Int) {
            fun address(id: Int) = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, id.toByte()))
            val properties = LinkProperties().apply {
                // RouteInfo has no public constructor in the SDK stubs.
                addRoute(RouteInfo::class.java.getConstructor(InetAddress::class.java).newInstance(address(gateway)))
                setDnsServers(dns.map { address(it) })
            }
            shadowOf(cm).setLinkProperties(wifi, properties)
            callback.onLinkPropertiesChanged(wifi, properties)
        }
        link(1, 3, 4)
        advance()
        val vpn = select(102, caps(NetworkCapabilities.TRANSPORT_VPN))
        callback.onLost(vpn)
        select(101)
        link(1, 3, 4)
        advance()
        link(1, 4, 3)
        advance()
        assertTrue(checks.isEmpty())
        link(2, 4, 3)
        advance()
        assertEquals(listOf("wifi"), checks)
        link(2)
        advance()
        assertEquals(listOf("wifi", "wifi"), checks)
    }
}
