package com.ars3nb.volta.core.gemini

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * A page fetched through a local SOCKS5 port, the way Android's OkHttp does it for the
 * Gemini check: the host name goes to the proxy unresolved, so the exit resolves it and
 * Google sees the exit's DNS and address. The explicitly approved comparison has its
 * own entry point. Neither route visits account pages or accepts cookies.
 *
 * Java's own HttpURLConnection resolves the name on this computer before it asks the
 * proxy, and java.net.http has no SOCKS at all: hence this small client. HTTP/1.1 with
 * `Connection: close`, identity encoding, chunked bodies; TLS with the host name checked.
 */
internal object SocksHttp {

    data class Response(val code: Int, val finalUrl: String, val body: String)

    private const val MAX_HEADER_BYTES = 64 * 1024

    /**
     * GET [url] through the SOCKS proxy on 127.0.0.1:[socksPort]. Throws [SocketTimeoutException]
     * when [timeoutMs] runs out, any other [IOException] when the request fails.
     * [onSocket] gets each socket opened, so a cancelled check can close it at once.
     */
    fun get(
        url: String,
        socksPort: Int,
        headers: Map<String, String>,
        timeoutMs: Long,
        bodyLimit: Int,
        onSocket: AtomicReference<Socket?>? = null,
        guard: () -> Unit = {}
    ): Response = read(url, Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)),
        headers, timeoutMs, bodyLimit, onSocket, guard)

    fun compare(headers: Map<String, String>, onSocket: AtomicReference<Socket?>, guard: () -> Unit): Response =
        read(GeminiMarkers.URL, Proxy.NO_PROXY, headers, GeminiMarkers.TIMEOUT_MS,
            GeminiMarkers.BODY_LIMIT_BYTES, onSocket, guard)

    private fun read(
        url: String, proxy: Proxy, headers: Map<String, String>, timeoutMs: Long,
        bodyLimit: Int, onSocket: AtomicReference<Socket?>?, guard: () -> Unit
    ): Response {
        val deadline = System.nanoTime() / 1_000_000L + timeoutMs
        var current = URI(url)
        repeat(GeminiMarkers.MAX_REDIRECTS + 1) {
            guard()
            val hop = once(current, proxy, headers, deadline, bodyLimit, onSocket, guard)
            val location = hop.location
            if (hop.code in REDIRECTS && location != null) {
                val next = current.resolve(location.trim().replace(" ", "%20"))
                if (next.scheme != current.scheme || next.rawAuthority != current.rawAuthority ||
                    next.rawPath !in setOf("/", "/app", "/app/")) return Response(hop.code, next.toString(), "")
                current = next
                return@repeat
            }
            return Response(hop.code, current.toString(), hop.body)
        }
        throw IOException("too many redirects")
    }

    private val REDIRECTS = setOf(301, 302, 303, 307, 308)

    private class Hop(val code: Int, val location: String?, val body: String)

    private fun once(
        uri: URI,
        proxy: Proxy,
        headers: Map<String, String>,
        deadline: Long,
        bodyLimit: Int,
        onSocket: AtomicReference<Socket?>?,
        guard: () -> Unit
    ): Hop {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: throw IOException("no scheme")
        if (scheme != "https" && scheme != "http") throw IOException("unsupported scheme $scheme")
        val host = uri.host ?: throw IOException("no host")
        val tls = scheme == "https"
        val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
        val raw = Socket(proxy)
        onSocket?.set(raw)
        try {
            raw.soTimeout = remaining(deadline)
            guard()
            val target = if (proxy == Proxy.NO_PROXY) InetSocketAddress(host, port)
                else InetSocketAddress.createUnresolved(host, port)
            guard()
            raw.connect(target, remaining(deadline))
            guard()
            val socket: Socket = if (tls) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, host, port, true) as SSLSocket
                ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                ssl.soTimeout = remaining(deadline)
                guard()
                ssl.startHandshake()
                ssl
            } else {
                raw
            }
            socket.use { s ->
                val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
                    (uri.rawQuery?.let { "?$it" } ?: "")
                val request = StringBuilder()
                    .append("GET ").append(path).append(" HTTP/1.1\r\n")
                    .append("Host: ").append(if (uri.port > 0) "$host:${uri.port}" else host).append("\r\n")
                headers.forEach { (k, v) -> request.append(k).append(": ").append(v).append("\r\n") }
                request.append("Accept-Encoding: identity\r\n")
                request.append("Connection: close\r\n")
                request.append("\r\n")
                s.getOutputStream().apply {
                    guard()
                    write(request.toString().toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
                val input = s.getInputStream().buffered()
                val head = readHead(input, deadline, s)
                val lines = head.split("\r\n")
                val status = lines.firstOrNull().orEmpty().split(' ')
                val code = status.getOrNull(1)?.toIntOrNull() ?: throw IOException("bad status line")
                val fields = lines.drop(1).mapNotNull { line ->
                    val i = line.indexOf(':')
                    if (i <= 0) null else line.substring(0, i).trim().lowercase(Locale.ROOT) to line.substring(i + 1).trim()
                }
                val location = fields.firstOrNull { it.first == "location" }?.second
                if (code in REDIRECTS && location != null) return Hop(code, location, "")
                val type = fields.firstOrNull { it.first == "content-type" }?.second.orEmpty()
                val chunked = fields.any { it.first == "transfer-encoding" && it.second.lowercase(Locale.ROOT).contains("chunked") }
                val length = fields.firstOrNull { it.first == "content-length" }?.second?.toLongOrNull()
                val bytes = when {
                    chunked -> readChunked(input, bodyLimit, deadline, s)
                    length != null -> readUpTo(input, minOf(length, bodyLimit.toLong()).toInt(), deadline, s)
                    else -> readUpTo(input, bodyLimit, deadline, s)
                }
                return Hop(code, null, String(bytes, charsetOf(type)))
            }
        } finally {
            onSocket?.compareAndSet(raw, null)
            runCatching { raw.close() }
        }
    }

    private fun remaining(deadline: Long): Int {
        val left = deadline - System.nanoTime() / 1_000_000L
        if (left <= 0) throw SocketTimeoutException("deadline")
        return left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun readHead(input: InputStream, deadline: Long, socket: Socket): String {
        val out = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (matched < 4) {
            socket.soTimeout = remaining(deadline)
            val b = input.read()
            if (b < 0) throw IOException("connection closed in the headers")
            out.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
            if (out.size() > MAX_HEADER_BYTES) throw IOException("headers too long")
        }
        return out.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r\n\r\n")
    }

    private fun readUpTo(input: InputStream, limit: Int, deadline: Long, socket: Socket): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        while (out.size() < limit) {
            socket.soTimeout = remaining(deadline)
            val n = input.read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun readLine(input: InputStream, deadline: Long, socket: Socket): String {
        val out = StringBuilder()
        while (true) {
            socket.soTimeout = remaining(deadline)
            val b = input.read()
            if (b < 0) break
            if (b == '\n'.code) break
            if (b != '\r'.code) out.append(b.toChar())
            if (out.length > 1024) throw IOException("chunk line too long")
        }
        return out.toString()
    }

    private fun readChunked(input: InputStream, limit: Int, deadline: Long, socket: Socket): ByteArray {
        val out = ByteArrayOutputStream()
        while (out.size() < limit) {
            val size = readLine(input, deadline, socket).substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size <= 0) break
            val take = minOf(size, limit - out.size())
            out.write(readUpTo(input, take, deadline, socket))
            if (take < size) break
            readLine(input, deadline, socket) // the CRLF after the chunk
        }
        return out.toByteArray()
    }

    private fun charsetOf(contentType: String): Charset {
        val name = contentType.split(';').map { it.trim() }
            .firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substringAfter('=')?.trim('"', ' ')
        return name?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
    }

    /** True when [e] means the time ran out rather than the request failing. */
    fun isTimeout(e: Throwable): Boolean = e is SocketTimeoutException || e is InterruptedIOException
}
