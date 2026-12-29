package com.ars3nb.volta.desktop.platform

/** Test-only XTLS/Xray-core v26.12.22 infra/conf/tun.go and proxy/tun/tun_windows.go.
 * No launcher, configuration export, native calls or client integration. DNS addresses
 * are documentation prefixes; the simulated exchanges below are supplied by the test.
 */
internal object WindowsTunSimulation {
    data class Lab(
        val version: String, val optedIn: Boolean, val elevationApproved: Boolean,
        val trustedWintun: Boolean, val isolated: Boolean, val otherVpn: Boolean,
        val forwarding: Boolean, val weakHostSend: Boolean, val lanConflict: Boolean,
        val adapterTaken: Boolean
    )

    fun prepare(lab: Lab): Inbound? = with(lab) {
        if (version == "v26.12.22" && optedIn && elevationApproved && trustedWintun && isolated &&
            !otherVpn && !forwarding && !weakHostSend && !lanConflict && !adapterTaken) Inbound() else null
    }

    class Settings {
        val name = "VoltaLab"
        val mtu = 1400
        val gateway = listOf("192.0.2.1/24", "2001:db8::1/64")
        val dns = listOf("192.0.2.53", "2001:db8::53")
        val autoSystemRoutingTable = listOf("0.0.0.0/0", "::/0")
        val autoOutboundsInterface = "auto"
        val autoSystemWfpBlockLeak = listOf("dns", "misconfigtun")
    }

    class Inbound {
        val protocol = "tun"
        val settings = Settings()

        fun simulate(state: MutableMap<String, String>, completedSteps: Int): Pending = with(settings) {
            val steps = listOf(
                "$name/adapter" to gateway.joinToString(), "$name/v4" to autoSystemRoutingTable[0],
                "$name/v6" to autoSystemRoutingTable[1], "$name/dns" to dns.joinToString()
            )
            require(completedSteps in 0..steps.size && steps.none { it.first in state })
            val changes = steps.take(completedSteps)
            state.putAll(changes)
            Pending(changes, completedSteps == steps.size)
        }
    }

    class Pending(private val changes: List<Pair<String, String>>, private var complete: Boolean) {
        fun accepts(state: Map<String, String>, appExchange: Boolean, udpExchange: Boolean) =
            complete && appExchange && udpExchange && changes.all { (key, value) -> state[key] == value }

        private var closed = false
        fun cleanup(state: MutableMap<String, String>) {
            if (closed) return
            closed = true
            complete = false
            for ((key, value) in changes.asReversed()) if (state[key] == value) state.remove(key)
        }
    }
}
