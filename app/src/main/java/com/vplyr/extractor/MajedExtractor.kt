package com.vplyr.extractor

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun b64uDecode(s: String): ByteArray {
        val pad = "=".repeat((4 - s.length % 4) % 4)
        return Base64.decode((s + pad).replace('-', '+').replace('_', '/'), Base64.DEFAULT)
    }

    private fun http(url: String, headers: Map<String, String> = emptyMap(), timeoutSec: Int = 12, retries: Int = 4): Pair<Int, String> {
        val hdrs = LinkedHashMap<String, String>()
        hdrs["User-Agent"] = UA
        hdrs["Accept"] = "*/*"
        hdrs["Connection"] = "close"
        hdrs.putAll(headers)
        var last: Exception? = null
        for (attempt in 0..retries) {
            try {
                val req = Request.Builder().url(url).get().apply { hdrs.forEach { (k, v) -> header(k, v) } }.build()
                client.newCall(req).execute().use { res ->
                    val body = res.body?.string().orEmpty()
                    if (res.code == 429 || res.code in 500..599) {
                        last = IllegalStateException("HTTP ${res.code}")
                    } else {
                        return res.code to body
                    }
                }
            } catch (e: Exception) {
                last = e
            }
            if (attempt < retries) {
                Thread.sleep(minOf((1.5 * (1L shl attempt)).toLong() * 1000L, 8000L))
            }
        }
        throw IllegalStateException("network error for $url after ${retries + 1} tries: ${last?.message}")
    }

    private fun todayRiyadh(): String {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("Asia/Riyadh"))
        val y = cal.get(java.util.Calendar.YEAR)
        val m = cal.get(java.util.Calendar.MONTH) + 1
        val d = cal.get(java.util.Calendar.DAY_OF_MONTH)
        return "%04d-%02d-%02d".format(y, m, d)
    }

    private fun teamName(t: Any?): String = when (t) {
        is org.json.JSONObject -> t.optString("name").ifBlank { t.optString("short_name").ifBlank { "?" } }
        is org.json.JSONArray -> t.toString()
        null -> "?"
        else -> t.toString()
    }

    private fun extractMk(watchUrl: String): String {
        val u = URL(watchUrl)
        val q = u.query.orEmpty()
        for (key in listOf("mk", "key", "m")) {
            val m = Regex("[?&]$key=([^&]+)").find("?$q")
            if (m != null) return m.groupValues[1]
        }
        val m2 = Regex("[?&](?:mk|key)=([A-Za-z0-9_\\-]+)").find(watchUrl)
        if (m2 != null) return m2.groupValues[1]
        throw IllegalStateException("no mk token in watch_url: $watchUrl")
    }

    private fun fetchMatches(date: String): List<org.json.JSONObject> {
        val url = "$SITE/api/v1/matches?date=$date&scope=all&lang=ar"
        val (code, body) = http(url, mapOf("Accept" to "application/json"))
        if (code != 200) throw IllegalStateException("matches endpoint returned HTTP $code")
        val j = JSONObject(body)
        var data: Any? = j.opt("data")
        if (data == null) data = j
        if (data is JSONObject) data = data.opt("matches") ?: data
        if (data !is org.json.JSONArray) throw IllegalStateException("unexpected matches payload shape")
        val out = mutableListOf<org.json.JSONObject>()
        for (i in 0 until data.length()) out.add(data.getJSONObject(i))
        return out
    }

    private fun fetchWatchCard(mk: String): JSONObject {
        val (code, body) = http("$SITE/api/public/watch-card?key=$mk", mapOf("Accept" to "application/json"))
        if (code != 200) throw IllegalStateException("watch-card HTTP $code")
        val j = JSONObject(body)
        if (!j.optBoolean("success", false)) throw IllegalStateException("watch-card not successful")
        val watch = j.optJSONObject("watch") ?: throw IllegalStateException("watch-card has no watch object")
        return watch
    }

    private fun fetchPlayerToken(playerUrl: String, referer: String?): String {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "text/html,application/xhtml+xml,*/*"
        referer?.let { headers["Referer"] = it }
        val (code, body) = http(playerUrl, headers)
        if (code != 200) throw IllegalStateException("player page HTTP $code (Referer required: $referer)")
        val authRe = Regex("""<meta[^>]+name=["']majed-player-authorization["'][^>]*content=["']([^"']+)["']""")
        val authReAlt = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]*name=["']majed-player-authorization["']""")
        val m = authRe.find(body) ?: authReAlt.find(body)
            ?: throw IllegalStateException("majed-player-authorization meta not found in player page")
        return m.groupValues[1]
    }

    private fun fetchStreamInfo(token: String, channel: String, playerUrl: String?): JSONObject {
        // The player is served under a path (possibly /v2/); its API is relative
        // to that page: ./api/stream.php. Derive the endpoint from playerUrl so we
        // hit the correct (versioned) API, falling back to /v2/api/stream.php.
        val endpoint = if (!playerUrl.isNullOrBlank()) {
            val u = java.net.URL(playerUrl)
            val base = u.path.let { p ->
                if (p.endsWith("/")) p else "$p/"
            }
            "${u.protocol}://${u.host}$base" + "api/stream.php"
        } else {
            "$PLAYER/v2/api/stream.php"
        }
        val (code, body) = http("$endpoint?id=$channel",
            mapOf("X-Player-Authorization" to token, "Accept" to "application/json"))
        if (code != 200) throw IllegalStateException("stream.php HTTP $code: ${body.take(160)}")
        val env = JSONObject(body)
        if (!(env.optString("v") == "1" && env.optString("alg") == "A256GCM"
                && env.optString("iv").isNotBlank() && env.optString("tag").isNotBlank()
                && env.optString("data").isNotBlank())) {
            throw IllegalStateException("unexpected stream envelope: ${env.keys().asSequence().toList()}")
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
        val date = todayRiyadh()
        val matches = fetchMatches(date)
        val match = matches.firstOrNull { it.optString("id") == matchId }
            ?: matches.firstOrNull { !it.optString("watch_url").isNullOrBlank() }
            ?: throw IllegalStateException("match id $matchId not found on this date")
        val watchUrl = match.optString("watch_url")
        if (watchUrl.isBlank()) throw IllegalStateException("no stream for this match")
        val mk = extractMk(watchUrl)
        val watch = fetchWatchCard(mk)
        val rawServers = (watch.optJSONArray("servers") ?: org.json.JSONArray()).let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optBoolean("enabled", true) }
        }
        if (rawServers.isEmpty()) throw IllegalStateException("no enabled servers in watch-card")

        val serverOptions = rawServers.mapIndexed { idx, srv ->
            val id = srv.optString("id").ifBlank { "srv_$idx" }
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
                val found = rawServers.indexOfFirst { it.optString("id") == serverId }
                if (found >= 0) found else 0
            }
            !preferredServerLabel.isNullOrBlank() -> {
                val found = serverOptions.indexOfFirst { it.label.equals(preferredServerLabel, ignoreCase = true) }
                if (found >= 0) found else {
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
        val playerUrl = srv.getString("url")
        val q = URL(playerUrl).query.orEmpty()
        val channel = Regex("[?&](?:channel|id)=([^&]+)").find("?$q")?.groupValues?.get(1)
            ?: throw IllegalStateException("no channel in player url")
        val wu = URL(watchUrl)
        val referer = "${wu.protocol}://${wu.host}/"
        val token = fetchPlayerToken(playerUrl, referer)
        val info = fetchStreamInfo(token, channel, playerUrl)
        val url = info.optString("url")
        if (url.isBlank()) throw IllegalStateException("decrypted payload has no url")
        val channelName = (info.optJSONObject("channel")?.optString("name"))?.ifBlank { null }
        val stream = MajedStream(url = url, userAgent = UA, referer = "https://player.majed-koora.live/", channelName = channelName)
        MajedResolution(stream = stream, servers = serverOptions, chosenServer = chosenOption)
    }

    suspend fun resolveMatchLegacy(matchId: String): MajedStream = resolveMatch(matchId).stream
}
