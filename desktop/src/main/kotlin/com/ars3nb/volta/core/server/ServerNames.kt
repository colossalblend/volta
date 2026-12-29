package com.ars3nb.volta.core.server

import com.ars3nb.volta.core.openflux.OpenFluxLink
import com.ars3nb.volta.core.parser.AmneziaConfigs
import com.ars3nb.volta.data.model.ProtocolType
import com.ars3nb.volta.data.model.ServerEntity
import java.util.Locale

/** Display only. The purpose badges describe the provider's label, never a connectivity check. */
data class ServerPresentation(
    val title: String,
    val details: String,
    val ai: Boolean,
    val gaming: Boolean,
    val search: String,
    val number: String? = null
)

object ServerNames {
    private val purpose = Regex(
        """(?:(?<![\p{L}\p{N}])(не|без|no|not|non|without)[\s\p{Z}\p{Pd}:(\[]+)?""" +
            """(?:(?<![\p{L}\p{N}])(?:для|for)[\s\p{Z}\p{Pd}]+)?""" +
            """(🤖|🎮|♾|(?<![\p{L}\p{N}.@])(?:ai|ии|gaming|games?|игры|игр|игровой|игровые)""" +
            """(?![\p{L}\p{N}]|\.[\p{L}\p{N}]))[\uFE0E\uFE0F]?""",
        RegexOption.IGNORE_CASE
    )
    private val emptyTag = Regex("""\(\s*\)|\[\s*\]|【\s*】""")
    private val flag = Regex("[🇦-🇿]{2}[\uFE0E\uFE0F]?")
    private val spaces = Regex("""[\s\p{Z}]+""")
    private val suffix = Regex("""[#№\p{Pd}−] *([0-9]+)$""")
    private val searchSeparators = Regex("""[^\p{L}\p{N}]+""")
    private const val SEPARATORS = " |｜·•—–+/"
    private val protocols = ProtocolType.entries.filter { it != ProtocolType.UNKNOWN }
        .associate { it.label.lowercase() to it.label }
    private val transports = mapOf(
        "tcp" to "TCP", "raw" to "TCP", "udp" to "UDP", "grpc" to "gRPC",
        "xhttp" to "XHTTP", "splithttp" to "XHTTP", "h2" to "XHTTP", "http" to "XHTTP",
        "ws" to "WS", "websocket" to "WS", "httpupgrade" to "HTTPUpgrade",
        "kcp" to "mKCP", "mkcp" to "mKCP", "quic" to "QUIC", "hysteria" to "Hysteria"
    )
    private val securityLabels = mapOf("tls" to "TLS", "reality" to "Reality", "aes-gcm" to "AES-GCM")

    fun display(server: ServerEntity): ServerPresentation = display(server, Locale.getDefault())

    fun display(server: ServerEntity, locale: Locale): ServerPresentation {
        // These import paths may leave the entity's default TCP without any transport information.
        val opaque = server.protocol == ProtocolType.UNKNOWN || server.protocol == ProtocolType.RAW_JSON
        val network = if (opaque && server.network.equals("tcp", true)) "" else server.network
        return display(server.remark, server.protocol, network, server.security, locale)
    }

    fun display(
        remark: String,
        protocol: ProtocolType = ProtocolType.UNKNOWN,
        network: String = "",
        security: String = "",
        locale: Locale = Locale.getDefault()
    ): ServerPresentation {
        var aiTag = false
        var gamingTag = false
        var noAi = false
        var noGaming = false
        val unmarked = purpose.replace(remark) { match ->
            val negative = match.groupValues[1].isNotEmpty()
            when (match.groupValues[2].lowercase()) {
                "🤖", "ai", "ии" -> if (negative) noAi = true else aiTag = true
                "♾" -> Unit
                else -> if (negative) noGaming = true else gamingTag = true
            }
            if (negative) match.value else " "
        }
        val ai = aiTag && !noAi
        val gaming = gamingTag && !noGaming
        val name = spaces.replace(emptyTag.replace(flag.replace(unmarked, " "), " "), " ").trimSeparators()
        val ending = suffix.find(name)
        val body = if (ending == null) name else name.substring(0, ending.range.first).trimEnd()

        // Peel only a known technical tail. Stop at the first unfamiliar word, preserving the rest verbatim.
        var cursor = body.length
        var end = cursor
        var namedProtocol: String? = null
        var namedTransport: String? = null
        var namedSecurity: String? = null
        while (cursor > 0) {
            var start = cursor
            while (start > 0 && body[start - 1] !in SEPARATORS) start--
            val key = body.substring(start, cursor).lowercase()
            when {
                key in protocols -> namedProtocol = protocols[key]
                key in transports -> namedTransport = transports[key]
                key in securityLabels -> namedSecurity = securityLabels[key]
                key.endsWith('…') && key.length >= 5 && protocol.label.startsWith(key.dropLast(1), true) -> Unit
                else -> break
            }
            end = start
            cursor = start
            while (cursor > 0 && body[cursor - 1] in SEPARATORS) cursor--
        }
        // A bare hyphen and digits may be part of a name (Studio-54). Only TCP-2 etc. imply a number.
        val hasTail = end < body.length
        val candidate = if (hasTail) body.substring(0, end).trimSeparators() else name
        val explicit = (if (hasTail) suffix.find(candidate) else ending)?.takeIf { it.value.first() in "#№" }
        val number = (explicit ?: ending?.takeIf { hasTail })?.groupValues?.get(1)
        val base = if (explicit == null) candidate else candidate.substring(0, explicit.range.first).trimSeparators()

        val net = network.trim().lowercase()
        val label = when (protocol) {
            ProtocolType.UNKNOWN -> namedProtocol
            ProtocolType.AMNEZIAWG -> AmneziaConfigs.generationLabel(net)
            else -> protocol.label
        }
        // Several importers store a generation/carrier here, or leave ServerEntity's default "tcp".
        val transport = when (protocol) {
            ProtocolType.AMNEZIAWG -> null
            ProtocolType.HYSTERIA, ProtocolType.HYSTERIA2, ProtocolType.WIREGUARD -> if (net == "udp") "UDP" else null
            ProtocolType.OPENFLUX -> net.split('+').filter { it == "direct" || it in OpenFluxLink.SERVICE_CARRIERS }
                .distinct().joinToString(" + ").takeIf { it.isNotEmpty() }
            else -> if (net.isEmpty()) namedTransport else transports[net]
        }
        val protection = if (security.isBlank()) namedSecurity else securityLabels[security.trim().lowercase()]
        val details = listOfNotNull(label, transport, protection).distinct().joinToString(" · ").ifEmpty { "—" }
        val shortName = base.ifBlank {
            Countries.codeOf(remark)?.let { Locale("", it).getDisplayCountry(locale).ifBlank { it } }
                ?: label ?: transport ?: details
        }
        val title = if (number == null) shortName else "$shortName №$number"
        val search = buildString {
            append(remark).append(' ').append(title).append(' ').append(details)
            val words = searchSeparators.replace(name, " ").trim()
            if (words != name) append(' ').append(words)
            if (number != null) append(" $shortName $number")
            if (ai) append(" ai ии")
            if (gaming) append(" gaming games игры")
        }.lowercase()
        return ServerPresentation(title, details, ai, gaming, search, number)
    }

    private fun String.trimSeparators() = trim(' ', '|', '｜', '·', '•', ':', '—', '–', '-')
}
