package com.vplyr.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Multi-connection ranged downloader for a single progressive file (MP4 and
 * friends).
 *
 * The file is split into [MAX_CONNECTIONS] byte ranges written at their own
 * offsets with RandomAccessFile, so several connections fill one file at once.
 * Every range's progress is persisted, which is what makes pause / app kill /
 * network drop resumable: on the next run each connection continues from its
 * own byte offset instead of starting the file again.
 *
 * Servers that ignore Range get a single sequential connection instead; their
 * resume point is the file length on disk.
 */
internal class ProgressiveJob(
    private val client: OkHttpClient,
    private val url: String,
    private val headers: Map<String, String>,
    private val dir: File,
) {
    @Volatile
    private var paused = false

    private val calls = CopyOnWriteArraySet<Call>()

    val isPaused: Boolean get() = paused

    fun pause() {
        paused = true
        calls.forEach { runCatching { it.cancel() } }
    }

    private class Seg(val index: Int, val start: Long, val end: Long) {
        @Volatile
        var done: Long = 0L

        val length: Long get() = end - start + 1
    }

    private data class Plan(val total: Long, val ranged: Boolean)

    private fun request(): Request.Builder =
        // Tag carries the original URL for the client's redirect guard.
        Request.Builder().url(url).tag(url).get().apply {
            headers.forEach { (k, v) -> header(k, v) }
            header("Accept-Encoding", "identity")
        }

    private fun probe(): Plan {
        val req = request().header("Range", "bytes=0-0").build()
        val call = client.newCall(req)
        calls.add(call)
        try {
            call.execute().use { resp ->
                val contentRange = resp.header("Content-Range")
                val total = contentRange?.substringAfterLast('/')?.toLongOrNull()
                    ?: resp.body?.contentLength()?.takeIf { it > 0 }
                    ?: -1L
                if (resp.code == 206 && total > 0) return Plan(total, true)
                if (resp.code == 200 && total > 0) return Plan(total, false)
                if (resp.code == 416) return Plan(0L, false)
                if (!resp.isSuccessful) throw IOException("HTTP " + resp.code)
                return Plan(-1L, false)
            }
        } finally {
            calls.remove(call)
        }
    }

    private fun plan(total: Long): List<Seg> {
        val per = maxOf(MIN_SEGMENT_BYTES, total / MAX_CONNECTIONS)
        val out = ArrayList<Seg>()
        var start = 0L
        var index = 0
        while (start < total) {
            val end = minOf(start + per - 1, total - 1)
            out.add(Seg(index++, start, end))
            start = end + 1
        }
        return out
    }

    private fun loadSegments(stateFile: File, plan: List<Seg>): Boolean {
        if (!stateFile.exists()) return false
        val text = runCatching { stateFile.readText() }.getOrNull().orEmpty()
        if (text.isBlank()) return false
        return runCatching {
            val arr = JSONArray(text)
            if (arr.length() != plan.size) return false
            for (i in 0 until arr.length()) {
                val o: JSONObject = arr.getJSONObject(i)
                val seg = plan[i]
                if (o.getLong("start") != seg.start || o.getLong("end") != seg.end) return false
                seg.done = o.getLong("done").coerceIn(0L, seg.length)
            }
            true
        }.getOrDefault(false)
    }

    private fun saveSegments(stateFile: File, segs: List<Seg>) {
        runCatching {
            val arr = JSONArray()
            segs.forEach { s ->
                arr.put(JSONObject().put("start", s.start).put("end", s.end).put("done", s.done))
            }
            stateFile.writeText(arr.toString())
        }
    }

    /**
     * Runs the transfer to completion. Throws if it cannot finish; returns the
     * finished file. Pausing cancels the connections, which surfaces here as an
     * IOException - callers check [isPaused] to tell a pause from a failure.
     */
    suspend fun run(onProgress: (done: Long, total: Long, speedBps: Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            val dataFile = File(dir, "media.bin")
            val stateFile = File(dir, "segments.json")

            val plan = probe()
            if (plan.total > 0) {
                // Refuse up front rather than filling the device mid-transfer.
                val usable = runCatching { dir.usableSpace }.getOrDefault(Long.MAX_VALUE)
                val already = File(dir, "media.bin").length()
                if (plan.total - already > usable - MIN_FREE_BYTES) {
                    throw IOException("Not enough free storage for this download")
                }
            }
            if (plan.total == 0L) {
                dataFile.createNewFile()
                onProgress(0L, 0L, 0L)
                return@withContext dataFile
            }

            val segs = if (plan.ranged) {
                val p = plan(plan.total)
                if (!loadSegments(stateFile, p)) p.forEach { it.done = 0L }
                p
            } else {
                // No range support: one sequential connection, resumable from
                // whatever is already on disk.
                val existing = dataFile.length()
                listOf(Seg(0, 0L, if (plan.total > 0) plan.total - 1 else -1L).also {
                    it.done = if (plan.total > 0) existing.coerceIn(0L, it.length) else 0L
                })
            }

            val total = plan.total
            var lastBytes = segs.sumOf { it.done }
            var lastTick = System.currentTimeMillis()
            var speed = 0L

            coroutineScope {
                segs.forEach { seg ->
                    launch { downloadSegment(seg, dataFile, stateFile, segs) }
                }
                launch {
                    while (isActive) {
                        delay(PROGRESS_TICK_MS)
                        val done = segs.sumOf { it.done }
                        val now = System.currentTimeMillis()
                        val dt = now - lastTick
                        if (dt > 0) {
                            val instant = ((done - lastBytes) * 1000L) / dt
                            speed = if (speed == 0L) instant else (speed * 2 + instant) / 3
                        }
                        lastBytes = done
                        lastTick = now
                        saveSegments(stateFile, segs)
                        onProgress(done, total, speed)
                        if (total > 0 && done >= total) break
                        if (total <= 0 && segs.all { it.end < 0 || it.done >= it.length }) break
                    }
                }
            }
            saveSegments(stateFile, segs)
            onProgress(segs.sumOf { it.done }, total, 0L)
            dataFile
        }

    /**
     * One connection at a time per segment, and never more than
     * [MAX_CONNECTIONS_TOTAL] across the whole queue, so a long queue cannot
     * saturate the link or the phone's radio.
     */
    private fun downloadSegment(seg: Seg, dataFile: File, stateFile: File, all: List<Seg>) {
        globalSlots.acquire()
        try {
            writeSegment(seg, dataFile, stateFile, all)
        } finally {
            globalSlots.release()
        }
    }

    private fun writeSegment(seg: Seg, dataFile: File, stateFile: File, all: List<Seg>) {
        RandomAccessFile(dataFile, "rw").use { raf ->
            var attempt = 0
            while (seg.done < seg.length) {
                if (paused) return
                val from = seg.start + seg.done
                val to = if (seg.end >= 0) seg.end else ""
                val req = request().header("Range", "bytes=" + from + "-" + to).build()
                val call = client.newCall(req)
                calls.add(call)
                try {
                    call.execute().use { resp ->
                        if (resp.code == 200 && from > 0L) {
                            throw IOException("server ignored range request")
                        }
                        if (!resp.isSuccessful) {
                            // A 4xx (other than timeout/rate-limit) will not
                            // heal by retrying; fail with the code at once.
                            if (resp.code in 400..499 && resp.code != 408 && resp.code != 429) {
                                throw FatalHttpException(resp.code)
                            }
                            throw IOException("HTTP " + resp.code)
                        }
                        val body = resp.body ?: throw IOException("empty body")
                        body.byteStream().use { input ->
                            val buf = ByteArray(BUFFER_BYTES)
                            while (true) {
                                if (paused) return
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n == 0) continue
                                raf.seek(from + seg.done)
                                raf.write(buf, 0, n)
                                seg.done += n.toLong()
                                if (seg.end >= 0 && seg.done >= seg.length) break
                            }
                        }
                    }
                } catch (t: FatalHttpException) {
                    throw t
                } catch (t: Throwable) {
                    if (paused) return
                    if (t is InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("download interrupted", t)
                    }
                    attempt++
                    if (attempt > MAX_RETRIES) {
                        throw IOException(t.message ?: "download failed", t)
                    }
                    Thread.sleep(700L * attempt)
                } finally {
                    calls.remove(call)
                }
            }
            saveSegments(stateFile, all)
        }
    }

    private class FatalHttpException(code: Int) : IOException("HTTP " + code)

    companion object {
        private const val MIN_FREE_BYTES = 100L * 1024 * 1024

        /**
         * Connections per file. One place to tune: the downloader splits the
         * file into this many ranges, and small files get fewer because no
         * range is smaller than MIN_SEGMENT_BYTES.
         */
        const val MAX_CONNECTIONS = 12

        /** Hard ceiling across every running download. */
        const val MAX_CONNECTIONS_TOTAL = 24

        private val globalSlots = java.util.concurrent.Semaphore(MAX_CONNECTIONS_TOTAL)

        const val MIN_SEGMENT_BYTES = 1L * 1024 * 1024
        const val BUFFER_BYTES = 64 * 1024
        const val MAX_RETRIES = 3
        const val PROGRESS_TICK_MS = 600L
    }
}
