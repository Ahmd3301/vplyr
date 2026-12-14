package com.vplyr.download

import android.content.Context
import com.vplyr.player.Redact
import com.vplyr.player.UrlShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The download queue. Small public surface on purpose: the UI only ever sees
 * [tasks] and the five commands below, so the UI can be developed and tested
 * without the transfer code and the transfer code without the UI.
 *
 * - Progressive files (MP4) go through [ProgressiveJob]: several ranged
 *   connections into one file, per-range progress persisted, so pause / kill /
 *   network drop resumes instead of restarting.
 * - HLS and DASH go through Media3's [StreamDownloads] (its own DownloadManager
 *   plus a SimpleCache), which fetches every segment.
 *
 * Everything is persisted, so the queue survives an app restart.
 */
class DownloadEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val store = DownloadStore(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        // Redirect guard, per network request: the original URL rides in the
        // request tag. An https download may never be redirected down to
        // cleartext, and credential headers never cross to another host.
        // (followSslRedirects(false) would also block harmless http->https
        // upgrades, so the check is done here instead.)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val original = request.tag(String::class.java)
            if (original != null) {
                val current = request.url.toString()
                if (UrlShape.isDowngrade(original, current)) {
                    throw IOException("Refused https to http redirect")
                }
                if (UrlShape.isCrossHost(original, current)) {
                    val stripped = request.newBuilder()
                        .removeHeader("Cookie")
                        .removeHeader("Authorization")
                        .removeHeader("Proxy-Authorization")
                        .build()
                    return@addNetworkInterceptor chain.proceed(stripped)
                }
            }
            chain.proceed(request)
        }
        .build()

    private val headersByUrl = ConcurrentHashMap<String, Map<String, String>>()
    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val runningTransfers = ConcurrentHashMap<String, ProgressiveJob>()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private var stream: StreamDownloads? = null
    private var lastSaveAt = 0L
    private val lastError = ConcurrentHashMap<String, String>()
    private val lastSample = ConcurrentHashMap<String, LongArray>()
    @Volatile private var serviceRunning = false

    /**
     * Everything that can block - reading the queue file, opening the Media3
     * cache, touching its database - runs on this one thread. The object is
     * created from the UI, so the constructor must return immediately.
     */
    private val io: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "vplyr-download").apply { isDaemon = true }
        }

    init {
        io.execute {
            val restored = runCatching { store.load() }.getOrDefault(emptyList())
            val loaded = restored.map { task ->
                when (task.status) {
                    DownloadStatus.RUNNING -> task.copy(status = DownloadStatus.PAUSED, speedBps = 0L)
                    else -> task
                }
            }
            // Anything enqueued while the file was being read stays in front.
            val merged = (loaded + _tasks.value).distinctBy { it.id }.sortedByDescending { it.createdAt }
            _tasks.value = merged
            loaded.forEach { rememberHeaders(it) }
            // Reconcile whatever was handed to Media3 before the process died.
            if (loaded.any { it.kind != DownloadKind.PROGRESSIVE }) {
                runCatching { stream() }.getOrNull()?.let { runCatching { syncFromMedia3() } }
            }
            runCatching { pumpNow() }
        }
    }

    // ---------------------------------------------------------------- commands

    /** Adds a URL to the queue and returns the new task id. */
    fun enqueue(
        title: String,
        url: String,
        referer: String = "",
        userAgent: String = "",
        origin: String = "",
        extraHeaders: String = "",
        drmKey: String = "",
        drmKid: String = "",
    ): String {
        val id = "d" + System.currentTimeMillis()
        val kind = kindOf(url)
        val task = DownloadTask(
            id = id,
            title = title.ifBlank { url.substringAfterLast('/').substringBefore('?').ifBlank { "Download" } },
            url = url,
            kind = kind,
            referer = referer,
            userAgent = userAgent,
            origin = origin,
            extraHeaders = extraHeaders,
            drmKey = drmKey,
            drmKid = drmKid,
            hasDrmKey = drmKey.isNotBlank() || drmKid.isNotBlank(),
            status = DownloadStatus.QUEUED,
            createdAt = System.currentTimeMillis(),
        )
        _tasks.value = (listOf(task) + _tasks.value)
        rememberHeaders(task)
        persist(force = true)
        pump()
        return id
    }

    fun pause(id: String) {
        val task = find(id) ?: return
        when (task.kind) {
            DownloadKind.PROGRESSIVE -> {
                runningTransfers[id]?.pause()
                runningJobs.remove(id)?.cancel()
                update(id) { it.copy(status = DownloadStatus.PAUSED, speedBps = 0L) }
            }
            else -> {
                runCatching { stream().pause(id) }
                update(id) { it.copy(status = DownloadStatus.PAUSED, speedBps = 0L) }
            }
        }
        persist(force = true)
        maybeStopService()
    }

    fun resume(id: String) {
        val task = find(id) ?: return
        if (task.status == DownloadStatus.COMPLETED) return
        update(id) { it.copy(status = DownloadStatus.QUEUED, error = null) }
        persist(force = true)
        pump()
    }

    fun cancel(id: String) {
        find(id)?.let { forgetHeaders(it) }
        runningTransfers.remove(id)?.pause()
        runningJobs.remove(id)?.cancel()
        runCatching { stream().remove(id) }
        store.deleteTaskFiles(id)
        _tasks.value = _tasks.value.filterNot { it.id == id }
        persist(force = true)
        maybeStopService()
        pump()
    }

    fun retry(id: String) {
        val task = find(id) ?: return
        if (task.kind != DownloadKind.PROGRESSIVE) {
            runCatching { stream().remove(id) }
        }
        update(id) { it.copy(status = DownloadStatus.QUEUED, error = null, speedBps = 0L) }
        persist(force = true)
        pump()
    }

    fun removeCompleted() {
        _tasks.value.filter { it.status == DownloadStatus.COMPLETED }.forEach { t ->
            forgetHeaders(t)
            store.deleteTaskFiles(t.id)
            runCatching { stream().remove(t.id) }
        }
        _tasks.value = _tasks.value.filterNot { it.status == DownloadStatus.COMPLETED }
        persist(force = true)
    }

    /** Builds a task without queueing it, so the options sheet can own it first. */
    fun buildTask(
        title: String,
        url: String,
        referer: String = "",
        userAgent: String = "",
        origin: String = "",
        extraHeaders: String = "",
        drmKey: String = "",
        drmKid: String = "",
    ): DownloadTask = DownloadTask(
        id = "d" + System.currentTimeMillis(),
        title = title.ifBlank { url.substringAfterLast('/').substringBefore('?').ifBlank { "Download" } },
        url = url,
        kind = kindOf(url),
        referer = referer,
        userAgent = userAgent,
        origin = origin,
        extraHeaders = extraHeaders,
        drmKey = drmKey,
        drmKid = drmKid,
        hasDrmKey = drmKey.isNotBlank() || drmKid.isNotBlank(),
        status = DownloadStatus.QUEUED,
        createdAt = System.currentTimeMillis(),
    )

    /**
     * Asks Media3 what tracks this stream offers, for the options sheet. Runs on
     * the download thread; the callbacks are handed back on the main thread.
     */
    fun prepareOptions(
        task: DownloadTask,
        onReady: (DownloadOptions) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (carriesDrmKey(task)) {
            onError(DRM_REFUSAL)
            return
        }
        scope.launch {
            try {
                val options = withContext(Dispatchers.Main.immediate) {
                    suspendCoroutine<DownloadOptions> { cont ->
                        try {
                            stream().prepareOptions(
                                task = task,
                                onReady = { cont.resume(it) },
                                onError = { message -> cont.resumeWithException(IOException(message)) },
                            )
                        } catch (t: Throwable) {
                            cont.resumeWithException(t)
                        }
                    }
                }
                withContext(Dispatchers.Main.immediate) { onReady(options) }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val message = describe(t)
                withContext(Dispatchers.Main.immediate) { onError(message) }
            }
        }
    }

    /** Queues the stream with the tracks the user picked in the sheet. */
    fun enqueuePrepared(
        task: DownloadTask,
        selection: DownloadSelection,
        options: DownloadOptions,
        onReady: () -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        if (carriesDrmKey(task)) {
            _tasks.value = (listOf(task.copy(status = DownloadStatus.FAILED, error = DRM_REFUSAL)) + _tasks.value)
            persist(force = true)
            onError(DRM_REFUSAL)
            return
        }
        rememberHeaders(task)
        _tasks.value = (listOf(task.copy(status = DownloadStatus.RUNNING)) + _tasks.value)
        persist(force = true)
        scope.launch {
            try {
                withContext(Dispatchers.Main.immediate) {
                    stream().enqueuePrepared(
                        task = task,
                        selection = selection,
                        options = options,
                        onReady = { onReady() },
                        onError = { message ->
                            lastError[task.id] = message
                            update(task.id) {
                                it.copy(status = DownloadStatus.FAILED, error = message, speedBps = 0L)
                            }
                            persist(force = true)
                            onError(message)
                        },
                    )
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val message = describe(t)
                lastError[task.id] = message
                update(task.id) { it.copy(status = DownloadStatus.FAILED, error = message, speedBps = 0L) }
                persist(force = true)
                withContext(Dispatchers.Main.immediate) { onError(message) }
            }
        }
    }

    /** Drops a prepared stream the user backed out of. */
    fun discardPrepared(taskId: String) {
        runCatching { stream?.discardPrepared(taskId) }
    }

    /** Makes sure Media3's cache is open so the player can read finished downloads offline. */
    fun prepareOffline(): Boolean {
        runCatching { stream() }
        return OfflineCache.cache != null
    }

    /** Queues an already built task with no track choice (a direct file). */
    fun enqueueTask(task: DownloadTask) {
        rememberHeaders(task)
        _tasks.value = (listOf(task) + _tasks.value)
        persist(force = true)
        pump()
    }

    fun hasActiveWork(): Boolean = _tasks.value.any { it.isActive }

    // ----------------------------------------------------------------- driving

    private fun pump() {
        io.execute { runCatching { pumpNow() } }
    }

    private fun pumpNow() {
        val active = _tasks.value.count { it.status == DownloadStatus.RUNNING }
        if (active >= MAX_CONCURRENT) return
        val next = _tasks.value
            .filter { it.status == DownloadStatus.QUEUED }
            .sortedBy { it.createdAt }
            .take(MAX_CONCURRENT - active)
        next.forEach { start(it) }
        if (_tasks.value.any { it.isActive }) {
            if (!serviceRunning) {
                serviceRunning = true
                VplyrDownloadService.start(appContext)
            }
        } else {
            maybeStopService()
        }
    }

    /**
     * Downloads of streams that need a DRM key supplied by the user are not
     * offered: there is no authorised offline licence behind them. Every path
     * that can start a transfer (queue, restored rows, the track sheet) goes
     * through this check.
     */
    private fun carriesDrmKey(task: DownloadTask): Boolean =
        task.hasDrmKey || task.drmKey.isNotBlank() || task.drmKid.isNotBlank()

    private fun refuseDrm(task: DownloadTask) {
        lastError[task.id] = DRM_REFUSAL
        update(task.id) { it.copy(status = DownloadStatus.FAILED, error = DRM_REFUSAL, speedBps = 0L) }
        persist(force = true)
    }

    private fun start(task: DownloadTask) {
        if (carriesDrmKey(task)) {
            refuseDrm(task)
            return
        }
        if (task.kind == DownloadKind.PROGRESSIVE) {
            startProgressive(task)
        } else {
            startStream(task)
        }
    }

    private fun startProgressive(task: DownloadTask) {
        val dir = store.taskDir(task.id)
        val job = ProgressiveJob(
            client = client,
            url = task.url,
            headers = headersFor(task.url),
            dir = dir,
        )
        runningTransfers[task.id] = job
        update(task.id) { it.copy(status = DownloadStatus.RUNNING, error = null) }
        persist(force = true)
        val coroutine = scope.launch {
            try {
                val file = job.run { done, total, speed ->
                    update(task.id) {
                        it.copy(
                            downloadedBytes = done,
                            totalBytes = if (total > 0) total else it.totalBytes,
                            speedBps = speed,
                        )
                    }
                    persist(force = false)
                }
                runningTransfers.remove(task.id)
                update(task.id) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        downloadedBytes = maxOf(it.downloadedBytes, file.length()),
                        totalBytes = if (it.totalBytes > 0) it.totalBytes else file.length(),
                        speedBps = 0L,
                        filePath = file.absolutePath,
                        completedAt = System.currentTimeMillis(),
                        error = null,
                    )
                }
                persist(force = true)
            } catch (t: Throwable) {
                runningTransfers.remove(task.id)
                if (t is CancellationException && !job.isPaused) throw t
                val wasPaused = job.isPaused
                update(task.id) {
                    if (wasPaused) {
                        it.copy(status = DownloadStatus.PAUSED, speedBps = 0L)
                    } else {
                        it.copy(
                            status = DownloadStatus.FAILED,
                            speedBps = 0L,
                            error = describe(t),
                        )
                    }
                }
                persist(force = true)
            } finally {
                runningJobs.remove(task.id)
                pump()
                maybeStopService()
            }
        }
        runningJobs[task.id] = coroutine
    }

    private fun startStream(task: DownloadTask) {
        update(task.id) {
            it.copy(status = DownloadStatus.RUNNING, error = null, startedAt = System.currentTimeMillis())
        }
        persist(force = true)
        scope.launch {
            try {
                // Ask the server for the manifest ourselves first: if it answers
                // 403 or an HTML challenge page, Media3 would retry that silently
                // and the row would look stuck. This turns it into a plain error.
                preflight(task)
                // Media3 prepares a manifest on a Looper thread and reports the
                // real failure reason through a callback, so the request is built
                // there rather than assembled by hand.
                withContext(Dispatchers.Main.immediate) {
                    stream().add(
                        task = task,
                        onError = { message ->
                            lastError[task.id] = message
                            update(task.id) {
                                it.copy(status = DownloadStatus.FAILED, error = message, speedBps = 0L)
                            }
                            persist(force = true)
                            maybeStopService()
                            pump()
                        },
                        onReady = { syncFromMedia3() },
                    )
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                lastError[task.id] = describe(t)
                update(task.id) {
                    it.copy(status = DownloadStatus.FAILED, error = describe(t), speedBps = 0L)
                }
                persist(force = true)
                maybeStopService()
                pump()
            }
        }
    }

    /** Fails fast, with a readable reason, when the manifest is not fetchable. */
    private fun preflight(task: DownloadTask) {
        if (task.kind == DownloadKind.PROGRESSIVE) return
        val builder = okhttp3.Request.Builder().url(task.url).tag(task.url).get().header("Range", "bytes=0-1023")
        headersFor(task.url).forEach { (k, v) -> builder.header(k, v) }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Manifest returned HTTP " + response.code)
            }
            val peek = response.body?.byteStream()?.let { input ->
                val buf = ByteArray(512)
                val read = input.read(buf)
                if (read > 0) String(buf, 0, read, Charsets.UTF_8) else ""
            }.orEmpty()
            val head = peek.trimStart().lowercase()
            if (head.startsWith("<!doctype") || head.startsWith("<html")) {
                throw IOException("Server returned a web page, not a manifest (Cloudflare or login wall?)")
            }
            if (peek.isBlank()) throw IOException("Manifest came back empty")
        }
    }

    private fun describe(t: Throwable): String {
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return Redact.text(raw).replace("\n", " ").take(160)
    }

    private fun stream(): StreamDownloads {
        stream?.let { return it }
        synchronized(this) {
            stream?.let { return it }
            val created = StreamDownloads(appContext, ::headersFor, { id, download, message ->
                if (id != null && !message.isNullOrBlank()) lastError[id] = message
                // Callbacks can arrive while the instance is still being built.
                // Touching stream() from there would create a second SimpleCache
                // on the same folder, so ignore them until it is assigned.
                if (stream != null) {
                    if (download != null) {
                        runCatching { applyMedia3(download, message) }
                    } else {
                        runCatching { syncFromMedia3() }
                    }
                }
            }, registerHeaders = { url, headers -> rememberHeadersFor(url, headers) })
            stream = created
            return created
        }
    }

    /**
     * Releases Media3's download manager/cache and drops the reference so a
     * later use rebuilds it. Not called on service stop: the engine is a
     * process singleton and offline playback reads the same cache.
     */
    fun releaseStreamDownloads() {
        synchronized(this) {
            stream?.let { runCatching { it.release() } }
            stream = null
        }
    }

    private fun syncFromMedia3() {
        val downloads: List<androidx.media3.exoplayer.offline.Download> =
            runCatching { stream().allDownloads() }.getOrNull() ?: emptyList()
        if (downloads.isEmpty()) return
        val byId = downloads.associateBy { it.request.id }
        var changed = false
        val next = _tasks.value.map { task ->
            val d = byId[task.id] ?: return@map task
            val status = when (d.state) {
                androidx.media3.exoplayer.offline.Download.STATE_COMPLETED -> DownloadStatus.COMPLETED
                androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING -> DownloadStatus.RUNNING
                androidx.media3.exoplayer.offline.Download.STATE_QUEUED -> DownloadStatus.QUEUED
                androidx.media3.exoplayer.offline.Download.STATE_STOPPED -> DownloadStatus.PAUSED
                androidx.media3.exoplayer.offline.Download.STATE_FAILED -> DownloadStatus.FAILED
                else -> task.status
            }
            val waiting = status == DownloadStatus.QUEUED &&
                runCatching { stream().isWaitingForRequirements() }.getOrDefault(false)
            val updated = task.copy(
                status = status,
                downloadedBytes = d.bytesDownloaded,
                totalBytes = totalFor(d, task.totalBytes),
                error = when {
                    status == DownloadStatus.FAILED ->
                        lastError[task.id] ?: ("Download failed (Media3 reason " + d.failureReason + ")")
                    waiting -> "Waiting for a network connection"
                    else -> null
                },
                completedAt = if (status == DownloadStatus.COMPLETED) {
                    System.currentTimeMillis()
                } else {
                    task.completedAt
                },
            )
            if (updated != task) changed = true
            updated
        }
        if (changed) {
            _tasks.value = next
            persist(force = true)
        }
        if (_tasks.value.none { it.isActive }) {
            maybeStopService()
        } else if (_tasks.value.any { it.status == DownloadStatus.QUEUED }) {
            pump()
        }
    }

    /** Media3's own state, in words, for the row while we debug downloads. */
    private val stuckChecked = ConcurrentHashMap<String, Boolean>()

    /**
     * One check, once per download, thirty seconds after Media3 first says it is
     * downloading. If not a single byte has arrived by then, the row gets one
     * plain-words line naming Media3's own reason, instead of sitting at 0 B
     * with no explanation. No loop and no polling: this fires once and stops.
     */
    private fun scheduleStuckCheck(id: String) {
        if (stuckChecked.putIfAbsent(id, true) != null) return
        scope.launch {
            delay(STUCK_CHECK_DELAY_MS)
            val task = _tasks.value.firstOrNull { it.id == id } ?: return@launch
            if (!task.isActive || task.downloadedBytes > 0L) return@launch
            val download = runCatching { stream().downloadFor(id) }.getOrNull()
            val detail = if (download == null) {
                "no Media3 record"
            } else {
                "state " + stateName(download.state) +
                    ", stopReason " + download.stopReason +
                    ", failureReason " + download.failureReason +
                    ", bytes " + download.bytesDownloaded
            }
            val drm = if (task.drmKey.isNotBlank()) "ClearKey supplied" else "no DRM key"
            val message = "Media3 says downloading but no bytes arrived in " +
                (STUCK_CHECK_DELAY_MS / 1000) + "s (" + detail + ", " + drm + ")"
            runCatching { android.util.Log.w("VplyrDownload", message) }
            val next = _tasks.value.map { t ->
                if (t.id == id && t.downloadedBytes == 0L) t.copy(error = message) else t
            }
            _tasks.value = next
            persist(force = true)
        }
    }

    private fun stateName(state: Int): String = when (state) {
        androidx.media3.exoplayer.offline.Download.STATE_QUEUED -> "queued"
        androidx.media3.exoplayer.offline.Download.STATE_STOPPED -> "stopped"
        androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING -> "downloading"
        androidx.media3.exoplayer.offline.Download.STATE_COMPLETED -> "completed"
        androidx.media3.exoplayer.offline.Download.STATE_FAILED -> "failed"
        androidx.media3.exoplayer.offline.Download.STATE_REMOVING -> "removing"
        androidx.media3.exoplayer.offline.Download.STATE_RESTARTING -> "restarting"
        else -> "state " + state
    }

    /**
     * One Media3 download, mapped onto its row the moment Media3 reports it.
     * This is the only source of bytes and speed: the engine never guesses
     * progress, so a row that shows 0 B is a row Media3 has not moved.
     */
    private fun applyMedia3(
        d: androidx.media3.exoplayer.offline.Download,
        message: String?,
    ) {
        val id = d.request.id
        val now = System.currentTimeMillis()
        val prev = lastSample[id]
        val speed = if (prev != null && now > prev[1]) {
            ((d.bytesDownloaded - prev[0]).coerceAtLeast(0L) * 1000L) / (now - prev[1])
        } else {
            0L
        }
        lastSample[id] = longArrayOf(d.bytesDownloaded, now)
        if (d.state == androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING) {
            scheduleStuckCheck(id)
            ensureProgressPoll()
        }

        var changed = false
        val next = _tasks.value.map { task ->
            if (task.id != id) return@map task
            val status = when (d.state) {
                androidx.media3.exoplayer.offline.Download.STATE_COMPLETED -> DownloadStatus.COMPLETED
                androidx.media3.exoplayer.offline.Download.STATE_FAILED -> DownloadStatus.FAILED
                androidx.media3.exoplayer.offline.Download.STATE_STOPPED -> DownloadStatus.PAUSED
                // Media3's QUEUED is still ours to drive, so it stays active;
                // the reason it has not started is shown in words instead.
                else -> DownloadStatus.RUNNING
            }
            val waiting = d.state == androidx.media3.exoplayer.offline.Download.STATE_QUEUED &&
                runCatching { stream().isWaitingForRequirements() }.getOrDefault(false)
            val reason = when {
                !message.isNullOrBlank() -> message
                status == DownloadStatus.FAILED ->
                    lastError[id] ?: ("Media3 stopped the download (failure reason " + d.failureReason + ")")
                waiting -> "Waiting for a network connection"
                else -> if (d.bytesDownloaded == 0L) task.error else null
            }
            val updated = task.copy(
                status = status,
                media3State = stateName(d.state),
                downloadedBytes = d.bytesDownloaded,
                totalBytes = totalFor(d, task.totalBytes),
                speedBps = if (status == DownloadStatus.RUNNING) speed else 0L,
                error = reason,
                startedAt = if (task.startedAt == 0L) now else task.startedAt,
                completedAt = if (status == DownloadStatus.COMPLETED) now else task.completedAt,
            )
            if (updated != task) changed = true
            updated
        }
        if (changed) {
            _tasks.value = next
            persist(force = false)
        }
        if (_tasks.value.none { it.isActive }) {
            maybeStopService()
        } else if (_tasks.value.any { it.status == DownloadStatus.QUEUED }) {
            pump()
        }
    }


    /**
     * Media3 reports byte counts only when asked: its listener fires on state
     * changes, not on progress. HLS and DASH also have no content length, so
     * the total is estimated from Media3's own percentage.
     */
    private fun totalFor(d: androidx.media3.exoplayer.offline.Download, fallback: Long): Long {
        if (d.contentLength > 0) return d.contentLength
        val pct = d.percentDownloaded
        if (pct > 0f && d.bytesDownloaded > 0L) return (d.bytesDownloaded * 100.0 / pct).toLong()
        return fallback
    }

    private var pollJob: Job? = null

    /** One-second poll of Media3's live byte counts while any stream download runs. */
    private fun ensureProgressPoll() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (true) {
                delay(1000)
                val live = runCatching { stream().allDownloads() }.getOrNull().orEmpty()
                val running = live.filter {
                    it.state == androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING
                }
                if (running.isEmpty()) break
                running.forEach { runCatching { applyMedia3(it, null) } }
            }
        }
    }

    private fun maybeStopService() {
        if (!hasActiveWork()) {
            serviceRunning = false
            VplyrDownloadService.stop(appContext)
        }
    }

    // --------------------------------------------------------------- internals

    private fun find(id: String): DownloadTask? = _tasks.value.firstOrNull { it.id == id }

    private fun update(id: String, block: (DownloadTask) -> DownloadTask) {
        _tasks.value = _tasks.value.map { if (it.id == id) block(it) else it }
    }

    private fun persist(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveAt < SAVE_INTERVAL_MS) return
        lastSaveAt = now
        val snapshot = _tasks.value
        io.execute { runCatching { store.save(snapshot) } }
    }

    // Headers are matched exact-URL first, then by the manifest's directory
    // prefix — never by bare host, so one download's Referer/Cookie cannot
    // leak into another download that happens to share a CDN host. Entries
    // are rebuilt from the persisted task list on restore, and Media3
    // requests additionally carry their headers in DownloadRequest data.
    private val headersByPrefix = ConcurrentHashMap<String, Map<String, String>>()

    private fun rememberHeaders(task: DownloadTask) {
        val map = linkedMapOf<String, String>()
        if (task.userAgent.isNotBlank()) map["User-Agent"] = task.userAgent
        if (task.referer.isNotBlank()) map["Referer"] = task.referer
        if (task.origin.isNotBlank()) map["Origin"] = task.origin
        parseExtraHeaders(task.extraHeaders).forEach { (k, v) -> map[k] = v }
        if (map.isEmpty()) return
        rememberHeadersFor(task.url, map)
    }

    private fun rememberHeadersFor(url: String, map: Map<String, String>) {
        if (map.isEmpty() || url.isBlank()) return
        headersByUrl[url] = map
        headersByUrl[url.substringBefore('?')] = map
        UrlShape.directoryPrefix(url)?.let { headersByPrefix[it] = map }
    }

    private fun forgetHeaders(task: DownloadTask) {
        headersByUrl.remove(task.url)
        headersByUrl.remove(task.url.substringBefore('?'))
        UrlShape.directoryPrefix(task.url)?.let { headersByPrefix.remove(it) }
    }

    private fun headersFor(url: String): Map<String, String> {
        headersByUrl[url]?.let { return it }
        headersByUrl[url.substringBefore('?')]?.let { return it }
        return headersByPrefix.entries
            .filter { UrlShape.isUnderDirectory(url, it.key) }
            .maxByOrNull { it.key.length }?.value
            ?: emptyMap()
    }

    private fun parseExtraHeaders(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        raw.split('\n', ';').forEach { part ->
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

    private fun kindOf(url: String): DownloadKind {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") || path.contains("m3u8") -> DownloadKind.HLS
            path.endsWith(".mpd") || path.contains(".mpd") -> DownloadKind.DASH
            else -> DownloadKind.PROGRESSIVE
        }
    }

    companion object {
        private const val MAX_CONCURRENT = 2
        private const val SAVE_INTERVAL_MS = 1_500L
        private const val WATCHDOG_TICK_MS = 3_000L
        private const val STUCK_AFTER_MS = 25_000L
        private const val STUCK_CHECK_DELAY_MS = 30_000L
        const val DRM_REFUSAL =
            "Downloads of DRM-protected streams are not supported. This stream needs a key, so it can be played but not saved."

        @Volatile
        private var instance: DownloadEngine? = null

        fun get(context: Context): DownloadEngine =
            instance ?: synchronized(this) {
                instance ?: DownloadEngine(context).also { instance = it }
            }
    }
}

/** Kept out of the engine so a future change of transport stays local. */
internal fun transferError(t: Throwable): String =
    if (t is IOException) Redact.text(t.message ?: "network error") else t.javaClass.simpleName
