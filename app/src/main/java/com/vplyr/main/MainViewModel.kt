package com.vplyr.main

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.vplyr.download.DownloadKind
import com.vplyr.download.DownloadOptions
import com.vplyr.download.DownloadSelection
import com.vplyr.download.DownloadEngine
import com.vplyr.download.DownloadTask
import com.vplyr.download.TrackChoice
import com.vplyr.download.dash.DashDownloadService
import com.vplyr.download.dash.DashDownloader
import com.vplyr.download.dash.DashManifest
import com.vplyr.history.HistoryEntry
import com.vplyr.history.HistoryStore
import com.vplyr.pip.PipEnvironment
import com.vplyr.player.PlaylistItem
import com.vplyr.player.PlayerViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/** Which of the two screens is on top. */
enum class Screen { MAIN, PLAYER }

enum class Field {
    Title, Url, Referer, UserAgent, Origin, ExtraHeaders, DrmKey, DrmKid, LicenseUrl,
}

enum class DrmKind(val id: String, val label: String) {
    NONE("none", "None"),
    CLEARKEY("clearkey", "ClearKey"),
    PLAYREADY("playready", "PlayReady"),
    WIDEVINE("widevine", "Widevine");

    companion object {
        fun of(id: String): DrmKind = entries.firstOrNull { it.id == id } ?: NONE
    }
}

data class MainUiState(
    val tab: Int = 0,
    val settingsOpen: Boolean = false,
    val searchOpen: Boolean = false,
    val searchQuery: String = "",
    val menuOpen: Boolean = false,
    val confirmClearOpen: Boolean = false,
    val day: Boolean = false,
    val title: String = "",
    val url: String = "",
    val referer: String = "",
    val userAgent: String = "",
    val origin: String = "",
    val extraHeaders: String = "",
    val drm: DrmKind = DrmKind.NONE,
    val drmKey: String = "",
    val drmKid: String = "",
    val licenseUrl: String = "",
    val cacheSize: String = "",
    val ostoraBase: String = OstoraConfig.DEFAULT_BASE,
    val ostoraUa: String = OstoraConfig.DEFAULT_UA,
    val ostoraAesKey: String = OstoraConfig.DEFAULT_AES_KEY,
    val ostoraAesIv: String = OstoraConfig.DEFAULT_AES_IV,
    val ostoraBaseError: String? = null,
    val ostoraUaError: String? = null,
    val ostoraAesKeyError: String? = null,
    val ostoraAesIvError: String? = null,
    val message: String? = null,
    val resumingFromMs: Long = 0L,
)

