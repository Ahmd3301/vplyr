package com.vplyr.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-item HTTP request headers (User-Agent / Referer / custom headers).
 * Filled on every loadPlaylist() and cleared with it, so headers never leak
 * from one link into another. Matches by full URI, then URI without query,
 * then host — so HLS/DASH segments inherit the parent item headers.
 */
object RequestHeadersStore {
    private data class Entry(
        val headers: Map<String, String>,
        val userAgent: String?,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    fun clear() {
        entries.clear()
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
        val uri = item.src.substringBefore("###")
        entries[uri] = Entry(props, item.userAgent)
        entries[uri.substringBefore('?')] = Entry(props, item.userAgent)
        hostOf(uri)?.let { entries[it] = Entry(props, item.userAgent) }
    }

    fun headersFor(url: String): Map<String, String> {
        entries[url]?.let { return it.headers }
        entries[url.substringBefore('?')]?.let { return it.headers }
        hostOf(url)?.let { host -> entries[host]?.let { return it.headers } }
        return emptyMap()
    }

    private fun hostOf(url: String): String? = try {
        Uri.parse(url).host?.lowercase()
    } catch (e: Exception) {
        null
    }

    private fun originOf(referer: String): String? = try {
        val uri = Uri.parse(referer)
        if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else null
    } catch (e: Exception) {
        null
    }
}

/**
 * Wraps DefaultHttpDataSource and injects per-URL headers on every open().
 * Segment requests of the same stream automatically inherit them.
 */
@OptIn(UnstableApi::class)
private class HeaderInjectingDataSource(
    private val upstream: DefaultHttpDataSource,
) : DataSource {
    override fun open(dataSpec: DataSpec): Long {
        RequestHeadersStore.headersFor(dataSpec.uri.toString()).forEach { (k, v) ->
            upstream.setRequestProperty(k, v)
        }
        // Live playlists are rewritten every few seconds, but a CDN in front of
        // them happily serves a stale copy (we saw an "age: 479" header on a
        // playlist that should be seconds old). Media3 reloads, gets identical
        // bytes and eventually throws PlaylistStuckException. Asking for no
        // cache on playlist requests only keeps segments cacheable.
        if (isPlaylistUri(dataSpec.uri.toString())) {
            upstream.setRequestProperty("Cache-Control", "no-cache, no-store")
            upstream.setRequestProperty("Pragma", "no-cache")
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
 * resolved stream URL; matching is by full URI, then by host, so segments
 * inherit the bypass decision.
 */
object LiveStreamsStore {
    private val hosts = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val uris = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun markLive(url: String) {
        if (url.isBlank()) return
        uris[url.substringBefore("###")] = true
        uris[url.substringBefore('?')] = true
        hostOf(url)?.let { hosts[it] = true }
    }

    fun isLiveUri(url: String): Boolean {
        if (url.isBlank()) return false
        if (uris.containsKey(url) || uris.containsKey(url.substringBefore('?'))) return true
        hostOf(url)?.let { if (hosts.containsKey(it)) return true }

        return false
    }

    private fun hostOf(url: String): String? = try {
        android.net.Uri.parse(url).host?.lowercase()
    } catch (e: Exception) {
        null
    }
}

/**
 * DataSource that bypasses the disk cache for live (adaptive) streams: a cached
 * live playlist would freeze playback on the first version. VOD streams keep
 * using the cache as before.
 */
@OptIn(UnstableApi::class)
class SmartCacheDataSource(
    private val cacheSource: androidx.media3.datasource.DataSource,
    private val directSource: androidx.media3.datasource.DataSource,
) : androidx.media3.datasource.DataSource {
    private var current: androidx.media3.datasource.DataSource? = null

    /** Cache-only reader over the download cache: no upstream, so it can never touch the network. */
    private val offlineSource: androidx.media3.datasource.DataSource? by lazy {
        com.vplyr.download.OfflineCache.cache?.let { c ->
            androidx.media3.datasource.cache.CacheDataSource.Factory()
                .setCache(c)
                .setUpstreamDataSourceFactory(null)
                .setFlags(0)
                .createDataSource()
        }
    }

    override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
        val offline = com.vplyr.download.OfflineCache.active
        val pick = when {
            offline && offlineSource != null -> offlineSource!!
            LiveStreamsStore.isLiveUri(dataSpec.uri.toString()) -> directSource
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
        .setAllowCrossProtocolRedirects(true)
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
