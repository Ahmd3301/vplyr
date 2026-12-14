package com.vplyr.extractor

import com.vplyr.main.OstoraConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Ostora (الأسطورة) extractor.
 *
 * The bot hands the app `vplyr://open?ostora=<id>`; the id is an Ostora
 * category id whose items are the episodes (verified live for 7083:
 * data.type="streams", 30 items, newest first). Each episode item carries
 * a direct HLS `source` (.../redirect.m3u8), a `download` mirror and the
 * playback `agent` UA. Protocol constants come from Settings via
 * [OstoraConfig] so a rotated mirror/key needs no rebuild.
 *
 * pageUrl convention (like Majed's bare match id): describe/loadSeason take
 * the bare numeric category id; EpisodeRef.pageUrl is "<categoryId>/<itemId>"
 * so resolveStream can refetch on a cold extractor (download flow).
 */
class OstoraExtractor(
    private val config: () -> OstoraConfig,
) : Extractor {
    override val id: String = "ostora"

    data class OstoraEpisode(
        val itemId: String,
        val name: String,
        val epNum: Int,
        val source: String,
        val download: String,
        val agent: String,
    )

    @Volatile
    private var cacheCategoryId: String = ""

    @Volatile
    private var cacheEpisodes: List<OstoraEpisode> = emptyList()

    @Volatile
    private var cacheName: String = ""

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor {
        val categoryId = requireCategoryId(pageUrl)
        val (name, episodes) = loadCategory(categoryId)
        if (episodes.isEmpty()) {
            throw ExtractionFailure.notFound("لم يتم العثور على حلقات لهذا العمل في الأسطورة.")
        }
        return SeriesDescriptor(
            name = name,
            seasons = listOf(SeasonRef(num = 1, pageUrl = categoryId)),
        )
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        val categoryId = requireCategoryId(season.pageUrl)
        val (_, episodes) = loadCategory(categoryId)
        return episodes.map { ep ->
            EpisodeRef(seasonNum = 1, epNum = ep.epNum, pageUrl = "$categoryId/${ep.itemId}")
        }
    }

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        val item = episodeFor(ep) ?: return emptyList()
        val out = mutableListOf<ServerOption>()
        if (item.source.isNotBlank()) out += ServerOption("source", "الأسطورة")
        if (item.download.isNotBlank() && item.download != item.source) {
            out += ServerOption("download", "تحميل")
        }
        return out
    }

    override suspend fun resolveStream(
        ep: EpisodeRef,
        fetch: Fetcher,
        serverId: String?,
    ): StreamRef? {
        val item = episodeFor(ep)
            ?: throw ExtractionFailure.notFound("الحلقة غير موجودة في الأسطورة.")
        val url = when (serverId) {
            "download" -> item.download.ifBlank { item.source }
            else -> item.source.ifBlank { item.download }
        }
        if (url.isBlank()) throw ExtractionFailure.noServers()
        return StreamRef(
            url = url,
            userAgent = item.agent.ifBlank { null },
            referer = null,
        )
    }

    private fun requireCategoryId(raw: String): String {
        val id = raw.trim()
        if (id.isEmpty() || id.length > 32 || !id.all { it.isDigit() }) {
            throw ExtractionFailure.notFound("معرّف الأسطورة غير صالح.")
        }
        return id
    }

    private fun episodeFor(ep: EpisodeRef): OstoraEpisode? {
        val categoryId = ep.pageUrl.substringBefore('/').trim()
        val itemId = ep.pageUrl.substringAfter('/', "").trim()
        if (categoryId.isEmpty() || itemId.isEmpty()) return null
        val (_, episodes) = loadCategory(categoryId)
        return episodes.firstOrNull { it.itemId == itemId }
            ?: episodes.firstOrNull { it.epNum == ep.epNum }
    }

    /** Fetches (and caches) every page of a category; episodes sorted ascending. */
    private fun loadCategory(categoryId: String): Pair<String, List<OstoraEpisode>> {
        if (cacheCategoryId == categoryId && cacheEpisodes.isNotEmpty()) {
            return cacheName to cacheEpisodes
        }
        val cfg = config()
        var name = ""
        val items = mutableListOf<JSONObject>()
        var page = 1
        var totalPages = 1
        while (page <= minOf(MAX_PAGES, totalPages)) {
            val url = cfg.base.trimEnd('/') + "/category/" + categoryId + "?page=" + page
            val body = httpGet(url, cfg.ua)
                ?: throw ExtractionFailure.network("ostora http")
            val root = OstoraCrypto.decryptToJson(body, cfg.aesKey, cfg.aesIv)
                ?: throw ExtractionFailure.parseFailed("ostora decrypt")
            val data = root.optJSONObject("data")
                ?: throw ExtractionFailure.notFound("العمل غير موجود في الأسطورة.")
            if (name.isBlank()) name = data.optString("name").trim()
            val arr: JSONArray = data.optJSONArray("items") ?: JSONArray()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items += it }
            val pages = data.optJSONObject("pagination")?.optString("pages")?.toIntOrNull()
            totalPages = pages ?: if (arr.length() < PAGE_SIZE_HINT) 1 else page + 1
            if (arr.length() == 0) break
            page++
        }
        val episodes = mapEpisodes(items)
        cacheCategoryId = categoryId
        cacheName = name
        cacheEpisodes = episodes
        return name to episodes
    }

    private fun httpGet(url: String, ua: String): String? = try {
        val request = Request.Builder().url(url).header("User-Agent", ua).build()
        http.newCall(request).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val MAX_PAGES = 50
        private const val PAGE_SIZE_HINT = 400

        /**
         * Maps raw category items to episodes. Items arrive newest-first;
         * the episode number is read from the Arabic name ("الحلقة 30") when
         * present, else derived from position. Only items with a playable
         * source/download are kept. Sorted ascending for display.
         */
        fun mapEpisodes(items: List<JSONObject>): List<OstoraEpisode> {
            val playable = items.filter {
                it.optString("source").isNotBlank() || it.optString("download").isNotBlank()
            }
            val total = playable.size
            return playable.mapIndexed { index, obj ->
                val name = obj.optString("name").trim()
                val parsed = Regex("""\d+""").findAll(name).lastOrNull()?.value?.toIntOrNull()
                OstoraEpisode(
                    itemId = obj.optString("id").trim(),
                    name = name,
                    epNum = parsed ?: (total - index),
                    source = obj.optString("source").trim(),
                    download = obj.optString("download").trim(),
                    agent = obj.optString("agent").trim(),
                )
            }.filter { it.itemId.isNotEmpty() }
                .sortedBy { it.epNum }
        }
    }
}

/** AES-256-CBC response decryption, mirroring the reference decryptAES. */
object OstoraCrypto {
    fun decryptToJson(base64Body: String, keyHex: String, ivHex: String): JSONObject? = try {
        val raw = Base64.getDecoder().decode(base64Body.trim())
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(hexToBytes(keyHex), "AES"),
            IvParameterSpec(hexToBytes(ivHex)),
        )
        val plain = cipher.doFinal(raw)
        if (plain.isEmpty()) {
            null
        } else {
            // Manual PKCS7 strip, exactly like the reference implementation.
            val pad = plain[plain.size - 1].toInt() and 0xFF
            if (pad !in 1..16 || pad > plain.size) {
                null
            } else {
                JSONObject(String(plain, 0, plain.size - pad, Charsets.UTF_8))
            }
        }
    } catch (e: Exception) {
        null
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { i ->
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex" }
            ((hi shl 4) or lo).toByte()
        }
    }
}
