package com.ars3nb.volta.desktop.platform

import com.ars3nb.volta.desktop.data.tunProcessName
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.Strictness
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException

/** One session per Tunnel. Only the owning Xray process creates the adapter, routes,
 * DNS and dynamic WFP filters. Never adopt, reset or delete an existing interface.
 * Caller must serialize prepare/start/exit/verifyStopped, including failed starts. */
object WindowsTun {
    private const val TAG = "volta-tun"
    private const val RESOLVER = "volta-tun-resolver"
    internal const val V4 = "198.18.92.1"
    internal const val V6 = "fd76:6f6c:7461:92::1"
    internal const val DNS4 = "1.1.1.1"
    internal const val DNS6 = "2606:4700:4700::1111"
    internal fun name(id: UUID) = "Volta-${id.toString().take(8)}"
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()
    private var session: UUID? = null

    @Synchronized
    fun prepare(resources: File, configJson: String, bypassProcesses: List<String>): String {
        check(session == null) { "TUN cleanup pending" }
        val id = UUID.randomUUID()
        val result = try {
            configure(configJson, bypassProcesses, id)
        } catch (_: RuntimeException) {
            // Tunnel reports the exception message; never echo provider JSON or application names.
            throw IllegalArgumentException("Unsupported TUN configuration")
        }
        check(WindowsTunHost.inspect(id, "preflight")) { "TUN preflight failed" }
        WindowsTunHost.checkBundle(resources)
        session = id
        return result
    }

    @Synchronized
    fun verifyReady(): Boolean = session?.let { inspect(it, "ready") } ?: false

    @Synchronized
    fun verifyStopped(): Boolean {
        val id = session ?: return true
        if (!inspect(id, "stopped")) return false
        session = null
        return true
    }

    private fun inspect(id: UUID, phase: String): Boolean = try {
        WindowsTunHost.inspect(id, phase)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private fun process(raw: String): String {
        val path = raw.replace('\\', '/')
        require(path.length in 5..1024 && path.endsWith(".exe", true) && path == path.trim())
        val absolute = '/' in path
        if (absolute) require(path.matches(Regex("[A-Za-z]:/.+")))
        val parts = (if (absolute) path.drop(3) else path).split('/')
        require(parts.all { s -> s.isNotBlank() && !s.endsWith('.') && s == s.trim() &&
            s.none { it.isISOControl() || it in "<>:\"|?*" } })
        require(tunProcessName(parts.last()) != null)
        return path
    }

    /** Input is ConfigBuilder's Windows configuration, never an arbitrary imported root. */
    internal fun configure(configJson: String, bypassProcesses: List<String>, id: UUID): String {
        val root = requireNotNull(gson.fromJson(configJson, JsonObject::class.java))
        val inputs = requireNotNull(root.getAsJsonArray("inbounds"))
        require(inputs.all { item ->
            val input = item.asJsonObject
            input["listen"]?.asString == "127.0.0.1" && input["protocol"]?.asString in setOf("http", "socks", "mixed") &&
                input["tag"]?.asString !in setOf(TAG, RESOLVER)
        })
        val outputs = root.getAsJsonArray("outbounds").map { it.asJsonObject }
        val byTag = outputs.associateBy { it["tag"].asString }
        require(outputs.size == byTag.size && byTag["direct"]?.get("protocol")?.asString == "freedom" &&
            byTag["block"]?.get("protocol")?.asString == "blackhole")
        val routing = root.getAsJsonObject("routing")
        val original = routing.getAsJsonArray("rules")
        val fallback = original.last().asJsonObject
        val pool = fallback["balancerTag"]?.asString == "proxy-balancer"
        val target = if (pool) "balancerTag" else "outboundTag"
        val tag = if (pool) "proxy-balancer" else "proxy"
        require(fallback[target]?.asString == tag && fallback.keySet().all { it in setOf("type", "network", target) })
        require(fallback.getAsJsonArray("network").map { it.asString }.toSet() == setOf("tcp", "udp"))
        val proxies = byTag.filterKeys { if (pool) it.startsWith("proxy-") else it == "proxy" }
        // A separate local helper's own connections are not bound by Xray's dialer.
        require(proxies.isNotEmpty() && byTag.filterKeys { it !in setOf("direct", "block", "dns-out") }.values.all {
            it["protocol"].asString.lowercase() !in setOf("freedom", "direct", "blackhole", "dns", "loopback", "socks", "http")
        })
        if (pool) {
            val balancer = routing.getAsJsonArray("balancers").single().asJsonObject
            require(balancer["tag"].asString == tag && balancer["fallbackTag"].asString in proxies &&
                balancer.getAsJsonArray("selector").single().asString == "proxy-")
        }
        require(bypassProcesses.size <= 256)
        val exceptions = bypassProcesses.map(::process).distinct()
        fun array(vararg values: String) = JsonArray().apply { values.forEach { add(it) } }
        val settings = JsonObject().apply {
            addProperty("name", name(id)); addProperty("guid", id.toString()); addProperty("mtu", 1400)
            add("gateway", array("$V4/30", "$V6/126"))
            add("dns", array(DNS4, DNS6))
            add("autoSystemRoutingTable", array("0.0.0.0/0", "::/0"))
            addProperty("autoOutboundsInterface", "auto")
            add("autoSystemWfpBlockLeak", array("allexceptlan", "misconfigtun"))
        }
        inputs.add(JsonObject().apply {
            addProperty("tag", TAG); addProperty("protocol", "tun"); add("settings", settings)
            add("sniffing", JsonObject().apply {
                addProperty("enabled", true); addProperty("routeOnly", true)
                add("destOverride", array("http", "tls", "quic"))
            })
        })
        val rules = JsonArray()
        fun rule(inbound: String = TAG, outbound: String? = null, fields: JsonObject.() -> Unit = {}) {
            rules.add(JsonObject().apply {
                addProperty("type", "field"); add("inboundTag", array(inbound))
                if (outbound == null) addProperty(target, tag) else addProperty("outboundTag", outbound)
                fields()
            })
        }
        rule(outbound = "block") { add("process", array("self/")) }
        val dnsOut = byTag["dns-out"]
        if (dnsOut != null) {
            require(dnsOut["protocol"].asString == "dns")
            val dns = root.getAsJsonObject("dns")
            val servers = JsonArray()
            for (entry in dns.getAsJsonArray("servers")) {
                val address = if (entry.isJsonObject) entry.asJsonObject["address"].asString else entry.asString
                if (address == "localhost") continue
                require(address.startsWith("https://") || address.startsWith("tls://") ||
                    address.matches(Regex("[0-9a-fA-F.:]+")))
                if (entry.isJsonObject) entry.asJsonObject.addProperty("tag", RESOLVER)
                servers.add(entry)
            }
            require(servers.size() > 0)
            dns.add("servers", servers); dns.addProperty("tag", RESOLVER)
            // Legacy skip sends non-address questions directly out of the DNS outbound.
            dnsOut.add("settings", JsonObject().apply { addProperty("nonIPQuery", "reject") })
            rule(RESOLVER)
        }
        rule(outbound = if (dnsOut == null) null else "dns-out") { addProperty("port", "53") }
        rule { addProperty("port", "853") }
        if (exceptions.isNotEmpty()) rule(outbound = "direct") { add("process", array(*exceptions.toTypedArray())) }
        // Keep ConfigBuilder's LAN policy, content filters, profile and TCP+UDP proxy fallback.
        rules.addAll(original)
        routing.add("rules", rules)
        return gson.toJson(root)
    }
}
