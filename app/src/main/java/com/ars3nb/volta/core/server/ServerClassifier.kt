package com.ars3nb.volta.core.server

import com.ars3nb.volta.core.openflux.OpenFluxLink
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.google.gson.JsonParser

/** Assigns a useful default role when a provider does not describe one. */
object ServerClassifier {
    // Provider labels and search synonyms are independent of the UI language.
    internal const val AI_RU = "ии"
    internal const val GAMES_RU = "игры"
    internal const val PURPOSE_PATTERN =
        """(?:(?<![\p{L}\p{N}])(не|без|no|not|non|without)[\s\p{Z}\p{Pd}:(\[]+)?""" +
            """(?:(?<![\p{L}\p{N}])(?:для|for)[\s\p{Z}\p{Pd}]+)?""" +
            """(🤖|🎮|♾|(?<![\p{L}\p{N}.@])(?:ai|$AI_RU|gaming|games?|$GAMES_RU|игр|игровой|игровые)""" +
            """(?![\p{L}\p{N}]|\.[\p{L}\p{N}]))[\uFE0E\uFE0F]?"""

    /**
     * Provider balancers: «Авто», «Автовыбор», «Автобалансер», «Балансер», "Auto",
     * "Load balance", "URL-test", "Fallback". Checked before the LTE markers, so a
     * «Балансер LTE» is still a balancer.
     */
    private const val AUTO = "[aа]u[tт][oо](?:select|balance(?:rs?)?)?|[аa]вт[оo](?:выбор|подбор|баланс(?:ер|ировка)?)?|" +
        "баланс(?:ер[ыа]?|ировка)?|(?:load ?)?balance(?:rs?)?|url ?test|fall ?back|лучший ?сервер|best ?server"
    private const val LTE = "(?:обход(?:а)? )?бел(?:ый|ые|ого|ых)? ?спис(?:ок|ки|ка|ков)|обход(?:а)?|white ?list|" +
        "(?:анти ?)?глушилк[аиу]|анти ?глуш|anti ?glush|bypass|l[tт][eе]|[45]g|мобильн(?:ый|ая|ого|ые)|моб ?ин(?:терн)?ет|mobile|cellular"
    private val separators = Regex("""[^\p{L}\p{N}]+""")
    private val marker = Regex("(?:^| )(?:(без|не(?: для)?|no|non|without|not(?: for)?) )?(?:($AUTO)|$LTE)(?= |$)")

    internal fun localizedGroup(key: String): ServerRole? = when (key) {
        "дом", "домашний", "домашние" -> ServerRole.NORMAL
        "обход", "белыйсписок", "белыесписки", "антиглушилка", "мобильные" -> ServerRole.BYPASS_WHITELIST
        "авто", "автовыбор", "автоподбор", "балансер", "балансеры", "автобалансер" -> ServerRole.AUTO
        else -> null
    }

    private fun words(remark: String): ServerRole {
        val text = remark.lowercase().replace("\uFE0F", "").replace("\uFE0E", "").replace(separators, " ")
        var role = ServerRole.NORMAL
        for (match in marker.findAll(text)) {
            if (match.groups[1] != null) continue
            if (match.groups[2] != null) return ServerRole.AUTO
            role = ServerRole.BYPASS_WHITELIST
        }
        return role
    }

    fun classify(remark: String): ServerRole {
        ServerMarkup.prefixRole(remark)?.let { return it.role }
        return words(remark)
    }

    /** A complete LTE list limits guesses; a partial AUTO list must never hide a balancer. */
    fun roleByName(remark: String, explicit: Set<ServerRole> = emptySet()): ServerRole {
        ServerMarkup.prefixRole(remark)?.let { return it.role }
        val guess = words(remark)
        return if (guess == ServerRole.BYPASS_WHITELIST && guess in explicit) ServerRole.NORMAL else guess
    }

    // A manual edit overwrites role. Keep the provider's exclusion in local metadata,
    // never in a share link, the display name or the core's configuration.
    private const val PROVIDER_AUTO = "\nvolta:provider-auto"

    fun isAutoCandidate(server: ServerEntity): Boolean =
        server.role != ServerRole.AUTO && !server.tags.endsWith(PROVIDER_AUTO) && classify(server.remark) != ServerRole.AUTO

