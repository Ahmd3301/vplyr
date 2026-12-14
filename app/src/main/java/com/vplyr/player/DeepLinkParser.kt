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
    // A deep link is an unauthenticated command channel: any app or web page
    // can hand us one. Everything below is therefore bounded and validated
    // before it can make the device fetch a URL or drive an extractor.
    // HMAC signing would need the sending bot to sign payloads; until that
    // coordination happens these caps/allowlists are the mitigation.
    private const val MAX_DATA_CHARS = 512 * 1024
    private const val MAX_DECODED_BYTES = 384 * 1024
    private const val MAX_ITEMS = 200
    private const val MAX_TITLE_CHARS = 500
    private const val MAX_URL_CHARS = 8192
    private const val MAX_HEADER_COUNT = 16
    private const val MAX_HEADER_NAME_CHARS = 64
    private const val MAX_HEADER_VALUE_CHARS = 2048
    private const val MAX_FIELD_CHARS = 2048

    /** Extractors a deep link may name. Anything else is an explicit error. */
    val KNOWN_EXTRACTORS = setOf("faselhd", "topcinema", "egydead", "krmzy", "majed", "ostora")

    /**
     * Headers a deep link may never set: hop-by-hop/framing headers break the
     * HTTP stack, Host enables virtual-host confusion, and Cookie/Authorization
     * would let a link make the device present credentials to a third party.
     * Referer/User-Agent have dedicated fields and stay allowed via headers too.
     */
    private val BLOCKED_HEADERS = setOf(
        "host", "content-length", "connection", "transfer-encoding", "te",
        "trailer", "upgrade", "proxy-authorization", "proxy-connection",
        "cookie", "authorization", "range", "accept-encoding",
    )

    fun parse(dataParam: String?): DeepLinkResult {
        if (dataParam.isNullOrBlank()) {
            return DeepLinkResult.Error("Missing data parameter")
        }
        if (dataParam.length > MAX_DATA_CHARS) {
            return DeepLinkResult.Error("Deep link payload too large")
        }

        return try {
            val bytes = decodeBase64(dataParam)
            if (bytes.size > MAX_DECODED_BYTES) {
                return DeepLinkResult.Error("Deep link payload too large")
            }
            val decoded = String(bytes, Charsets.UTF_8).trim()
            when {
                decoded.startsWith("{") -> parseV2(JSONObject(decoded))
                decoded.startsWith("[") -> parseLegacy(JSONArray(decoded))
                else -> DeepLinkResult.Error("Unsupported payload: must start with [ or {")
            }
        } catch (e: IllegalArgumentException) {
            // Validation messages are ours and carry no payload values.
            DeepLinkResult.Error(e.message ?: "Invalid deep link")
        } catch (e: Exception) {
            DeepLinkResult.Error("Failed to parse deep link")
        }
    }

    private fun parseLegacy(jsonArray: JSONArray): DeepLinkResult {
        if (jsonArray.length() == 0) {
            return DeepLinkResult.Error("Empty playlist")
        }
        if (jsonArray.length() > MAX_ITEMS) {
            return DeepLinkResult.Error("Playlist too large")
        }
        val items = buildList {
            for (i in 0 until jsonArray.length()) {
                parseItem(jsonArray.getJSONObject(i))?.let { add(it) }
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
        if (itemsArray.length() > MAX_ITEMS) {
            return DeepLinkResult.Error("Playlist too large")
        }
        val items = buildList {
            for (i in 0 until itemsArray.length()) {
                parseItem(itemsArray.getJSONObject(i))?.let { add(it) }
            }
        }
        if (items.isEmpty()) {
            return DeepLinkResult.Error("No valid playlist entries")
        }
        return DeepLinkResult.Success(items)
    }

    private fun parseItem(obj: JSONObject): PlaylistItem? {
        val title = obj.optString("title", "Untitled").take(MAX_TITLE_CHARS)
        val src = obj.optString("src", "").trim()
        val extractor = obj.optString("extractor", "").trim().lowercase().ifBlank { null }
        val pageUrl = obj.optString("pageUrl", "").trim().ifBlank { null }
        if (src.isBlank() && (extractor == null || pageUrl == null)) {
            return null
        }
        if (extractor != null && extractor !in KNOWN_EXTRACTORS) {
            throw IllegalArgumentException("Unknown extractor in deep link")
        }
        if (src.isNotBlank()) requireFetchableUrl(src, "src")
        if (pageUrl != null) {
            // Majed/Ostora pageUrls are bare numeric ids, not URLs.
            if ((extractor == "majed" || extractor == "ostora") && pageUrl.all { it.isDigit() }) {
                if (pageUrl.length > 32) throw IllegalArgumentException("Invalid pageUrl in deep link")
            } else {
                requireFetchableUrl(pageUrl, "pageUrl")
            }
        }
        val headers = parseHeaders(obj.optJSONObject("headers"))
        var drmKey: String? = null
        var drmKid: String? = null
        val drm = obj.optJSONObject("drm")
        if (drm != null) {
            val scheme = drm.optString("scheme", "clearkey")
            if (!scheme.equals("clearkey", ignoreCase = true)) {
                throw IllegalArgumentException("Unsupported drm.scheme in deep link")
            }
            drmKey = drm.optString("key", "").trim().ifBlank { null }
            drmKid = drm.optString("kid", "").trim().ifBlank { null }
            if (drmKey == null || drmKid == null) {
                throw IllegalArgumentException("V2 clearkey requires drm.key and drm.kid")
            }
            if (drmKey.length > 128 || drmKid.length > 128) {
                throw IllegalArgumentException("Invalid drm material in deep link")
            }
        }
        return PlaylistItem(
            title = title,
            src = src,
            userAgent = boundedField(obj, "userAgent"),
            referer = boundedField(obj, "referer")?.also { requireFetchableUrl(it, "referer") },
            headers = headers,
            drmKey = drmKey,
            drmKid = drmKid,
            extractor = extractor,
            pageUrl = pageUrl,
            server = obj.optString("server", "").trim().take(256).ifBlank { null },
            live = obj.optBoolean("live", false),
        )
    }

    private fun boundedField(obj: JSONObject, name: String): String? {
        val value = obj.optString(name, "").trim().ifBlank { return null }
        if (value.length > MAX_FIELD_CHARS || value.any { it == '\r' || it == '\n' }) {
            throw IllegalArgumentException("Invalid $name in deep link")
        }
        return value
    }

    private fun parseHeaders(h: JSONObject?): Map<String, String> {
        if (h == null) return emptyMap()
        if (h.length() > MAX_HEADER_COUNT) {
            throw IllegalArgumentException("Too many headers in deep link")
        }
        return buildMap {
            for (key in h.keys()) {
                val name = key.trim()
                val value = h.optString(key, "").trim()
                if (name.isEmpty() || name.length > MAX_HEADER_NAME_CHARS ||
                    !name.all { it.isLetterOrDigit() || it == '-' || it == '_' }
                ) {
                    throw IllegalArgumentException("Invalid header name in deep link")
                }
                if (name.lowercase() in BLOCKED_HEADERS) continue
                if (value.length > MAX_HEADER_VALUE_CHARS ||
                    value.any { it == '\r' || it == '\n' }
                ) {
                    throw IllegalArgumentException("Invalid header value in deep link")
                }
                if (value.isNotEmpty()) put(name, value)
            }
        }
    }

    /**
     * Only http/https URLs with a public host may be fetched on a deep link's
     * say-so. http stays allowed for direct streams (some CDNs are still
     * cleartext-only and the manifest already permits cleartext), but an
     * https URL may never be downgraded by a redirect — that is enforced in
     * the data sources. Literal private/loopback hosts are refused so a link
     * cannot aim the device at LAN services; DNS rebinding to a private
     * address behind a public name is not detectable here.
     */
    internal fun requireFetchableUrl(url: String, field: String) {
        if (url.length > MAX_URL_CHARS) {
            throw IllegalArgumentException("Invalid $field in deep link")
        }
        // Legacy ClearKey suffix: validate the URL part only.
        val clean = url.substringBefore("###")
        val schemeEnd = clean.indexOf("://")
        if (schemeEnd <= 0) throw IllegalArgumentException("Invalid $field in deep link")
        val scheme = clean.substring(0, schemeEnd).lowercase()
        if (scheme != "https" && scheme != "http") {
            throw IllegalArgumentException("Unsupported URL scheme in deep link")
        }
        val authority = clean.substring(schemeEnd + 3)
            .substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.contains('@')) {
            throw IllegalArgumentException("Invalid $field in deep link")
        }
        val host = authority.substringBefore(':').trim('[', ']').lowercase()
        if (host.isEmpty() || isPrivateHost(host)) {
            throw IllegalArgumentException("Refused non-public host in deep link")
        }
    }

    internal fun isPrivateHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal")) return true
        if (host == "::1" || host.startsWith("fe80:") || host.startsWith("fc") && host.contains(':') ||
            host.startsWith("fd") && host.contains(':')
        ) return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
            val octets = parts.map { it.toIntOrNull() ?: return true }
            if (octets.any { it > 255 }) return true
            val (a, b) = octets[0] to octets[1]
            return a == 0 || a == 10 || a == 127 ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
                (a == 169 && b == 254) || (a == 100 && b in 64..127) || a >= 224
        }
        // Bare integer / hex IP forms (2130706433, 0x7f000001) resolve as IPs
        // in some stacks; a real hostname never looks like that.
        if (host.all { it.isDigit() }) return true
        if (host.startsWith("0x") && host.drop(2).all { Character.digit(it, 16) >= 0 }) return true
        return false
    }

    /**
     * Bot watch links redirect to vplyr://open?ostora=<id> (no data blob).
     * Returns the validated numeric Ostora category id, or null.
     */
    fun parseOstoraId(raw: String?): String? {
        val id = raw?.trim().orEmpty()
        return if (id.isNotEmpty() && id.length <= 32 && id.all { it.isDigit() }) id else null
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
