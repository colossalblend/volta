package com.ars3nb.volta.desktop.data

import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SubscriptionFetcherTest {
    @Test fun aMissingOrInvalidExitNeverDefaultsToDirect() {
        assertNull(SubscriptionFetcher.proxyFor(false, null))
        assertNull(SubscriptionFetcher.proxyFor(false, 0))
        assertNull(SubscriptionFetcher.proxyFor(true, 10010))
        assertSame(Proxy.NO_PROXY, SubscriptionFetcher.proxyFor(true, null))
        val exit = SubscriptionFetcher.proxyFor(false, 10010)!!
        assertEquals(Proxy.Type.SOCKS, exit.type())
        assertEquals(10010, (exit.address() as InetSocketAddress).port)
    }

    @Test fun revokedRouteAbortsBeforeOpeningTheSubscription() {
        val failure = runCatching {
            SubscriptionFetcher.fetch("https://panel.invalid/secret", "", "1", "private", 10010) { false }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(failure.toString().contains("secret"))
        assertFalse(failure.toString().contains("private"))
    }
}
