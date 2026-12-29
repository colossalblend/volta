package com.ars3nb.volta.core.routing

import com.ars3nb.volta.core.vpn.AdBlockLists
import com.ars3nb.volta.data.model.AdBlockMode
import com.ars3nb.volta.data.model.RouteOutbound
import com.ars3nb.volta.data.model.RoutingRuleDto

/** An exception is a user-owned, exact VPN rule. Its id survives profile export and refresh. */
object RoutePolicy {
    private const val PREFIX = "volta:ad-exception:"

    fun exception(text: String): RoutingRuleDto? {
        val entry = Presets.parseEntry(text) as? Presets.Entry.Domain ?: return null
        if (!entry.value.startsWith("full:") && !entry.value.startsWith("domain:")) return null
        val host = entry.value.substringAfter(':')
        if ('.' !in host) return null
        return RoutingRuleDto(id = PREFIX + host, name = host, domains = listOf("full:$host"))
    }

    fun isException(rule: RoutingRuleDto) = rule.source == "user" && rule.id.startsWith(PREFIX)

    internal fun hasConditions(r: RoutingRuleDto) = r.ports.isNotBlank() || r.sourcePorts.isNotBlank() ||
        r.network.isNotBlank() || r.protocol.isNotEmpty() || r.inboundTags.isNotEmpty() ||
        r.users.isNotEmpty() || r.attributes.isNotBlank()

    data class Plan(val rules: List<RoutingRuleDto>, val exceptions: List<String>)

    fun plan(merged: List<RoutingRuleDto>, mode: AdBlockMode): Plan {
        val (requested, rules) = merged.filter { it.enabled }.partition(::isException)
        if (mode == AdBlockMode.OFF || requested.isEmpty()) return Plan(rules, emptyList())
        val blocks = rules.filter { it.source == "user" && it.outbound == RouteOutbound.BLOCK }
        val exceptions = requested.mapNotNull { r ->
            val host = r.id.removePrefix(PREFIX)
            if (r.outbound != RouteOutbound.PROXY || r.ips.isNotEmpty() || hasConditions(r) ||
                r.domains != listOf("full:$host") || exception(host)?.id != r.id) return@mapNotNull null
            // A conditional or dynamic user block may also match. Never bypass it on a guess.
            if (blocks.any { it.domains.isEmpty() || it.domains.any { d -> matches(d, host) != false } }) null
            else "full:$host"
        }.distinct()
        return Plan(rules, exceptions)
    }

    /** null means the core needs geodata or a regex. Never execute provider expressions in the UI. */
    internal fun matches(pattern: String, host: String): Boolean? {
        val value = pattern.substringAfter(':').lowercase()
        return when (pattern.substringBefore(':', "").lowercase()) {
            "full" -> host == value
            "domain" -> host == value || host.endsWith(".$value")
            "keyword", "" -> value in host
            else -> null
        }
    }

    private fun inRange(range: String, address: ByteArray): Boolean? {
        val network = Presets.address(range.substringBefore('/')) ?: return null
        if (network.size != address.size) return false
        val bits = if ('/' in range) range.substringAfter('/').toIntOrNull() ?: return null else address.size * 8
        if (bits !in 0..address.size * 8) return null
        return (0 until bits).all { bit ->
            val mask = 128 shr (bit % 8)
            (address[bit / 8].toInt() and mask) == (network[bit / 8].toInt() and mask)
        }
    }

    data class Preview(val outbound: RouteOutbound, val source: String, val conflict: Boolean, val partial: Boolean, val name: String)

    /** Local preview of this profile only, without DNS, destination port, or remote geodata. */
    fun preview(text: String, rules: List<RoutingRuleDto>, provider: Boolean, mode: AdBlockMode): Preview? {
        val entry = Presets.parseEntry(text) ?: return null
        val address = if (entry is Presets.Entry.Ip) Presets.address(entry.value) ?: return null else null
        val host = if (address == null) exception(text)?.name ?: return null else ""
        val merged = RoutingEngine.mergeRules(rules, provider, "", "")
        val plan = plan(merged, mode)
        val hits = mutableListOf<Pair<RouteOutbound, String>>()
        var partial = address != null || mode != AdBlockMode.OFF || (provider && merged.none { it.source == "provider" })
        var name = ""
        val requested = mode != AdBlockMode.OFF && merged.any { isException(it) && it.id == PREFIX + host }
        if ("full:$host" in plan.exceptions) hits += RouteOutbound.PROXY to "exception"
        if (AdBlockLists.domainsFor(mode).any { matches(it, host) == true }) hits += RouteOutbound.BLOCK to "ads"
        for (r in plan.rules) {
            if (hasConditions(r) || (r.ips.isNotEmpty() && r.domains.isNotEmpty())) {
                if (hits.isEmpty()) partial = true
                continue
            }
            val values = if (address == null) r.domains else r.ips
            val match = values.any {
                val result = if (address == null) matches(it, host) else inRange(it, address)
                if (result == null && hits.isEmpty()) partial = true
                result == true
            }
            if (match) {
                if (hits.isEmpty()) name = r.name
                hits += r.outbound to r.source
            }
        }
        val (outbound, source) = hits.firstOrNull() ?: (RouteOutbound.PROXY to "default")
        val conflict = hits.any { it.first != outbound } || (requested && source != "exception")
        val veto = requested && source == "ads" && (RouteOutbound.BLOCK to "user") in hits
        return Preview(outbound, if (veto) "user" else source, conflict, partial, name)
    }
}
