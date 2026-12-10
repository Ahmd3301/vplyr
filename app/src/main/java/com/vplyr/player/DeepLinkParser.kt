package com.vplyr.player

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

data class PlaylistItem(
    val title: String,
    val src: String,
    val youtubeIndex: Int? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val drmKey: String? = null,
    val drmKid: String? = null,
    val extractor: String? = null,
    val pageUrl: String? = null,
    val server: String? = null,
    val series: SeriesRef? = null,
    val live: Boolean = false,
    /** "dash" or "hls" when this is a finished download played from the device cache. */
    val offlineKind: String? = null,
)

data class SeriesRef(
    val seasonNum: Int,
    val epNum: Int? = null,
    val pageUrl: String = "",
)

fun PlaylistItem.isExtractorItem(): Boolean =
    !extractor.isNullOrBlank() && !pageUrl.isNullOrBlank()

fun PlaylistItem.isYoutubeItem(): Boolean = isYoutubeUrl(src)

fun PlaylistItem.isYoutubePlaylist(): Boolean =
    isYoutubeUrl(src) && (src.contains("list=", ignoreCase = true) || src.contains("/playlist", ignoreCase = true))

fun isYoutubeUrl(src: String): Boolean {
    val lower = src.lowercase()
    return lower.contains("youtube.com") || lower.contains("youtu.be")
}

private val YOUTUBE_HOSTS = setOf(
    "youtube.com",
    "www.youtube.com",
    "m.youtube.com",
    "music.youtube.com",
    "youtu.be",
)

fun isYoutubeHost(host: String?): Boolean =
    host?.lowercase() in YOUTUBE_HOSTS

private val YOUTUBE_URL_IN_TEXT =
    Regex("""https?://\S*?(?:youtube\.com/\S*|youtu\.be/\S*)""", RegexOption.IGNORE_CASE)

/** Extracts the first YouTube watch/share URL from shared text, if any. */
fun extractYoutubeUrl(text: String): String? =
    YOUTUBE_URL_IN_TEXT.find(text)?.value?.trimEnd('.', ',', ')', ']', '"', '\'')

sealed class DeepLinkResult {
    data class Success(val items: List<PlaylistItem>) : DeepLinkResult()
    data class Error(val message: String) : DeepLinkResult()
}

object DeepLinkParser {
    fun parse(dataParam: String?): DeepLinkResult {
        if (dataParam.isNullOrBlank()) {
            return DeepLinkResult.Error("Missing data parameter")
        }

        return try {
            val decoded = String(decodeBase64(dataParam), Charsets.UTF_8).trim()
            if (decoded.startsWith("{")) {
                parseV2(JSONObject(decoded))
            } else if (decoded.startsWith("[")) {
                parseLegacy(JSONArray(decoded))
            } else {
                DeepLinkResult.Error("Unsupported payload: must start with [ or {")
            }
        } catch (e: Exception) {
            DeepLinkResult.Error(e.message ?: "Failed to parse deep link")
        }
    }

    private fun parseLegacy(jsonArray: JSONArray): DeepLinkResult {
        if (jsonArray.length() == 0) {
            return DeepLinkResult.Error("Empty playlist")
        }

        val items = buildList {
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                parseItem(obj)?.let { add(it) }
            }
        }

        if (items.isEmpty()) {
            return DeepLinkResult.Error("No valid playlist entries")
        }

        return DeepLinkResult.Success(items)
    }

    private fun parseV2(root: JSONObject): DeepLinkResult {
        val itemsArray = root.optJSONArray("items")
            ?: return DeepLinkResult.Error("V2 requires non-empty items array")
        if (itemsArray.length() == 0) {
            return DeepLinkResult.Error("V2 requires non-empty items array")
        }

        val items = buildList {
            for (i in 0 until itemsArray.length()) {
                val obj = itemsArray.getJSONObject(i)
                parseItem(obj)?.let { add(it) }
            }
        }

        if (items.isEmpty()) {
            return DeepLinkResult.Error("No valid playlist entries")
        }

        return DeepLinkResult.Success(items)
    }

    private fun parseItem(obj: JSONObject): PlaylistItem? {
        val title = obj.optString("title", "Untitled")
        val src = obj.optString("src", "")
        val extractor = obj.optString("extractor", "").ifBlank { null }
        val pageUrl = obj.optString("pageUrl", "").ifBlank { null }
        if (src.isBlank() && (extractor == null || pageUrl == null)) {
            return null
        }
        val headers = buildMap {
            val h = obj.optJSONObject("headers") ?: return@buildMap
            for (key in h.keys()) {
                put(key, h.optString(key, ""))
            }
        }
        var drmKey: String? = null
        var drmKid: String? = null
        val drm = obj.optJSONObject("drm")
        if (drm != null) {
            val scheme = drm.optString("scheme", "clearkey")
            if (!scheme.equals("clearkey", ignoreCase = true)) {
                throw IllegalArgumentException("Unsupported drm.scheme: $scheme")
            }
            drmKey = drm.optString("key", "").ifBlank { null }
            drmKid = drm.optString("kid", "").ifBlank { null }
            if (drmKey == null || drmKid == null) {
                throw IllegalArgumentException("V2 clearkey requires drm.key and drm.kid")
            }
        }
        return PlaylistItem(
            title = title,
            src = src,
            userAgent = obj.optString("userAgent", "").ifBlank { null },
            referer = obj.optString("referer", "").ifBlank { null },
            headers = headers,
            drmKey = drmKey,
            drmKid = drmKid,
            extractor = extractor,
            pageUrl = pageUrl,
            server = obj.optString("server", "").ifBlank { null },
            live = obj.optBoolean("live", false),
        )
    }

    fun playlistItemToJson(item: PlaylistItem): JSONObject =
        JSONObject().apply {
            put("title", item.title)
            put("src", item.src)
            item.userAgent?.let { put("userAgent", it) }
            item.referer?.let { put("referer", it) }
            if (item.headers.isNotEmpty()) {
                put("headers", JSONObject(item.headers))
            }
            if (item.drmKey != null && item.drmKid != null) {
                put("drm", JSONObject().put("scheme", "clearkey").put("key", item.drmKey).put("kid", item.drmKid))
            }
            item.extractor?.let { put("extractor", it) }
            item.pageUrl?.let { put("pageUrl", it) }
            item.server?.let { put("server", it) }
        }

    fun decodeBase64(input: String): ByteArray {
        val sanitized = input.replace(' ', '+').trim()
            .replace('-', '+')
            .replace('_', '/')
            .let { it + "=".repeat((4 - it.length % 4) % 4) }
        return try {
            Base64.decode(sanitized, Base64.DEFAULT)
        } catch (e: Throwable) {
            java.util.Base64.getDecoder().decode(sanitized)
        }
    }
}
