package com.ars3nb.volta.desktop.data

import com.ars3nb.volta.core.parser.ConfigParser
import com.ars3nb.volta.core.routing.GeoDatabase
import com.ars3nb.volta.desktop.i18n.I18n
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Downloads a subscription the way the Android app does: the same User-Agent shape and
 * x-* device headers, and the provider's response headers (profile-title,
 * subscription-userinfo, routing, support-url, announce, profile-update-interval,
 * profile-web-page-url, content-disposition) folded into the body as `#key: value` lines,
 * which ConfigParser reads exactly as it reads them from the body itself.
 */
object SubscriptionFetcher {

    data class Fetched(val body: String, val routingHeader: String = "")

    class FetchException(message: String) : Exception(message)

    const val DEFAULT_USER_AGENT = "Volta/1.0 (Windows)"

    fun normalizeUrl(url: String): String {
        var value = url.trim().removePrefix("﻿")
        if (value.startsWith("<") && value.endsWith(">") && value.length > 2) {
            value = value.substring(1, value.lastIndex).trim()
        }
        return value
    }

    /** Pasted content rather than an address: returned as it is. */
    internal fun isInlineContent(url: String): Boolean =
        url.startsWith("data:") ||
            url.contains(Regex("(?i)(vless|vmess|trojan|ss|socks5?|hysteria2|hy2|wireguard)://")) ||
            url.startsWith("{") || url.startsWith("[") || url.contains("\n")

    internal fun proxyFor(disconnected: Boolean, exitPort: Int?): Proxy? = when {
        disconnected && exitPort == null -> Proxy.NO_PROXY
        !disconnected && exitPort != null && exitPort in 1..65535 ->
            Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", exitPort))
        else -> null
    }

    fun fetch(
        url: String,
        userAgent: String,
        appVersion: String,
        hwid: String?,
        exitPort: Int? = null,
        current: () -> Boolean = { true }
    ): Fetched {
        val normalized = normalizeUrl(url)
        if (isInlineContent(normalized)) return Fetched(normalized.removePrefix("data:"))

        val headers = buildMap {
            put("User-Agent", userAgent.trim().ifBlank { DEFAULT_USER_AGENT })
            put("x-device-os", "Windows")
            put("x-ver-os", System.getProperty("os.version").orEmpty())
            put("x-device-model", System.getProperty("os.name").orEmpty().ifBlank { "PC" })
            put("x-app-version", appVersion)
            if (!hwid.isNullOrBlank()) put("x-hwid", hwid)
        }
        return request(normalized, exitPort, current, headers) { fields, bytes ->
            val body = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            if (body.isBlank()) throw FetchException(I18n.s.errEmpty)
            fun header(name: String): String = fields[name].orEmpty()

            val title = header("profile-title").ifBlank { titleFromContentDisposition(header("content-disposition")) }
            val userInfo = header("subscription-userinfo")
            val routing = header("routing")
            val extra = buildString {
                if (title.isNotBlank()) appendLine("#profile-title: $title")
                if (userInfo.isNotBlank()) appendLine("#subscription-userinfo: $userInfo")
                if (routing.isNotBlank()) appendLine("#routing-link: $routing")
                header("support-url").takeIf { it.isNotBlank() }?.let { appendLine("#support-url: $it") }
                header("announce").takeIf { it.isNotBlank() }?.let { appendLine("#announce: $it") }
                header("profile-update-interval").takeIf { it.isNotBlank() }
                    ?.let { appendLine("#profile-update-interval: $it") }
                header("profile-web-page-url").takeIf { it.isNotBlank() }
                    ?.let { appendLine("#profile-web-page-url: $it") }
            }
            Fetched(body = extra + body, routingHeader = routing)
        }
    }

    internal fun downloadGeo(url: String, target: File, exitPort: Int?, current: () -> Boolean) {
        request(url, exitPort, current, mapOf("User-Agent" to DEFAULT_USER_AGENT)) { _, bytes ->
            GeoDatabase.copy(bytes.inputStream(), bytes.size.toLong(), target)
        }
    }

