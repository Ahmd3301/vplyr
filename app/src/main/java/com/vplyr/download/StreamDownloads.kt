package com.vplyr.download

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadHelper
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.scheduler.Requirements
import com.vplyr.player.Redact
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * HLS/DASH downloads, delegated to Media3's own DownloadManager: it walks the
 * manifest, fetches every segment into a SimpleCache and keeps its own index
 * database. Nothing about segment merging is hand-rolled here - that is exactly
 * what Media3 does well.
 *
 * Two things this wrapper owns that Media3 does not do for us:
 *  - it reports every state change together with the failure message, so a
 *    download can never fail silently;
 *  - it exposes the "waiting for requirements" state, which is the one case
 *    where a queued download is legitimately doing nothing.
 */
@OptIn(UnstableApi::class)
internal class StreamDownloads(
    private val context: Context,
    private val headerLookup: (String) -> Map<String, String>,
    private val onChanged: (id: String?, download: Download?, message: String?) -> Unit,
    private val registerHeaders: (String, Map<String, String>) -> Unit = { _, _ -> },
) {
    private val databaseProvider = StandaloneDatabaseProvider(context)
    // Bounded LRU instead of unbounded growth. The cap is deliberately
    // generous — these are downloads the user chose to keep — but a finite
    // ceiling plus the free-space check in add()/enqueuePrepared() means the
    // cache can no longer fill the device. Note: an existing cache already
    // over the cap will evict least-recently-used downloads on open.
    private val cache: Cache = SimpleCache(
        File(context.filesDir, "stream_cache"),
        LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
        databaseProvider,
    )
    private val executor = Executors.newFixedThreadPool(2)

    private val httpFactory = DataSource.Factory {
        HeaderDataSource(
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(false)
                .setConnectTimeoutMs(20_000)
                .setReadTimeoutMs(20_000)
                .setUserAgent(DEFAULT_UA)
                .createDataSource() as DefaultHttpDataSource,
            headerLookup,
        )
    }

    val manager: DownloadManager = DownloadManager(
        context,
        databaseProvider,
        cache,
        httpFactory,
        executor,
    ).also {
        it.maxParallelDownloads = 2
        it.minRetryCount = 2
        // The default requirement is "network". Downloads are the point of the
        // feature, so make that explicit and never leave a task parked on a
        // requirement the user cannot see.
        it.setRequirements(Requirements(Requirements.NETWORK))
    }

    private val listener = object : DownloadManager.Listener {
        override fun onDownloadChanged(
            downloadManager: DownloadManager,
            download: Download,
            finalException: Exception?,
        ) {
            onChanged(download.request.id, download, finalException?.let { describe(it) })
        }

        override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
            onChanged(download.request.id, null, null)
        }

        override fun onIdle(downloadManager: DownloadManager) {
            onChanged(null, null, null)
        }
    }

    init {
        OfflineCache.cache = cache
        manager.addListener(listener)
        // Restore per-download headers persisted inside each DownloadRequest
        // (see encodeHeaders) so a download resumed after process death
        // fetches with its own Referer/UA instead of an empty header store.
        runCatching {
            manager.currentDownloads.forEach { download ->
                decodeHeaders(download.request.data)?.let { headers ->
                    registerHeaders(download.request.uri.toString(), headers)
                }
            }
        }
    }

    /**
     * Releases the manager, cache and executor. The engine is a process
     * singleton and offline playback reads this cache, so this is for app
     * teardown / tests, not for service stop; after release the engine must
     * drop its reference so the next use builds a fresh instance (a second
     * SimpleCache on the same folder while this one lives would clash).
     */
    fun release() {
        prepared.values.forEach { runCatching { it.release() } }
        prepared.clear()
        runCatching { manager.removeListener(listener) }
        runCatching { manager.release() }
        if (OfflineCache.cache === cache) OfflineCache.cache = null
        runCatching { cache.release() }
        runCatching { executor.shutdown() }
    }

    private fun hasFreeSpace(): Boolean =
        runCatching { context.filesDir.usableSpace > MIN_FREE_BYTES }.getOrDefault(true)

    /** Headers for [task] as request data, so Media3 persists them with the download. */
    private fun encodeHeaders(task: DownloadTask): ByteArray? {
        val headers = headerLookup(task.url)
        if (headers.isEmpty()) return null
        val json = JSONObject()
        headers.forEach { (k, v) -> json.put(k, v) }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    private fun decodeHeaders(data: ByteArray?): Map<String, String>? {
        if (data == null || data.isEmpty()) return null
        return runCatching {
            val json = JSONObject(String(data, Charsets.UTF_8))
            buildMap {
                for (key in json.keys()) {
                    val value = json.optString(key)
                    if (value.isNotBlank()) put(key, value)
                }
            }.ifEmpty { null }
        }.getOrNull()
    }

    /**
     * Builds the request through Media3's own DownloadHelper: it prepares the
     * manifest (with a ClearKey session manager when the task carries keys),
     * picks the tracks and reports the real reason if the stream cannot be
     * prepared. Assembling a DownloadRequest by hand skipped all of that and
     * left the failure invisible.
     */
    private fun buildHelper(task: DownloadTask): DownloadHelper {
        val mime = when (task.kind) {
            DownloadKind.HLS -> MimeTypes.APPLICATION_M3U8
            DownloadKind.DASH -> MimeTypes.APPLICATION_MPD
            DownloadKind.PROGRESSIVE -> MimeTypes.VIDEO_MP4
        }
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(task.url))
            .setMimeType(mime)
            .build()
        return DownloadHelper.forMediaItem(
            mediaItem,
            TrackSelectionParameters.DEFAULT,
            DefaultRenderersFactory(context),
            httpFactory,
            ClearKey.sessionManager(task.drmKey, task.drmKid),
        )
    }

    /** Helpers kept alive between the options sheet and the queue, per task. */
    private val prepared = java.util.concurrent.ConcurrentHashMap<String, DownloadHelper>()

    /**
     * Prepares the stream once and reports what the sheet can offer. The helper
     * stays alive so [enqueuePrepared] builds the request from this exact
     * prepared data - the sheet never causes a second parse.
     */
    fun prepareOptions(
        task: DownloadTask,
        onReady: (DownloadOptions) -> Unit,
        onError: (String) -> Unit,
    ) {
        val helper = buildHelper(task)
        helper.prepare(object : DownloadHelper.Callback {
            override fun onPrepared(helper: DownloadHelper, isForPlayback: Boolean) {
                try {
                    prepared.remove(task.id)?.let { runCatching { it.release() } }
                    prepared[task.id] = helper
                    onReady(optionsOf(helper))
                } catch (t: Throwable) {
                    runCatching { helper.release() }
                    onError("Media3 could not read this stream's tracks: " + describe(t))
                }
            }

            override fun onPrepareError(helper: DownloadHelper, e: IOException) {
                runCatching { helper.release() }
                onError("Media3 could not prepare this stream: " + describe(e))
            }
        })
    }

    /** Reads the prepared tracks into the sheet's lists. */
    private fun optionsOf(helper: DownloadHelper): DownloadOptions {
        val tracks = runCatching { helper.getTracks(0) }.getOrNull()
            ?: return DownloadOptions()
        val video = mutableListOf<TrackChoice>()
        val audio = mutableListOf<TrackChoice>()
        val text = mutableListOf<TrackChoice>()
        var groupIndex = 0
        for (group in tracks.groups) {
            val type = group.getMediaTrackGroup().type
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                when (type) {
                    androidx.media3.common.C.TRACK_TYPE_VIDEO -> video += TrackChoice(
                        groupIndex = groupIndex,
                        trackIndex = i,
                        label = videoLabel(format),
                        detail = bitrateLabel(format),
                    )
                    androidx.media3.common.C.TRACK_TYPE_AUDIO -> audio += TrackChoice(
                        groupIndex = groupIndex,
                        trackIndex = i,
                        label = languageLabel(format),
                        detail = bitrateLabel(format),
                    )
                    androidx.media3.common.C.TRACK_TYPE_TEXT -> text += TrackChoice(
                        groupIndex = groupIndex,
                        trackIndex = i,
                        label = languageLabel(format),
                        detail = format.label.orEmpty(),
                    )
                }
            }
            groupIndex++
        }
        return DownloadOptions(
            video = video.sortedByDescending { qualityHeightOf(it.label) },
            audio = audio,
            text = text,
        )
    }

    private fun videoLabel(format: androidx.media3.common.Format): String {
        val height = format.height
        return if (height > 0) height.toString() + "p" else format.label.orEmpty().ifBlank { "Video" }
    }

    private fun bitrateLabel(format: androidx.media3.common.Format): String {
        val bits = format.bitrate
        if (bits <= 0) return ""
        val mbps = bits / 1_000_000.0
        return if (mbps >= 1.0) String.format(java.util.Locale.US, "%.1f Mbps", mbps)
        else (bits / 1000).toString() + " kbps"
    }

    private fun languageLabel(format: androidx.media3.common.Format): String {
        val lang = format.language
        val base = if (!lang.isNullOrBlank()) lang else "Track"
        val label = format.label
        return if (!label.isNullOrBlank() && !label.equals(base, true)) base + " - " + label else base
    }

    /**
     * Queues the stream with the user's choice. Uses the helper prepared for the
     * sheet, so the tracks downloaded are exactly the tracks listed.
     */
    fun enqueuePrepared(
        task: DownloadTask,
        selection: DownloadSelection,
        options: DownloadOptions,
        onReady: () -> Unit,
        onError: (String) -> Unit,
    ) {
        if (!hasFreeSpace()) {
            discardPrepared(task.id)
            return onError("Not enough free storage for this download.")
        }
        val helper = prepared.remove(task.id)
            ?: return onError("This stream is no longer prepared. Tap Download again.")
        try {
            val tracks = helper.getTracks(0)
            val builder = TrackSelectionParameters.Builder()
            options.video.getOrNull(selection.video)?.let { choice ->
                overrideFor(tracks, choice)?.let { builder.setOverrideForType(it) }
            }
            options.audio.getOrNull(selection.audio)?.let { choice ->
                overrideFor(tracks, choice)?.let { builder.setOverrideForType(it) }
            }
            val subtitle = options.text.getOrNull(selection.text)
            if (subtitle != null) {
                overrideFor(tracks, subtitle)?.let { builder.setOverrideForType(it) }
            } else {
                builder.setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
            }
            helper.replaceTrackSelections(0, builder.build())
            val request = helper.getDownloadRequest(encodeHeaders(task)).copyWithId(task.id)
            manager.addDownload(request)
            runCatching { manager.resumeDownloads() }
            onReady()
        } catch (t: Throwable) {
            onError("Media3 rejected the request: " + describe(t))
        } finally {
            runCatching { helper.release() }
        }
    }

    /** Forgets a prepared stream the user abandoned. */
    fun discardPrepared(taskId: String) {
        prepared.remove(taskId)?.let { runCatching { it.release() } }
    }

    private fun overrideFor(
        tracks: androidx.media3.common.Tracks,
        choice: TrackChoice,
    ): androidx.media3.common.TrackSelectionOverride? {
        val group = tracks.groups.getOrNull(choice.groupIndex) ?: return null
        return androidx.media3.common.TrackSelectionOverride(
            group.getMediaTrackGroup(),
            choice.trackIndex.coerceIn(0, (group.length - 1).coerceAtLeast(0)),
        )
    }

    fun add(task: DownloadTask, onError: (String) -> Unit, onReady: () -> Unit) {
        if (!hasFreeSpace()) {
            onError("Not enough free storage for this download.")
            return
        }
        val helper = buildHelper(task)
        helper.prepare(object : DownloadHelper.Callback {
            override fun onPrepared(helper: DownloadHelper, isForPlayback: Boolean) {
                try {
                    val request = helper.getDownloadRequest(encodeHeaders(task)).copyWithId(task.id)
                    manager.addDownload(request)
                    // Media3 only runs the downloader while the manager is not
                    // paused; an explicit resume makes a restored queue start.
                    runCatching { manager.resumeDownloads() }
                    onReady()
                } catch (t: Throwable) {
                    onError("Media3 rejected the request: " + describe(t))
                } finally {
                    runCatching { helper.release() }
                }
            }

            override fun onPrepareError(helper: DownloadHelper, e: IOException) {
                runCatching { helper.release() }
                onError("Media3 could not prepare this stream: " + describe(e))
            }
        })
    }

    fun pause(id: String) = manager.setStopReason(id, STOP_REASON_PAUSED)

    fun resume(id: String) = manager.setStopReason(id, Download.STOP_REASON_NONE)

    fun remove(id: String) = manager.removeDownload(id)

    fun downloadFor(id: String): Download? =
        runCatching { manager.downloadIndex.getDownload(id) }.getOrNull()

    fun allDownloads(): List<Download> =
        runCatching { manager.currentDownloads }.getOrDefault(emptyList())

    fun isWaitingForRequirements(): Boolean =
        runCatching { manager.isWaitingForRequirements() }.getOrDefault(false)

    fun notMetRequirements(): Int = runCatching { manager.notMetRequirements }.getOrDefault(0)

    private fun describe(t: Throwable): String {
        // Exception messages from the HTTP layer embed the signed URL.
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return Redact.text(raw).replace("\n", " ").take(160)
    }

    companion object {
        /** Any non-zero stop reason stops the download; STOP_REASON_NONE resumes it. */
        private const val STOP_REASON_PAUSED = 1

        private const val MAX_CACHE_BYTES = 16L * 1024 * 1024 * 1024
        private const val MIN_FREE_BYTES = 200L * 1024 * 1024

        const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}

/** Injects the per-item request headers on every open, segments included. */
@OptIn(UnstableApi::class)
private class HeaderDataSource(
    private val upstream: DefaultHttpDataSource,
    private val lookup: (String) -> Map<String, String>,
) : DataSource {
    private val appliedKeys = mutableSetOf<String>()

    override fun open(dataSpec: DataSpec): Long {
        // A reused source must not carry the previous download's headers.
        appliedKeys.forEach { upstream.clearRequestProperty(it) }
        appliedKeys.clear()
        lookup(dataSpec.uri.toString()).forEach { (k, v) ->
            upstream.setRequestProperty(k, v)
            appliedKeys += k
        }
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        upstream.read(buffer, offset, length)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }
}
