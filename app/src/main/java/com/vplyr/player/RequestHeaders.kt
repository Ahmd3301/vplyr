package com.vplyr.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import java.util.concurrent.ConcurrentHashMap

/**
 * Redaction for anything that can reach a log line or the screen. Signed
 * stream URLs carry their token in the query string and headers carry
 * cookies; neither may ever be shown. What survives is scheme + host (+ path
 * for a URL), which is enough to diagnose which CDN refused us.
 */
internal object Redact {
    private val URL_IN_TEXT = Regex("""https?://[^\s"'<>\]]+""", RegexOption.IGNORE_CASE)
    private val KEY_SUFFIX = Regex("""###[^\s]*""")
    private val SECRET_PAIR = Regex(
        """(?i)\b(cookie|authorization|set-cookie|token|key|kid|signature|sig|password)\s*[:=]\s*(?:bearer\s+)?[^\s,;]+""",
    )

    /** scheme://host/path with query, fragment and any ###key:kid suffix dropped. */
    fun url(raw: String?): String {
        if (raw.isNullOrBlank()) return "(no url)"
        val clean = raw.substringBefore("###").substringBefore('?').substringBefore('#')
        val schemeEnd = clean.indexOf("://")
        if (schemeEnd <= 0) return "(non-http url)"
        val rest = clean.substring(schemeEnd + 3)
        val host = rest.substringBefore('/').substringBefore('@').ifBlank { return "(no host)" }
        val path = rest.substringAfter('/', "").let { if (it.isEmpty()) "" else "/$it" }
        return clean.substring(0, schemeEnd).lowercase() + "://" + host.lowercase() + path
    }

    /** Host only, for error lines. */
    fun host(raw: String?): String {
        if (raw.isNullOrBlank()) return "unknown host"
        val clean = raw.substringBefore("###")
        val schemeEnd = clean.indexOf("://")
        if (schemeEnd <= 0) return "unknown host"
        return clean.substring(schemeEnd + 3).substringBefore('/').substringBefore(':')
            .substringAfter('@').lowercase().ifBlank { "unknown host" }
    }

    /** Free text (exception messages, extractor traces) with URLs and secrets scrubbed. */
    fun text(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var out = KEY_SUFFIX.replace(raw, "###[redacted]")
        out = URL_IN_TEXT.replace(out) { url(it.value) }
        out = SECRET_PAIR.replace(out) { it.groupValues[1] + "=[redacted]" }
        return out
    }
}

/** Pure URL-shape helpers shared by the header/live stores and redirect checks. */
internal object UrlShape {
    fun schemeOf(url: String): String? {
        val end = url.indexOf("://")
        return if (end > 0) url.substring(0, end).lowercase() else null
    }

    fun hostOf(url: String): String? {
        val end = url.indexOf("://")
        if (end <= 0) return null
        return url.substring(end + 3).substringBefore('/').substringBefore('?')
            .substringBefore('#').substringBefore(':').substringAfter('@')
            .lowercase().ifBlank { null }
    }

    /**
     * scheme://host + the directory containing the URL path, e.g.
     * https://cdn.example/hls/abc/ for .../hls/abc/master.m3u8. Segments and
     * variant playlists live under the same directory, so this is the widest
     * scope per-item headers may inherit to — never the whole host.
     */
    fun directoryPrefix(url: String): String? {
        val clean = url.substringBefore("###").substringBefore('?').substringBefore('#')
        val scheme = schemeOf(clean) ?: return null
        val host = hostOf(clean) ?: return null
        val path = clean.substring(clean.indexOf("://") + 3).substringAfter('/', "")
        val dir = path.substringBeforeLast('/', "")
        return if (dir.isEmpty()) "$scheme://$host/" else "$scheme://$host/$dir/"
    }

    fun isUnderDirectory(url: String, prefix: String): Boolean {
        val clean = url.substringBefore("###").substringBefore('?').substringBefore('#')
        val scheme = schemeOf(clean) ?: return false
        val host = hostOf(clean) ?: return false
        val path = clean.substring(clean.indexOf("://") + 3).substringAfter('/', "")
        return "$scheme://$host/$path".startsWith(prefix)
    }

    /** True when following [to] from [from] would drop TLS. */
    fun isDowngrade(from: String, to: String): Boolean =
        schemeOf(from) == "https" && schemeOf(to) == "http"

    fun isCrossHost(from: String, to: String): Boolean {
        val a = hostOf(from)
        val b = hostOf(to)
        return a != null && b != null && a != b
    }

    /** Headers that must not follow a redirect to a different host. */
    val CREDENTIAL_HEADERS = setOf("cookie", "authorization", "proxy-authorization")

