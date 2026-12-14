package com.vplyr.player

import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Works out what a stream actually is.
 *
 * Some sites serve an HLS master playlist from a URI with any extension at all,
 * ".css" being a common disguise. Media3's DefaultMediaSourceFactory only looks
 * at the URI extension, so such a link is built as a progressive source and
 * fails. A known extension still wins; anything else is settled by asking the
 * server and looking at the first bytes.
 *
 * The probe presents the same headers playback will (callers pass the item's
 * User-Agent/Referer/custom headers) and reads only a small range, so it is
 * as close to the real request as a sniff can be; a one-time-token CDN can
 * still be burned by any probe, which is why known extensions never probe.
 * Results are cached in a bounded, expiring cache keyed without the query
 * string, so signed tokens are not retained and a failed probe is retried
 * after a short negative TTL instead of misclassifying the stream forever.
 */
internal object StreamType {

    private const val MAX_CACHE_ENTRIES = 128
    private const val SUCCESS_TTL_MS = 30L * 60 * 1000
    private const val FAILURE_TTL_MS = 60L * 1000
    private const val MAX_REDIRECTS = 5

    private class Cached<T>(val value: T, val expiresAtMs: Long)

    /** Access-ordered, bounded, synchronized: safe from IO and main alike. */
    private class BoundedCache<T> {
        private val map = object : LinkedHashMap<String, Cached<T>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached<T>>): Boolean =
                size > MAX_CACHE_ENTRIES
        }

        @Synchronized
        fun get(key: String): T? {
            val hit = map[key] ?: return null
            if (hit.expiresAtMs < System.currentTimeMillis()) {
                map.remove(key)
                return null
            }
            return hit.value
        }

        @Synchronized
        fun put(key: String, value: T, ttlMs: Long) {
            map[key] = Cached(value, System.currentTimeMillis() + ttlMs)
        }
    }

    private val cache = BoundedCache<String>()
    private val liveCache = BoundedCache<Boolean>()

    /** Query strings carry signed tokens; classification only needs the path. */
    private fun cacheKey(uri: String): String =
        uri.substringBefore("###").substringBefore('?').substringBefore('#')

    /** The same desktop identity the player presents, so the probe is not refused. */
    private const val PROBE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val knownProgressive = listOf(
        ".mp4", ".m4v", ".mkv", ".webm", ".ts", ".mov", ".flv", ".avi", ".aac", ".mp3",
    )

    /** A MIME type from the extension alone, "" for a known progressive file, null when unknown. */
    private fun fromExtension(uri: String): String? {
        val path = uri.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") || path.contains("playlist.m3u8") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            knownProgressive.any { path.endsWith(it) } -> ""
            else -> null
        }
    }

    /**
     * The MIME type to force on the MediaItem, or null to leave Media3 to decide.
     * Safe to call from a coroutine: the network probe runs on IO.
     */
    suspend fun mimeTypeFor(uri: String, headers: Map<String, String> = emptyMap()): String? {
        fromExtension(uri)?.let { return it.ifEmpty { null } }
        cache.get(cacheKey(uri))?.let { return it.ifEmpty { null } }
        val sniffed = withContext(Dispatchers.IO) { sniff(uri, headers) }
        // "" means "probe failed or inconclusive": cache it only briefly.
        cache.put(cacheKey(uri), sniffed, if (sniffed.isEmpty()) FAILURE_TTL_MS else SUCCESS_TTL_MS)
        return sniffed.ifEmpty { null }
    }

    /** What this URI was classified as, in words, for an error message. */
    fun describe(uri: String): String = when {
        fromExtension(uri) == MimeTypes.APPLICATION_M3U8 -> "hls (extension)"
        fromExtension(uri) == MimeTypes.APPLICATION_MPD -> "dash (extension)"
        fromExtension(uri) == "" -> "progressive (extension)"
        cache.get(cacheKey(uri)) == MimeTypes.APPLICATION_M3U8 -> "hls (sniffed)"
        cache.get(cacheKey(uri)) == MimeTypes.APPLICATION_MPD -> "dash (sniffed)"
        cache.get(cacheKey(uri)) == "" -> "progressive (sniffed)"
        else -> "unknown (not probed)"
    }

    private fun sniff(uri: String, headers: Map<String, String>): String {
        val (type, body) = head(uri, headers) ?: return ""
        return when {
            type.contains("mpegurl") -> MimeTypes.APPLICATION_M3U8
            type.contains("dash+xml") -> MimeTypes.APPLICATION_MPD
            body.trimStart().startsWith("#EXTM3U") -> MimeTypes.APPLICATION_M3U8
            body.contains("<MPD") -> MimeTypes.APPLICATION_MPD
            else -> ""
        }
    }

    /**
     * True when this URI is an HLS playlist that is still growing, i.e. a live
     * channel. Follows one master-playlist hop to the first variant.
     *
     * A live playlist must never be served from the disk cache. A cached copy
     * keeps listing segments the CDN has already dropped, so playback runs to
     * the end of that window and then dies with an IO error - which is exactly
     * what a live stream stopping after twenty-odd seconds looks like.
     */
    suspend fun isLiveHls(uri: String, headers: Map<String, String> = emptyMap()): Boolean =
        withContext(Dispatchers.IO) {
            liveCache.get(cacheKey(uri)) ?: probeLive(uri, headers, 0).also {
                liveCache.put(cacheKey(uri), it, if (it) SUCCESS_TTL_MS else FAILURE_TTL_MS)
            }
        }

    private fun probeLive(uri: String, headers: Map<String, String>, depth: Int): Boolean {
        val (_, body) = head(uri, headers) ?: return false
        if (!body.trimStart().startsWith("#EXTM3U")) return false
        if (body.contains("#EXT-X-ENDLIST")) return false
        if (body.contains("#EXTINF")) return true
        if (depth >= 1) return false
        val variant = body.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?: return false
        val resolved = resolve(uri, variant)
        // A variant hop inherits headers only within the same host and scheme
        // class; never downgrade, never forward credentials cross-host.
        if (UrlShape.isDowngrade(uri, resolved)) return false
        val hopHeaders = if (UrlShape.isCrossHost(uri, resolved)) {
            UrlShape.withoutCredentials(headers)
        } else {
            headers
        }
        return probeLive(resolved, hopHeaders, depth + 1)
    }

    private fun resolve(base: String, relative: String): String = try {
        java.net.URI(base).resolve(relative).toString()
    } catch (t: Throwable) {
        base.substringBeforeLast('/') + "/" + relative
    }

    /**
     * First bytes of a URI, with the player's own headers, or null on any
     * failure. Redirects are followed manually so an https probe can never
     * be downgraded to cleartext and credential headers never cross hosts.
     */
    private fun head(uri: String, headers: Map<String, String>): Pair<String, String>? {
        var current = uri.substringBefore("###")
        var currentHeaders = headers
        repeat(MAX_REDIRECTS + 1) { hop ->
            var connection: HttpURLConnection? = null
            try {
                val scheme = UrlShape.schemeOf(current)
                if (scheme != "https" && scheme != "http") return null
                connection = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 4000
                    readTimeout = 4000
                    requestMethod = "GET"
                    setRequestProperty("Range", "bytes=0-4095")
                    setRequestProperty("Accept", "*/*")
                    if (currentHeaders.keys.none { it.equals("User-Agent", true) }) {
                        setRequestProperty("User-Agent", PROBE_UA)
                    }
                    currentHeaders.forEach { (k, v) ->
                        if (k.isNotBlank() && v.isNotBlank()) setRequestProperty(k, v)
                    }
                }
                val conn = connection
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return null
                    if (hop == MAX_REDIRECTS) return null
                    val next = resolve(current, location)
                    if (UrlShape.isDowngrade(current, next)) return null
                    if (UrlShape.isCrossHost(current, next)) {
                        currentHeaders = UrlShape.withoutCredentials(currentHeaders)
                    }
                    current = next
                    return@repeat
                }
                if (code !in 200..299) return null
                val type = conn.contentType?.lowercase().orEmpty()
                val body = runCatching {
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(4096)
                        val read = input.read(buffer)
                        if (read > 0) String(buffer, 0, read, Charsets.UTF_8) else ""
                    }
                }.getOrDefault("")
                return type to body
            } catch (t: Throwable) {
                return null
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
        return null
    }
}
