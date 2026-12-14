package com.vplyr.extractor

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

data class HttpResp(
    val code: Int,
    val body: String,
    val location: String?,
    val server: String?,
    val cfMitigated: Boolean,
    val finalUrl: String = "",
    /** Raw `cf-mitigated` header value ("challenge" proves an interstitial). */
    val cfMitigatedValue: String? = null,
    /** Parsed `Retry-After` delay in ms, when the server sent one. */
    val retryAfterMs: Long? = null,
)

/** Read-only diagnostics of the most recent fetch (for extractor traces). */
data class FetchInfo(val code: Int, val finalUrl: String, val length: Int, val viaBrowser: Boolean)

/**
 * Debug-only logging for the fetch layer. Gated on the debuggable flag (the
 * runtime equivalent of BuildConfig.DEBUG — this module does not generate
 * BuildConfig) so release builds stay silent. Callers must never pass cookie,
 * token or query-string values; use [redactUrl] for URLs.
 */
internal object FetchLog {
    @Volatile
    private var debuggable: Boolean? = null

    fun d(context: Context, message: String) {
        val enabled = debuggable ?: try {
            ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                .also { debuggable = it }
        } catch (e: Exception) {
            false
        }
        if (enabled) Log.d("SiteHttp", message)
    }

    /** scheme://host/path only — query strings carry signed tokens. */
    fun redactUrl(url: String): String = try {
        val u = URL(url)
        "${u.protocol}://${u.host}${u.path}"
    } catch (e: Exception) {
        url.substringBefore('?').substringBefore('#')
    }
}

/** Pure retry timing: exponential backoff with jitter, Retry-After aware. */
internal object RetryPolicy {
    const val BASE_MS: Long = 500L
    const val CAP_MS: Long = 8_000L
    /** Never honour an absurd Retry-After beyond this; the deadline also caps. */
    const val RETRY_AFTER_CAP_MS: Long = 60_000L

    /**
     * Backoff before retry number [attempt] (0-based): BASE * 2^attempt,
     * capped, with +/-25% jitter. [random01] is injected for testability.
     */
    fun backoffMs(attempt: Int, random01: Double = Random.nextDouble()): Long {
        val shift = attempt.coerceIn(0, 10)
        val base = min(CAP_MS, BASE_MS shl shift)
        val jitter = 0.75 + 0.5 * random01.coerceIn(0.0, 1.0)
        return (base * jitter).toLong().coerceAtLeast(50L)
    }

    /** Delay before a retry: server instruction wins when it is longer. */
    fun delayMs(attempt: Int, retryAfterMs: Long?, random01: Double = Random.nextDouble()): Long {
        val backoff = backoffMs(attempt, random01)
        val server = retryAfterMs?.coerceIn(0L, RETRY_AFTER_CAP_MS) ?: return backoff
        return maxOf(backoff, server)
    }

    /** Parses `Retry-After` as delta-seconds or an HTTP-date; null if absent/bad. */
    fun parseRetryAfterMs(value: String?, nowMs: Long): Long? {
        val v = value?.trim().orEmpty()
        if (v.isEmpty()) return null
        v.toLongOrNull()?.let { return (it.coerceAtLeast(0L)) * 1000L }
        return try {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("GMT")
            val at = fmt.parse(v)?.time ?: return null
            (at - nowMs).coerceAtLeast(0L)
        } catch (e: Exception) {
            null
        }
    }
}

/** Pure redirect decisions (manual redirect handling in SiteClient/Fetcher). */
internal object Redirects {
    fun isRedirect(code: Int): Boolean = code == 301 || code == 302 || code == 303 ||
        code == 307 || code == 308

    /**
     * Method for the next hop. Only 303 converts to GET (per RFC 9110);
     * 301/302 deliberately keep re-POSTing — the sites' Server.php-style
     * flows depend on the form body surviving canonical-host redirects,
     * and 307/308 require the same method anyway.
     */
    fun nextMethod(code: Int, method: String): String =
        if (code == 303 && !method.equals("HEAD", ignoreCase = true)) "GET" else method

