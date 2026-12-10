package com.vplyr.extractor

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URL
import java.util.concurrent.TimeUnit

data class HttpResp(
    val code: Int,
    val body: String,
    val location: String?,
    val server: String?,
    val cfMitigated: Boolean,
    val finalUrl: String = "",
)

/** Read-only diagnostics of the most recent fetch (for extractor traces). */
data class FetchInfo(val code: Int, val finalUrl: String, val length: Int, val viaBrowser: Boolean)

/**
 * Raw HTTP client with browser fingerprint, manual redirects and a persistent
 * cookie jar (private storage — the in-app counterpart of .faselhd-cookies.json).
 * All calls are blocking; run them on Dispatchers.IO (see Fetcher).
 */
class SiteClient(private val context: Context, siteTag: String) {
    companion object {
        /** ~22 min: approximates the real cf_clearance lifetime at Cloudflare. */
        const val BROWSER_MODE_TTL_MS: Long = 22 * 60 * 1000L
        const val PAGE_CACHE_TTL_MS: Long = 90_000L
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("extractor_cookies_$siteTag", Context.MODE_PRIVATE)

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun get(url: String, headers: Map<String, String>): HttpResp {
        val req = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> req.header(k, v) }
        cookieHeaderFor(url)?.let { req.header("Cookie", it) }
        client.newCall(req.build()).execute().use { res ->
            storeCookies(url, res.headers("Set-Cookie"))
            return HttpResp(
                code = res.code,
                body = res.body?.string().orEmpty(),
                location = absoluteUrl(url, res.header("Location")),
                server = res.header("Server"),
                cfMitigated = res.header("cf-mitigated") != null || res.header("cf-chl-outcome") != null,
                finalUrl = url,
            )
        }
    }

    /**
     * POST with manual redirect hops (re-POST, max 5) — mirrors exEgyDeed
     * rawPost: episode URLs that 301/302 (trailing slash, canonical host)
     * must still receive View=1 at the final location, otherwise the
     * returned page has no server list and resolution fails as "unavailable".
     */
    fun postForm(url: String, fields: Map<String, String>, headers: Map<String, String>): HttpResp {
        var current = url
        var hops = 0
        while (true) {
            val form = FormBody.Builder()
            fields.forEach { (k, v) -> form.add(k, v) }
            val req = Request.Builder().url(current).post(form.build())
            headers.forEach { (k, v) -> req.header(k, v) }
            cookieHeaderFor(current)?.let { req.header("Cookie", it) }
            var next: String? = null
            var resp: HttpResp? = null
            client.newCall(req.build()).execute().use { res ->
                storeCookies(current, res.headers("Set-Cookie"))
                val loc = absoluteUrl(current, res.header("Location"))
                if (loc != null && hops++ < 5) {
                    res.close()
                    next = loc
                } else {
                    resp = HttpResp(
                        code = res.code,
                        body = res.body?.string().orEmpty(),
                        location = loc,
                        server = res.header("Server"),
                        cfMitigated = res.header("cf-mitigated") != null || res.header("cf-chl-outcome") != null,
                        finalUrl = current,
                    )
                }
            }
            if (next != null) {
                current = next
                continue
            }
            return resp!!
        }
    }

    /** Imports a raw "a=b; c=d" cookie header (e.g. synced from the challenge WebView). */
    fun syncCookiesFromHeader(url: String, cookieHeader: String) {        val host = hostOf(url) ?: return
        var changed = false
        cookieHeader.split(';').forEach { pair ->
            val m = Regex("""^\s*([^=;\s]+)=(.+?)\s*$""").find(pair) ?: return@forEach
            prefs.edit().putString("$host|${m.groupValues[1]}", m.groupValues[2]).apply()
            changed = true
        }
        if (changed) Unit
    }

