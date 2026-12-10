package com.vplyr.player

import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Works out what a stream actually is.
 *
 * Some sites serve an HLS master playlist from a URI with any extension at all,
 * ".css" being a common disguise. Media3's DefaultMediaSourceFactory only looks
 * at the URI extension, so such a link is built as a progressive source and
 * fails. A known extension still wins; anything else is settled by asking the
 * server and looking at the first bytes. The result is cached, so a playlist of
 * many items costs one request per distinct URI.
 */
internal object StreamType {

    private val cache = ConcurrentHashMap<String, String>()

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
        cache[uri]?.let { return it.ifEmpty { null } }
        val sniffed = withContext(Dispatchers.IO) { sniff(uri, headers) }
        // An inconclusive probe is not cached: the next play asks again instead
        // of being stuck with a wrong answer for the rest of the session.
        if (sniffed == null) {
            // Unknown extension (a playlist served as .css, say) and the probe
            // told us nothing. Leaving the type unset lets Media3 read that
            // extension as progressive and fail, so HLS is the fallback here.
            return MimeTypes.APPLICATION_M3U8
        }
        cache[uri] = sniffed
        return sniffed.ifEmpty { null }
    }

    /** What this URI was classified as, in words, for an error message. */
    fun describe(uri: String): String = when {
        fromExtension(uri) == MimeTypes.APPLICATION_M3U8 -> "hls (extension)"
        fromExtension(uri) == MimeTypes.APPLICATION_MPD -> "dash (extension)"
        fromExtension(uri) == "" -> "progressive (extension)"
        cache[uri] == MimeTypes.APPLICATION_M3U8 -> "hls (sniffed)"
        cache[uri] == MimeTypes.APPLICATION_MPD -> "dash (sniffed)"
        cache[uri] == "" -> "progressive (sniffed)"
        else -> "unknown (not probed)"
    }

    private fun sniff(uri: String, headers: Map<String, String>): String? {
        var (type, body) = head(uri, headers) ?: return null
        if (type.isBlank() && body.isBlank()) {
            // some CDNs refuse a ranged request on a playlist; ask once more plainly
            val plain = head(uri, headers, ranged = false) ?: return null
            type = plain.first
            body = plain.second
        }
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
            liveCache[uri] ?: probeLive(uri, headers, 0).also { liveCache[uri] = it }
        }

    private val liveCache = ConcurrentHashMap<String, Boolean>()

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
        return probeLive(resolve(uri, variant), headers, depth + 1)
    }

    private fun resolve(base: String, relative: String): String = try {
        java.net.URI(base).resolve(relative).toString()
    } catch (t: Throwable) {
        base.substringBeforeLast('/') + "/" + relative
    }

    /** First bytes of a URI, with the player's own headers, or null on any failure. */
    private fun head(uri: String, headers: Map<String, String>, ranged: Boolean = true): Pair<String, String>? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(uri).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 4000
                readTimeout = 4000
                requestMethod = "GET"
                if (ranged) setRequestProperty("Range", "bytes=0-4095")
                setRequestProperty("Accept", "*/*")
                if (headers.keys.none { it.equals("User-Agent", true) }) {
                    setRequestProperty("User-Agent", PROBE_UA)
                }
                headers.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) setRequestProperty(k, v)
                }
            }
            val conn = connection
            val type = conn.contentType?.lowercase().orEmpty()
            val body = runCatching {
                conn.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    val read = input.read(buffer)
                    if (read > 0) String(buffer, 0, read, Charsets.UTF_8) else ""
                }
            }.getOrDefault("")
            type to body
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}