    fun withoutCredentials(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { it.lowercase() !in CREDENTIAL_HEADERS }
}

/**
 * Per-item HTTP request headers (User-Agent / Referer / custom headers).
 * Filled on every loadPlaylist() and cleared with it, so headers never leak
 * from one link into another. Matches by full URI, then URI without query,
 * then the manifest's directory prefix — so HLS/DASH segments inherit the
 * parent item headers, but another item on the same CDN host does not.
 * Entries expire after [TTL_MS] without use; every hit renews them, so a
 * long film keeps its headers while a stale entry cannot leak forever.
 */
object RequestHeadersStore {
    private const val TTL_MS = 2L * 60 * 60 * 1000
    private const val MAX_ENTRIES = 256

    private class Entry(
        val headers: Map<String, String>,
        @Volatile var expiresAtMs: Long,
    )

    private val exact = ConcurrentHashMap<String, Entry>()
    private val prefixes = ConcurrentHashMap<String, Entry>()

    fun clear() {
        exact.clear()
        prefixes.clear()
    }

    fun put(item: PlaylistItem) {
        val props = mutableMapOf<String, String>()
        props.putAll(item.headers)
        item.userAgent?.let { props["User-Agent"] = it }
        item.referer?.let { ref ->
            props["Referer"] = ref
            if (!props.keys.any { it.equals("Origin", ignoreCase = true) }) {
                originOf(ref)?.let { props["Origin"] = it }
            }
        }
        if (props.isEmpty() || item.src.isBlank()) return
        putForUrl(item.src.substringBefore("###"), props)
    }

    /** Registers [headers] for [url] and everything under its directory. */
    fun putForUrl(url: String, headers: Map<String, String>) {
        if (headers.isEmpty() || url.isBlank()) return
        val clean = url.substringBefore("###")
        val entry = Entry(headers.toMap(), System.currentTimeMillis() + TTL_MS)
        exact[clean] = entry
        exact[clean.substringBefore('?')] = entry
        UrlShape.directoryPrefix(clean)?.let { prefixes[it] = entry }
        trim()
    }

    fun headersFor(url: String): Map<String, String> {
        val now = System.currentTimeMillis()
        val clean = url.substringBefore("###")
        val hit = exact[clean] ?: exact[clean.substringBefore('?')]
            ?: prefixes.entries
                .filter { UrlShape.isUnderDirectory(clean, it.key) }
                .maxByOrNull { it.key.length }?.value
            ?: return emptyMap()
        if (hit.expiresAtMs < now) {
            exact.values.remove(hit)
            prefixes.values.remove(hit)
            return emptyMap()
        }
        hit.expiresAtMs = now + TTL_MS
        return hit.headers
    }

    private fun trim() {
        if (exact.size <= MAX_ENTRIES && prefixes.size <= MAX_ENTRIES) return
        val now = System.currentTimeMillis()
        exact.entries.removeIf { it.value.expiresAtMs < now }
        prefixes.entries.removeIf { it.value.expiresAtMs < now }
        while (prefixes.size > MAX_ENTRIES) {
            val oldest = prefixes.entries.minByOrNull { it.value.expiresAtMs } ?: break
            prefixes.remove(oldest.key)
            exact.values.remove(oldest.value)
        }
    }

    private fun originOf(referer: String): String? {
        val scheme = UrlShape.schemeOf(referer) ?: return null
        val host = UrlShape.hostOf(referer) ?: return null
        return "$scheme://$host"
    }
}

/**
 * Wraps DefaultHttpDataSource and injects per-URL headers on every open().
 * Segment requests of the same stream automatically inherit them. Properties
 * set for a previous open() on a reused source are cleared first, so one
 * item's headers (or a playlist's no-cache) can never stick to the next item.
 */
@OptIn(UnstableApi::class)
private class HeaderInjectingDataSource(
    private val upstream: DefaultHttpDataSource,
) : DataSource {
    private val appliedKeys = mutableSetOf<String>()

    override fun open(dataSpec: DataSpec): Long {
        appliedKeys.forEach { upstream.clearRequestProperty(it) }
        appliedKeys.clear()
        RequestHeadersStore.headersFor(dataSpec.uri.toString()).forEach { (k, v) ->
            upstream.setRequestProperty(k, v)
            appliedKeys += k
        }
        // Live playlists are rewritten every few seconds, but a CDN in front of
        // them happily serves a stale copy (we saw an "age: 479" header on a
        // playlist that should be seconds old). Media3 reloads, gets identical
        // bytes and eventually throws PlaylistStuckException. Asking for no
        // cache on playlist requests only keeps segments cacheable.
        if (isPlaylistUri(dataSpec.uri.toString())) {
            upstream.setRequestProperty("Cache-Control", "no-cache, no-store")
            upstream.setRequestProperty("Pragma", "no-cache")
            appliedKeys += "Cache-Control"
            appliedKeys += "Pragma"
        }
        return upstream.open(dataSpec)
    }

    private fun isPlaylistUri(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".mpd") ||
            path.contains("master.css") || path.contains("playlist")
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        upstream.read(buffer, offset, length)

    @OptIn(UnstableApi::class)
    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }
}

