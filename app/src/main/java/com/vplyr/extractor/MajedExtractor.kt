package com.vplyr.extractor

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

data class MajedStream(
    val url: String,
    val userAgent: String,
    val referer: String,
    val channelName: String?,
)

data class MajedResolution(
    val stream: MajedStream,
    val servers: List<ServerOption>,
    val chosenServer: ServerOption,
)

object MajedExtractor {
    private const val SITE = "https://majed-koora.live"
    private const val PLAYER = "https://player.majed-koora.live"
    private const val KDF_PREFIX = "majed-player-stream-v1"
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // NOTE (audit 15): Majed keeps its own client instead of the shared
    // Fetcher — it talks to a JSON API + a separate player host with its own
    // desktop UA and no Cloudflare session to share, so routing it through
    // SiteClient would be invasive for no session benefit. The retry policy
    // below is the part that mattered: cancellable, IO/429/5xx only.
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun b64uDecode(s: String): ByteArray {
        val pad = "=".repeat((4 - s.length % 4) % 4)
        return Base64.decode((s + pad).replace('-', '+').replace('_', '/'), Base64.DEFAULT)
    }

    /**
     * GET with bounded retries: only IOException / HTTP 429 / 5xx are
     * retried (a bad URL or TLS failure will not heal), backoff is
     * exponential with jitter, Retry-After is honoured when present, and
     * the wait is a cancellable [delay] — never Thread.sleep (audit 15).
     * Error messages carry the redacted URL only: no query, no token.
     */
    private suspend fun http(
        url: String,
        headers: Map<String, String> = emptyMap(),
        retries: Int = 3,
    ): Pair<Int, String> {
        val hdrs = LinkedHashMap<String, String>()
        hdrs["User-Agent"] = UA
        hdrs["Accept"] = "*/*"
        hdrs.putAll(headers)
        var lastError: String = "unknown"
        for (attempt in 0..retries) {
            var retryAfterMs: Long? = null
            try {
                val req = Request.Builder().url(url).get()
                    .apply { hdrs.forEach { (k, v) -> header(k, v) } }.build()
                client.newCall(req).execute().use { res ->
                    val body = res.body?.string().orEmpty()
                    if (res.code == 429 || res.code in 500..599) {
                        lastError = "HTTP ${res.code}"
                        retryAfterMs = res.header("Retry-After")?.trim()?.toLongOrNull()
                            ?.let { (it * 1000L).coerceIn(0L, 15_000L) }
                    } else {
                        return res.code to body
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastError = ExtractorKit.shortErr(e)
            } catch (e: Exception) {
                // Non-IO failure (malformed URL, TLS config, …): retrying
                // cannot help, fail immediately with a redacted message.
                throw ExtractionFailure.network(
                    "request failed for ${ExtractorKit.redactUrl(url)}: ${ExtractorKit.shortErr(e)}",
                )
            }
            if (attempt < retries) {
                val backoff = minOf(1500L * (1L shl attempt), 8000L)
                val jitter = Random.nextLong(0L, 500L)
                delay(retryAfterMs ?: (backoff + jitter))
            }
        }
        throw ExtractionFailure.network(
            "network error for ${ExtractorKit.redactUrl(url)} after ${retries + 1} tries: $lastError",
        )
    }

    /**
     * Riyadh dates to search for a match, in order: today, yesterday,
     * tomorrow. A match crossing midnight (or listed under the neighbouring
     * day) is found explicitly instead of falling back to a wrong match
     * (audit 6). Pure and testable.
     */
    internal fun riyadhDateWindow(nowMs: Long = System.currentTimeMillis()): List<String> {
        val tz = TimeZone.getTimeZone("Asia/Riyadh")
        return listOf(0, -1, 1).map { offset ->
            val cal = Calendar.getInstance(tz)
            cal.timeInMillis = nowMs
            cal.add(Calendar.DAY_OF_MONTH, offset)
            "%04d-%02d-%02d".format(
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
            )
        }
    }

    internal fun extractMk(watchUrl: String): String {
        val u = URL(watchUrl)
        val q = ExtractorKit.htmlUnescape(u.query.orEmpty())
        for (key in listOf("mk", "key", "m")) {
            val m = Regex("[?&]$key=([^&]+)").find("?$q")
            if (m != null) {
                // Entity-decode (&amp; in scraped links) and percent-decode
                // without turning '+' into a space (audit 25/26).
                return ExtractorKit.percentDecode(ExtractorKit.htmlUnescape(m.groupValues[1]))
            }
        }
        val m2 = Regex("[?&](?:mk|key)=([A-Za-z0-9_\\-]+)").find(watchUrl)
        if (m2 != null) return m2.groupValues[1]
        // Never echo the watch_url: it carries the token (audit 28).
        throw ExtractionFailure.parseFailed("no mk token in watch_url")
    }

    private suspend fun fetchMatches(date: String): List<JSONObject> {
        val url = ExtractorKit.withQueryParam(
            ExtractorKit.withQueryParam(
                ExtractorKit.withQueryParam("$SITE/api/v1/matches", "date", date),
                "scope", "all",
            ),
            "lang", "ar",
        )
        val (code, body) = http(url, mapOf("Accept" to "application/json"))
        if (code != 200) throw ExtractionFailure.network("matches endpoint returned HTTP $code")
        val j = JSONObject(body)
        var data: Any? = j.opt("data")
        if (data == null) data = j
        if (data is JSONObject) data = data.opt("matches") ?: data
        if (data !is org.json.JSONArray) {
            throw ExtractionFailure.parseFailed("unexpected matches payload shape")
        }
        val out = mutableListOf<JSONObject>()
        for (i in 0 until data.length()) out.add(data.getJSONObject(i))
        return out
    }

    private suspend fun fetchWatchCard(mk: String): JSONObject {
        val url = ExtractorKit.withQueryParam("$SITE/api/public/watch-card", "key", mk)
        val (code, body) = http(url, mapOf("Accept" to "application/json"))
        if (code != 200) throw ExtractionFailure.network("watch-card HTTP $code")
        val j = JSONObject(body)
        if (!j.optBoolean("success", false)) {
            throw ExtractionFailure.parseFailed("watch-card not successful")
        }
        return j.optJSONObject("watch")
            ?: throw ExtractionFailure.parseFailed("watch-card has no watch object")
    }

    private suspend fun fetchPlayerToken(playerUrl: String, referer: String?): String {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "text/html,application/xhtml+xml,*/*"
        referer?.let { headers["Referer"] = it }
        val (code, body) = http(playerUrl, headers)
        if (code != 200) {
            throw ExtractionFailure.network("player page HTTP $code")
        }
        return parsePlayerToken(body)
            ?: throw ExtractionFailure.parseFailed(
                "majed-player-authorization meta not found in player page",
            )
    }

    internal fun parsePlayerToken(html: String): String? {
        // Attribute-order independent (audit 18).
        for (attrs in ExtractorKit.tagAttrs(html, "meta")) {
            if (ExtractorKit.attr(attrs, "name") == "majed-player-authorization") {
                ExtractorKit.attr(attrs, "content")?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return null
    }

    /**
     * stream.php endpoint for a player page. A path ending in '/' or in a
     * bare segment ("/v2") is a directory; a path ending in a file
     * ("/player.php") resolves against its directory — the old code treated
     * the file as a directory ("/player.php/api/stream.php", audit 23).
     * Port and scheme are preserved via real URL resolution.
     */
    internal fun streamEndpoint(playerUrl: String?): String {
        if (playerUrl.isNullOrBlank()) return "$PLAYER/v2/api/stream.php"
        val clean = playerUrl.substringBefore('?').substringBefore('#')
        val u = URL(clean)
        val lastSegment = u.path.substringAfterLast('/')
        val base = if (u.path.endsWith("/") || !lastSegment.contains('.')) {
            if (u.path.endsWith("/")) clean else "$clean/"
        } else {
            clean
        }
        return URL(URL(base), "api/stream.php").toString()
    }

    private suspend fun fetchStreamInfo(token: String, channel: String, playerUrl: String?): JSONObject {
        // The player is served under a path (possibly /v2/); its API is relative
        // to that page: ./api/stream.php. Derive the endpoint from playerUrl so we
        // hit the correct (versioned) API, falling back to /v2/api/stream.php.
        val endpoint = ExtractorKit.withQueryParam(streamEndpoint(playerUrl), "id", channel)
        val (code, body) = http(
            endpoint,
            mapOf("X-Player-Authorization" to token, "Accept" to "application/json"),
        )
        if (code != 200) {
            // Status only — never the response body (audit 28).
            throw ExtractionFailure.network("stream.php HTTP $code")
        }
        val env = JSONObject(body)
        if (!(env.optString("v") == "1" && env.optString("alg") == "A256GCM"
                && env.optString("iv").isNotBlank() && env.optString("tag").isNotBlank()
                && env.optString("data").isNotBlank())
        ) {
            throw ExtractionFailure.parseFailed(
                "unexpected stream envelope: ${env.keys().asSequence().toList()}",
            )
        }
        val key = MessageDigest.getInstance("SHA-256").digest((KDF_PREFIX + "|" + token).toByteArray())
        val iv = b64uDecode(env.getString("iv"))
        val data = b64uDecode(env.getString("data"))
        val tag = b64uDecode(env.getString("tag"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(KDF_PREFIX.toByteArray())
        val plain = cipher.doFinal(data + tag)
        return JSONObject(String(plain))
    }

    suspend fun resolveMatch(
        matchId: String,
        serverId: String? = null,
        preferredServerLabel: String? = null,
    ): MajedResolution = withContext(Dispatchers.IO) {
        // Exact id match only, searching today/yesterday/tomorrow (Riyadh).
        // The old fallback silently played the first match with a watch_url
        // when the id was absent — wrong content with no error (audit 6).
        var match: JSONObject? = null
        val searched = mutableListOf<String>()
        for (date in riyadhDateWindow()) {
            searched += date
            match = fetchMatches(date).firstOrNull { it.optString("id") == matchId }
            if (match != null) break
        }
        val found = match ?: throw ExtractionFailure.notFound(
            "المباراة غير موجودة في قائمة اليوم أو الأمس أو الغد — ربما انتهت أو تغيّر رابطها.",
            "match id $matchId not found on ${searched.joinToString(",")}",
        )
        val watchUrl = found.optString("watch_url")
        if (watchUrl.isBlank() || !ExtractorKit.isHttpUrl(watchUrl)) {
            throw ExtractionFailure.noServers("no watch_url for this match")
        }
        val mk = extractMk(watchUrl)
        val watch = fetchWatchCard(mk)
        val rawServers = (watch.optJSONArray("servers") ?: org.json.JSONArray()).let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
                .filter { it.optBoolean("enabled", true) }
        }
        if (rawServers.isEmpty()) throw ExtractionFailure.noServers("no enabled servers in watch-card")

        val serverOptions = rawServers.mapIndexed { idx, srv ->
            // API id when present (it is what deep links persist); otherwise a
            // stable hash of the player URL, never the position (audit 16).
            val id = srv.optString("id").ifBlank {
                ExtractorKit.stableId("srv", srv.optString("url"))
            }
            val name = srv.optString("name").ifBlank { "Server ${idx + 1}" }
            val quality = srv.optString("quality").trim()
            val label = if (quality.isNotBlank() && quality != "تلقائي" && !name.contains(quality)) {
                "$name ($quality)"
            } else {
                name
            }
            ServerOption(id = id, label = label)
        }

        val chosenIndex = when {
            !serverId.isNullOrBlank() -> {
                // Explicit pick: no silent fallback to server 0 (audit 16).
                val foundIdx = serverOptions.indexOfFirst { it.id == serverId }
                if (foundIdx < 0) throw ExtractionFailure.selectedServerMissing()
                foundIdx
            }
            !preferredServerLabel.isNullOrBlank() -> {
                val foundIdx = serverOptions.indexOfFirst {
                    it.label.equals(preferredServerLabel, ignoreCase = true)
                }
                if (foundIdx >= 0) foundIdx else {
                    val def = rawServers.indexOfFirst { it.optBoolean("is_default", false) }
                    if (def >= 0) def else 0
                }
            }
            else -> {
                val def = rawServers.indexOfFirst { it.optBoolean("is_default", false) }
                if (def >= 0) def else 0
            }
        }

        val srv = rawServers[chosenIndex]
        val chosenOption = serverOptions[chosenIndex]
        val playerUrl = srv.optString("url")
        if (!ExtractorKit.isHttpUrl(playerUrl)) {
            throw ExtractionFailure.parseFailed("player url is not http(s)")
        }
        val q = URL(playerUrl).query.orEmpty()
        val channelRaw = Regex("[?&](?:channel|id)=([^&]+)").find("?$q")?.groupValues?.get(1)
            ?: throw ExtractionFailure.parseFailed("no channel in player url")
        val channel = ExtractorKit.percentDecode(ExtractorKit.htmlUnescape(channelRaw))
        val referer = (ExtractorKit.originOf(watchUrl) ?: SITE) + "/"
        val token = fetchPlayerToken(playerUrl, referer)
        val info = fetchStreamInfo(token, channel, playerUrl)
        val url = info.optString("url")
        if (url.isBlank() || !ExtractorKit.isHttpUrl(url)) {
            throw ExtractionFailure.parseFailed("decrypted payload has no http(s) url")
        }
        val channelName = (info.optJSONObject("channel")?.optString("name"))?.ifBlank { null }
        val stream = MajedStream(
            url = url,
            userAgent = UA,
            referer = (ExtractorKit.originOf(playerUrl) ?: PLAYER) + "/",
            channelName = channelName,
        )
        MajedResolution(stream = stream, servers = serverOptions, chosenServer = chosenOption)
    }

    suspend fun resolveMatchLegacy(matchId: String): MajedStream = resolveMatch(matchId).stream
}
