package com.vplyr.player

import android.app.Application
import android.net.Uri
import android.util.Base64
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.datasource.DefaultHttpDataSource
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch


import com.vplyr.extractor.EpisodeRef
import com.vplyr.extractor.ChallengeNeeded
import com.vplyr.extractor.ChallengeRecurred
import com.vplyr.extractor.CloudflareGate
import com.vplyr.extractor.EgyDeadExtractor
import com.vplyr.extractor.EgyDeadFailure
import com.vplyr.extractor.FaselHdExtractor
import com.vplyr.extractor.MajedExtractor
import com.vplyr.extractor.OstoraExtractor
import com.vplyr.main.OstoraConfigStore
import com.vplyr.extractor.Fetcher
import com.vplyr.extractor.BrowserNotReadyException
import com.vplyr.extractor.JsExecutor
import com.vplyr.extractor.KrmzyExtractor
import com.vplyr.extractor.SeasonRef
import com.vplyr.extractor.ServerOption
import com.vplyr.extractor.SiteClient
import com.vplyr.extractor.TopCinemaExtractor
import com.vplyr.extractor.episodeLabel
import com.vplyr.extractor.seasonLabel
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

enum class VideoScaleMode {
    Fill,
    Fit,
    Zoom,
}

enum class SettingsPanel {
    Home,
    Quality,
    Speed,
    Captions,
    Audio,
}

data class QualityOption(
    val label: String,
    val height: Int? = null,
    val isAuto: Boolean = false,
    val selectable: Boolean = true,
    val youtubeVideoUrl: String? = null,
    val youtubeAudioUrl: String? = null,
)

data class AudioTrackOption(
    val label: String,
    val rendererIndex: Int,
    val groupIndex: Int,
    val trackIndex: Int,
)

data class CaptionTrackOption(
    val label: String,
    val rendererIndex: Int = -1,
    val groupIndex: Int = -1,
    val trackIndex: Int = -1,
    val isOff: Boolean = false,
)

data class PlayerUiState(
    val playlist: List<PlaylistItem> = emptyList(),
    val currentIndex: Int = 0,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Float = 1f,
    val isMuted: Boolean = false,
    val playbackSpeed: Float = 1f,
    val scaleMode: VideoScaleMode = VideoScaleMode.Fill,
    val controlsVisible: Boolean = true,
    val playlistOpen: Boolean = false,
    val settingsOpen: Boolean = false,
    val settingsPanel: SettingsPanel = SettingsPanel.Home,
    val qualityOptions: List<QualityOption> = emptyList(),
    val selectedQualityLabel: String = "Auto",
    val audioOptions: List<AudioTrackOption> = emptyList(),
    val selectedAudioLabel: String = "",
    val captionOptions: List<CaptionTrackOption> = listOf(CaptionTrackOption(label = "Off", isOff = true)),
    val selectedCaptionLabel: String = "Off",
    val seriesActive: Boolean = false,
    /** Playable servers of the current episode (empty → Server's bar hidden). */
    val servers: List<ServerOption> = emptyList(),
    val selectedServerId: String? = null,
    val selectedServerLabel: String = "",
    val serversOpen: Boolean = false,
    val defaultServerLabel: String? = null,
    val extractionLoading: Boolean = false,
    val extractionMessage: String = "",
    val challengeUrl: String? = null,
    val isAdaptiveSource: Boolean = false,
    val errorMessage: String? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val hasValidPlaylist: Boolean = false,
    val resolvingYoutube: Boolean = false,
    val playbackEnded: Boolean = false,
)

