package com.vplyr.extractor

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Pure (Android-free) model + codec for a persisted Cloudflare/login session.
 *
 * A session is everything needed to resume a solved challenge after process
 * death: the cookies the WebView held at solve time (cf_clearance included),
 * the host they belong to, the User-Agent they were issued to (cf_clearance
 * is bound to UA + IP + fingerprint), and when they were saved / expire.
 *
 * Kept free of android.* imports so the serialization, expiry and
 * host-matching rules are unit-testable on the JVM in CI.
 */
data class CfCookie(
    val name: String,
    val value: String,
    /** Cookie Domain attribute, normalised (lowercase, no leading dot). Null = host-only. */
    val domain: String? = null,
    val path: String = "/",
    /** Epoch ms; null = expiry unknown (e.g. read back from WebView getCookie). */
    val expiresAtMs: Long? = null,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
) {
    fun isExpired(nowMs: Long): Boolean = expiresAtMs != null && expiresAtMs <= nowMs

    /** RFC 6265 domain-match: host-only cookies match exactly; Domain cookies match subdomains. */
    fun matchesHost(host: String): Boolean {
        val h = CfSessionHosts.normalize(host) ?: return false
        val d = domain ?: return true // host-only: caller already scoped by session host
        return h == d || h.endsWith(".$d")
    }
}

data class CfSession(
    /** Normalised host the session was solved on (lowercase, www. stripped). */
    val host: String,
    val cookies: List<CfCookie>,
    val userAgent: String,
    val savedAtMs: Long,
    /** Hard cap for cookies whose real expiry is unknown. */
    val unknownExpiryCapMs: Long = DEFAULT_UNKNOWN_EXPIRY_CAP_MS,
) {
    fun clearance(): CfCookie? = cookies.firstOrNull { it.name == "cf_clearance" }

    /** Cookies still usable at [nowMs] (known-expired ones dropped). */
    fun liveCookies(nowMs: Long): List<CfCookie> = cookies.filter { !it.isExpired(nowMs) }

    /**
     * A session is reusable until it *truly* ends: its cf_clearance (or every
     * cookie) has a known expiry in the past, or the unknown-expiry cap is
     * exceeded. A fresh challenge from the site is the other invalidation
     * signal and is handled by the caller (see Fetcher), because only the
     * site knows when it revoked the clearance early (IP change, etc.).
     */
    fun isValidAt(nowMs: Long): Boolean {
        if (cookies.isEmpty()) return false
        if (nowMs - savedAtMs > unknownExpiryCapMs && clearance()?.expiresAtMs == null) return false
        val live = liveCookies(nowMs)
        if (live.isEmpty()) return false
        val c = clearance()
        if (c != null && c.isExpired(nowMs)) return false
        return true
    }

    /** "a=b; c=d" header for [host], or null when nothing applies. */
    fun cookieHeaderFor(host: String, nowMs: Long): String? {
        val parts = liveCookies(nowMs)
            .filter { it.matchesHost(host) }
            .map { "${it.name}=${it.value}" }
        return if (parts.isEmpty()) null else parts.joinToString("; ")
    }

    /** Merge freshly observed cookies over this session (same name+domain+path wins). */
    fun mergedWith(fresh: List<CfCookie>, nowMs: Long, userAgent: String = this.userAgent): CfSession {
        val byKey = LinkedHashMap<String, CfCookie>()
        for (c in cookies) byKey[c.key()] = c
        for (c in fresh) {
            if (c.isExpired(nowMs) || c.value.isEmpty()) byKey.remove(c.key()) else byKey[c.key()] = c
        }
        return copy(cookies = byKey.values.toList(), userAgent = userAgent, savedAtMs = nowMs)
    }

    companion object {
        /**
         * Cap for sessions whose cookie expiries are unknown (the WebView
         * getCookie() API strips attributes). 24h is deliberately generous:
         * the real end is detected by a fresh challenge invalidating the
         * session, not by this cap — the cap only stops resurrecting
         * long-dead clearances forever.
         */
        const val DEFAULT_UNKNOWN_EXPIRY_CAP_MS: Long = 24 * 60 * 60 * 1000L
    }
}

private fun CfCookie.key(): String = "${name.lowercase()}|${domain.orEmpty()}|$path"

/** Host normalisation + candidate keys for host variants / redirects. */
object CfSessionHosts {
    fun normalize(host: String?): String? {
        val h = host?.trim()?.lowercase()?.trimEnd('.')?.removePrefix(".") ?: return null
        if (h.isEmpty() || h.contains(' ') || h.contains('/')) return null
        return h.removePrefix("www.")
    }

    fun hostOf(url: String): String? = try {
        normalize(URL(url).host)
    } catch (e: Exception) {
        null
    }

    /**
     * Storage keys to try for [host], most specific first: the host itself,
     * then parent domains (a session solved on example.com must serve
     * www.example.com / web.example.com after a canonical-host redirect,
     * and vice versa). Stops at two labels so a session is never shared
     * across unrelated registrable domains.
     */
    fun candidateKeys(host: String): List<String> {
        val h = normalize(host) ?: return emptyList()
        val labels = h.split('.')
        val out = mutableListOf<String>()
        for (i in 0..(labels.size - 2)) {
            out.add(labels.drop(i).joinToString("."))
        }
        return out
    }