/**
 * Tracks which streams are LIVE (so their playlists must never be served from
 * the disk cache — a cached live playlist freezes playback). Registered per
 * resolved stream URL; matching is by full URI, then by directory prefix, so
 * variant playlists inherit the bypass but a later VOD on the same host does
 * not. Entries expire and the store is cleared with each new playlist.
 */
object LiveStreamsStore {
    private const val TTL_MS = 12L * 60 * 60 * 1000

    private val uris = ConcurrentHashMap<String, Long>()
    private val prefixes = ConcurrentHashMap<String, Long>()

    fun clear() {
        uris.clear()
        prefixes.clear()
    }

    fun markLive(url: String) {
        if (url.isBlank()) return
        val expiry = System.currentTimeMillis() + TTL_MS
        uris[url.substringBefore("###")] = expiry
        uris[url.substringBefore('?')] = expiry
        UrlShape.directoryPrefix(url)?.let { prefixes[it] = expiry }
    }

    fun isLiveUri(url: String): Boolean {
        if (url.isBlank()) return false
        val now = System.currentTimeMillis()
        val clean = url.substringBefore("###")
        val exact = uris[clean] ?: uris[clean.substringBefore('?')]
        if (exact != null) {
            if (exact >= now) return true
            uris.remove(clean)
        }
        val prefix = prefixes.entries
            .filter { UrlShape.isUnderDirectory(clean, it.key) }
            .maxByOrNull { it.key.length }
        if (prefix != null) {
            if (prefix.value >= now) return true
            prefixes.remove(prefix.key)
        }
        return false
    }
}

/**
 * DataSource that bypasses the disk cache for live (adaptive) streams: a cached
 * live playlist would freeze playback on the first version. VOD streams keep
 * using the cache as before. Finished downloads are read cache-only, scoped
 * to the offline items' directories so a mixed playlist still streams its
 * online items from the network.
 */
@OptIn(UnstableApi::class)
class SmartCacheDataSource(
    private val cacheSource: androidx.media3.datasource.DataSource,
    private val directSource: androidx.media3.datasource.DataSource,
) : androidx.media3.datasource.DataSource {
    private var current: androidx.media3.datasource.DataSource? = null

    /**
     * Cache-only reader over the download cache: no upstream, so it can never
     * touch the network. Rebuilt whenever the download cache instance
     * changes, so a null captured before the cache opened cannot stick.
     */
    private var offlineSource: androidx.media3.datasource.DataSource? = null
    private var offlineSourceCache: androidx.media3.datasource.cache.Cache? = null

    private fun offlineSource(): androidx.media3.datasource.DataSource? {
        val cache = com.vplyr.download.OfflineCache.cache ?: return null
        if (offlineSource == null || offlineSourceCache !== cache) {
            offlineSource = androidx.media3.datasource.cache.CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(null)
                .setFlags(0)
                .createDataSource()
            offlineSourceCache = cache
        }
        return offlineSource
    }

    override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
        val uri = dataSpec.uri.toString()
        val pick = when {
            com.vplyr.download.OfflineCache.isOfflineUri(uri) -> offlineSource() ?: cacheSource
            LiveStreamsStore.isLiveUri(uri) -> directSource
            // Playlists/manifests must never come from the disk cache: a
            // cached live playlist freezes playback at the end of its
            // window. Disguised extensions (.css) included.
            uri.substringBefore('?').lowercase().let {
                it.endsWith(".m3u8") || it.endsWith(".mpd") || it.endsWith(".css")
            } -> directSource
            else -> cacheSource
        }
        current = pick
        return pick.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        (current ?: directSource).read(buffer, offset, length)

    override fun getUri(): android.net.Uri? = current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        current?.responseHeaders ?: emptyMap()

    override fun close() {
        current?.close()
    }

    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        cacheSource.addTransferListener(transferListener)
        directSource.addTransferListener(transferListener)
    }
}

/** Drop-in replacement for the shared DefaultHttpDataSource.Factory. */
@OptIn(UnstableApi::class)
class PerItemHttpDataSourceFactory : DataSource.Factory {
    private val upstream = DefaultHttpDataSource.Factory()
        // Never let an https manifest/segment redirect down to cleartext with
        // our Referer/Cookie attached. Cross-host https redirects still keep
        // request properties inside Media3 — there is no hook to strip them
        // there without an OkHttp data source (see NOTES).
        .setAllowCrossProtocolRedirects(false)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(15_000)
        // Browser-like default UA: many CDNs answer 404 to non-browser agents
        // (verified with ments.shop). Per-item User-Agent still overrides this.
        .setUserAgent(DEFAULT_PLAYBACK_UA)

    override fun createDataSource(): DataSource {
        val ds = upstream.createDataSource()
        return if (ds is DefaultHttpDataSource) HeaderInjectingDataSource(ds) else ds
    }

    companion object {
        const val DEFAULT_PLAYBACK_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}