    // A new socket for every hop: a cached direct connection must never be reused by
    // an exit request. SOCKS resolves the panel name remotely, before TLS verification.
    private fun <T> request(url: String, exitPort: Int?, current: () -> Boolean, headers: Map<String, String>,
                            consume: (Map<String, String>, ByteArray) -> T): T {
        fun guard() { if (!current()) throw CancellationException("Subscription route changed") }
        guard()
        val proxy = proxyFor(exitPort == null, exitPort) ?: throw FetchException(I18n.s.errLoad)
        try {
            var uri = URI(url)
            repeat(6) {
                guard()
                val host = uri.host ?: throw FetchException(I18n.s.errNotRecognized)
                val tls = uri.scheme.equals("https", true)
                if (!tls && !(headers.containsKey("x-device-os") && exitPort == null && uri.scheme == "http" && host == "127.0.0.1"))
                    throw FetchException(I18n.s.errHttps)
                val port = if (uri.port != -1) uri.port else if (tls) 443 else 80
                Socket(proxy).use { raw ->
                    val target = if (exitPort == null) InetSocketAddress(host, port)
                        else InetSocketAddress.createUnresolved(host, port)
                    guard()
                    raw.soTimeout = 30_000
                    raw.connect(target, 15_000)
                    guard()
                    val socket = if (!tls) raw else {
                        val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                            .createSocket(raw, host, port, true) as SSLSocket
                        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                        ssl.startHandshake()
                        ssl
                    }
                    socket.use {
                        val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { q -> "?$q" } ?: "")
                        val request = buildString {
                            append("GET $path HTTP/1.1\r\nHost: $host${if (uri.port == -1) "" else ":$port"}\r\n")
                            for ((key, value) in headers) {
                                require('\r' !in value && '\n' !in value)
                                append("$key: $value\r\n")
                            }
                            append("Accept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n")
                        }.toByteArray(Charsets.UTF_8)
                        guard()
                        socket.getOutputStream().write(request)
                        val input = socket.getInputStream().buffered()
                        val code = input.line().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException()
                        val fields = mutableMapOf<String, String>()
                        var budget = 65536
                        while (true) {
                            val line = input.line()
                            if (line.isEmpty()) break
                            budget -= line.length
                            require(budget >= 0 && ':' in line)
                            fields[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        guard()
                        if (code in setOf(301, 302, 303, 307, 308)) {
                            val next = uri.resolve(fields.getValue("location"))
                            require(next.scheme == uri.scheme && next.rawAuthority == uri.rawAuthority)
                            uri = next
                            return@repeat
                        }
                        if (code != 200) throw FetchException(I18n.s.errHttp(code))
                        val bytes = input.body(fields)
                        guard()
                        val result = consume(fields, bytes)
                        guard()
                        return result
                    }
                }
            }
            throw FetchException(I18n.s.errLoad)
        } catch (e: CancellationException) { throw e }
        catch (e: FetchException) { throw e }
        catch (e: Exception) {
            guard()
            throw FetchException(when (e) {
                is UnknownHostException -> I18n.s.errNoNet
                is SocketTimeoutException -> I18n.s.errTimeout
                is SSLException -> I18n.s.errTls
                else -> I18n.s.errLoad
            })
        }
    }

    private fun InputStream.line(): String = buildString {
        while (length < 16384) {
            val c = read()
            if (c < 0) throw IOException()
            if (c == 10) return@buildString
            if (c != 13) append(c.toChar())
        }
        throw IOException()
    }

    private fun InputStream.body(fields: Map<String, String>): ByteArray {
        val limit = 64 * 1024 * 1024
        if (fields["transfer-encoding"].equals("chunked", true)) {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val size = line().substringBefore(';').trim().toInt(16)
                if (size == 0) return out.toByteArray()
                require(size in 1..(limit - out.size()))
                val chunk = readNBytes(size)
                require(chunk.size == size && line().isEmpty())
                out.write(chunk)
            }
        }
        val size = fields["content-length"]?.toInt()
        require(size == null || size in 0..limit)
        return readNBytes(size ?: (limit + 1)).also { require(it.size <= limit && (size == null || size == it.size)) }
    }

    fun titleFromContentDisposition(cd: String): String {
        if (cd.isBlank()) return ""
        val m = Regex("""filename\*?=(?:UTF-8''|")?([^";]+)""", RegexOption.IGNORE_CASE).find(cd) ?: return ""
        return ConfigParser.decodeProfileTitle(m.groupValues[1].trim().trim('"'))
    }

    /** An error text with every trace of a hidden subscription's address taken out. */
    fun conceal(message: String?, url: String): String {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        var text = message?.trim().orEmpty()
        listOf(url, host).filter { it.isNotBlank() }.forEach { text = text.replace(it, "…", ignoreCase = true) }
        text = text.replace(Regex("https?://\\S+"), "…")
        return text.ifBlank { I18n.s.errRefresh }
    }
}
