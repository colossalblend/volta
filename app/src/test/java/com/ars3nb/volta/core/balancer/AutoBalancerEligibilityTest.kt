package com.ars3nb.volta.core.balancer

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.core.ping.NetworkProbe
import com.ars3nb.volta.core.ping.PingEngine
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.NetworkRegime
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class AutoBalancerEligibilityTest {
    private val provider = ServerEntity(
        id = 1, remark = "Provider", address = "provider.example", port = 443, role = ServerRole.AUTO
    )
    private val offline = NetworkProbe.Outcome(NetworkRegime.BLOCKED, emptyList(), 0, 3, 0, 3)

    @Test
    fun emptyAndProviderOnlyPoolsCannotReselectThePreviousServerOrStartProbes() = runBlocking {
        val balancer = AutoBalancer(PingEngine(RuntimeEnvironment.getApplication()))
        for (scope in BalancerScope.entries) {
            for (pool in listOf(emptyList(), listOf(provider))) {
                val decision = balancer.choose(
                    pool, scope, current = provider, remembered = mapOf(scope to provider.id), quick = true,
                    onPhase = { error("No work expected: $it") }
                )
                assertNull(decision.selected)
                assertFalse(decision.switched)
                assertTrue(decision.ranked.isEmpty())
            }
        }
    }

    @Test
    fun blockedSitesOnlyPermitServerMeasurementsOnAnActivePath() {
        assertTrue(AutoBalancer.canMeasure(offline, startingOnActivePath = true))
        assertFalse(AutoBalancer.canMeasure(offline, startingOnActivePath = false))
        val login = offline.copy(observations = mapOf("site" to NetworkProbe.Observation.LOGIN_REQUIRED))
        assertFalse(AutoBalancer.canMeasure(login, startingOnActivePath = true))
    }

    @Test
    fun offlineDoesNotAuthorizeDialingAnOldSelection() = runBlocking {
        val balancer = AutoBalancer(PingEngine(RuntimeEnvironment.getApplication()))
        val home = provider.copy(id = 2, role = ServerRole.NORMAL, uuid = "00000000-0000-4000-8000-000000000001")
        val decision = balancer.choose(
            listOf(home), BalancerScope.ALL, current = provider, knownNetwork = offline,
            onPhase = { error("No work expected: $it") }
        )
        assertNull(decision.selected)
        assertEquals(provider, decision.previous)
        assertTrue(decision.retryLater)
        assertTrue(decision.ranked.isEmpty())
        assertEquals(offline, decision.network)
    }
}