    /**
     * Resolves a Location header against the request URL (relative,
     * protocol-relative and query-only references included). Non-http(s)
     * targets are refused.
     */
    fun resolve(base: String, loc: String?): String? {
        if (loc.isNullOrBlank()) return null
        return try {
            val resolved = URL(URL(base), loc.trim())
            if (resolved.protocol == "http" || resolved.protocol == "https") {
                resolved.toString()
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Page-cache identity: URL plus a fingerprint of the headers that can change
 * the response body (X-* API headers, Authorization, Cookie, and the Accept
 * class). Navigation dressing (User-Agent, Accept-Language, Sec-Fetch-*,
 * Referer) is excluded on purpose: the app has a single UA/locale identity,
 * and a page seeded from the solved challenge WebView (stored with no
 * headers) must still match the following navigation-header fetch of the
 * same URL. Header values are hashed, never stored raw.
 */
internal object PageCacheKey {
    fun of(url: String, headers: Map<String, String>): String =
        url + "\n" + fingerprint(headers)

    fun fingerprint(headers: Map<String, String>): String {
        val influential = headers.entries.mapNotNull { (name, value) ->
            val n = name.lowercase(Locale.US)
            when {
                n.startsWith("x-") || n == "authorization" || n == "cookie" ->
                    n + "=" + value.trim()
                n == "accept" -> "accept=" + acceptClass(value)
                else -> null
            }
        }.sorted()
        if (influential.isEmpty()) return "nav"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(influential.joinToString("\n").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    private fun acceptClass(accept: String): String {
        val a = accept.lowercase(Locale.US)
        return when {
            a.contains("application/json") -> "json"
            a.contains("text/html") -> "html"
            else -> a.trim()
        }
    }
}

/**
 * Bounded LRU page cache (entry count and approximate byte size), TTL-aware.
 * Keys come from [PageCacheKey]; [dropUrl] removes every header variant of a
 * URL, preserving the old dropCache semantics.
 */
internal class BoundedPageCache(
    private val maxEntries: Int = 24,
    private val maxBytes: Long = 8L * 1024 * 1024,
) {
    private class Entry(val atMs: Long, val html: String) {
        val bytes: Long get() = html.length * 2L
    }

    // Access-ordered: iteration starts at the least recently used entry.
    private val map = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var totalBytes: Long = 0L

    @Synchronized
    fun get(key: String, ttlMs: Long, nowMs: Long): String? {
        val entry = map[key] ?: return null
        if (nowMs - entry.atMs > ttlMs) {
            map.remove(key)
            totalBytes -= entry.bytes
            return null
        }
        return entry.html
    }

    @Synchronized
    fun put(key: String, html: String, nowMs: Long) {
        val entry = Entry(nowMs, html)
        if (entry.bytes > maxBytes) return // one huge page must not flush the cache
        map.remove(key)?.let { totalBytes -= it.bytes }
        map[key] = entry
        totalBytes += entry.bytes
        val it = map.entries.iterator()
        while ((map.size > maxEntries || totalBytes > maxBytes) && it.hasNext()) {
            val eldest = it.next()
            if (eldest.key == key) break
            totalBytes -= eldest.value.bytes
            it.remove()
        }
    }

    @Synchronized
    fun dropUrl(url: String) {
        val prefix = "$url\n"
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key == url || e.key.startsWith(prefix)) {
                totalBytes -= e.value.bytes
                it.remove()
            }
        }
    }

    @Synchronized
    fun size(): Int = map.size
}

/**
 * Sec-Fetch-Site correctness: callers hardcode "none" (typed-URL
 * navigation), which is wrong when a Referer shows this is a same-site
 * navigation — and a fingerprint tell. Rewrite only that one header, only
 * when a Referer is present; everything else passes through.
 */
internal object FetchHeaders {
    fun adjusted(url: String, headers: Map<String, String>): Map<String, String> {
        val siteKey = headers.keys.firstOrNull { it.equals("Sec-Fetch-Site", ignoreCase = true) }
            ?: return headers
        if (!headers[siteKey].equals("none", ignoreCase = true)) return headers
        val referer = headers.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            ?: return headers
        val targetHost = try { URL(url).host?.lowercase(Locale.US) } catch (e: Exception) { null }
        val refererHost = try { URL(referer).host?.lowercase(Locale.US) } catch (e: Exception) { null }
        if (targetHost.isNullOrBlank() || refererHost.isNullOrBlank()) return headers
        val value = when {
            targetHost == refererHost -> "same-origin"
            targetHost.endsWith(".$refererHost") || refererHost.endsWith(".$targetHost") ->
                "same-site"
            else -> "cross-site"
        }
        return headers.toMutableMap().apply { put(siteKey, value) }
    }
}

/**
 * Raw HTTP client with browser fingerprint, manual redirects and a persistent
 * cookie jar (private storage — the in-app counterpart of .faselhd-cookies.json).
 * All calls are blocking; run them on Dispatchers.IO (see Fetcher).
 */
class SiteClient(val context: Context, siteTag: String) {
    companion object {
        /** ~22 min: approximates the real cf_clearance lifetime at Cloudflare. */
        const val BROWSER_MODE_TTL_MS: Long = 22 * 60 * 1000L
        const val PAGE_CACHE_TTL_MS: Long = 90_000L

        /** Process-wide cap on concurrent raw requests per host. */
        private const val MAX_CONCURRENT_PER_HOST: Int = 4
        private val hostPermits = ConcurrentHashMap<String, Semaphore>()

        internal fun permitsFor(host: String): Semaphore =
            hostPermits.getOrPut(host) { Semaphore(MAX_CONCURRENT_PER_HOST, true) }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("extractor_cookies_$siteTag", Context.MODE_PRIVATE)

    init {
        // Cold start / process death: push persisted solved sessions back
        // into the WebView CookieManager before any fetch, and migrate the
        // legacy plaintext cookie prefs into encrypted session storage.
        CfSessionStore.restoreIntoWebView(context)
        migrateLegacyCookies()
    }

    /**
     * One-time migration: legacy cookies were stored plaintext, per host,
     * with no expiry. Move them into CfSessionStore (encrypted) and clear
     * the plaintext copy. Idempotent — a no-op once prefs are empty.
     */
    private fun migrateLegacyCookies() {
        val all = prefs.all
        if (all.isEmpty()) return
        val byHost = mutableMapOf<String, MutableList<CfCookie>>()
        for ((k, v) in all) {
            val sep = k.indexOf('|')
            if (sep <= 0) continue
            val host = CfSessionHosts.normalize(k.substring(0, sep)) ?: continue
            byHost.getOrPut(host) { mutableListOf() }
                .add(CfCookie(name = k.substring(sep + 1), value = v.toString()))
        }
        val now = System.currentTimeMillis()
        for ((host, cookies) in byHost) {
            if (CfSessionStore.load(context, host) == null) {
                CfSessionStore.save(
                    context,
                    CfSession(host, cookies, ExtractorUa.ANDROID, now),
                )
            }
        }
        prefs.edit().clear().apply()
    }

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Runs [block] under the per-host concurrency cap (best effort). */
    private fun <T> withHostPermit(url: String, block: () -> T): T {
        val host = try { URL(url).host?.lowercase(Locale.US) } catch (e: Exception) { null }
        if (host.isNullOrBlank()) return block()
        val semaphore = permitsFor(host)
        // Bounded wait: a stalled queue must not deadlock extraction; after
        // the wait we proceed unpermitted rather than fail the fetch.
        val acquired = try {
            semaphore.tryAcquire(30, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        try {
            return block()
        } finally {
            if (acquired) semaphore.release()
        }
    }

    private fun execute(url: String, method: String, fields: Map<String, String>?, headers: Map<String, String>): HttpResp {
        val req = Request.Builder().url(url)
        if (method == "POST") {
            val form = FormBody.Builder()
            fields.orEmpty().forEach { (k, v) -> form.add(k, v) }
            req.post(form.build())
        } else {
            req.get()
        }
        FetchHeaders.adjusted(url, headers).forEach { (k, v) -> req.header(k, v) }
        cookieHeaderFor(url)?.let { req.header("Cookie", it) }
        return withHostPermit(url) {
            client.newCall(req.build()).execute().use { res ->
                storeCookies(url, res.headers("Set-Cookie"))
                val cfValue = res.header("cf-mitigated")
                FetchLog.d(context, "$method ${FetchLog.redactUrl(url)} -> ${res.code}")
                HttpResp(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    location = Redirects.resolve(url, res.header("Location")),
                    server = res.header("Server"),
                    cfMitigated = cfValue != null || res.header("cf-chl-outcome") != null,
                    finalUrl = url,
                    cfMitigatedValue = cfValue,
                    retryAfterMs = RetryPolicy.parseRetryAfterMs(
                        res.header("Retry-After"), System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    fun get(url: String, headers: Map<String, String>): HttpResp =
        execute(url, "GET", null, headers)

    /**
     * POST with manual redirect hops (max 5) — mirrors exEgyDeed rawPost:
     * episode URLs that 301/302 (trailing slash, canonical host) must still
     * receive View=1 at the final location, otherwise the returned page has
     * no server list and resolution fails as "unavailable". Only 303
     * converts the follow-up to GET (see [Redirects.nextMethod]); Location
     * is followed on 3xx responses only.
     */
    fun postForm(url: String, fields: Map<String, String>, headers: Map<String, String>): HttpResp {
        var current = url
        var method = "POST"
        var hops = 0
        while (true) {
            val resp = execute(current, method, if (method == "POST") fields else null, headers)
            val loc = resp.location
            if (loc != null && Redirects.isRedirect(resp.code) && hops++ < 5) {
                method = Redirects.nextMethod(resp.code, method)
                current = loc
                continue
            }
            return resp
        }
    }

    /**
     * Imports a raw "a=b; c=d" cookie header synced from the challenge
     * WebView and persists it as an encrypted session (host + UA + saved-at),
     * so the solve survives process death and app restarts.
     */
    fun syncCookiesFromHeader(url: String, cookieHeader: String) {
        CfSessionStore.saveFromCookieHeader(context, url, cookieHeader, ExtractorUa.ANDROID)
    }

    private fun cookieHeaderFor(url: String): String? =
        CfSessionStore.cookieHeaderFor(context, url)

    private fun storeCookies(url: String, setCookies: List<String>) {
        // Honours Domain/Path/Max-Age/Expires; expired cookies delete the
        // stored copy instead of being resent forever.
        CfSessionStore.mergeSetCookies(context, url, setCookies, ExtractorUa.ANDROID)
    }

    /** Session page cache (URL + header fingerprint -> html, 90s TTL, LRU-bounded). */
    private val pageCache = BoundedPageCache()

    fun enableBrowserMode(hostOrUrl: String = "", ttlMs: Long = BROWSER_MODE_TTL_MS) {
        // Callers pass full URLs; the latch is keyed by normalised host.
        // (The old code stored the whole URL while lookups used the bare
        // host, so the latch never matched and every fetch retried raw.)
        val host = CfSessionHosts.hostOf(hostOrUrl) ?: CfSessionHosts.normalize(hostOrUrl)
        if (!host.isNullOrBlank()) CfSessionStore.markBrowserNeeded(context, host)
    }

    fun enableBrowserModeFor(host: String) {
        CfSessionStore.markBrowserNeeded(context, host)
    }

    /**
     * True when persisted browser mode is enabled for the host of the given url.
     */
    fun consumeValidBrowserMode(url: String = ""): Boolean {
        val host = try { java.net.URL(url).host?.lowercase() } catch (e: Exception) { null } ?: return false
        return CfSessionStore.needsBrowser(context, host)
    }

    fun browserModeActive(url: String = ""): Boolean = consumeValidBrowserMode(url)

    fun getCachedPage(
        url: String,
        headers: Map<String, String> = emptyMap(),
        ttlMs: Long = PAGE_CACHE_TTL_MS,
    ): String? = pageCache.get(PageCacheKey.of(url, headers), ttlMs, System.currentTimeMillis())

    fun storePage(url: String, html: String, headers: Map<String, String> = emptyMap()) {
        pageCache.put(PageCacheKey.of(url, headers), html, System.currentTimeMillis())
    }

    /** Drops every header variant of [url] (old dropCache semantics). */
    fun dropCachedPage(url: String) {
        pageCache.dropUrl(url)
    }
}

/**
 * Suspending fetch layer: manual redirect hops + retries + Cloudflare gate.
 * onChallenge is invoked only when a challenge is actually hit; it must return
 * true once the user cleared it (cookies are synced by the caller afterwards).
 *
 * Retry policy: transient failures (I/O errors, 429/503 with Retry-After)
 * retry with exponential backoff + jitter under an overall raw-phase
 * deadline. A strongly-signalled Cloudflare challenge is never retried raw
 * (that only burns IP reputation) — it goes straight to the browser/manual
 * solve. A weakly-signalled one (short body / text match on a 200) earns at
 * most one backed-off raw retry. The deadline bounds the raw phase only;
 * manual solving and browser loads keep their own timeouts.
 */
class Fetcher(
    private val client: SiteClient,
    private val onChallenge: (suspend (url: String) -> Boolean)? = null,
    private val browserLoad: (suspend (url: String) -> String?)? = null,
    private val browserWatch: (suspend (url: String) -> String?)? = null,
) {
    companion object {
        /** Cap on the raw request phase (attempts + backoff + redirects). */
        const val DEFAULT_DEADLINE_MS: Long = 90_000L
    }

    // NOTE: browserMode + page cache live on SiteClient (session lifetime),
    // never here: Fetcher objects are recreated per extraction step and must
    // all observe the same latch.

    /** Diagnostics of the latest fetch performed by this Fetcher. */
    var lastFetch: FetchInfo? = null
        private set

    /** True when the latest fetch hit a challenge and asked for a manual solve. */
    var lastNeededSolve: Boolean = false
        private set

    /** Milliseconds left in the raw phase; <= 0 means stop retrying raw. */
    private fun remainingMs(startNanos: Long, deadlineMs: Long): Long =
        deadlineMs - (System.nanoTime() - startNanos) / 1_000_000L

    /**
     * Backed-off wait before a raw retry. Returns false when the wait would
     * overrun the raw-phase deadline (caller then stops retrying raw).
     */
    private suspend fun awaitRetry(
        attempt: Int,
        retryAfterMs: Long?,
        startNanos: Long,
        deadlineMs: Long,
    ): Boolean {
        val wait = RetryPolicy.delayMs(attempt, retryAfterMs)
        if (wait >= remainingMs(startNanos, deadlineMs)) return false
        delay(wait)
        return remainingMs(startNanos, deadlineMs) > 0
    }

    private fun isRateLimited(resp: HttpResp): Boolean =
        resp.code == 429 || (resp.code == 503 && resp.retryAfterMs != null &&
            !CloudflareGate.isStrongChallenge(resp.code, resp.server, resp.cfMitigatedValue))

    /**
     * Serves one request through the hidden browser. If the result is still a
     * challenge, the user is asked once more; a second consecutive failure
     * right after a solve throws ChallengeRecurred (IP/reputation suspect),
     * not a silent retry loop.
     */
    private suspend fun viaBrowser(url: String, minExpectedLength: Int? = 2000): String {
        val load = browserLoad ?: throw BrowserNotReadyException()
        val html = try {
            load(url)
        } catch (e: BrowserNotReadyException) {
            // Browser was still attaching/recreating: it already waited for
            // readiness internally, so one short retry covers the race
            // instead of failing the whole extraction.
            delay(750)
            load(url)
        } ?: throw BrowserLoadException(url)
        if (!CloudflareGate.isChallenge(html, 200, null, false, minExpectedLength = minExpectedLength)) {
            lastFetch = FetchInfo(200, url, html.length, true)
            return html
        }
        // Still challenged through the browser: the stored session is truly
        // expired/revoked — drop it so it is never resurrected, then re-solve.
        CfSessionStore.invalidateForUrl(client.context, url)
        lastNeededSolve = true
        val cleared = onChallenge?.invoke(url) ?: false
        if (!cleared) throw ChallengeNeeded(url)
        val retry = load(url)
        if (retry != null && !CloudflareGate.isChallenge(retry, 200, null, false)) {
            lastFetch = FetchInfo(200, url, retry.length, true)
            return retry
        }
        throw ChallengeRecurred(url)
    }

    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        retries: Int = 2,
        minExpectedLength: Int? = 2000,
        deadlineMs: Long = DEFAULT_DEADLINE_MS,
    ): String =
        withContext(Dispatchers.IO) {
            lastNeededSolve = false
            // Valid latched mode → browser directly, no wasted raw attempt.
            if (client.consumeValidBrowserMode(url)) {
                client.getCachedPage(url, headers)?.let {
                    lastFetch = FetchInfo(200, url, it.length, true)
                    return@withContext it
                }
                val html = viaBrowser(url, minExpectedLength)
                client.storePage(url, html, headers)
                return@withContext html
            }
            client.getCachedPage(url, headers)?.let {
                lastFetch = FetchInfo(200, url, it.length, false)
                return@withContext it
            }
            val startNanos = System.nanoTime()
            var current = url
            var attempt = 0
            var weakChallengeRetried = false
            var hops = 0
            while (true) {
                val resp = try {
                    client.get(current, headers)
                } catch (e: IOException) {
                    if (attempt < retries &&
                        awaitRetry(attempt, null, startNanos, deadlineMs)
                    ) {
                        attempt++
                        continue
                    }
                    throw e
                }
                if (resp.location != null && Redirects.isRedirect(resp.code) && hops++ < 10) {
                    if (remainingMs(startNanos, deadlineMs) <= 0) {
                        throw IllegalStateException(
                            "Fetch deadline exceeded for ${FetchLog.redactUrl(url)}",
                        )
                    }
                    current = resp.location
                    continue
                }
                if (isRateLimited(resp) && attempt < retries) {
                    if (awaitRetry(attempt, resp.retryAfterMs, startNanos, deadlineMs)) {
                        attempt++
                        continue
                    }
                    throw IllegalStateException(
                        "HTTP ${resp.code} for ${FetchLog.redactUrl(current)}",
                    )
                }
                if (CloudflareGate.isChallenge(
                        resp.body, resp.code, resp.server, resp.cfMitigatedValue,
                        minExpectedLength = minExpectedLength,
                    )
                ) {
                    // Strong challenge: never re-send the identical raw
                    // request. Weak signal: one backed-off retry at most.
                    val strong = CloudflareGate.isStrongChallenge(
                        resp.code, resp.server, resp.cfMitigatedValue,
                    )
                    if (!strong && !weakChallengeRetried && attempt < retries &&
                        awaitRetry(attempt, resp.retryAfterMs, startNanos, deadlineMs)
                    ) {
                        weakChallengeRetried = true
                        attempt++
                        continue
                    }
                    lastNeededSolve = true
                    val cleared = onChallenge?.invoke(current) ?: false
                    if (!cleared) throw ChallengeNeeded(current)
                    // Immediate escalation on THIS request (it just proved raw
                    // fails), and latch it session-wide at the same moment.
                    client.enableBrowserMode(current)
                    val html = viaBrowser(current, minExpectedLength)
                    if (current == url) client.storePage(url, html, headers)
                    return@withContext html
                }
                lastFetch = FetchInfo(resp.code, current, resp.body.length, false)
                if (resp.code !in 200..299) {
                    throw IllegalStateException(
                        "HTTP ${resp.code} for ${FetchLog.redactUrl(current)}",
                    )
                }
                CfSessionHosts.hostOf(current)?.let { CfSessionStore.markOk(client.context, it) }
                if (current == url) {
                    client.storePage(url, resp.body, headers)
                }
                return@withContext resp.body
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException("unreachable")
        }

    /** True while the session browser-mode latch is active and unexpired. */
    fun browserModeActive(url: String = ""): Boolean =
        client.consumeValidBrowserMode(url)
    /**
     * Single browser-POST path shared by both entry points: submit the watch
     * form through the hidden browser (a real browser POST with the real TLS
     * fingerprint), verify the result, ask once more on challenge, and only
     * then blame the network. Raw OkHttp is NEVER retried after a solve —
     * on hostile networks it stays rejected even with valid cookies.
     */
    private suspend fun viaBrowserPost(url: String): String {
        val watch = browserWatch ?: throw BrowserNotReadyException()
        val html = try {
            watch(url)
        } catch (e: BrowserNotReadyException) {
            delay(750)
            watch(url)
        } ?: throw BrowserLoadException(url)
        lastFetch = FetchInfo(200, url, html.length, true)
        if (!CloudflareGate.isChallenge(html, 200, null, false)) return html
        CfSessionStore.invalidateForUrl(client.context, url)
        lastNeededSolve = true
        val cleared = onChallenge?.invoke(url) ?: false
        if (!cleared) throw ChallengeNeeded(url)
        val retry = watch(url) ?: throw BrowserLoadException(url)
        if (!CloudflareGate.isChallenge(retry, 200, null, false)) {
            lastFetch = FetchInfo(200, url, retry.length, true)
            return retry
        }
        throw ChallengeRecurred(url)
    }

    suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String>,
        deadlineMs: Long = DEFAULT_DEADLINE_MS,
    ): String = withContext(Dispatchers.IO) {
        lastNeededSolve = false
        if (client.consumeValidBrowserMode(url)) {
            return@withContext viaBrowserPost(url)
        }
        val startNanos = System.nanoTime()
        var attempt = 0
        while (true) {
            val resp = client.postForm(url, fields, headers)
            lastFetch = FetchInfo(resp.code, resp.finalUrl.ifBlank { url }, resp.body.length, false)
            // 429 is the server explicitly asking for a later retry; the
            // watch form (View=1) is safe to resubmit. Other failures and
            // challenges are never blindly re-POSTed.
            if (resp.code == 429 && attempt < 2 &&
                awaitRetry(attempt, resp.retryAfterMs, startNanos, deadlineMs)
            ) {
                attempt++
                continue
            }
            if (!CloudflareGate.isChallenge(
                    resp.body, resp.code, resp.server, resp.cfMitigatedValue,
                )
            ) {
                if (resp.code !in 200..299) {
                    throw IllegalStateException(
                        "HTTP ${resp.code} for ${FetchLog.redactUrl(resp.finalUrl.ifBlank { url })}",
                    )
                }
                return@withContext resp.body
            }
            lastNeededSolve = true
            val cleared = onChallenge?.invoke(url) ?: false
            if (!cleared) throw ChallengeNeeded(url)
            client.enableBrowserMode(url)
            return@withContext viaBrowserPost(url)
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("unreachable")
    }

    fun syncCookies(url: String, cookieHeader: String) {
        client.syncCookiesFromHeader(url, cookieHeader)
    }

    /**
     * Raw-only GET for header-dependent API/JSON endpoints (MegaMax Inertia
     * partial). Mirrors UniExtract uniRequest: raw HTTP with explicit headers
     * + redirect hops. It NEVER goes through the hidden browser — a plain
     * WebView load drops custom X- headers and returns full HTML instead of
     * the JSON partial (downstream JSON parsing then fails). After a manual
     * solve it retries RAW (video infra is not TLS-hostile like the
     * CF-guarded site), and it bypasses the page cache entirely so a
     * same-URL page body can never shadow the API body.
     */
    suspend fun getApi(
        url: String,
        headers: Map<String, String>,
        retries: Int = 2,
        deadlineMs: Long = DEFAULT_DEADLINE_MS,
    ): String = withContext(Dispatchers.IO) {
        lastNeededSolve = false
        var startNanos = System.nanoTime()
        var current = url
        var attempt = 0
        var hops = 0
        var solvedOnce = false
        var weakChallengeRetried = false
        while (true) {
            val resp = try {
                client.get(current, headers)
            } catch (e: IOException) {
                if (!solvedOnce && attempt < retries &&
                    awaitRetry(attempt, null, startNanos, deadlineMs)
                ) {
                    attempt++
                    continue
                }
                throw e
            }
            if (resp.location != null && Redirects.isRedirect(resp.code) && hops++ < 10) {
                if (remainingMs(startNanos, deadlineMs) <= 0) {
                    throw IllegalStateException(
                        "Fetch deadline exceeded for ${FetchLog.redactUrl(url)}",
                    )
                }
                current = resp.location
                continue
            }
            if (isRateLimited(resp) && attempt < retries &&
                awaitRetry(attempt, resp.retryAfterMs, startNanos, deadlineMs)
            ) {
                attempt++
                continue
            }
            if (CloudflareGate.isChallenge(
                    resp.body, resp.code, resp.server, resp.cfMitigatedValue,
                )
            ) {
                // Raw retry already failed post-solve: the network/host is
                // genuinely rejecting us — a header-dropping browser load
                // could not help here anyway.
                if (solvedOnce) throw ChallengeRecurred(current)
                val strong = CloudflareGate.isStrongChallenge(
                    resp.code, resp.server, resp.cfMitigatedValue,
                )
                if (!strong && !weakChallengeRetried && attempt < retries &&
                    awaitRetry(attempt, resp.retryAfterMs, startNanos, deadlineMs)
                ) {
                    weakChallengeRetried = true
                    attempt++
                    continue
                }
                lastNeededSolve = true
                val cleared = onChallenge?.invoke(current) ?: false
                if (!cleared) throw ChallengeNeeded(current)
                client.enableBrowserMode(current)
                solvedOnce = true
                // One raw retry with the fresh session (see class doc);
                // the deadline restarts so a long manual solve cannot
                // starve it.
                attempt = 0
                startNanos = System.nanoTime()
                continue
            }
            lastFetch = FetchInfo(resp.code, current, resp.body.length, false)
            if (resp.code !in 200..299) {
                throw IllegalStateException(
                    "HTTP ${resp.code} for ${FetchLog.redactUrl(current)}",
                )
            }
            return@withContext resp.body
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("unreachable")
    }

    /**
     * Drops one URL (all header variants) from the session page cache.
     * Required when the same URL must be fetched twice with different
     * headers for different bodies (MegaMax: page HTML first, Inertia JSON
     * second) — otherwise the second fetch wrongly returns the cached
     * first body.
     */
    fun dropCache(url: String) {
        client.dropCachedPage(url)
    }
}