    /**
     * The group of a server nobody marked: the name check, and for OpenFlux what its
     * carriers say. An OpenFlux server whose carriers all ride Russian services
     * (Yandex and Mail.ru documents, Cups, Avito…) and never dial the exit itself is
     * what still works when a mobile network lets only white-listed sites through, so
     * its name saying nothing puts it in LTE. One that dials its exit directly stays
     * Home, like any VPN server. As with names, a group the provider marked explicitly
     * stays as the provider made it.
     */
    fun autoRole(server: ServerEntity, explicit: Set<ServerRole> = emptySet()): ServerRole {
        val byName = roleByName(server.remark, explicit)
        if (byName != ServerRole.NORMAL || server.protocol != ProtocolType.OPENFLUX) return byName
        return if (ridesServicesOnly(server) && ServerRole.BYPASS_WHITELIST !in explicit) {
            ServerRole.BYPASS_WHITELIST
        } else {
            ServerRole.NORMAL
        }
    }

    /** An OpenFlux server with only service carriers ([OpenFluxLink.SERVICE_CARRIERS]). */
    fun ridesServicesOnly(server: ServerEntity): Boolean {
        if (server.protocol != ProtocolType.OPENFLUX) return false
        val carriers = server.network.split('+').map { it.trim() }.filter { it.isNotEmpty() }
        return carriers.isNotEmpty() && carriers.all { it in OpenFluxLink.SERVICE_CARRIERS }
    }

    fun classify(server: ServerEntity): ServerEntity = classify(server, ServerMarkup.TypeMap.EMPTY, -1)

    /**
     * A manual choice wins. Otherwise provider markup first (see [ServerMarkup]):
     * JSON group (already set, [ServerEntity.roleFromProvider]) → `[L]/[H]/[A]` prefix →
     * `server-type` position ([position] is 0-based) → the name check ([autoRole]).
     * The same for every protocol, OpenFlux included.
     */
    fun classify(
        server: ServerEntity,
        types: ServerMarkup.TypeMap,
        position: Int,
        explicit: Set<ServerRole> = types.explicit
    ): ServerEntity {
        val prefixed = ServerMarkup.prefixRole(server.remark)
        val remark = prefixed?.remark ?: server.remark
        val providerRole = when {
            server.roleFromProvider -> server.role
            prefixed != null -> prefixed.role
            else -> types.roles[position + 1]
        }
        // Conflicting markup can set the displayed group, never lift an AUTO exclusion.
        val auto = providerRole == ServerRole.AUTO || prefixed?.role == ServerRole.AUTO ||
            types.roles[position + 1] == ServerRole.AUTO
        return server.copy(
            remark = remark,
            role = if (server.roleManual) server.role else providerRole ?: autoRole(server, explicit),
            roleFromProvider = providerRole != null,
            tags = if (auto && !server.tags.endsWith(PROVIDER_AUTO)) server.tags + PROVIDER_AUTO else server.tags
        )
    }

    /** Every group the provider marked anywhere in this list (for [roleByName]). */
    fun explicitGroups(incoming: List<ServerEntity>, types: ServerMarkup.TypeMap): Set<ServerRole> =
        buildSet {
            incoming.forEachIndexed { index, s ->
                val role = if (s.roleFromProvider && !s.roleManual) s.role
                    else ServerMarkup.prefixRole(s.remark)?.role ?: types.roles[maxOf(index, s.sortOrder) + 1]
                if (role != null) add(role)
            }
        }

    /**
     * Identity of a node across refreshes.
     *
     * Includes the transport: providers routinely publish the same host/port/uuid several
     * times with different networks (ws and grpc, or two paths). Keying on address alone
     * made them collide, and the collision deleted every duplicate but one on each refresh.
     * Only a change of label is cosmetic. A changed dial config must not inherit a
     * verified exit, including caches keyed by the stored id.
     */
    fun stableKey(server: ServerEntity): String {
        if (server.protocol == ProtocolType.OPENFLUX) {
            // Its address is often just the document service (docs.yandex.ru:443), the
            // same for every exit: the link's carriers and context tell exits apart.
            val identity = OpenFluxLink.parse(server.rawLink)?.identity ?: server.rawLink.trim()
            return "${server.protocol.name}|$identity|${server.rawLink.substringBefore('#')}"
        }
        return xrayKey(server)
    }

