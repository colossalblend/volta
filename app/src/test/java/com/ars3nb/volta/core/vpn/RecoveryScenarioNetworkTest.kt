package com.ars3nb.volta.core.vpn

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.data.model.VpnConnectionState
import com.ars3nb.volta.data.repository.RepositoryRoute
import com.ars3nb.volta.data.repository.RepositoryStamp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Suppress("DEPRECATION") // Robolectric indexes the active Network by NetworkInfo.type.
class RecoveryScenarioNetworkTest {
    private val app = RuntimeEnvironment.getApplication()
    private val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
    private val connectivity = shadowOf(cm)
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val start = SystemClock.elapsedRealtime()
    private val checks = mutableListOf<Pair<Long, Network?>>()
    private val completed = mutableListOf<Network?>()
    private var slowPath: Network? = null
    private var generation = 0L
    private var callbacks = emptySet<ConnectivityManager.NetworkCallback>()

    @Before
    fun watch() {
        connectivity.setActiveNetworkInfo(null)
        val existing = connectivity.networkCallbacks.toSet()
        NetworkWatcher(app, scope) {
            val path = cm.activeNetwork
            checks += (SystemClock.elapsedRealtime() - start) to path
            if (path != null && path == slowPath) delay(8_000)
            completed += path
        }.start { generation++ }
        callbacks = connectivity.networkCallbacks - existing
        check(callbacks.isNotEmpty()) { "NetworkWatcher did not register a callback" }
    }

    @After
    fun stop() {
        scope.cancel()
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private fun available(
        id: Int,
        transport: Int = NetworkCapabilities.TRANSPORT_WIFI,
        captive: Boolean = false
    ): Network {
        connectivity.setActiveNetworkInfo(
            ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, id, 0, true, NetworkInfo.State.CONNECTED)
        )
        val network = checkNotNull(cm.activeNetwork)
        callbacks.forEach { it.onAvailable(network) }
        capabilities(network, transport, captive)
        return network
    }

    private fun capabilities(network: Network, transport: Int, captive: Boolean = false) {
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).apply {
            addTransportType(transport)
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            addCapability(
                if (captive) NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                else NetworkCapabilities.NET_CAPABILITY_VALIDATED
            )
        }
        connectivity.setNetworkCapabilities(network, caps)
        callbacks.forEach { it.onCapabilitiesChanged(network, caps) }
    }

    private fun lost(network: Network) {
        connectivity.removeNetwork(network)
        callbacks.forEach { it.onLost(network) }
    }

    @Test
    fun s05_wifiToHotspotAndBackChecksEachNewPathOnceInEitherCallbackOrder() {
        val home = available(101)
        advance(5_000)
        val hotspot = available(102)
        advance(100)
        lost(home)
        advance(5_000)
        capabilities(hotspot, NetworkCapabilities.TRANSPORT_WIFI)
        advance(5_000)

        lost(hotspot)
        advance(100)
        val homeAgain = available(103)
        advance(5_000)
        assertEquals("Checks (ms, path): $checks", listOf(hotspot, homeAgain), checks.map { it.second })
    }

    @Test
    fun s05_returnToWifiCancelsTheRunningMobileCheckBeforeItsLateReply() {
        val wifi = available(101)
        advance(5_000)
        val mobile = available(102, NetworkCapabilities.TRANSPORT_CELLULAR)
        slowPath = mobile
        lost(wifi)
        advance(5_000)
        val restored = available(101)
        lost(mobile)
        advance(13_000)

        assertEquals("Checks (ms, path): $checks", listOf(mobile, restored), checks.map { it.second })
        assertEquals(listOf(restored), completed)
    }

    @Test
    fun s05_fastRoundTripInvalidatesAnExitReplyBeforeTheNextSettledCheck() = runBlocking {
        val wifi = available(101)
        advance(5_000)
        fun stamp() = RepositoryStamp(
            1, RepositoryRoute(generation, cm.activeNetwork?.toString()), VpnConnectionState.CONNECTED, 1, 100
        )
        val first = stamp()
        var probes = 0
        val late = verifyTunnel(2, 0, current = { first.permits(stamp(), true, true) }) {
            probes++
            val hotspot = available(102)
            advance(100)
            available(101)
            lost(hotspot)
            true
        }
        assertEquals(1, probes)
        assertEquals(wifi, cm.activeNetwork)
        assertNull(late)
        assertTrue(checks.isEmpty())
        advance(5_000)
        assertEquals(listOf(wifi), completed)
    }

    @Test
    fun s01_resumedTrafficVoidsAnInFlightFailureWithoutAnotherProbe() = runBlocking {
        val stalls = TunnelStallPolicy()
        fun tick(down: Long): TunnelStallPolicy.Signal? {
            advance(2_000)
            return stalls.sample(SystemClock.elapsedRealtime(), up = 512, down = down)
        }
        assertNull(tick(0))
        val signal = checkNotNull(tick(0))
        var probes = 0
        val verdict = verifyTunnel(2, 0, current = { signal.current }) {
            probes++
            assertNull(tick(4096))
            false
        }
        assertEquals(1, probes)
        assertNull(verdict)
    }

    @Test
    fun s06_offlineThenPortalThenValidationOnTheSameWifiWakesTheWatcher() {
        val wifi = available(101)
        advance(5_000)
        lost(wifi)
        advance(5_000)
        assertEquals(DeviceState.Underlying.NONE, DeviceState.underlying(app))
        assertEquals(InternetCheck.Status.NO_NETWORK, InternetCheck.status(app))

        val hotel = available(102, captive = true)
        advance(5_000)
        assertEquals(DeviceState.Underlying.CAPTIVE, DeviceState.underlying(app))
        assertEquals(InternetCheck.Status.CAPTIVE, InternetCheck.status(app))
        assertTrue(checks.isEmpty())
        capabilities(hotel, NetworkCapabilities.TRANSPORT_WIFI)
        advance(5_000)
        assertEquals(DeviceState.Underlying.OK, DeviceState.underlying(app))
        assertEquals(InternetCheck.Status.OK, InternetCheck.status(app))
        assertEquals("Checks after login (ms, path): $checks", listOf(hotel), checks.map { it.second })
    }
}