    /** True when a session stored for [sessionHost] may serve [requestHost]. */
    fun sessionServes(sessionHost: String, requestHost: String): Boolean =
        candidateKeys(requestHost).contains(normalize(sessionHost))
}

/** Parsing of Cookie / Set-Cookie headers into [CfCookie]s. */
object CfCookieParser {
    /** Parses a WebView-style "a=b; c=d" header (no attributes available). */
    fun parseCookieHeader(header: String): List<CfCookie> =
        header.split(';').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val name = pair.substring(0, eq).trim()
            val value = pair.substring(eq + 1).trim()
            if (name.isEmpty()) null else CfCookie(name = name, value = value)
        }

    /**
     * Parses one Set-Cookie header value, honouring Domain / Path / Max-Age /
     * Expires / Secure / HttpOnly. Max-Age wins over Expires (RFC 6265).
     * A cookie already expired at [nowMs] is returned as-is with its past
     * expiry so merge logic can delete the stored copy.
     */
    fun parseSetCookie(header: String, nowMs: Long): CfCookie? {
        val parts = header.split(';')
        val first = parts.firstOrNull()?.trim() ?: return null
        val eq = first.indexOf('=')
        if (eq <= 0) return null
        val name = first.substring(0, eq).trim()
        val value = first.substring(eq + 1).trim()
        if (name.isEmpty()) return null
        var domain: String? = null
        var path = "/"
        var expiresAtMs: Long? = null
        var maxAgeSec: Long? = null
        var secure = false
        var httpOnly = false
        for (attr in parts.drop(1)) {
            val a = attr.trim()
            val aEq = a.indexOf('=')
            val aName = (if (aEq >= 0) a.substring(0, aEq) else a).trim().lowercase()
            val aValue = if (aEq >= 0) a.substring(aEq + 1).trim() else ""
            when (aName) {
                "domain" -> domain = CfSessionHosts.normalize(aValue)
                "path" -> if (aValue.startsWith("/")) path = aValue
                "max-age" -> maxAgeSec = aValue.toLongOrNull()
                "expires" -> expiresAtMs = parseHttpDate(aValue)
                "secure" -> secure = true
                "httponly" -> httpOnly = true
            }
        }
        if (maxAgeSec != null) expiresAtMs = nowMs + maxAgeSec * 1000L
        return CfCookie(name, value, domain, path, expiresAtMs, secure, httpOnly)
    }

    private fun parseHttpDate(value: String): Long? {
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy",
        )
        for (p in patterns) {
            try {
                val fmt = SimpleDateFormat(p, Locale.US)
                fmt.timeZone = TimeZone.getTimeZone("GMT")
                return fmt.parse(value)?.time
            } catch (e: Exception) {
                // try next pattern
            }
        }
        return null
    }
}

/** JSON codec for [CfSession]; returns null (never throws) on corrupt input. */
object CfSessionCodec {
    private const val VERSION = 1

    fun encode(session: CfSession): String {
        val arr = JSONArray()
        for (c in session.cookies) {
            arr.put(
                JSONObject()
                    .put("n", c.name)
                    .put("v", c.value)
                    .put("d", c.domain ?: JSONObject.NULL)
                    .put("p", c.path)
                    .put("e", c.expiresAtMs ?: JSONObject.NULL)
                    .put("s", c.secure)
                    .put("h", c.httpOnly),
            )
        }
        return JSONObject()
            .put("version", VERSION)
            .put("host", session.host)
            .put("ua", session.userAgent)
            .put("savedAt", session.savedAtMs)
            .put("cap", session.unknownExpiryCapMs)
            .put("cookies", arr)
            .toString()
    }

    fun decode(json: String?): CfSession? {
        if (json.isNullOrBlank()) return null
        return try {
            val o = JSONObject(json)
            if (o.optInt("version", -1) != VERSION) return null
            val host = CfSessionHosts.normalize(o.optString("host")) ?: return null
            val arr = o.optJSONArray("cookies") ?: return null
            val cookies = mutableListOf<CfCookie>()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val name = c.optString("n")
                if (name.isBlank()) continue
                cookies.add(
                    CfCookie(
                        name = name,
                        value = c.optString("v"),
                        domain = if (c.isNull("d")) null else CfSessionHosts.normalize(c.optString("d")),
                        path = c.optString("p", "/").ifBlank { "/" },
                        expiresAtMs = if (c.isNull("e")) null else c.optLong("e"),
                        secure = c.optBoolean("s"),
                        httpOnly = c.optBoolean("h"),
                    ),
                )
            }
            CfSession(
                host = host,
                cookies = cookies,
                userAgent = o.optString("ua"),
                savedAtMs = o.optLong("savedAt"),
                unknownExpiryCapMs = o.optLong("cap", CfSession.DEFAULT_UNKNOWN_EXPIRY_CAP_MS),
            )
        } catch (e: Exception) {
            null
        }
    }
}