class PlayerViewModel(application: Application) : AndroidViewModel(application) {
    private val ytdlpClient = YtDlpClient(application)
    private val httpDataSourceFactory = PerItemHttpDataSourceFactory()
    private val dataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(application, httpDataSourceFactory)
    // Disk cache (250MB, LRU): wraps the current factory; falls back to the
    // old direct path if the cache cannot be created. YouTube path untouched.
    private var exoCache: androidx.media3.datasource.cache.SimpleCache? = null
    private val cacheDataSourceFactory: androidx.media3.datasource.DataSource.Factory = runCatching {
        val cacheDir = java.io.File(getApplication<Application>().cacheDir, "media_cache")
        val evictor = androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(250L * 1024 * 1024)
        val dbProvider = androidx.media3.database.StandaloneDatabaseProvider(getApplication())
        exoCache = androidx.media3.datasource.cache.SimpleCache(cacheDir, evictor, dbProvider)
        androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(exoCache!!)
            .setUpstreamDataSourceFactory(dataSourceFactory)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setEventListener(object : androidx.media3.datasource.cache.CacheDataSource.EventListener {
                override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytes: Long) {
                }

                override fun onCacheIgnored(reason: Int) {
                }
            })
    }.getOrElse { dataSourceFactory }
    private val trackSelector = DefaultTrackSelector(application)
    private val smartCacheFactory = androidx.media3.datasource.DataSource.Factory {
        SmartCacheDataSource(cacheDataSourceFactory.createDataSource(), dataSourceFactory.createDataSource())
    }
    private val mediaSourceFactory = DefaultMediaSourceFactory(smartCacheFactory)
        // Live streams lose a segment every few seconds; one refused request
        // must not end playback. Six retries with backoff.
        .setLoadErrorHandlingPolicy(
            androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(6),
        )
        .setDrmSessionManagerProvider { mediaItem ->
            val drmConfiguration = mediaItem.localConfiguration?.drmConfiguration
            val licenseUri = drmConfiguration?.licenseUri?.toString().orEmpty()
            if (drmConfiguration?.scheme == C.CLEARKEY_UUID && licenseUri.startsWith(CLEARKEY_DATA_URI_PREFIX)) {
                val encodedJwk = licenseUri.removePrefix(CLEARKEY_DATA_URI_PREFIX)
                val jwk = Base64.decode(encodedJwk, Base64.DEFAULT)
                DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setPlayClearSamplesWithoutKeys(true)
                    .build(LocalMediaDrmCallback(jwk))
            } else if (drmConfiguration?.scheme == C.CLEARKEY_UUID &&
                (licenseUri.startsWith("https://") || licenseUri.startsWith("http://"))
            ) {
                // ClearKey license server declared in the manifest (Laurl):
                // POST the CDM challenge there, same as browser players do.
                DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setPlayClearSamplesWithoutKeys(true)
                    .build(HttpMediaDrmCallback(licenseUri, dataSourceFactory))
            } else {
                DrmSessionManager.DRM_UNSUPPORTED
            }
        }
    val player: ExoPlayer = ExoPlayer.Builder(application)
        .setTrackSelector(trackSelector)
        .setMediaSourceFactory(mediaSourceFactory)
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    MIN_BUFFER_MS,
                    MAX_BUFFER_MS,
                    PLAYBACK_START_BUFFER_MS,
                    REBUFFER_START_BUFFER_MS,
                )
                .setBackBuffer(30_000, true)
                .setTargetBufferBytes(C.LENGTH_UNSET)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build(),
        )
        .build()
        .also { }

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    // PiP return: bump to force Compose SurfaceView re-creation & re-bind.
    private val _surfaceEpoch = MutableStateFlow(0)
    val surfaceEpoch: StateFlow<Int> = _surfaceEpoch.asStateFlow()
    fun bumpSurfaceEpoch() { _surfaceEpoch.value++ }

    private var pollingJob: Job? = null
    private var autoHideJob: Job? = null
    private var transientBufferingJob: Job? = null
    private var youtubeRequestId = 0
    private var lastUserInteractionMs = System.currentTimeMillis()
    private var lastBufferStartMs = 0L

    // Embedded extraction session (TopCinema / FaselHD).
    private var seriesExtractor: com.vplyr.extractor.Extractor? = null
    private var seriesSiteClient: SiteClient? = null
    private var seriesName: String = ""
    private var seriesSeasons: List<SeasonRef> = emptyList()
    private var expandedSeason: Int = 0
    private var seasonEpisodes: Map<Int, List<EpisodeRef>> = emptyMap()
    // Episode the Server's bar currently refers to (survives a failed resolve,
    // when currentIndex still points at the previous successful item).
    private var lastRequestedRef: SeriesRef? = null
    private var lastRequestedIndex: Int = 0
    private var extractionJob: Job? = null
    private var directLoadJob: Job? = null
    // Automatic recovery when signed variant/segment links are invalidated
    // (e.g. Flash Bot /killlinks or ban-epoch rotation): re-request the
    // original master link for fresh variant links and resume. Bounded:
    // at most 3 attempts per minute, with backoff, never a loop.
    private var recoveryJob: Job? = null
    private val recoveryAttemptTimesMs = mutableListOf<Long>()
    private var loadGeneration: Int = 0
    // One in-flight challenge request, coalesced: concurrent callers await
    // the same solve instead of orphaning each other's deferred. The failure
    // counter is keyed by host, so a rotated URL cannot reset it.
    private val challengeLock = Any()
    private var challengeDeferred: CompletableDeferred<Boolean>? = null
    private var challengeFailHost: String? = null
    private var challengeFailCount: Int = 0
    // Cache: manifest URL (query stripped) → ClearKey license URI whose JWK
    // was already augmented with the manifest-declared kids. Bounded LRU and
    // only ever touched under its own monitor (IO and main both reach it).
    // Values contain key material: never log this cache.
    private val clearKeyManifestKidsCache =
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean =
                size > 32
        }
    private val manifestKidRegex = Regex("""cenc:default_KID\s*=\s*"([0-9A-Fa-f\-]+)"""")

    /** Wired by the UI layer to the hidden WebView (FaselHD decoder scripts). */
    var jsExecutor: JsExecutor? = null

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _uiState.update { it.copy(isPlaying = isPlaying) }
            updatePolling(shouldPollPlayback())
            updateAutoHide()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val buffering = playbackState == Player.STATE_BUFFERING
            if (buffering) {
                lastBufferStartMs = System.currentTimeMillis()
            } else if (lastBufferStartMs != 0L) {
                lastBufferStartMs = 0L
            }
            if (!buffering) {
                transientBufferingJob?.cancel()
                transientBufferingJob = null
            }
            _uiState.update { it.copy(isBuffering = buffering, playbackEnded = playbackState == Player.STATE_ENDED) }
            if (playbackState == Player.STATE_READY) {
                refreshQualityOptions()
                refreshTrackOptions()
                updateVideoSize()
            }
            updatePolling(shouldPollPlayback())
            updateAutoHide()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val index = player.currentMediaItemIndex
            val playingYoutubeItem = _uiState.value.playlist.getOrNull(_uiState.value.currentIndex)?.isYoutubeItem() == true
            if (index >= 0 && !playingYoutubeItem) {
                _uiState.update { it.copy(currentIndex = index) }
            }
            refreshQualityOptions()
            refreshTrackOptions()
            updateVideoSize()
        }

        override fun onPlayerError(error: PlaybackException) {
            if (tryAutoRecover(error)) return
            val message = extractDetailedErrorMessage(error)
            _uiState.update { it.copy(errorMessage = message) }
        }

        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            updateVideoSize()
        }

        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            refreshQualityOptions()
            refreshTrackOptions()
            updateVideoSize()
        }

        override fun onRenderedFirstFrame() {
        }
    }

    init {
        player.addListener(playerListener)
        player.prepare()
    }

    fun loadPlaylist(items: List<PlaylistItem>) {
        // A new playlist supersedes any direct load still building items.
        loadGeneration++
        directLoadJob?.cancel()
        directLoadJob = null
        recoveryJob?.cancel()
        recoveryJob = null
        recoveryAttemptTimesMs.clear()
        com.vplyr.download.OfflineCache.registerOfflineUris(
            items.filter { it.offlineKind != null }.map { it.src },
        )
        RequestHeadersStore.clear()
        LiveStreamsStore.clear()
        items.forEach { RequestHeadersStore.put(it) }
        resetSeriesState()
        val extractorItem = items.firstOrNull { it.isExtractorItem() }
        if (extractorItem != null) {
            if (extractorItem.extractor.equals("majed", ignoreCase = true)) {
                startMajedMatch(extractorItem)
                return
            }
            startSeriesExtraction(extractorItem)
            return
        }
        if (items.isNotEmpty() && items.all { it.isYoutubeItem() }) {
            loadYoutubeEntries(items)
            return
        }

        loadDirectPlaylist(items)
    }

    private fun loadDirectPlaylist(items: List<PlaylistItem>) {
        items.forEach { it ->
            if (it.live) LiveStreamsStore.markLive(it.src)
        }
        nextYoutubeRequestId()
        val generation = ++loadGeneration
        directLoadJob?.cancel()

        _uiState.update {
            it.copy(
                playlist = items,
                currentIndex = 0,
                hasValidPlaylist = true,
                errorMessage = null,
                resolvingYoutube = false,
                playbackEnded = false,
                qualityOptions = emptyList(),
                selectedQualityLabel = "Auto",
                isAdaptiveSource = false,
                audioOptions = emptyList(),
                selectedAudioLabel = "",
                captionOptions = listOf(CaptionTrackOption(label = "Off", isOff = true)),
                selectedCaptionLabel = "Off",
                servers = emptyList(),
                selectedServerId = null,
                selectedServerLabel = "",
                serversOpen = false,
            )
        }
        directLoadJob = viewModelScope.launch {
            // Media item building may fetch the manifest off the main thread
            // (ClearKey kid augmentation below). If a newer playlist arrived
            // meanwhile, this load must not overwrite it.
            val mediaItems = items.map { item -> withContext(Dispatchers.IO) { buildDirectMediaItem(item) } }
            if (generation != loadGeneration) return@launch
            player.setMediaItems(mediaItems)
            player.prepare()
            player.playWhenReady = true
            showTransientBuffering()
            refreshQualityOptions()
            showControls(resetTimer = true)
        }
    }

    private suspend fun buildDirectMediaItem(item: PlaylistItem): MediaItem {
        val media = parseMediaSource(item)
        val builder = MediaItem.Builder()
            .setUri(Uri.parse(media.uri))
            // Clean URI only: item.src may carry a ###key:kid suffix.
            .setMediaId(media.uri.substringBefore('?'))
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(item.title)
                    .build(),
            )

        // A known extension wins; anything else (a playlist served as .css, for
        // example) is settled by asking the server what the body actually is.
        // Probe with the same headers playback will send, custom ones too.
        val probeHeaders = buildMap {
            putAll(item.headers)
            item.userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
            item.referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
        }
        val offline = item.offlineKind != null
        val probedType = when (item.offlineKind) {
            "dash" -> MimeTypes.APPLICATION_MPD
            "hls" -> MimeTypes.APPLICATION_M3U8
            else -> StreamType.mimeTypeFor(media.uri, probeHeaders)
        }
        probedType?.let { builder.setMimeType(it) }
        if (!offline && probedType == MimeTypes.APPLICATION_M3U8) markIfLiveHls(media.uri, probeHeaders)

        if (media.clearKey != null) {
            val licenseUri = if (offline) media.clearKey.licenseUri
            else maybeAugmentClearKeyWithManifestKids(media.uri, media.clearKey.licenseUri, item)
            builder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                    .setLicenseUri(licenseUri)
                    .build(),
            )
        } else if (!offline && probedType == MimeTypes.APPLICATION_MPD) {
            // No keys in the link: use the ClearKey license URL (Laurl) the
            // manifest itself declares, when it declares one.
            fetchManifestLaurl(media.uri, item)?.let { laurl ->
                builder.setDrmConfiguration(
                    MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                        .setLicenseUri(laurl)
                        .build(),
                )
            }
        }

        return builder.build()
    }


    private suspend fun fetchManifestLaurl(uri: String, item: PlaylistItem): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL(uri).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 5000
                    instanceFollowRedirects = true
                    item.userAgent?.takeIf { it.isNotBlank() }?.let { setRequestProperty("User-Agent", it) }
                    item.referer?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                    item.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    Regex("""Laurl[^>]*>([^<]+)<""").find(body)?.groupValues?.get(1)
                        ?.replace("&amp;", "&")?.trim()?.takeIf { it.startsWith("http") }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }

    /**
     * Some DASH bots encode the ClearKey kid differently than the manifest
     * itself (hex vs base64, dashes, stray characters). The ClearKey CDM
     * matches the license by the kid derived from the manifest's
     * cenc:default_KID, so any encoding skew ends in ERROR_DRM_NO_LICENSE.
     * Best-effort fix: fetch the manifest once and offer every default_KID it
     * declares, mapped to the provided key. Failures keep the bot-provided
     * license (previous behavior).
     */
    private suspend fun maybeAugmentClearKeyWithManifestKids(
        uri: String,
        licenseUri: String,
        item: PlaylistItem,
    ): String = withContext(Dispatchers.IO) {
        val lower = uri.substringBefore('?').lowercase()
        val isDash = lower.endsWith(".mpd") || lower.contains(".ism/")
        if (!isDash) return@withContext licenseUri
        val cacheKey = uri.substringBefore('?').substringBefore('#')
        val cached = synchronized(clearKeyManifestKidsCache) { clearKeyManifestKidsCache[cacheKey] }
        if (cached != null) return@withContext cached

        val kidUrls = runCatching {
            fetchManifestKidUrls(uri, item)
        }.getOrDefault(emptyList())

        val merged = if (kidUrls.isEmpty()) {
            licenseUri
        } else {
            val attempt = runCatching { mergeKidsIntoJwk(licenseUri, kidUrls) }.getOrNull()
            attempt ?: licenseUri
        }
        synchronized(clearKeyManifestKidsCache) { clearKeyManifestKidsCache[cacheKey] = merged }
        merged
    }

    private fun fetchManifestKidUrls(uri: String, item: PlaylistItem): List<String> {
        // Manual redirects: never downgrade https, never forward the Referer
        // (or any credential header) to a different host.
        var current = uri.substringBefore("###")
        var sendReferer = true
        repeat(6) { hop ->
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 5000
                instanceFollowRedirects = false
                item.userAgent?.takeIf { it.isNotBlank() }?.let { setRequestProperty("User-Agent", it) }
                if (sendReferer) {
                    item.referer?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return emptyList()
                    if (hop == 5) return emptyList()
                    val next = try {
                        java.net.URI(current).resolve(location).toString()
                    } catch (e: Exception) {
                        return emptyList()
                    }
                    if (UrlShape.isDowngrade(current, next)) return emptyList()
                    if (UrlShape.isCrossHost(current, next)) sendReferer = false
                    current = next
                    return@repeat
                }
                if (code !in 200..299) return emptyList()
                // Bounded read: a manifest is small; anything huge is not one.
                val body = conn.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    val out = java.io.ByteArrayOutputStream()
                    while (out.size() < 2 * 1024 * 1024) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                }
                return manifestKidRegex.findAll(body)
                    .mapNotNull { match -> kidBytesFromUuid(match.groupValues[1]) }
                    .distinct()
                    .toList()
            } finally {
                conn.disconnect()
            }
        }
        return emptyList()
    }

    private fun kidBytesFromUuid(uuidish: String): String? {
        val hex = uuidish.replace("-", "").lowercase()
        if (hex.length != 32) return null
        val bytes = ByteArray(16)
        for (i in bytes.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun mergeKidsIntoJwk(licenseUri: String, kids: List<String>): String {
        val json = Base64.decode(licenseUri.removePrefix(CLEARKEY_DATA_URI_PREFIX), Base64.DEFAULT)
            .toString(Charsets.UTF_8)
        val jwk = JSONObject(json)
        val keys = jwk.optJSONArray("keys") ?: JSONArray()
        val existingKids = (0 until keys.length())
            .mapNotNull { index -> keys.optJSONObject(index)?.optString("kid") }
            .toSet()
        val keyMaterial = (0 until keys.length())
            .mapNotNull { index -> keys.optJSONObject(index)?.optString("k") }
            .firstOrNull()
        for (kid in kids) {
            if (kid in existingKids) continue
            keys.put(
                JSONObject()
                    .put("kty", "oct")
                    .put("k", keyMaterial)
                    .put("kid", kid),
            )
        }
        jwk.put("keys", keys)
        val encodedJwk = Base64.encodeToString(jwk.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "$CLEARKEY_DATA_URI_PREFIX$encodedJwk"
    }

    private fun loadYoutubeEntries(items: List<PlaylistItem>) {
        val firstPlaylist = items.firstOrNull { it.isYoutubePlaylist() && it.youtubeIndex == null }
        if (firstPlaylist != null) {
            resolveYoutubePlaylist(firstPlaylist.src)
            return
        }

        val normalizedItems = items.mapIndexed { index, item ->
            item.copy(title = item.title.ifBlank { "YouTube video ${index + 1}" })
        }
        _uiState.update {
            it.copy(
                playlist = normalizedItems,
                currentIndex = 0,
                hasValidPlaylist = true,
                errorMessage = null,
                resolvingYoutube = true,
                isBuffering = true,
                playbackEnded = false,
                qualityOptions = emptyList(),
                selectedQualityLabel = "Resolving",
                audioOptions = emptyList(),
                selectedAudioLabel = "",
                captionOptions = listOf(CaptionTrackOption(label = "Off", isOff = true)),
                selectedCaptionLabel = "Off",
                extractionLoading = true,
            )
        }
        resolveYoutubeItem(normalizedItems.first(), 0, startPositionMs = 0L, autoplay = true)
    }

    private fun resolveYoutubePlaylist(src: String) {
        val requestId = nextYoutubeRequestId()
        _uiState.update {
            it.copy(
                playlist = listOf(PlaylistItem(title = "Loading playlist", src = src, youtubeIndex = 1)),
                currentIndex = 0,
                hasValidPlaylist = true,
                errorMessage = null,
                resolvingYoutube = true,
                isBuffering = true,
                playbackEnded = false,
                qualityOptions = emptyList(),
                selectedQualityLabel = "Resolving",
                extractionLoading = true,
            )
        }
        ytdlpClient.fetch(YtDlpParser.playlistTitlesRequest(src)) { text ->
            if (requestId != youtubeRequestId) return@fetch
            runCatching { YtDlpParser.parsePlaylistItems(src, text) }
                .onSuccess { playlist ->
                    if (playlist.isEmpty()) {
                        _uiState.update {
                            it.copy(
                                resolvingYoutube = false,
                                isBuffering = false,
                                extractionLoading = false,
                                errorMessage = "No videos returned by yt-dlp playlist request",
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                playlist = playlist,
                                currentIndex = 0,
                                hasValidPlaylist = true,
                                errorMessage = null,
                            )
                        }
                        resolveYoutubeItem(playlist.first(), 0, startPositionMs = 0L, autoplay = true)
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                                resolvingYoutube = false,
                                isBuffering = false,
                                extractionLoading = false,
                                errorMessage = Redact.text(error.message).ifBlank { "Failed to parse YouTube playlist" },
                        )
                    }
                }
        }
    }

    private fun resolveYoutubeItem(
        item: PlaylistItem,
        index: Int,
        startPositionMs: Long,
        autoplay: Boolean,
    ) {
        val requestId = nextYoutubeRequestId()
        showTransientBuffering()
        _uiState.update {
            it.copy(
                currentIndex = index,
                playlistOpen = false,
                settingsOpen = false,
                settingsPanel = SettingsPanel.Home,
                resolvingYoutube = true,
                isBuffering = true,
                playbackEnded = false,
                qualityOptions = emptyList(),
                selectedQualityLabel = "Resolving",
                audioOptions = emptyList(),
                selectedAudioLabel = "",
                captionOptions = listOf(CaptionTrackOption(label = "Off", isOff = true)),
                selectedCaptionLabel = "Off",
                errorMessage = null,
                extractionLoading = true,
            )
        }

        ytdlpClient.fetch(YtDlpParser.videoRequest(item.src, item.youtubeIndex)) { text ->
            if (requestId != youtubeRequestId) return@fetch
            runCatching { YtDlpParser.parseMediaResult(text) }
                .onSuccess { result ->
                    val sorted = result.options.sortedWith(
                        compareByDescending<YoutubeMediaOption> { it.height ?: 0 }
                            .thenBy { it.label },
                    )
                    // Cap at 1080p and default to 480p (user can change).
                    val capped = sorted.filter { it.height == null || it.height <= 1080 }
                    val options = if (capped.isNotEmpty()) capped else sorted
                    val preferred = options.firstOrNull { it.height == 480 } ?: options.first()
                    val title = if (isPlaceholderTitle(item.title)) {
                        result.title.ifBlank { item.title }
                    } else {
                        item.title
                    }
                    _uiState.update { state ->
                        val updatedPlaylist = state.playlist.toMutableList().also { list ->
                            if (index in list.indices && isPlaceholderTitle(list[index].title)) {
                                list[index] = list[index].copy(title = result.title.ifBlank { list[index].title })
                            }
                        }
                        state.copy(playlist = updatedPlaylist)
                    }
                    playYoutubeOption(
                        option = preferred,
                        title = title,
                        index = index,
                        startPositionMs = startPositionMs,
                        autoplay = autoplay,
                        allOptions = options,
                    )
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                            resolvingYoutube = false,
                            isBuffering = false,
                            extractionLoading = false,
                            errorMessage = Redact.text(error.message).ifBlank { "Failed to resolve YouTube video" },
                        )
                    }
                }
        }
    }

    @OptIn(UnstableApi::class)
    private fun playYoutubeOption(
        option: YoutubeMediaOption,
        title: String,
        index: Int,
        startPositionMs: Long,
        autoplay: Boolean,
        allOptions: List<YoutubeMediaOption>,
    ) {
        showTransientBuffering()
        val videoItem = MediaItem.Builder()
            .setUri(option.videoUrl)
            .setMediaId("youtube:$index:${option.label}")
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(title)
                    .build(),
            )
            .build()
        val sourceFactory = ProgressiveMediaSource.Factory(httpDataSourceFactory)
        val videoSource = sourceFactory.createMediaSource(videoItem)
        val mediaSource = if (option.audioUrl.isNullOrBlank()) {
            videoSource
        } else {
            val audioItem = MediaItem.Builder()
                .setUri(option.audioUrl)
                .setMediaId("youtube:$index:audio")
                .build()
            val audioSource = sourceFactory.createMediaSource(audioItem)
            MergingMediaSource(true, videoSource, audioSource)
        }

        player.setMediaSource(mediaSource, startPositionMs)
        player.playWhenReady = autoplay
        player.prepare()

        _uiState.update {
            it.copy(
                currentIndex = index,
                hasValidPlaylist = true,
                resolvingYoutube = false,
                errorMessage = null,
                playbackEnded = false,
                isAdaptiveSource = false,
                selectedQualityLabel = option.label,
                extractionLoading = false,
                qualityOptions = allOptions.map { mediaOption ->
                    QualityOption(
                        label = mediaOption.label,
                        height = mediaOption.height,
                        selectable = true,
                        youtubeVideoUrl = mediaOption.videoUrl,
                        youtubeAudioUrl = mediaOption.audioUrl,
                    )
                },
            )
        }
        updatePolling(true)
        updateAutoHide()
    }

    private fun nextYoutubeRequestId(): Int {
        youtubeRequestId += 1
        return youtubeRequestId
    }

    private fun isPlaceholderTitle(title: String): Boolean =
        title.isBlank() || title.trim() == "YouTube video" || title.startsWith("YouTube video ")

    fun setError(message: String) {
        nextYoutubeRequestId()
        _uiState.update { it.copy(errorMessage = Redact.text(message), hasValidPlaylist = false) }
    }

    /**
     * Signed-link recovery: a 401/403 on a variant/segment/key request
     * usually means the shared links were invalidated (bot /killlinks or
     * ban-epoch rotation) while the personal master link is still valid.
     * Re-request the master for fresh variant links and resume at the
     * current position (live edge for live). Returns false — showing the
     * normal error — when the master itself is refused (banned/expired
     * personal link), the item is not a direct stream, or the attempt
     * budget (3 per minute) is exhausted.
     */
    private fun tryAutoRecover(error: PlaybackException): Boolean {
        var responseCode: Int? = null
        var failingUri: String? = null
        var current: Throwable? = error
        while (current != null) {
            if (current is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                responseCode = current.responseCode
                failingUri = current.dataSpec.uri.toString()
            }
            current = current.cause
        }
        if (responseCode != 401 && responseCode != 403) return false
        val index = player.currentMediaItemIndex
        val item = _uiState.value.playlist.getOrNull(index) ?: return false
        if (item.isYoutubeItem() || item.isExtractorItem() || item.offlineKind != null) return false
        if (!item.src.startsWith("http")) return false
        // The master itself was refused: personal link banned/expired.
        val masterUri = parseMediaSource(item).uri
        if (failingUri != null && failingUri == masterUri) return false
        if (recoveryJob?.isActive == true) return true
        val now = System.currentTimeMillis()
        recoveryAttemptTimesMs.removeAll { now - it > 60_000 }
        if (recoveryAttemptTimesMs.size >= 3) return false
        recoveryAttemptTimesMs.add(now)
        val attempt = recoveryAttemptTimesMs.size
        val resumePositionMs = player.currentPosition.coerceAtLeast(0L)
        val wasLive = item.live || player.isCurrentMediaItemLive
        val shouldPlay = player.playWhenReady
        val generation = loadGeneration
        _uiState.update { it.copy(errorMessage = null, isBuffering = true) }
        showTransientBuffering()
        recoveryJob = viewModelScope.launch {
            delay(1_000L * attempt)
            if (generation != loadGeneration) return@launch
            // If the master itself now refuses us, stop with the real error.
            val masterCode = withContext(Dispatchers.IO) { probeMasterStatus(item, masterUri) }
            if (generation != loadGeneration) return@launch
            if (masterCode == 401 || masterCode == 403) {
                _uiState.update {
                    it.copy(errorMessage = extractDetailedErrorMessage(error), isBuffering = false)
                }
                return@launch
            }
            val mediaItem = withContext(Dispatchers.IO) { buildDirectMediaItem(item) }
            if (generation != loadGeneration) return@launch
            if (index !in 0 until player.mediaItemCount) return@launch
            player.replaceMediaItem(index, mediaItem)
            if (wasLive) player.seekToDefaultPosition(index)
            else player.seekTo(index, resumePositionMs)
            player.prepare()
            player.playWhenReady = shouldPlay
        }
        return true
    }

    /** Status of the original master link, or null on network failure. */
    private fun probeMasterStatus(item: PlaylistItem, masterUri: String): Int? =
        runCatching {
            val conn = (URL(masterUri).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 5000
                instanceFollowRedirects = true
                item.userAgent?.takeIf { it.isNotBlank() }?.let { setRequestProperty("User-Agent", it) }
                item.referer?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                item.headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            try {
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

    /**
     * Turns a PlaybackException into a short, safe line: error code, stream
     * classification, HTTP status and the failing host. Response bodies,
     * signed query strings and header values (Cookie above all) never reach
     * the screen or Logcat — screenshots of this error are how users report
     * problems. Debug builds additionally get the redacted URL path and the
     * cause class.
     */
    private fun extractDetailedErrorMessage(error: PlaybackException): String {
        val code = runCatching { error.errorCodeName }.getOrNull() ?: error.errorCode.toString()
        var current: Throwable? = error
        var causeClass: String? = null
        var uri: String? = null
        var responseCode: Int? = null
        while (current != null) {
            if (current !== error && causeClass == null) {
                causeClass = current.javaClass.simpleName
            }
            if (current is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                responseCode = current.responseCode
            }
            if (current is androidx.media3.datasource.HttpDataSource.HttpDataSourceException && uri == null) {
                uri = current.dataSpec.uri.toString()
            }
            current = current.cause
        }

        val parts = mutableListOf<String>()
        parts += "[" + code + "]"
        if (uri != null) {
            parts += StreamType.describe(uri)
            parts += Redact.host(uri)
        }
        if (responseCode != null) parts += "HTTP " + responseCode
        if (com.vplyr.BuildConfig.DEBUG) {
            causeClass?.let { parts += it }
            uri?.let { parts += Redact.url(it) }
        }
        val line = parts.joinToString(" - ")
        runCatching { android.util.Log.e("VplyrPlayback", line) }
        return line
    }

    /** Stops background audio when leaving the player (home/recentApps). */
    fun pausePlayback() {
        try {
            player.pause()
        } catch (e: Exception) {
        }
    }

    fun togglePlayPause() {        if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
        onUserInteraction()
    }

    fun seekBack10() {
        player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0))
        onUserInteraction()
    }

    fun seekForward10() {
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        player.seekTo((player.currentPosition + 10_000).coerceAtMost(duration))
        onUserInteraction()
    }

    fun seekTo(positionMs: Long) {
        if (positionMs > player.bufferedPosition) {
            showTransientBuffering()
        }
        player.seekTo(positionMs)
        _uiState.update { it.copy(positionMs = positionMs) }
        onUserInteraction()
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        val muted = clamped == 0f
        player.volume = if (muted) 0f else clamped
        _uiState.update { it.copy(volume = clamped, isMuted = muted) }
        onUserInteraction()
    }

    fun toggleMute() {
        val muted = !_uiState.value.isMuted
        val restoredVolume = _uiState.value.volume.takeIf { it > 0f } ?: 1f
        player.volume = if (muted) 0f else restoredVolume
        _uiState.update { it.copy(volume = restoredVolume, isMuted = muted) }
        onUserInteraction()
    }

    fun cycleScaleMode() {
        val next = when (_uiState.value.scaleMode) {
            VideoScaleMode.Fill -> VideoScaleMode.Fit
            VideoScaleMode.Fit -> VideoScaleMode.Zoom
            VideoScaleMode.Zoom -> VideoScaleMode.Fill
        }
        _uiState.update { it.copy(scaleMode = next) }
        onUserInteraction()
    }

    fun togglePlaylist() {
        _uiState.update { it.copy(playlistOpen = !it.playlistOpen) }
        onUserInteraction()
        updateAutoHide()
    }

    fun toggleSettings() {
        _uiState.update {
            it.copy(
                settingsOpen = !it.settingsOpen,
                settingsPanel = if (!it.settingsOpen) SettingsPanel.Home else it.settingsPanel,
            )
        }
        onUserInteraction()
        updateAutoHide()
    }

    fun closeMenus() {
        _uiState.update {
            it.copy(
                settingsOpen = false,
                settingsPanel = SettingsPanel.Home,
                playlistOpen = false,
                serversOpen = false,
            )
        }
        onUserInteraction()
        updateAutoHide()
    }

    /** Opens/closes the Server's bar (no-op when the episode has no servers). */
    fun toggleServers() {
        if (_uiState.value.servers.isEmpty()) return
        _uiState.update { it.copy(serversOpen = !it.serversOpen) }
        onUserInteraction()
        updateAutoHide()
    }

    /**
     * Plays a specific server for the episode the bar refers to. The chosen
     * server is attempted alone (no silent fallback) so the user sees exactly
     * which server failed and can pick another chip.
     */
    fun selectServer(server: ServerOption) {
        val ref = lastRequestedRef
        if (ref != null) {
            _uiState.update {
                it.copy(serversOpen = false, selectedServerId = server.id, selectedServerLabel = server.label)
            }
            resolveAndPlayEpisode(
                index = lastRequestedIndex,
                ref = ref,
                serverIdOverride = server.id,
                refreshServers = false,
            )
            return
        }
        val majedItem = lastMajedItem
        if (majedItem != null) {
            _uiState.update {
                it.copy(serversOpen = false, selectedServerId = server.id, selectedServerLabel = server.label)
            }
            startMajedMatch(majedItem, serverIdOverride = server.id)
            return
        }
    }

    /**
     * Saves a per-site default server (long-press on a chip). Latin labels are
     * matched case-insensitively next time the same extractor resolves an
     * episode; with no saved default the first server always opens.
     */
    fun setDefaultServer(server: ServerOption) {
        val extractorId = seriesExtractor?.id ?: if (lastMajedItem != null) "majed" else null ?: return
        defaultServerPrefs().edit().putString(defaultServerKey(extractorId), server.label).apply()
        _uiState.update { it.copy(defaultServerLabel = server.label) }
        onUserInteraction()
    }

    private fun defaultServerPrefs() =
        getApplication<Application>().getSharedPreferences(SERVER_PREFS, android.content.Context.MODE_PRIVATE)

    private fun defaultServerKey(extractorId: String) = "default_server_$extractorId"

    fun setSettingsPanel(panel: SettingsPanel) {
        _uiState.update { it.copy(settingsPanel = panel) }
        onUserInteraction()
    }

    fun selectPlaylistItem(index: Int) {
        val current = _uiState.value
        val seriesItem = current.playlist.getOrNull(index)
        if (current.seriesActive && seriesItem?.series != null) {
            val ref = seriesItem.series
            if (ref.epNum == null) {
                loadSeriesSeason(ref.seasonNum)
            } else {
                resolveAndPlayEpisode(index, ref)
            }
            return
        }
        if (index in _uiState.value.playlist.indices) {
            val item = _uiState.value.playlist[index]
            if (item.isYoutubeItem()) {
                resolveYoutubeItem(item, index, startPositionMs = 0L, autoplay = true)
            } else {
                showTransientBuffering()
                player.seekTo(index, 0)
                _uiState.update { it.copy(currentIndex = index, playlistOpen = false) }
            }
            onUserInteraction()
            updateAutoHide()
        }
    }

    fun selectQuality(option: QualityOption) {
        if (!option.selectable) return

        if (option.youtubeVideoUrl != null) {
            val resumePosition = player.currentPosition.coerceAtLeast(0L)
            val shouldPlay = player.playWhenReady
            playYoutubeOption(
                option = YoutubeMediaOption(
                    label = option.label,
                    videoUrl = option.youtubeVideoUrl,
                    audioUrl = option.youtubeAudioUrl,
                    height = option.height,
                ),
                title = _uiState.value.playlist.getOrNull(_uiState.value.currentIndex)?.title.orEmpty(),
                index = _uiState.value.currentIndex,
                startPositionMs = resumePosition,
                autoplay = shouldPlay,
                allOptions = _uiState.value.qualityOptions.mapNotNull {
                    val videoUrl = it.youtubeVideoUrl ?: return@mapNotNull null
                    YoutubeMediaOption(it.label, videoUrl, it.youtubeAudioUrl, it.height)
                },
            )
            onUserInteraction()
            return
        }

        if (option.isAuto) {
            showTransientBuffering()
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .clearVideoSizeConstraints()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .build(),
            )
            _uiState.update { it.copy(selectedQualityLabel = option.label, settingsPanel = SettingsPanel.Home) }
        } else if (option.height != null) {
            showTransientBuffering()
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                    .setMaxVideoSize(Int.MAX_VALUE, option.height)
                    .setMinVideoSize(0, option.height)
                    .build(),
            )
            _uiState.update { it.copy(selectedQualityLabel = option.label, settingsPanel = SettingsPanel.Home) }
        }
        onUserInteraction()
    }

    fun selectSpeed(speed: Float, label: String) {
        player.setPlaybackSpeed(speed)
        _uiState.update { it.copy(playbackSpeed = speed, settingsPanel = SettingsPanel.Home) }
        onUserInteraction()
    }

    // ================= Embedded series extraction =================

    private fun resetSeriesState() {
        extractionJob?.cancel()
        synchronized(challengeLock) {
            challengeDeferred?.complete(false)
            challengeDeferred = null
        }
        challengeFailHost = null
        challengeFailCount = 0
        seriesExtractor = null
        seriesSiteClient = null
        seriesName = ""
        seriesSeasons = emptyList()
        expandedSeason = 0
        seasonEpisodes = emptyMap()
        lastRequestedRef = null
        lastMajedItem = null
        _uiState.update {
            it.copy(
                seriesActive = false,
                extractionLoading = false,
                challengeUrl = null,
                servers = emptyList(),
                selectedServerId = null,
                selectedServerLabel = "",
                serversOpen = false,
                defaultServerLabel = null,
            )
        }
    }

    /** A deep link that asked for a download rather than playback. */
    data class DeepLinkDownload(
        val title: String,
        val url: String,
        val userAgent: String = "",
        val referer: String = "",
        val drmKey: String = "",
        val drmKid: String = "",
        /** "Name: value" lines for DownloadEngine.enqueue's extraHeaders. */
        val extraHeaders: String = "",
    )

    /**
     * Resolves the first item of a deep link to a direct stream, for a link that
     * carries mode=download. Direct sources are used as they are; page items go
     * through the same extractor the player uses, so the bot's {title, extractor,
     * pageUrl} items resolve to the stream they would have played.
     */
    suspend fun resolveDeepLinkDownload(items: List<PlaylistItem>): DeepLinkDownload? {
        val item = items.firstOrNull() ?: return null
        if (item.src.isNotBlank() && !item.isExtractorItem()) {
            return DeepLinkDownload(
                title = item.title,
                url = item.src,
                userAgent = item.userAgent.orEmpty(),
                referer = item.referer.orEmpty(),
                drmKey = item.drmKey.orEmpty(),
                drmKid = item.drmKid.orEmpty(),
                extraHeaders = item.headers.entries.joinToString("\n") { (k, v) -> "$k: $v" },
            )
        }
        val pageUrl = item.pageUrl ?: item.series?.pageUrl ?: item.src.takeIf { it.isNotBlank() } ?: return null
        val extractor = extractorFor(item.extractor)
        val siteClient = SiteClient(getApplication(), extractor.id)
        val fetch = Fetcher(
            siteClient,
            { url -> awaitChallengeClearance(url) },
            { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadPage(url) },
            { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadWatchPage(url) },
        )
        val episode = EpisodeRef(item.series?.seasonNum ?: 1, item.series?.epNum ?: 1, pageUrl)
        val stream = withContext(Dispatchers.IO) { extractor.resolveStream(episode, fetch, null) } ?: return null
        return DeepLinkDownload(
            title = item.title,
            url = stream.url,
            userAgent = stream.userAgent.orEmpty(),
            referer = stream.referer.orEmpty(),
            drmKey = item.drmKey.orEmpty(),
            drmKid = item.drmKid.orEmpty(),
        )
    }

    /** One episode the download sheet can offer. */
    data class EpisodeOption(
        val seasonNum: Int,
        val epNum: Int,
        val pageUrl: String,
        val label: String,
    )

    private fun fetcherFor(extractor: com.vplyr.extractor.Extractor): Fetcher = Fetcher(
        SiteClient(getApplication(), extractor.id),
        { url -> awaitChallengeClearance(url) },
        { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadPage(url) },
        { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadWatchPage(url) },
    )

    /**
     * Lists the episodes of a series page for the download sheet. The extractor
     * gives season and episode numbers plus the episode URL; the site's own
     * titles are not exposed by it, so the label carries the number and any
     * readable slug from the URL.
     */
    suspend fun listEpisodes(item: PlaylistItem): List<EpisodeOption> {
        val pageUrl = item.pageUrl ?: item.series?.pageUrl ?: item.src
        if (pageUrl.isBlank()) return emptyList()
        val extractor = extractorFor(item.extractor)
        val fetch = fetcherFor(extractor)
        val descriptor = withContext(Dispatchers.IO) { extractor.describe(pageUrl, fetch) }
        val out = mutableListOf<EpisodeOption>()
        // A series can list dozens of seasons; the first few are what the sheet
        // shows, and the rest stay reachable from the site itself.
        descriptor.seasons.take(8).forEach { season ->
            val episodes = try {
                withContext(Dispatchers.IO) { extractor.loadSeason(season, fetch) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            episodes.forEach { ep ->
                out += EpisodeOption(
                    seasonNum = ep.seasonNum,
                    epNum = ep.epNum,
                    pageUrl = ep.pageUrl,
                    label = episodeOptionLabel(ep),
                )
            }
        }
        return out
    }

    private fun episodeOptionLabel(ep: com.vplyr.extractor.EpisodeRef): String {
        val base = "S" + ep.seasonNum.toString().padStart(2, '0') +
            " E" + ep.epNum.toString().padStart(2, '0')
        val slug = ep.pageUrl.substringAfterLast('/').substringBefore('?')
            .replace('-', ' ')
            .replace("_", " ")
        val looksReadable = slug.length in 3..60 && slug.any { it.isLetter() } &&
            !slug.contains("http") && slug.count { it.isDigit() } < slug.length / 2
        return if (looksReadable) base + " - " + slug else base
    }

    /** Resolves one chosen episode to a direct stream for downloading. */
    suspend fun resolveEpisodeStream(item: PlaylistItem, episode: EpisodeOption): DeepLinkDownload? {
        val extractor = extractorFor(item.extractor)
        val fetch = fetcherFor(extractor)
        val ref = EpisodeRef(episode.seasonNum, episode.epNum, episode.pageUrl)
        val stream = withContext(Dispatchers.IO) { extractor.resolveStream(ref, fetch, null) } ?: return null
        return DeepLinkDownload(
            title = item.title.ifBlank { episode.label },
            url = stream.url,
            userAgent = stream.userAgent.orEmpty(),
            referer = stream.referer.orEmpty(),
            drmKey = item.drmKey.orEmpty(),
            drmKid = item.drmKid.orEmpty(),
        )
    }

    private fun extractorFor(id: String?): com.vplyr.extractor.Extractor {
        // Forward EVERY JsExecutor method. The interface carries default
        // implementations returning null — overriding only executeDecoder
        // silently disables loadPage/loadWatchPage/fetchJsonViaBrowser for
        // the extractor (this broke all hidden-browser fallbacks).
        val js: JsExecutor = object : JsExecutor {
            override suspend fun executeDecoder(script: String, pageUrl: String): String? =
                jsExecutor?.executeDecoder(script, pageUrl)

            override suspend fun loadPage(url: String): String? =
                jsExecutor?.loadPage(url)

            override suspend fun loadWatchPage(url: String): String? =
                jsExecutor?.loadWatchPage(url)

            override suspend fun fetchJsonViaBrowser(
                pageUrl: String,
                apiPath: String,
                headers: Map<String, String>,
            ): String? = jsExecutor?.fetchJsonViaBrowser(pageUrl, apiPath, headers)
        }
        // Unknown extractor names are an explicit error, never a silent
        // fall-through to TopCinema (which would fetch the page with the
        // wrong site's logic). DeepLinkParser rejects them even earlier.
        return when {
            id.equals("faselhd", ignoreCase = true) -> FaselHdExtractor(js)
            id.equals("egydead", ignoreCase = true) -> EgyDeadExtractor(js)
            id.equals("krmzy", ignoreCase = true) -> KrmzyExtractor()
            id.equals("topcinema", ignoreCase = true) -> TopCinemaExtractor()
            id.equals("ostora", ignoreCase = true) ->
                OstoraExtractor { OstoraConfigStore.load(getApplication()) }
            else -> throw IllegalArgumentException("Unknown extractor")
        }
    }

    private fun extractionErrorMessage(
        e: Exception,
        extractor: com.vplyr.extractor.Extractor? = null,
        fallback: String,
    ): String {
        val base = if (e is EgyDeadFailure) {
            e.arabic
        } else if (e is ChallengeNeeded) {
            "تعذّر تجاوز حماية Cloudflare (انتهت المهلة)."
        } else if (e is ChallengeRecurred) {
            getApplication<Application>().getString(com.vplyr.R.string.challenge_recurred)
        } else {
            e.message?.takeIf { it.isNotBlank() } ?: fallback
        }
        // Clean message for the user; the extractor trace (which can carry
        // signed URLs) only in debug builds, and redacted even then.
        val clean = Redact.text(base)
        if (!com.vplyr.BuildConfig.DEBUG) return clean
        val trace = Redact.text(extractor?.lastTrace().orEmpty())
        return if (trace.isNotBlank()) {
            "$clean\n---- debug ----\n$trace"
        } else {
            "$clean\n---- debug ----\n(no trace — failure was before resolveStream)"
        }
    }

    private fun startSeriesExtraction(item: PlaylistItem) {
        extractionJob?.cancel()
        // Stop any running playback immediately so no background audio leaks
        // into the extraction screen.
        try {
            player.pause()
        } catch (e: Exception) {
        }
        val extractor = try {
            extractorFor(item.extractor)
        } catch (e: IllegalArgumentException) {
            _uiState.update {
                it.copy(extractionLoading = false, errorMessage = "Unknown extractor in link")
            }
            return
        }
        seriesExtractor = extractor
        val client = SiteClient(getApplication(), extractor.id)
        seriesSiteClient = client
        extractionJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    extractionLoading = true,
                    extractionMessage = "",
                    errorMessage = null,
                    hasValidPlaylist = false,
                    playlist = emptyList(),
                )
            }
            try {
                val fetch = Fetcher(
                    client,
                    { url -> awaitChallengeClearance(url) },
                    { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadPage(url) },
                    { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadWatchPage(url) },
                )
                val desc = withContext(Dispatchers.IO) {
                    extractor.describe(item.pageUrl.orEmpty(), fetch)
                }
                seriesName = desc.name.ifBlank { item.title }
                seriesSeasons = desc.seasons.sortedBy { it.num }
                if (seriesSeasons.isEmpty()) throw IllegalStateException("لم يتم العثور على مواسم في هذه الصفحة.")
                val first = seriesSeasons.first()
                val eps = withContext(Dispatchers.IO) { extractor.loadSeason(first, fetch) }
                if (eps.isEmpty()) throw IllegalStateException("لم يتم العثور على حلقات في هذه الصفحة.")
                seasonEpisodes = mapOf(first.num to eps)
                expandedSeason = first.num
                val display = buildSeriesDisplay()
                _uiState.update {
                    it.copy(
                        playlist = display,
                        currentIndex = 0,
                        hasValidPlaylist = display.isNotEmpty(),
                        seriesActive = true,
                        extractionLoading = false,
                    )
                }
                challengeFailHost = null
                challengeFailCount = 0
                showControls(resetTimer = true)
                // Series link → show EVERY episode first and wait for the user
                // to pick one (krmzy.py flow). The chosen episode then resolves
                // and reveals its servers in the Server's bar. No autoplay.
                _uiState.update { it.copy(playlistOpen = true) }
                updateAutoHide()
                onUserInteraction()
            } catch (e: CancellationException) {
                // Superseded by a newer load: write no state.
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        extractionLoading = false,
                        seriesActive = false,
                        errorMessage = extractionErrorMessage(
                            e,
                            extractor,
                            "تعذّر فتح صفحة العمل. تحقق من الرابط أو الشبكة.",
                        ),
                    )
                }
            }
        }
    }

    private fun loadSeriesSeason(num: Int) {
        val extractor = seriesExtractor ?: return
        val season = seriesSeasons.find { it.num == num } ?: return
        val client = seriesSiteClient ?: return
        extractionJob?.cancel()
        extractionJob = viewModelScope.launch {
            _uiState.update { it.copy(extractionLoading = true) }
            try {
                val fetch = Fetcher(
                    client,
                    { url -> awaitChallengeClearance(url) },
                    { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadPage(url) },
                    { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadWatchPage(url) },
                )
                val eps = withContext(Dispatchers.IO) { extractor.loadSeason(season, fetch) }
                seasonEpisodes = seasonEpisodes + (num to eps)
                expandedSeason = num
                val display = buildSeriesDisplay()
                val firstEpIndex = display
                    .indexOfFirst { it.series?.seasonNum == num && it.series?.epNum != null }
                    .takeIf { it >= 0 } ?: 0
                _uiState.update {
                    it.copy(
                        playlist = display,
                        currentIndex = firstEpIndex,
                        hasValidPlaylist = true,
                        extractionLoading = false,
                    )
                }
                challengeFailHost = null
                challengeFailCount = 0
                onUserInteraction()
                updateAutoHide()
                // Season switch: refresh the cards and keep the episode list
                // open for the user to pick from (no autoplay), same as a
                // freshly-opened series link.
            } catch (e: CancellationException) {
                // Superseded by a newer load: write no state.
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        extractionLoading = false,
                        errorMessage = extractionErrorMessage(
                            e,
                            extractor,
                            "تعذّر تحميل حلقات الموسم $num.",
                        ),
                    )
                }
            }
        }
    }

    private fun resolveAndPlayEpisode(
        index: Int,
        ref: SeriesRef,
        serverIdOverride: String? = null,
        refreshServers: Boolean = true,
    ) {
        val extractor = seriesExtractor ?: return
        val client = seriesSiteClient ?: return
        extractionJob?.cancel()
        lastRequestedRef = ref
        lastRequestedIndex = index
        // Stop current playback NOW so its audio never continues behind the
        // extraction screen while the next episode resolves.
        try {
            player.pause()
        } catch (e: Exception) {
        }
        extractionJob = viewModelScope.launch {
            // Episode navigation exits playlist mode: close the panel so the
            // video fills the screen (reopen anytime via the title chip).
            _uiState.update { it.copy(extractionLoading = true, playlistOpen = false, serversOpen = false) }
            try {
                val fetch = Fetcher(
                    client,
                    { url -> awaitChallengeClearance(url) },
                    { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadPage(url) },
                    { url -> (jsExecutor ?: throw BrowserNotReadyException()).loadWatchPage(url) },
                )
                val title = _uiState.value.playlist.getOrNull(index)?.title.orEmpty()
                val ep = EpisodeRef(ref.seasonNum, ref.epNum ?: 1, ref.pageUrl)
                val savedDefault = defaultServerPrefs().getString(defaultServerKey(extractor.id), null)
                // Server list for this episode (Server's bar). A failure to
                // list must not break playback: fall back to the legacy
                // resolve-all path by passing a null server id.
                val servers = if (refreshServers) {
                    try {
                        withContext(Dispatchers.IO) { extractor.listServers(ep, fetch) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ChallengeNeeded) {
                        throw e
                    } catch (e: ChallengeRecurred) {
                        throw e
                    } catch (e: Exception) {
                        emptyList()
                    }
                } else {
                    _uiState.value.servers
                }
                val preferred = if (serverIdOverride != null) {
                    servers.firstOrNull { it.id == serverIdOverride }
                } else {
                    servers.firstOrNull { it.label.equals(savedDefault, ignoreCase = true) }
                }
                val selected = preferred ?: if (serverIdOverride != null) null else servers.firstOrNull()
                val serverId = serverIdOverride ?: selected?.id
                if (refreshServers) {
                    _uiState.update {
                        it.copy(
                            servers = servers,
                            selectedServerId = selected?.id,
                            selectedServerLabel = selected?.label.orEmpty(),
                            defaultServerLabel = savedDefault,
                        )
                    }
                }
                val stream = withContext(Dispatchers.IO) {
                    extractor.resolveStream(ep, fetch, serverId)
                } ?: throw IllegalStateException(
                    "تعذّر تشغيل ${title.ifBlank { "الحلقة" }}: السيرفر غير متاح.",
                )
                val streamItem = PlaylistItem(
                    title = title,
                    src = stream.url,
                    userAgent = stream.userAgent,
                    referer = stream.referer,
                )
                RequestHeadersStore.put(streamItem)
                player.setMediaItem(buildStreamMediaItem(streamItem))
                player.prepare()
                player.playWhenReady = true
                showTransientBuffering()
                _uiState.update {
                    it.copy(
                        currentIndex = index,
                        extractionLoading = false,
                        errorMessage = null,
                        playbackEnded = false,
                        serversOpen = false,
                    )
                }
                challengeFailHost = null
                challengeFailCount = 0
                updatePolling(true)
                updateAutoHide()
                onUserInteraction()
            } catch (e: CancellationException) {
                // Superseded by a newer load: write no state.
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        extractionLoading = false,
                        errorMessage = extractionErrorMessage(e, extractor, "تعذّر تشغيل الحلقة."),
                    )
                }
            }
        }
    }

    private fun buildSeriesDisplay(): List<PlaylistItem> {
        // Single movie/episode → one card with the series name.
        if (seriesSeasons.size == 1) {
            val eps = seasonEpisodes[seriesSeasons.first().num].orEmpty()
            if (eps.size == 1) {
                val ep = eps[0]
                return listOf(
                    PlaylistItem(
                        title = seriesName,
                        src = "",
                        series = SeriesRef(ep.seasonNum, ep.epNum, ep.pageUrl),
                    ),
                )
            }
        }
        val out = mutableListOf<PlaylistItem>()
        seriesSeasons.sortedBy { it.num }.forEach { season ->
            if (season.num == expandedSeason) {
                val eps = seasonEpisodes[season.num].orEmpty()
                if (eps.isEmpty()) {
                    out.add(
                        PlaylistItem(
                            title = seasonLabel(seriesName, season.num),
                            src = "",
                            series = SeriesRef(season.num, null, season.pageUrl),
                        ),
                    )
                } else {
                    eps.forEach { ep ->
                        out.add(
                            PlaylistItem(
                                title = episodeLabel(seriesName, ep.seasonNum, ep.epNum),
                                src = "",
                                series = SeriesRef(ep.seasonNum, ep.epNum, ep.pageUrl),
                            ),
                        )
                    }
                }
            } else {
                out.add(
                    PlaylistItem(
                        title = seasonLabel(seriesName, season.num),
                        src = "",
                        series = SeriesRef(season.num, null, season.pageUrl),
                    ),
                )
            }
        }
        return out
    }

    private var lastMajedItem: PlaylistItem? = null

    private fun startMajedMatch(item: PlaylistItem, serverIdOverride: String? = null) {
        lastMajedItem = item
        extractionJob?.cancel()
        try { player.pause() } catch (_: Exception) { }
        val savedDefaultServer = defaultServerPrefs().getString(defaultServerKey("majed"), null)
        extractionJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    extractionLoading = true,
                    extractionMessage = "",
                    errorMessage = null,
                    hasValidPlaylist = false,
                    playlist = emptyList(),
                    defaultServerLabel = savedDefaultServer,
                )
            }
            try {
                val rawId = item.pageUrl.orEmpty()
                val matchId = Regex("""\d+""").find(rawId)?.value ?: rawId.trim()
                val targetServerId = serverIdOverride ?: item.server
                val resolution = withContext(Dispatchers.IO) {
                    MajedExtractor.resolveMatch(
                        matchId = matchId,
                        serverId = targetServerId,
                        preferredServerLabel = savedDefaultServer,
                    )
                }
                val stream = resolution.stream
                val streamItem = PlaylistItem(
                    title = item.title.ifBlank { stream.channelName.orEmpty().ifBlank { "مباراة" } },
                    src = stream.url,
                    userAgent = stream.userAgent,
                    referer = stream.referer,
                )
                RequestHeadersStore.put(streamItem)
                LiveStreamsStore.markLive(stream.url)
                player.setMediaItem(buildMajedMediaItem(streamItem))
                player.prepare()
                player.playWhenReady = true
                showTransientBuffering()
                _uiState.update {
                    it.copy(
                        playlist = listOf(streamItem),
                        currentIndex = 0,
                        hasValidPlaylist = true,
                        extractionLoading = false,
                        errorMessage = null,
                        playbackEnded = false,
                        qualityOptions = emptyList(),
                        selectedQualityLabel = "Auto",
                        isAdaptiveSource = true,
                        audioOptions = emptyList(),
                        selectedAudioLabel = "",
                        captionOptions = listOf(CaptionTrackOption(label = "Off", isOff = true)),
                        selectedCaptionLabel = "Off",
                        servers = resolution.servers,
                        selectedServerId = resolution.chosenServer.id,
                        selectedServerLabel = resolution.chosenServer.label,
                        defaultServerLabel = savedDefaultServer,
                        serversOpen = false,
                    )
                }
                updatePolling(true)
                updateAutoHide()
                onUserInteraction()
            } catch (e: CancellationException) {
                // Superseded by a newer load: write no state.
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        extractionLoading = false,
                        errorMessage = "تعذّر تشغيل المباراة: ${Redact.text(e.message).ifBlank { "خطأ غير معروف" }}",
                    )
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun buildMajedMediaItem(item: PlaylistItem): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(Uri.parse(item.src))
            .setMediaId(item.src.substringBefore("###").substringBefore('?'))
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(item.title)
                    .build(),
            )
        // Majed streams are always HLS (master playlist, possibly .css-mimicry URL).
        builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        return builder.build()
    }

    @OptIn(UnstableApi::class)
    private suspend fun buildStreamMediaItem(item: PlaylistItem): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(Uri.parse(item.src))
            .setMediaId(item.src.substringBefore("###").substringBefore('?'))
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(item.title)
                    .build(),
            )
        // Probe with the same headers playback will send, custom ones too.
        val probeHeaders = buildMap {
            putAll(item.headers)
            item.userAgent?.takeIf { it.isNotBlank() }?.let { put("User-Agent", it) }
            item.referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
        }
        val probedType = StreamType.mimeTypeFor(item.src, probeHeaders)
        probedType?.let { builder.setMimeType(it) }
        if (probedType == MimeTypes.APPLICATION_M3U8) markIfLiveHls(item.src, probeHeaders)
        return builder.build()
    }

    /**
     * Keeps a live HLS stream off the disk cache. Without this the player reads
     * a cached playlist listing segments the CDN has already dropped, plays to
     * the end of that window and stops with an IO error.
     */
    private suspend fun markIfLiveHls(uri: String, headers: Map<String, String>) {
        if (StreamType.isLiveHls(uri, headers)) LiveStreamsStore.markLive(uri)
    }

    private suspend fun awaitChallengeClearance(url: String): Boolean {
        // Coalesce: if a challenge is already being solved, await that same
        // solve instead of replacing the deferred and orphaning the first
        // caller until its timeout. The fetcher retries afterwards and will
        // raise a fresh challenge if this host still needs one.
        val existing = synchronized(challengeLock) { challengeDeferred }
        if (existing != null) {
            return try {
                withTimeout(5 * 60 * 1000L) { existing.await() }
            } catch (e: TimeoutCancellationException) {
                false
            }
        }
        // Loop guard: if the same host keeps challenging after several manual
        // solves, the device/network itself is rejected — stop looping and
        // say so instead of spinning forever. Keyed by host, not the literal
        // URL, so URL rotation cannot reset the counter.
        val host = UrlShape.hostOf(url) ?: url
        val deferred = synchronized(challengeLock) {
            if (challengeFailHost != host) {
                challengeFailHost = host
                challengeFailCount = 0
            }
            challengeFailCount++
            if (challengeFailCount > 3) {
                challengeFailHost = null
                challengeFailCount = 0
                null
            } else {
                CompletableDeferred<Boolean>().also { challengeDeferred = it }
            }
        }
        if (deferred == null) {
            _uiState.update { it.copy(challengeUrl = null) }
            throw IllegalStateException(
                getApplication<Application>().getString(com.vplyr.R.string.challenge_giveup),
            )
        }
        _uiState.update { it.copy(challengeUrl = url) }
        return try {
            withTimeout(5 * 60 * 1000L) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            false
        } finally {
            synchronized(challengeLock) {
                if (challengeDeferred === deferred) challengeDeferred = null
            }
            // Unblock coalesced waiters if this owner was cancelled/timed out
            // (no-op when the solve already completed it).
            deferred.complete(false)
            _uiState.update { it.copy(challengeUrl = null) }
        }
    }

    fun onChallengeSolved(cookieHeader: String, pageHtml: String? = null) {
        val url = _uiState.value.challengeUrl ?: return
        // Persist the solved session encrypted, unconditionally: download
        // flows build their own SiteClient, so seriesSiteClient may be null
        // and the old sync silently dropped the solve.
        com.vplyr.extractor.CfSessionStore.saveFromCookieHeader(
            getApplication(), url, cookieHeader, com.vplyr.extractor.ExtractorUa.ANDROID,
        )
        seriesSiteClient?.syncCookiesFromHeader(url, cookieHeader)
        // Resume from the actually-loaded solved page instead of refetching
        // from zero (stored on the session-level SiteClient cache).
        if (!pageHtml.isNullOrBlank() &&
            !CloudflareGate.isChallenge(pageHtml, 200, null, false, minExpectedLength = 2000)
        ) {
            seriesSiteClient?.storePage(url, pageHtml)
        }
        // A real solve resets the loop guard: later challenges on other URLs
        // start counting from zero instead of tripping on stale strikes.
        val deferred = synchronized(challengeLock) {
            challengeFailHost = null
            challengeFailCount = 0
            challengeDeferred.also { challengeDeferred = null }
        }
        deferred?.complete(true)
    }

    fun onChallengeTimeout() {
        val deferred = synchronized(challengeLock) {
            challengeDeferred.also { challengeDeferred = null }
        }
        deferred?.complete(false)
    }

    fun onUserInteraction() {
        lastUserInteractionMs = System.currentTimeMillis()
        showControls(resetTimer = true)
    }

    fun showControls(resetTimer: Boolean) {
        _uiState.update { it.copy(controlsVisible = true) }
        if (resetTimer) {
            updateAutoHide()
        }
    }

    private fun updateAutoHide() {
        autoHideJob?.cancel()
        val state = _uiState.value
        if (!state.isPlaying || state.settingsOpen || state.playlistOpen || state.serversOpen || !state.hasValidPlaylist) {
            _uiState.update { it.copy(controlsVisible = true) }
            return
        }

        autoHideJob = viewModelScope.launch {
            delay(2000)
            if (System.currentTimeMillis() - lastUserInteractionMs >= 2000) {
                _uiState.update { it.copy(controlsVisible = false) }
            }
        }
    }

    private fun showTransientBuffering() {
        transientBufferingJob?.cancel()
        _uiState.update { it.copy(isBuffering = true) }
        updatePolling(true)
        transientBufferingJob = viewModelScope.launch {
            delay(750)
            if (player.playbackState != Player.STATE_BUFFERING) {
                _uiState.update { it.copy(isBuffering = false) }
                updatePolling(shouldPollPlayback())
            }
        }
    }

    private fun shouldPollPlayback(): Boolean {
        val state = _uiState.value
        return state.hasValidPlaylist &&
            player.playbackState != Player.STATE_IDLE &&
            player.playbackState != Player.STATE_ENDED
    }

    private fun updatePolling(shouldPoll: Boolean) {
        pollingJob?.cancel()
        if (!shouldPoll) {
            _uiState.update {
                it.copy(
                    positionMs = player.currentPosition,
                    bufferedPositionMs = player.bufferedPosition,
                    durationMs = player.duration.takeIf { d -> d != C.TIME_UNSET } ?: 0L,
                )
            }
            return
        }

        pollingJob = viewModelScope.launch {
            while (isActive && shouldPollPlayback()) {
                _uiState.update {
                    it.copy(
                        positionMs = player.currentPosition,
                        bufferedPositionMs = player.bufferedPosition,
                        durationMs = player.duration.takeIf { d -> d != C.TIME_UNSET } ?: 0L,
                    )
                }
                delay(if (player.isPlaying || _uiState.value.isBuffering) 250 else 750)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun refreshQualityOptions(attempt: Int = 0) {
        if (_uiState.value.qualityOptions.any { it.youtubeVideoUrl != null }) {
            return
        }

        // Weak-network detection (non-YouTube only): on mobile data set a
        // minimum video bitrate floor; on WiFi keep current behavior and let
        // ExoPlayer climb automatically afterwards.
        val connectivityManager = getApplication<Application>().getSystemService(
            android.content.Context.CONNECTIVITY_SERVICE,
        ) as? android.net.ConnectivityManager
        @Suppress("DEPRECATION")
        val networkType = connectivityManager?.activeNetworkInfo?.type
        if (networkType == android.net.ConnectivityManager.TYPE_MOBILE) {
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .setMinVideoBitrate(500_000)
                    .build(),
            )
        }

        val currentItem = player.currentMediaItem ?: return
        val uri = currentItem.localConfiguration?.uri?.toString().orEmpty()
        val adaptive = isAdaptiveUri(uri)

        val heights = linkedSetOf<Int>()

        // 1. Collect from player.currentTracks (Media3 standard tracks model)
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            val mediaTrackGroup = group.mediaTrackGroup
            for (trackIndex in 0 until mediaTrackGroup.length) {
                val format = mediaTrackGroup.getFormat(trackIndex)
                if (format.height > 0) {
                    heights.add(format.height)
                }
            }
        }

        // 2. Also collect from trackSelector.currentMappedTrackInfo
        val mapped = trackSelector.currentMappedTrackInfo
        if (mapped != null) {
            for (rendererIndex in 0 until mapped.rendererCount) {
                if (mapped.getRendererType(rendererIndex) != C.TRACK_TYPE_VIDEO) continue
                val groupArray = mapped.getTrackGroups(rendererIndex)
                for (groupIndex in 0 until groupArray.length) {
                    val group = groupArray[groupIndex]
                    for (trackIndex in 0 until group.length) {
                        val format = group.getFormat(trackIndex)
                        if (format.height > 0) {
                            heights.add(format.height)
                        }
                    }
                }
            }
        }

        val hasMultipleQualities = heights.size > 1
        val isAdaptiveStream = adaptive || hasMultipleQualities || (lastMajedItem != null)

        if (!isAdaptiveStream && heights.isEmpty()) {
            val height = player.videoFormat?.height ?: 0
            val label = if (height > 0) "${height}p" else "Original"
            _uiState.update {
                it.copy(
                    isAdaptiveSource = false,
                    qualityOptions = listOf(QualityOption(label = label, selectable = false)),
                    selectedQualityLabel = label,
                )
            }
            return
        }

        if (heights.isEmpty()) {
            // Track info may not be mapped yet on first render; retry a few
            // times, but never an unbounded chain spawned by every listener
            // event, and only while the same item is still current.
            if (attempt < MAX_QUALITY_RETRIES) {
                val retryUri = uri
                viewModelScope.launch {
                    kotlinx.coroutines.delay(1000)
                    val nowUri = player.currentMediaItem?.localConfiguration?.uri?.toString().orEmpty()
                    if (nowUri == retryUri) refreshQualityOptions(attempt + 1)
                }
            }
            return
        }

        val options = buildList {
            add(QualityOption(label = "Auto", isAuto = true))
            heights.sortedDescending().forEach { h ->
                add(QualityOption(label = "${h}p", height = h))
            }
        }

        _uiState.update {
            it.copy(
                isAdaptiveSource = true,
                qualityOptions = options,
                selectedQualityLabel = if (it.selectedQualityLabel in options.map { o -> o.label }) {
                    it.selectedQualityLabel
                } else {
                    "Auto"
                },
            )
        }
    }

    @OptIn(UnstableApi::class)
    private fun refreshTrackOptions() {
        val mapped = trackSelector.currentMappedTrackInfo ?: return
        val offLabel = getApplication<Application>().getString(com.vplyr.R.string.off)
        val audioOpts = mutableListOf<AudioTrackOption>()
        val captionOpts = mutableListOf(CaptionTrackOption(label = offLabel, isOff = true))
        for (rendererIndex in 0 until mapped.rendererCount) {
            when (mapped.getRendererType(rendererIndex)) {
                C.TRACK_TYPE_AUDIO -> {
                    val groups = mapped.getTrackGroups(rendererIndex)
                    for (groupIndex in 0 until groups.length) {
                        val group = groups[groupIndex]
                        for (trackIndex in 0 until group.length) {
                            val format = group.getFormat(trackIndex)
                            val label = format.label?.takeIf { it.isNotBlank() }
                                ?: format.language?.takeIf { it.isNotBlank() }
                                ?: "Audio ${audioOpts.size + 1}"
                            audioOpts.add(AudioTrackOption(label, rendererIndex, groupIndex, trackIndex))
                        }
                    }
                }
                C.TRACK_TYPE_TEXT -> {
                    val groups = mapped.getTrackGroups(rendererIndex)
                    for (groupIndex in 0 until groups.length) {
                        val group = groups[groupIndex]
                        for (trackIndex in 0 until group.length) {
                            val format = group.getFormat(trackIndex)
                            val label = format.label?.takeIf { it.isNotBlank() }
                                ?: format.language?.takeIf { it.isNotBlank() }
                                ?: "CC ${captionOpts.size}"
                            captionOpts.add(CaptionTrackOption(label, rendererIndex, groupIndex, trackIndex))
                        }
                    }
                }
            }
        }
        var selectedAudio = _uiState.value.selectedAudioLabel
        if (selectedAudio !in audioOpts.map { it.label }) {
            selectedAudio = currentSelectedTrackLabel(C.TRACK_TYPE_AUDIO)
                ?: audioOpts.firstOrNull()?.label.orEmpty()
        }
        var selectedCaption = _uiState.value.selectedCaptionLabel
        if (selectedCaption !in captionOpts.map { it.label }) {
            selectedCaption = currentSelectedTrackLabel(C.TRACK_TYPE_TEXT) ?: offLabel
        }
        _uiState.update {
            it.copy(
                audioOptions = audioOpts,
                selectedAudioLabel = selectedAudio,
                captionOptions = captionOpts,
                selectedCaptionLabel = selectedCaption,
            )
        }
    }

    private fun currentSelectedTrackLabel(trackType: Int): String? {
        for (group in player.currentTracks.groups) {
            if (!group.isSelected || group.type != trackType || group.length == 0) continue
            val format = group.getTrackFormat(0)
            return format.label?.takeIf { it.isNotBlank() }
                ?: format.language?.takeIf { it.isNotBlank() }
        }
        return null
    }

    fun selectAudio(option: AudioTrackOption) {
        val mapped = trackSelector.currentMappedTrackInfo
        if (mapped != null && option.rendererIndex in 0 until mapped.rendererCount) {
            val groups = mapped.getTrackGroups(option.rendererIndex)
            if (option.groupIndex in 0 until groups.length) {
                val group = groups.get(option.groupIndex)
                if (option.trackIndex in 0 until group.length) {
                    trackSelector.setParameters(
                        trackSelector.buildUponParameters()
                            .setOverrideForType(TrackSelectionOverride(group, option.trackIndex))
                            .build(),
                    )
                }
            }
        }
        _uiState.update { it.copy(selectedAudioLabel = option.label, settingsPanel = SettingsPanel.Home) }
        onUserInteraction()
    }

    fun selectCaption(option: CaptionTrackOption) {
        if (option.isOff) {
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setRendererDisabled(C.TRACK_TYPE_TEXT, true)
                    .build(),
            )
        } else {
            val mapped = trackSelector.currentMappedTrackInfo
            if (mapped != null && option.rendererIndex in 0 until mapped.rendererCount) {
                val groups = mapped.getTrackGroups(option.rendererIndex)
                if (option.groupIndex in 0 until groups.length) {
                    val group = groups.get(option.groupIndex)
                    if (option.trackIndex in 0 until group.length) {
                        trackSelector.setParameters(
                            trackSelector.buildUponParameters()
                                .setRendererDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(group, option.trackIndex))
                                .build(),
                        )
                    }
                }
            }
        }
        _uiState.update { it.copy(selectedCaptionLabel = option.label, settingsPanel = SettingsPanel.Home) }
        onUserInteraction()
    }

    private fun updateVideoSize() {
        val format = player.videoFormat
        _uiState.update {
            it.copy(
                videoWidth = format?.width ?: player.videoSize.width,
                videoHeight = format?.height ?: player.videoSize.height,
            )
        }
    }

    private fun isAdaptiveUri(uri: String): Boolean {
        val lower = uri.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mpd") ||
            lower.contains("application/x-mpegurl") || lower.contains("application/dash+xml") ||
            lower.contains(".css") || lower.contains("majedcss") || lower.contains("master.css")) {
            return true
        }
        // Streams whose manifest URL is disguised (e.g. majed's master.css)
        // but whose MediaItem carries an explicit HLS/DASH mime type.
        val mime = player.currentMediaItem?.localConfiguration?.mimeType?.lowercase().orEmpty()
        if (mime.contains("mpegurl") || mime.contains("dash+xml")) {
            return true
        }
        if (lastMajedItem != null || _uiState.value.servers.isNotEmpty()) {
            return true
        }
        return false
    }

    private data class ParsedMediaSource(
        val uri: String,
        val clearKey: ClearKeyConfig?,
    )

    private data class ClearKeyConfig(
        val licenseUri: String,
    )

    private fun parseMediaSource(item: PlaylistItem): ParsedMediaSource {
        val src = item.src
        // Structured v2 ClearKey fields (preferred over the ### suffix).
        // Strip the legacy ###key:kid suffix on src if present
        // so ExoPlayer receives a clean manifest URL.
        if (item.drmKey != null && item.drmKid != null && src.isNotBlank()) {
            return ParsedMediaSource(
                uri = src.substringBefore("###").trim().ifBlank { src },
                clearKey = clearKeyLicenseUri(item.drmKey, item.drmKid)
                    ?.let { ClearKeyConfig(licenseUri = it) },
            )
        }
        if (!src.contains("###")) {
            return ParsedMediaSource(uri = src, clearKey = null)
        }

        val cleanUri = src.substringBefore("###")
        val keyAndKid = src.substringAfter("###")
        val key = keyAndKid.substringBefore(":", missingDelimiterValue = "").trim()
        val kid = keyAndKid.substringAfter(":", missingDelimiterValue = "").trim()

        if (cleanUri.isBlank() || key.isBlank() || kid.isBlank()) {
            return ParsedMediaSource(uri = cleanUri.ifBlank { src }, clearKey = null)
        }

        return ParsedMediaSource(
            uri = cleanUri,
            clearKey = clearKeyLicenseUri(key, kid)?.let { ClearKeyConfig(licenseUri = it) },
        )
    }

    /**
     * License URI for a ClearKey pair, via the shared decode path in
     * [com.vplyr.download.ClearKey] (same validation as downloads: hex or
     * base64, exactly 16 bytes each, no silent truncation). Null when the
     * material is invalid — the stream then plays without a DRM config and
     * fails visibly instead of with a malformed license.
     */
    private fun clearKeyLicenseUri(key: String, kid: String): String? {
        val jwk = com.vplyr.download.ClearKey.jwkJson(key, kid) ?: return null
        val encodedJwk = Base64.encodeToString(jwk.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "$CLEARKEY_DATA_URI_PREFIX$encodedJwk"
    }

    override fun onCleared() {
        pollingJob?.cancel()
        autoHideJob?.cancel()
        transientBufferingJob?.cancel()
        extractionJob?.cancel()
        directLoadJob?.cancel()
        synchronized(challengeLock) {
            challengeDeferred?.complete(false)
            challengeDeferred = null
        }
        RequestHeadersStore.clear()
        LiveStreamsStore.clear()
        com.vplyr.download.OfflineCache.clearOfflineScope()
        player.removeListener(playerListener)
        player.release()
        try {
            exoCache?.release()
        } catch (e: Exception) {
        }
        super.onCleared()
    }

    private companion object {
        const val CLEARKEY_DATA_URI_PREFIX = "data:application/json;base64,"
        const val SERVER_PREFS = "vplyr_servers"
        const val MIN_BUFFER_MS = 40_000
        const val MAX_BUFFER_MS = 120_000
        const val PLAYBACK_START_BUFFER_MS = 1_000
        const val REBUFFER_START_BUFFER_MS = 2_000
        const val MAX_QUALITY_RETRIES = 5
    }
}