    private fun xrayKey(server: ServerEntity): String = listOf(
        server.protocol.name,
        server.address.trim().lowercase(),
        server.port,
        server.uuid,
        server.network.trim().lowercase(),
        server.security.trim().lowercase(),
        server.path, server.serviceName, server.host, server.headerType,
        server.flow, server.encryption, server.sni, server.fp, server.pbk, server.sid, server.spx, server.alpn,
        configKey(server.extraJson, false), configKey(server.rawJson, true),
        server.rawLink.takeIf { it.contains("[Interface]", ignoreCase = true) }.orEmpty()
    ).joinToString("") { "${it.toString().length}:$it" }

    private fun configKey(json: String, outbound: Boolean): String {
        if (json.isBlank()) return ""
        return runCatching {
            var obj = JsonParser.parseString(json).asJsonObject
            if (outbound) {
                obj.remove("remarks")
                // Older imports stored just the outbound. Only unwrap an equivalent
                // single-outbound config; routing or other settings change the key.
                if (obj.entrySet().size == 1 && obj.has("outbounds")) {
                    obj.getAsJsonArray("outbounds").singleOrNull()?.let { obj = it.asJsonObject }
                }
                if (!obj.has("outbounds")) obj.remove("tag")
            }
            obj.entrySet().sortedBy { it.key }.joinToString { "${it.key.length}:${it.key}=${it.value}" }
        }.getOrDefault(json)
    }

    /**
     * Applies a fresh provider list over the stored one, carrying user state
     * (selection, favourite, manual role) and measured health across the update.
     */
    fun mergeProviderUpdate(
        previous: List<ServerEntity>,
        incoming: List<ServerEntity>,
        subscriptionId: Long,
        /** `server-type` from the import link, as stored with the subscription. */
        serverTypes: String = ""
    ): List<ServerEntity> {
        val types = ServerMarkup.parseServerTypes(serverTypes)
        val explicit = explicitGroups(incoming, types)
        val rows = incoming.mapIndexed { index, raw ->
            val position = maxOf(index, raw.sortOrder) // Parser may have skipped unsupported rows.
            classify(raw.copy(subscriptionId = subscriptionId, sortOrder = position), types, position, explicit)
        }
        if (previous.isEmpty()) return rows
        // Reserve exact names before assigning renamed duplicates. A stored id is
        // consumed once, otherwise REPLACE would silently collapse two incoming rows.
        val byKey = previous.filter { it.subscriptionId == null || it.subscriptionId == subscriptionId }.groupBy(::stableKey)
        val matched = arrayOfNulls<ServerEntity>(rows.size)
        for ((key, indices) in rows.indices.groupBy { stableKey(rows[it]) }) {
            val old = byKey[key] ?: continue
            if (old.size == 1 && indices.size == 1) {
                matched[indices.first()] = old.first()
                continue
            }
            val named = old.groupBy { it.remark }.mapValues { it.value.iterator() }
            for (i in indices) matched[i] = named[rows[i].remark]?.takeIf { it.hasNext() }?.next()
            val remaining = named.values.asSequence().flatMap { it.asSequence() }.iterator()
            for (i in indices) if (matched[i] == null && remaining.hasNext()) matched[i] = remaining.next()
        }
        return rows.mapIndexed { i, classified ->
            val old = matched[i] ?: return@mapIndexed classified
            val tags = classified.tags.removeSuffix(PROVIDER_AUTO).ifBlank { old.tags.removeSuffix(PROVIDER_AUTO) }
            classified.copy(
                id = old.id,
                isSelected = old.isSelected,
                isFavorite = old.isFavorite,
                role = if (old.roleManual && !classified.roleManual) old.role else classified.role,
                roleManual = old.roleManual || classified.roleManual,
                latencyMs = old.latencyMs,
                ewmaMs = old.ewmaMs,
                failStreak = old.failStreak,
                lastPingAt = old.lastPingAt,
                tags = if (classified.tags.endsWith(PROVIDER_AUTO)) tags + PROVIDER_AUTO else tags
            )
        }
    }
}