/**
 * State for the main screen: the form, the pager, the theme, history and the
 * download queue. The player itself is untouched - this talks to it through
 * [PlayerViewModel]'s public API only.
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("vplyr_main", Context.MODE_PRIVATE)
    val history = HistoryStore(app)
    // Built on first use, never during startup.
    val engine: DownloadEngine by lazy { DownloadEngine.get(app) }

    private val _ui = MutableStateFlow(
        MainUiState(
            day = prefs.getBoolean("day", false),
            userAgent = prefs.getString("user_agent", "") ?: "",
            ostoraBase = OstoraConfigStore.load(app).base,
            ostoraUa = OstoraConfigStore.load(app).ua,
            ostoraAesKey = OstoraConfigStore.load(app).aesKey,
            ostoraAesIv = OstoraConfigStore.load(app).aesIv,
        ),
    )
    val ui: StateFlow<MainUiState> = _ui.asStateFlow()

    private val _screen = MutableStateFlow(Screen.MAIN)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private var player: PlayerViewModel? = null
    private var trackJob: Job? = null
    private var resumeJob: Job? = null
    private var currentUrl: String = ""
    private var lastTrackAt = 0L

    init {
        viewModelScope.launch {
            history.entries.collect { entries ->
                // keep the form's "resume" hint in sync with the newest entry
                val match = entries.firstOrNull { it.url == _ui.value.url.trim() }
                if (match != null && _ui.value.resumingFromMs != match.positionMs) {
                    _ui.value = _ui.value.copy(resumingFromMs = match.positionMs)
                }
            }
        }
        viewModelScope.launch { refreshCacheSize() }
        cleanupOldCache()
    }

    // ------------------------------------------------------------- player glue

    fun attachPlayer(playerViewModel: PlayerViewModel) {
        if (player == playerViewModel) return
        player = playerViewModel
        trackJob?.cancel()
        trackJob = viewModelScope.launch {
            playerViewModel.uiState.collect { s ->
                if (!s.hasValidPlaylist || s.durationMs <= 0) return@collect
                val src = s.playlist.getOrNull(s.currentIndex)?.src
                if (!src.isNullOrBlank()) currentUrl = src.substringBefore("###")
                val now = System.currentTimeMillis()
                if (now - lastTrackAt > TRACK_INTERVAL_MS) {
                    lastTrackAt = now
                    history.updateProgress(currentUrl, s.positionMs, s.durationMs)
                }
            }
        }
    }

    fun showMain() {
        if (_screen.value == Screen.PLAYER) {
            runCatching {
                player?.let {
                    val s = it.uiState.value
                    if (s.durationMs > 0) history.updateProgress(currentUrl, s.positionMs, s.durationMs)
                    it.pausePlayback()
                    it.player.stop()
                    it.player.clearMediaItems()
                }
            }
        }
        _screen.value = Screen.MAIN
        _ui.value = _ui.value.copy(settingsOpen = false, menuOpen = false, searchOpen = false)
    }

    fun enterPlayer() {
        _screen.value = Screen.PLAYER
        _ui.value = _ui.value.copy(menuOpen = false, confirmClearOpen = false)
    }

    // ------------------------------------------------------------- ui commands

    fun setTab(index: Int) {
        if (_ui.value.settingsOpen) return
        _ui.value = _ui.value.copy(tab = index.coerceIn(0, 2))
    }

    fun setField(field: Field, value: String) {
        val s = _ui.value
        _ui.value = when (field) {
            Field.Title -> s.copy(title = value)
            Field.Url -> s.copy(url = value, resumingFromMs = history.find(value.trim())?.positionMs ?: 0L)
            Field.Referer -> s.copy(referer = value)
            Field.UserAgent -> s.copy(userAgent = value)
            Field.Origin -> s.copy(origin = value)
            Field.ExtraHeaders -> s.copy(extraHeaders = value)
            Field.DrmKey -> s.copy(drmKey = value)
            Field.DrmKid -> s.copy(drmKid = value)
            Field.LicenseUrl -> s.copy(licenseUrl = value)
        }
        if (field == Field.UserAgent) prefs.edit().putString("user_agent", value).apply()
    }

    fun setDrm(kind: DrmKind) {
        _ui.value = _ui.value.copy(drm = kind)
    }

    fun openSearch() = run { _ui.value = _ui.value.copy(searchOpen = true, menuOpen = false) }

    fun closeSearch() = run { _ui.value = _ui.value.copy(searchOpen = false, searchQuery = "") }

    fun setSearchQuery(q: String) = run { _ui.value = _ui.value.copy(searchQuery = q) }

    fun toggleMenu() {
        val s = _ui.value
        _ui.value = s.copy(menuOpen = !s.menuOpen, searchOpen = false)
    }

    fun closeMenu() = run { _ui.value = _ui.value.copy(menuOpen = false) }

    fun openSettings() = run {
        _ui.value = _ui.value.copy(settingsOpen = true, menuOpen = false, searchOpen = false)
        viewModelScope.launch { refreshCacheSize() }
    }

    fun closeSettings() = run { _ui.value = _ui.value.copy(settingsOpen = false) }

    /**
     * Ostora settings: the draft always updates so typing is never fought,
     * but only a valid value is persisted - an invalid edit keeps the last
     * valid stored value and surfaces an inline Arabic error.
     */
    fun setOstoraField(field: OstoraField, value: String) {
        val s = _ui.value
        val error = OstoraValidation.errorFor(field, value)
        _ui.value = when (field) {
            OstoraField.BASE -> s.copy(ostoraBase = value, ostoraBaseError = error)
            OstoraField.UA -> s.copy(ostoraUa = value, ostoraUaError = error)
            OstoraField.AES_KEY -> s.copy(ostoraAesKey = value, ostoraAesKeyError = error)
            OstoraField.AES_IV -> s.copy(ostoraAesIv = value, ostoraAesIvError = error)
        }
        if (error == null) {
            val current = OstoraConfigStore.load(getApplication())
            OstoraConfigStore.save(
                getApplication(),
                when (field) {
                    OstoraField.BASE -> current.copy(base = value.trim())
                    OstoraField.UA -> current.copy(ua = value.trim())
                    OstoraField.AES_KEY -> current.copy(aesKey = value.trim().lowercase())
                    OstoraField.AES_IV -> current.copy(aesIv = value.trim().lowercase())
                },
            )
        }
    }

    fun resetOstora() {
        val d = OstoraConfigStore.reset(getApplication())
        _ui.value = _ui.value.copy(
            ostoraBase = d.base,
            ostoraUa = d.ua,
            ostoraAesKey = d.aesKey,
            ostoraAesIv = d.aesIv,
            ostoraBaseError = null,
            ostoraUaError = null,
            ostoraAesKeyError = null,
            ostoraAesIvError = null,
        )
        showMessage("تمت إعادة قيم الأسطورة الافتراضية")
    }

    fun askClearHistory() = run {
        _ui.value = _ui.value.copy(confirmClearOpen = true, menuOpen = false)
    }

    fun dismissClearHistory() = run { _ui.value = _ui.value.copy(confirmClearOpen = false) }

    fun confirmClearHistory() {
        history.clear()
        _ui.value = _ui.value.copy(confirmClearOpen = false)
    }

    fun toggleDay() {
        val day = !_ui.value.day
        prefs.edit().putBoolean("day", day).apply()
        _ui.value = _ui.value.copy(day = day, menuOpen = false)
    }

    fun clearMessage() = run { _ui.value = _ui.value.copy(message = null) }

    fun showMessage(text: String) = run { _ui.value = _ui.value.copy(message = text) }

    // ---------------------------------------------------------------- playback

    fun play() {
        val s = _ui.value
        val url = s.url.trim()
        if (url.isBlank()) {
            showMessage("Enter a stream URL first")
            return
        }
        if (s.drm == DrmKind.PLAYREADY || s.drm == DrmKind.WIDEVINE) {
            showMessage("This build plays ClearKey only - " + s.drm.label + " licence playback is not wired yet")
            return
        }
        val item = buildItem(s, url)
        val resumeAt = history.find(url)?.positionMs ?: 0L
        rememberHistory(s, url)
        player?.loadPlaylist(listOf(item))
        currentUrl = url
        enterPlayer()
        if (resumeAt > 0) seekWhenReady(resumeAt)
    }

    fun playHistory(entry: HistoryEntry) {
        val s = _ui.value.copy(
            title = entry.title,
            url = entry.url,
            referer = entry.referer,
            userAgent = entry.userAgent,
            origin = entry.origin,
            extraHeaders = entry.extraHeaders,
            drm = DrmKind.of(entry.drmKind),
            drmKey = entry.drmKey,
            drmKid = entry.drmKid,
            licenseUrl = entry.licenseUrl,
            tab = 0,
        )
        _ui.value = s
        play()
    }

    fun loadToStream(entry: HistoryEntry) {
        _ui.value = _ui.value.copy(
            title = entry.title,
            url = entry.url,
            referer = entry.referer,
            userAgent = entry.userAgent,
            origin = entry.origin,
            extraHeaders = entry.extraHeaders,
            drm = DrmKind.of(entry.drmKind),
            drmKey = entry.drmKey,
            drmKid = entry.drmKid,
            licenseUrl = entry.licenseUrl,
            resumingFromMs = entry.positionMs,
            tab = 0,
        )
    }

    fun playDownload(task: DownloadTask) {
        val s = _ui.value
        // Offline playback is for unprotected downloads only. A task that carries
        // DRM key material is never replayed from the cache and its key is never
        // handed to the player here.
        val offlineStream = task.kind != com.vplyr.download.DownloadKind.PROGRESSIVE &&
            task.status == com.vplyr.download.DownloadStatus.COMPLETED &&
            task.drmKey.isBlank() && task.drmKid.isBlank()
        if (offlineStream) {
            // Open Media3's cache off the main thread, then play from it.
            viewModelScope.launch {
                val ready = withContext(kotlinx.coroutines.Dispatchers.IO) { engine.prepareOffline() }
                startDownloadPlayback(task, offline = ready)
            }
            return
        }
        startDownloadPlayback(task, offline = false)
    }

    private fun startDownloadPlayback(task: DownloadTask, offline: Boolean) {
        val src = if (task.kind == com.vplyr.download.DownloadKind.PROGRESSIVE && !task.filePath.isNullOrBlank()) {
            "file://" + task.filePath
        } else {
            task.url
        }
        val item = PlaylistItem(
            title = task.title,
            src = src,
            userAgent = task.userAgent.ifBlank { null },
            referer = task.referer.ifBlank { null },
            headers = buildHeaders(task.origin, task.extraHeaders),
            offlineKind = if (!offline) null else if (task.kind == com.vplyr.download.DownloadKind.DASH) "dash" else "hls",
        )
        player?.loadPlaylist(listOf(item))
        currentUrl = src
        enterPlayer()
    }

    private fun seekWhenReady(positionMs: Long) {
        resumeJob?.cancel()
        resumeJob = viewModelScope.launch {
            withTimeoutOrNull(25_000) {
                val p = player ?: return@withTimeoutOrNull
                p.uiState.first { it.durationMs > 0 }
                p.seekTo(positionMs)
            }
        }
    }

    private fun buildItem(s: MainUiState, url: String): PlaylistItem {
        val title = s.title.trim().ifBlank {
            url.substringAfterLast('/').substringBefore('?').ifBlank { "Stream" }
        }
        return PlaylistItem(
            title = title,
            src = url,
            userAgent = s.userAgent.trim().ifBlank { null },
            referer = s.referer.trim().ifBlank { null },
            headers = buildHeaders(s.origin, s.extraHeaders),
            drmKey = if (s.drm == DrmKind.CLEARKEY) s.drmKey.trim().ifBlank { null } else null,
            drmKid = if (s.drm == DrmKind.CLEARKEY) s.drmKid.trim().ifBlank { null } else null,
        )
    }

    private fun buildHeaders(origin: String, extra: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (origin.isNotBlank()) out["Origin"] = origin.trim()
        extra.split('\n', ';').forEach { part ->
            val line = part.trim()
            if (line.isEmpty()) return@forEach
            val idx = line.indexOf(':')
            if (idx <= 0) return@forEach
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
        }
        return out
    }

    private fun rememberHistory(s: MainUiState, url: String) {
        val title = s.title.trim().ifBlank {
            url.substringAfterLast('/').substringBefore('?').ifBlank { "Stream" }
        }
        history.record(
            HistoryEntry(
                id = "",
                title = title,
                url = url,
                referer = s.referer.trim(),
                userAgent = s.userAgent.trim(),
                origin = s.origin.trim(),
                extraHeaders = s.extraHeaders.trim(),
                drmKind = s.drm.id,
                drmKey = s.drmKey.trim(),
                drmKid = s.drmKid.trim(),
                licenseUrl = s.licenseUrl.trim(),
            ),
        )
    }

    // --------------------------------------------------------------- downloads


    private fun taskHeaders(task: DownloadTask): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (task.referer.isNotBlank()) out["Referer"] = task.referer
        if (task.userAgent.isNotBlank()) out["User-Agent"] = task.userAgent
        out.putAll(buildHeaders(task.origin, task.extraHeaders))
        return out
    }

    private fun dashOptions(manifest: DashManifest): DownloadOptions {
        fun choices(tracks: List<com.vplyr.download.dash.DashTrack>) =
            tracks.mapIndexed { index, track ->
                TrackChoice(index, 0, track.label, track.segmentUrls.size.toString() + " segments")
            }
        val video = manifest.video.mapIndexed { index, track -> index to track }
            .sortedByDescending { it.second.bandwidth }
            .map { (index, track) ->
                TrackChoice(index, 0, track.label, track.segmentUrls.size.toString() + " segments")
            }
        return DownloadOptions(video = video, audio = choices(manifest.audio), text = choices(manifest.subtitles))
    }

    /**
     * One entry for every Download press: a ClearKey DASH stream is probed
     * with the DASH engine and its qualities/audio/subtitles fill the same
     * options sheet; everything else keeps the Media3 path.
     */
    private fun prepareDownload(
        task: DownloadTask,
        base: PendingDownload? = null,
        onTrivial: () -> Unit,
    ) {
        val cleanUrl = task.url.substringBefore("###")
        val suffix = task.url.substringAfter("###", "")
        val suffixPair = suffix.split(":").map { it.trim() }.filter { it.isNotEmpty() }
        val effective = task.copy(
            url = cleanUrl,
            drmKid = task.drmKid.ifBlank { suffixPair.getOrNull(1).orEmpty() },
            drmKey = task.drmKey.ifBlank { suffixPair.getOrNull(0).orEmpty() },
        )
        val hasKey = effective.drmKey.isNotBlank() || effective.drmKid.isNotBlank()
        if (effective.kind == DownloadKind.DASH || cleanUrl.contains(".mpd", ignoreCase = true)) {
            viewModelScope.launch {
                val manifest = runCatching {
                    DashDownloader(getApplication()).fetchManifest(cleanUrl, taskHeaders(effective))
                }.getOrNull()
                val isClearKey = manifest != null &&
                    (hasKey || manifest.defaultKidHex != null || manifest.laurl != null)
                if (manifest != null && isClearKey && !manifest.hasWidevineOnly) {
                    val options = dashOptions(manifest)
                    _pending.value = (base ?: PendingDownload(task = effective, options = options)).copy(
                        task = effective,
                        options = options,
                        selection = DownloadSelection(
                            video = 0,
                            audio = 0,
                            text = if (options.text.isNotEmpty()) 0 else -1,
                        ),
                        resolving = false,
                        episodeError = null,
                        dashManifest = manifest,
                        step = base?.step ?: 0,
                    )
                    return@launch
                }
                if (hasKey) {
                    _pending.value = null
                    _ui.value = _ui.value.copy(
                        message = "Could not read this ClearKey stream. Check the link and key.",
                    )
                    return@launch
                }
                prepareMedia3(effective, base, onTrivial)
            }
            return
        }
        prepareMedia3(effective, base, onTrivial)
    }

    private fun prepareMedia3(task: DownloadTask, base: PendingDownload?, onTrivial: () -> Unit) {
        engine.prepareOptions(
            task = task,
            onReady = { options ->
                if (options.isTrivial && base == null) {
                    onTrivial()
                } else {
                    _pending.value = (base ?: PendingDownload(task = task, options = options)).copy(
                        task = task,
                        options = options,
                        resolving = false,
                        episodeError = null,
                        dashManifest = null,
                    )
                    if (options.isTrivial) queuePending()
                }
            },
            onError = { message ->
                if (base != null) {
                    _pending.value = base.copy(task = task, options = DownloadOptions(), resolving = false)
                    queuePending()
                } else {
                    engine.enqueueTask(task)
                    _ui.value = _ui.value.copy(message = "Added to downloads (" + message.take(80) + ")")
                }
            },
        )
    }

    /** A deep link that carries an extractor page: episodes first, then tracks. */
    fun downloadDeepLinkItem(item: PlaylistItem) {
        if (item.extractor.isNullOrBlank() || item.pageUrl.isNullOrBlank()) {
            _ui.value = _ui.value.copy(tab = 2, message = "Reading available tracks")
            _screen.value = Screen.MAIN
            val task = engine.buildTask(
                title = item.title, url = item.src,
                referer = item.referer.orEmpty(), userAgent = item.userAgent.orEmpty(),
                drmKey = item.drmKey.orEmpty(), drmKid = item.drmKid.orEmpty(),
            )
            _pending.value = PendingDownload(task = task, options = DownloadOptions(), resolving = true)
            prepareDownload(task) {
                _pending.value = null
                engine.enqueueTask(task)
                _ui.value = _ui.value.copy(message = "Added to downloads")
            }
            return
        }
        downloadFromItem(item)
    }

    /** A deep link asked for a download: queue the resolved stream, show the queue. */
    fun downloadDeepLink(spec: PlayerViewModel.DeepLinkDownload) {
        if (spec.url.isBlank()) {
            showMessage("Nothing to download in this link")
            return
        }
        val task = engine.buildTask(
            title = spec.title,
            url = spec.url,
            referer = spec.referer,
            userAgent = spec.userAgent,
            drmKey = spec.drmKey,
            drmKid = spec.drmKid,
        )
        _ui.value = _ui.value.copy(tab = 2, message = "Reading available tracks")
        _screen.value = Screen.MAIN
        _pending.value = PendingDownload(task = task, options = DownloadOptions(), resolving = true)
        prepareDownload(task) {
            _pending.value = null
            engine.enqueueTask(task)
            _ui.value = _ui.value.copy(message = "Added to downloads")
        }
    }

    /** An https bridge link that carries dl=1: download that URL directly. */
    fun downloadDirectUrl(url: String, title: String = "") {
        engine.enqueueTask(engine.buildTask(title = title, url = url))
        _ui.value = _ui.value.copy(tab = 2, message = "Added to downloads")
        _screen.value = Screen.MAIN
    }

    /** A download waiting for the user to choose an episode and/or tracks. */
    data class PendingDownload(
        val task: DownloadTask,
        val options: DownloadOptions,
        val selection: DownloadSelection = DownloadSelection(),
        val episodes: List<PlayerViewModel.EpisodeOption> = emptyList(),
        val episodeIndex: Int = 0,
        val episodesLoading: Boolean = false,
        val episodeError: String? = null,
        val resolving: Boolean = false,
        val item: PlaylistItem? = null,
        /** Set when this download runs on the ClearKey DASH engine. */
        val dashManifest: DashManifest? = null,
        /** Sheet step: episode, then quality, then audio, then subtitles. */
        val step: Int = 0,
    ) {
        val chosenEpisode: PlayerViewModel.EpisodeOption? get() = episodes.getOrNull(episodeIndex)
        val needsEpisodeChoice: Boolean get() = episodes.size > 1
    }

    private val _pending = MutableStateFlow<PendingDownload?>(null)
    val pending: StateFlow<PendingDownload?> = _pending.asStateFlow()

    /** The Download button: ask Media3 what this stream offers, then show the sheet. */
    fun download() {
        val s = _ui.value
        val url = s.url.trim()
        if (url.isBlank()) {
            showMessage("Enter a stream URL first")
            return
        }
        val title = s.title.trim().ifBlank {
            url.substringAfterLast('/').substringBefore('?').ifBlank { "Stream" }
        }
        val task = engine.buildTask(
            title = title,
            url = url,
            referer = s.referer.trim(),
            userAgent = s.userAgent.trim(),
            origin = s.origin.trim(),
            extraHeaders = s.extraHeaders.trim(),
            drmKey = if (s.drm == DrmKind.CLEARKEY) s.drmKey.trim() else "",
            drmKid = if (s.drm == DrmKind.CLEARKEY) s.drmKid.trim() else "",
        )
        _ui.value = _ui.value.copy(tab = 2, message = "Reading available tracks")
        // The sheet opens at once: quality first, then audio, then download.
        _pending.value = PendingDownload(task = task, options = DownloadOptions(), resolving = true)
        prepareDownload(task) {
            _pending.value = null
            engine.enqueueTask(task)
            _ui.value = _ui.value.copy(message = "Added to downloads")
        }
    }

    /**
     * A deep link (or a series page) that asks for a download: list the episodes
     * first, on a background thread, and open the sheet while it loads.
     */
    fun downloadFromItem(item: PlaylistItem) {
        _ui.value = _ui.value.copy(tab = 2, message = "Reading episodes")
        _screen.value = Screen.MAIN
        _pending.value = PendingDownload(
            task = engine.buildTask(title = item.title, url = item.src),
            options = DownloadOptions(),
            episodesLoading = true,
            item = item,
        )
        viewModelScope.launch {
            val playerViewModel = player
            val episodes = if (playerViewModel == null) {
                emptyList()
            } else {
                runCatching { playerViewModel.listEpisodes(item) }.getOrElse { emptyList() }
            }
            val current = _pending.value ?: return@launch
            _pending.value = if (episodes.isEmpty()) {
                current.copy(
                    episodesLoading = false,
                    episodeError = "Could not list the episodes of this page. Tap Download to try the first one.",
                )
            } else {
                current.copy(episodes = episodes, episodesLoading = false, episodeIndex = 0)
            }
        }
    }

    fun selectEpisode(index: Int) = updatePending { it.copy(episodeIndex = index, episodeError = null) }

    /**
     * The sheet's one action: resolve the chosen episode if that has not
     * happened yet, read its tracks, then queue with the chosen tracks. A
     * second tap on a pending sheet queues immediately.
     */
    fun confirmPendingDownload() {
        val pending = _pending.value ?: return
        val episode = pending.chosenEpisode
        val needsResolve = pending.task.url.isBlank() && episode != null
        if (needsResolve) {
            val item = pending.item
            if (item == null) {
                _pending.value = pending.copy(episodeError = "This link has no page to read episodes from.")
                return
            }
            _pending.value = pending.copy(resolving = true, episodeError = null)
            viewModelScope.launch {
                val spec = runCatching { player?.resolveEpisodeStream(item, episode) }.getOrNull()
                val base = _pending.value ?: return@launch
                if (spec == null || spec.url.isBlank()) {
                    _pending.value = base.copy(
                        resolving = false,
                        episodeError = "Could not resolve this episode. Try another one.",
                    )
                    return@launch
                }
                val task = engine.buildTask(
                    title = spec.title.ifBlank { episode.label },
                    url = spec.url,
                    referer = spec.referer,
                    userAgent = spec.userAgent,
                    drmKey = spec.drmKey,
                    drmKid = spec.drmKid,
                )
                prepareDownload(task, base = base.copy(step = if (base.episodes.isNotEmpty()) 1 else 0)) {
                    queuePending()
                }
            }
            return
        }
        queuePending()
    }

    private fun queuePending() {
        val pending = _pending.value ?: return
        _pending.value = null
        val manifest = pending.dashManifest
        if (manifest != null) {
            val video = pending.options.video.getOrNull(pending.selection.video)
                ?.let { manifest.video.getOrNull(it.groupIndex) }
                ?: manifest.video.maxByOrNull { it.bandwidth }
            val audio = pending.options.audio.getOrNull(pending.selection.audio)
                ?.let { manifest.audio.getOrNull(it.groupIndex) }
            val subtitle = if (pending.selection.text >= 0) {
                pending.options.text.getOrNull(pending.selection.text)
                    ?.let { manifest.subtitles.getOrNull(it.groupIndex) }
            } else {
                null
            }
            val kidKey = listOf(pending.task.drmKid, pending.task.drmKey)
                .filter { it.isNotBlank() }.joinToString(":")
            DashDownloadService.start(getApplication())
            _ui.value = _ui.value.copy(tab = 2, message = "Downloading")
            viewModelScope.launch {
                runCatching {
                    DashDownloader(getApplication()).download(
                        manifestUrl = pending.task.url,
                        manifest = manifest,
                        video = video,
                        audios = listOfNotNull(audio),
                        subtitles = listOfNotNull(subtitle),
                        kidKey = kidKey,
                        fileName = pending.task.title,
                        threads = 16,
                        headers = taskHeaders(pending.task),
                    )
                }.onSuccess {
                    _ui.value = _ui.value.copy(message = "Download complete - saved in Download/Vplyr")
                }.onFailure { e ->
                    _ui.value = _ui.value.copy(message = (e.message ?: "Download failed").take(120))
                }
            }
            return
        }
        if (pending.options.isTrivial) {
            engine.enqueueTask(pending.task)
            _ui.value = _ui.value.copy(message = "Added to downloads")
        } else {
            engine.enqueuePrepared(
                task = pending.task,
                selection = pending.selection,
                options = pending.options,
                onReady = { _ui.value = _ui.value.copy(message = "Downloading with your selection") },
                onError = { message -> _ui.value = _ui.value.copy(message = message.take(120)) },
            )
        }
    }

    fun selectVideo(index: Int) = updatePending { it.copy(selection = it.selection.copy(video = index)) }

    fun selectAudio(index: Int) = updatePending { it.copy(selection = it.selection.copy(audio = index)) }

    fun selectSubtitle(index: Int) = updatePending { it.copy(selection = it.selection.copy(text = index)) }

    fun nextDownloadStep() = updatePending { it.copy(step = it.step + 1) }

    fun backDownloadStep() = updatePending { it.copy(step = (it.step - 1).coerceAtLeast(0)) }

    private fun updatePending(block: (PendingDownload) -> PendingDownload) {
        _pending.value = _pending.value?.let(block)
    }

    fun confirmDownloadOptions() {
        val pending = _pending.value ?: return
        _pending.value = null
        engine.enqueuePrepared(
            task = pending.task,
            selection = pending.selection,
            options = pending.options,
            onReady = { _ui.value = _ui.value.copy(message = "Downloading with your selection") },
            onError = { message -> _ui.value = _ui.value.copy(message = message.take(120)) },
        )
    }

    fun dismissDownloadOptions() {
        val pending = _pending.value ?: return
        _pending.value = null
        engine.discardPrepared(pending.task.id)
    }

    fun pauseDownload(id: String) = engine.pause(id)

    fun resumeDownload(id: String) = engine.resume(id)

    fun cancelDownload(id: String) = engine.cancel(id)

    fun retryDownload(id: String) = engine.retry(id)

    fun clearCompletedDownloads() = engine.removeCompleted()

    // ---------------------------------------------------------------- settings

    fun cycleScaleMode() {
        player?.cycleScaleMode()
    }

    fun currentScaleMode(): String = player?.uiState?.value?.scaleMode?.name ?: "Fill"

    fun canDrawOverlays(): Boolean = PipEnvironment.canDrawOverlays(getApplication())

    fun openOverlaySettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getApplication<Application>().packageName),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            getApplication<Application>().startActivity(intent)
        }
    }

    fun refreshCacheSize() {
        viewModelScope.launch {
            val size = withContext(Dispatchers.IO) {
                computeDirSize(File(getApplication<Application>().cacheDir, "media_cache"))
            }
            _ui.value = _ui.value.copy(cacheSize = formatBytes(size))
        }
    }

    /**
     * Clearing a live SimpleCache's files underneath it can corrupt its index, so
     * the directory is renamed instead: the running cache keeps its open handles,
     * a fresh directory is created on the next launch, and the old one is deleted
     * then.
     */
    fun clearMediaCache() {
        viewModelScope.launch {
            val cacheDir = File(getApplication<Application>().cacheDir, "media_cache")
            val stamp = System.currentTimeMillis()
            val moved = runCatching {
                if (cacheDir.exists()) cacheDir.renameTo(File(cacheDir.parentFile, "media_cache_old_" + stamp)) else false
            }.getOrDefault(false)
            if (!moved) showMessage("Could not clear the cache right now")
            _ui.value = _ui.value.copy(cacheSize = "0 B", message = "Media cache cleared")
        }
    }

    private fun cleanupOldCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
            val cacheRoot = getApplication<Application>().cacheDir
            cacheRoot.listFiles()?.forEach { f ->
                if (f.isDirectory && f.name.startsWith("media_cache_old_")) {
                    runCatching { f.deleteRecursively() }
                }
            }
            }
        }
    }

    private fun computeDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { f -> if (f.isFile) total += f.length() }
        return total
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    override fun onCleared() {
        trackJob?.cancel()
        resumeJob?.cancel()
        super.onCleared()
    }

    companion object {
        private const val TRACK_INTERVAL_MS = 4_000L
    }
}
