package com.ars3nb.volta.desktop.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsTunSimulationTest {
    private val lab = WindowsTunSimulation.Lab(
        version = "v26.12.22", optedIn = true, elevationApproved = true, trustedWintun = true,
        isolated = true, otherVpn = false, forwarding = false, weakHostSend = false,
        lanConflict = false, adapterTaken = false
    )

    @Test fun noPlanWithoutExplicitConsentAndCompatibleLab() {
        for (blocked in listOf(
            lab.copy(version = "v26.7.28"), lab.copy(optedIn = false), lab.copy(elevationApproved = false),
            lab.copy(trustedWintun = false), lab.copy(isolated = false), lab.copy(otherVpn = true),
            lab.copy(forwarding = true), lab.copy(weakHostSend = true), lab.copy(lanConflict = true),
            lab.copy(adapterTaken = true)
        )) assertNull(WindowsTunSimulation.prepare(blocked))
    }

    @Test fun planIsAnInboundOnlyWithSyntheticDualStackDnsAndLoopPrevention() {
        val plan = checkNotNull(WindowsTunSimulation.prepare(lab))
        assertEquals("tun", plan.protocol)
        assertEquals(listOf("0.0.0.0/0", "::/0"), plan.settings.autoSystemRoutingTable)
        assertEquals(listOf("192.0.2.53", "2001:db8::53"), plan.settings.dns)
        assertEquals("auto", plan.settings.autoOutboundsInterface)
        assertEquals(listOf("dns", "misconfigtun"), plan.settings.autoSystemWfpBlockLeak)
    }

    @Test fun failedStartupAndCrashReleaseOnlyUnchangedLabEntries() {
        val plan = checkNotNull(WindowsTunSimulation.prepare(lab))
        val initial = mapOf("other/dns" to "existing", "other/route" to "LAN")
        for (step in 0..4) {
            val state = initial.toMutableMap()
            val pending = plan.simulate(state, step)
            assertEquals(step, state.size - initial.size)
            pending.cleanup(state)
            pending.cleanup(state)
            assertEquals(initial, state)
        }
        val state = initial.toMutableMap()
        val pending = plan.simulate(state, 4)
        state["VoltaLab/dns"] = "manual"
        pending.cleanup(state)
        assertEquals(initial + ("VoltaLab/dns" to "manual"), state)
    }

    @Test fun udpAndApplicationChecksMustBothUseThisTunnel() {
        val plan = checkNotNull(WindowsTunSimulation.prepare(lab))
        val state = mutableMapOf<String, String>()
        val pending = plan.simulate(state, 4)
        assertFalse(pending.accepts(state, appExchange = true, udpExchange = false))
        assertFalse(pending.accepts(state, appExchange = false, udpExchange = true))
        assertTrue(pending.accepts(state, appExchange = true, udpExchange = true))
        pending.cleanup(state)
        assertFalse(pending.accepts(state, appExchange = true, udpExchange = true))
    }
}
