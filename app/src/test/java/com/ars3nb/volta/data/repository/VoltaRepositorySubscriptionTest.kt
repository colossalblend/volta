package com.ars3nb.volta.data.repository

import com.ars3nb.volta.core.vpn.ConfigBuilder
import com.ars3nb.volta.data.model.VpnConnectionState
import java.net.InetSocketAddress
import java.net.Proxy
import org.junit.Assert.*
import org.junit.Test

class VoltaRepositorySubscriptionTest {
    @Test fun onlyAStableExitCanSendSubscriptionHeaders() {
        val up = RepositoryStamp(7, RepositoryRoute(2, "net"), VpnConnectionState.CONNECTED, 1, 200)
        val proxy = up.subscriptionProxy(up, true)!!
        assertEquals(Proxy.Type.SOCKS, proxy.type())
        assertEquals(ConfigBuilder.EXIT_CHECK_PORT, (proxy.address() as InetSocketAddress).port)
        assertNull(up.subscriptionProxy(up.copy(attempt = 8), true))
        assertNull(up.subscriptionProxy(up.copy(route = RepositoryRoute(3, "net")), true))
        assertNull(up.subscriptionProxy(up, false))
        val off = up.copy(state = VpnConnectionState.DISCONNECTED, liveId = 0, since = 0)
        assertSame(Proxy.NO_PROXY, off.subscriptionProxy(off, true))
        val retained = off.copy(liveId = 7)
        assertSame(Proxy.NO_PROXY, retained.subscriptionProxy(retained, true))
        assertNull(up.subscriptionProxy(off, true))
        assertNull(off.subscriptionProxy(up, true))
        for (state in listOf(VpnConnectionState.CONNECTING, VpnConnectionState.DISCONNECTING, VpnConnectionState.ERROR)) {
            val moving = off.copy(state = state)
            assertNull(moving.subscriptionProxy(moving, true))
        }
    }
}
