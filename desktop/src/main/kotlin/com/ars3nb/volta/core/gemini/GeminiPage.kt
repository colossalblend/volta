package com.ars3nb.volta.core.gemini

import java.net.URI
import java.util.Locale

enum class GeminiPath { TUNNEL, OWN_CORE, DIRECT }

/** What a Gemini check found out about one server. */
enum class GeminiStatus {
    /** gemini.google.com, opened through the server, says Gemini is on there. */
    AVAILABLE,

    /** Gemini answered through the server and is not offered in its country. */
    UNSUPPORTED_REGION,

    /** No verdict: the request failed, Google blocked it, or the page was not recognised. */
    BLOCKED_OR_ERROR
}

/** Why the verdict is what it is: what the screen may add in small print. */
enum class GeminiReason {
    FLAG_ON,
    FLAG_OFF,
    NOT_AVAILABLE_TEXT,
    UNSUPPORTED_REGION_LIST,

    /** No switch, but Google placed the request in a country where Gemini is offered. */
    SUPPORTED_REGION,

    /** The switch was off but the page named no country: not enough to say "doesn't work". */
    UNSURE,
    LEGAL_BLOCK,
    SIGN_IN,
    STALE,
    CONSENT,
    CAPTCHA,
    FORBIDDEN,
    HTTP_ERROR,
    UNRECOGNIZED,
    NETWORK,
    TIMEOUT,

    /** The server runs in a helper of its own: only while connected to it. */
    NEEDS_CONNECTION,

    /** This build cannot open a connection through the server at all. */
    CANNOT_DIAL
}

/**
 * One check's outcome. [region] is the alpha-3 code Google placed the request in, when
 * the page named one; [checkedAt] when it was made, for the cache.
 */
data class GeminiResult(
    val status: GeminiStatus,
    val reason: GeminiReason,
    val region: String? = null,
    val httpCode: Int = 0,
    val checkedAt: Long = 0,
    val path: GeminiPath? = null,
    /** Process-local monotonic timestamp; disk history never restores this. */
    val measuredAtMs: Long? = null
) {
    /** [region] as an alpha-2 code ("US"), for a flag and a name; null when unknown. */
    val regionAlpha2: String? get() = region?.let(GeminiPage::alpha2)

    fun isFresh(now: Long, maxAgeMs: Long): Boolean =
        measuredAtMs?.let { now >= it && now - it in 0 until maxAgeMs } == true

    internal fun stale() = copy(status = GeminiStatus.BLOCKED_OR_ERROR, reason = GeminiReason.STALE,
        region = null, measuredAtMs = null)
}

/**
 * Reads gemini.google.com's answer. Pure: the code and the text in, the verdict out, so
 * the rules can be tested on saved pages. The markers are in [GeminiMarkers].
 *
 * A region code is informational. A positive verdict concerns only the anonymous web page.
 */
object GeminiPage {

    fun evaluate(httpCode: Int, finalUrl: String, body: String): GeminiResult {
        val url = runCatching { URI(finalUrl) }.getOrNull()
        val host = url?.host?.lowercase(Locale.ROOT)
        val lower = body.lowercase(Locale.ROOT)
        val region = GeminiMarkers.REGION.find(body)?.groupValues?.get(1)

        fun result(status: GeminiStatus, reason: GeminiReason) =
            GeminiResult(status, reason, region, httpCode)

        fun unknown(reason: GeminiReason) = result(GeminiStatus.BLOCKED_OR_ERROR, reason)
        if (url == null || !url.scheme.equals("https", true) || url.rawUserInfo != null ||
            (url.port != -1 && url.port != 443)) return unknown(GeminiReason.UNRECOGNIZED)
        if (host == GeminiMarkers.SIGN_IN_HOST) return unknown(GeminiReason.SIGN_IN)
        if (host == GeminiMarkers.CONSENT_HOST) return unknown(GeminiReason.CONSENT)
        if ((host == "www.google.com" || host == GeminiMarkers.HOST) &&
            url.path.orEmpty().startsWith(GeminiMarkers.CAPTCHA_PATH)) return unknown(GeminiReason.CAPTCHA)
        if (host != GeminiMarkers.HOST) return unknown(GeminiReason.UNRECOGNIZED)
        if (GeminiMarkers.CAPTCHA_TEXT.any { it in lower } || "class=\"g-recaptcha\"" in lower)
            return unknown(GeminiReason.CAPTCHA)
        if (GeminiMarkers.CONSENT_TEXT.any { it in lower }) return unknown(GeminiReason.CONSENT)
        if (httpCode == 401 || "sign in - google accounts" in lower || "id=\"identifierid\"" in lower)
            return unknown(GeminiReason.SIGN_IN)
        if (httpCode == 451) return result(GeminiStatus.UNSUPPORTED_REGION, GeminiReason.LEGAL_BLOCK)
        if (httpCode == 200 || httpCode == 403) {
            val visible = scripts.replace(lower, " ").replace("&#39;", "'").replace('’', '\'')
            if (GeminiMarkers.NOT_AVAILABLE_TEXT.any { it in visible })
                return result(GeminiStatus.UNSUPPORTED_REGION, GeminiReason.NOT_AVAILABLE_TEXT)
        }
        if (httpCode == 403) return unknown(GeminiReason.FORBIDDEN)
        if (httpCode != 200) return unknown(GeminiReason.HTTP_ERROR)
        if ("<html" !in lower || !GeminiMarkers.GEMINI_PAGE_TEXT.all { it in body })
            return unknown(GeminiReason.UNRECOGNIZED)
        return when {
            GeminiMarkers.FLAG_OFF.containsMatchIn(body) -> unknown(GeminiReason.UNSURE)
            GeminiMarkers.FLAG_ON.containsMatchIn(body) || GeminiMarkers.FALLBACK_ON.containsMatchIn(body) ->
                result(GeminiStatus.AVAILABLE, GeminiReason.FLAG_ON)
            else -> result(GeminiStatus.BLOCKED_OR_ERROR, GeminiReason.UNRECOGNIZED)
        }
    }

    /** The request itself failed: nothing came back to read. */
    fun failed(timeout: Boolean): GeminiResult = GeminiResult(
        GeminiStatus.BLOCKED_OR_ERROR,
        if (timeout) GeminiReason.TIMEOUT else GeminiReason.NETWORK
    )

    private val scripts = Regex("""<script\b[^>]*>.*?(?:</script>|$)""", RegexOption.DOT_MATCHES_ALL)

    private val alpha3To2: Map<String, String> by lazy {
        Locale.getISOCountries().mapNotNull { code ->
            runCatching { Locale.Builder().setRegion(code).build().isO3Country }.getOrNull()
                ?.takeIf { it.length == 3 }
                ?.let { it.uppercase(Locale.ROOT) to code }
        }.toMap()
    }

    /** "USA" → "US"; null for a code no country has. */
    fun alpha2(alpha3: String): String? = alpha3To2[alpha3.uppercase(Locale.ROOT)]
}