    private fun cookieHeaderFor(url: String): String? {
        val host = hostOf(url) ?: return null
        val parts = mutableListOf<String>()
        prefs.all.forEach { (k, v) ->
            val sep = k.indexOf('|')
            if (sep > 0 && k.substring(0, sep) == host) {
                parts.add(k.substring(sep + 1) + "=" + v.toString())
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString("; ")
    }

    private fun storeCookies(url: String, setCookies: List<String>) {
        val host = hostOf(url) ?: return
        val editor = prefs.edit()
        var changed = false
        setCookies.forEach { c ->
            val m = Regex("""^\s*([^=;\s]+)=([^;]*)""").find(c) ?: return@forEach
            editor.putString("$host|${m.groupValues[1]}", m.groupValues[2])
            changed = true
        }
        if (changed) editor.apply()
    }

    /** Session page cache (URL -> fetchedAt + html, 90s TTL). */
    private val pageCache = mutableMapOf<String, Pair<Long, String>>()

    fun enableBrowserMode(host: String = "", ttlMs: Long = BROWSER_MODE_TTL_MS) {
        val h = host.ifBlank { "" }
        if (h.isNotBlank()) CfSessionStore.markBrowserNeeded(context, h)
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

    fun getCachedPage(url: String, ttlMs: Long = PAGE_CACHE_TTL_MS): String? {
        val (at, html) = pageCache[url] ?: return null
        if (System.currentTimeMillis() - at > ttlMs) {
            pageCache.remove(url)
            return null
        }
        return html
    }

    fun storePage(url: String, html: String) {
        pageCache[url] = System.currentTimeMillis() to html
    }

    fun dropCachedPage(url: String) {
        pageCache.remove(url)
    }

    private fun hostOf(url: String): String? = try {
        URL(url).host.lowercase()
    } catch (e: Exception) {
        null
    }

    private fun absoluteUrl(base: String, loc: String?): String? {
        if (loc.isNullOrBlank()) return null
        if (loc.startsWith("http")) return loc
        return try {
            val b = URL(base)
            if (loc.startsWith("/")) "${b.protocol}://${b.host}$loc" else "$base/$loc"
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Suspending fetch layer: manual redirect hops + retries + Cloudflare gate.
 * onChallenge is invoked only when a challenge is actually hit; it must return
 * true once the user cleared it (cookies are synced by the caller afterwards).
 */
class Fetcher(
    private val client: SiteClient,
    private val onChallenge: (suspend (url: String) -> Boolean)? = null,
    private val browserLoad: (suspend (url: String) -> String?)? = null,
    private val browserWatch: (suspend (url: String) -> String?)? = null,
) {
    // NOTE: browserMode + page cache live on SiteClient (session lifetime),
    // never here: Fetcher objects are recreated per extraction step and must
    // all observe the same latch.

    /** Diagnostics of the latest fetch performed by this Fetcher. */
    var lastFetch: FetchInfo? = null
        private set

    /** True when the latest fetch hit a challenge and asked for a manual solve. */
    var lastNeededSolve: Boolean = false
        private set

    /**
     * Serves one request through the hidden browser. If the result is still a
     * challenge, the user is asked once more; a second consecutive failure
     * right after a solve throws ChallengeRecurred (IP/reputation suspect),
     * not a silent retry loop.
     */
    private suspend fun viaBrowser(url: String, minExpectedLength: Int? = 2000): String {
        val html = browserLoad?.invoke(url)
            ?: throw IllegalStateException("Browser unavailable")
        if (!CloudflareGate.isChallenge(html, 200, null, false, minExpectedLength = minExpectedLength)) {
            lastFetch = FetchInfo(200, url, html.length, true)
            return html
        }
        lastNeededSolve = true
        val cleared = onChallenge?.invoke(url) ?: false
        if (!cleared) throw ChallengeNeeded(url)
        val retry = browserLoad?.invoke(url)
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
    ): String =
        withContext(Dispatchers.IO) {
            lastNeededSolve = false
            // Valid latched mode → browser directly, no wasted raw attempt.
            if (client.consumeValidBrowserMode(url)) {
                client.getCachedPage(url)?.let {
                    lastFetch = FetchInfo(200, url, it.length, true)
                    return@withContext it
                }
                val html = viaBrowser(url, minExpectedLength)
                client.storePage(url, html)
                return@withContext html
            }
            client.getCachedPage(url)?.let {
                lastFetch = FetchInfo(200, url, it.length, false)
                return@withContext it
            }
            var current = url
            var remaining = retries
            var hops = 0
            while (true) {
                val resp = client.get(current, headers)
                if (resp.location != null && hops++ < 10) {
                    current = resp.location
                    continue
                }
                if (CloudflareGate.isChallenge(resp.body, resp.code, resp.server, resp.cfMitigated, minExpectedLength = minExpectedLength)) {
                    if (remaining-- > 0) {
                        Thread.sleep(300)
                        continue
                    }
                    lastNeededSolve = true
                    val cleared = onChallenge?.invoke(current) ?: false
                    if (!cleared) throw ChallengeNeeded(current)
                    // Immediate escalation on THIS request (it just proved raw
                    // fails), and latch it session-wide at the same moment.
                    client.enableBrowserMode(current)
                    val html = viaBrowser(current, minExpectedLength)
                    if (current == url) client.storePage(url, html)
                    return@withContext html
                }
                lastFetch = FetchInfo(resp.code, current, resp.body.length, false)
                if (resp.code !in 200..299) {
                    throw IllegalStateException("HTTP ${resp.code} for $current")
                }
                if (current == url) {
                    client.storePage(url, resp.body)
                    return@withContext resp.body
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
        val watch = browserWatch ?: throw IllegalStateException("Browser unavailable")
        val html = watch(url) ?: throw IllegalStateException("Browser watch failed for $url")
        lastFetch = FetchInfo(200, url, html.length, true)
        if (!CloudflareGate.isChallenge(html, 200, null, false)) return html
        lastNeededSolve = true
        val cleared = onChallenge?.invoke(url) ?: false
        if (!cleared) throw ChallengeNeeded(url)
        val retry = watch(url) ?: throw IllegalStateException("Browser watch failed for $url")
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
    ): String = withContext(Dispatchers.IO) {
        lastNeededSolve = false
        if (client.consumeValidBrowserMode(url)) {
            return@withContext viaBrowserPost(url)
        }
        val resp = client.postForm(url, fields, headers)
        lastFetch = FetchInfo(resp.code, resp.finalUrl.ifBlank { url }, resp.body.length, false)
        if (!CloudflareGate.isChallenge(resp.body, resp.code, resp.server, resp.cfMitigated)) {
            if (resp.code !in 200..299) {
                throw IllegalStateException("HTTP ${resp.code} for ${resp.finalUrl.ifBlank { url }}")
            }
            return@withContext resp.body
        }
        lastNeededSolve = true
        val cleared = onChallenge?.invoke(url) ?: false
        if (!cleared) throw ChallengeNeeded(url)
        client.enableBrowserMode(url)
        return@withContext viaBrowserPost(url)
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
    ): String = withContext(Dispatchers.IO) {
        lastNeededSolve = false
        var current = url
        var remaining = retries
        var hops = 0
        var solvedOnce = false
        while (true) {
            val resp = client.get(current, headers)
            if (resp.location != null && hops++ < 10) {
                current = resp.location
                continue
            }
            if (CloudflareGate.isChallenge(resp.body, resp.code, resp.server, resp.cfMitigated)) {
                if (!solvedOnce && remaining-- > 0) {
                    Thread.sleep(300)
                    continue
                }
                // Raw retry already failed post-solve: the network/host is
                // genuinely rejecting us — a header-dropping browser load
                // could not help here anyway.
                if (solvedOnce) throw ChallengeRecurred(current)
                lastNeededSolve = true
                val cleared = onChallenge?.invoke(current) ?: false
                if (!cleared) throw ChallengeNeeded(current)
                client.enableBrowserMode(current)
                solvedOnce = true
                continue
            }
            lastFetch = FetchInfo(resp.code, current, resp.body.length, false)
            if (resp.code !in 200..299) {
                throw IllegalStateException("HTTP ${resp.code} for $current")
            }
            return@withContext resp.body
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("unreachable")
    }

    /**
     * Drops one URL from the session page cache. Required when the same URL
     * must be fetched twice with different headers for different bodies
     * (MegaMax: page HTML first, Inertia JSON second) — otherwise the second
     * fetch wrongly returns the cached first body.
     */
    fun dropCache(url: String) {
        client.dropCachedPage(url)
    }
}
