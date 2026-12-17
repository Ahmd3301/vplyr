package com.vplyr.download.dash

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.vplyr.download.ClearKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class DashJobState(
    val running: Boolean = false,
    val phase: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val bytes: Long = 0,
    val message: String = "",
    val finishedPath: String? = null,
    val error: String? = null,
    val swappedKeys: Boolean = false,
) {
    val progress: Float get() = if (total > 0) done.toFloat() / total else 0f
}

object DashDownloadState {
    val state = MutableStateFlow(DashJobState())
}

/**
 * Parallel ClearKey DASH downloader: fetch manifest, download selected
 * tracks' segments concurrently (resume via segment files), decrypt CENC
 * on the fly, auto-swap reversed kid/key, mux stream-copy into MP4.
 * Subtitles are saved as sidecar SRT in phase 1; MKV muxing is phase 2.
 */
class DashDownloader(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun fetch(url: String, headers: Map<String, String>): ByteArray {
        var last: Exception? = null
        repeat(10) { attempt ->
            try {
                val req = Request.Builder().url(url).apply {
                    headers.forEach { (k, v) -> header(k, v) }
                    if (!headers.keys.any { it.equals("User-Agent", true) })
                        header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                }.build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    return resp.body?.bytes() ?: throw IllegalStateException("empty body")
                }
            } catch (e: Exception) {
                last = e
                if (attempt < 9) Thread.sleep(minOf(1000L * (attempt + 1), 8000L))
            }
        }
        throw last ?: IllegalStateException("fetch failed")
    }

    suspend fun fetchManifest(url: String, headers: Map<String, String> = emptyMap()): DashManifest =
        withContext(Dispatchers.IO) {
            val xml = String(fetch(url, headers), Charsets.UTF_8)
            MpdParser.parse(xml, url)
        }

    private fun keyFromLaurl(laurl: String, headers: Map<String, String>): Pair<ByteArray, ByteArray>? {
        return try {
            val body = String(fetch(laurl, headers), Charsets.UTF_8)
            val keys = JSONObject(body).optJSONArray("keys") ?: return null
            if (keys.length() == 0) return null
            val k = keys.getJSONObject(0)
            val kid = ClearKey.decode(k.optString("kid")) ?: return null
            val key = ClearKey.decode(k.optString("k")) ?: return null
            kid to key
        } catch (e: Exception) { null }
    }

    /**
     * @param kidKey "kid:key" hex (either order; auto-swapped when reversed)
     */
    suspend fun download(
        manifestUrl: String,
        manifest: DashManifest,
        video: DashTrack?,
        audios: List<DashTrack>,
        subtitles: List<DashTrack>,
        kidKey: String,
        fileName: String,
        threads: Int = 8,
        headers: Map<String, String> = emptyMap(),
    ): String = withContext(Dispatchers.IO) {
        fun update(f: (DashJobState) -> DashJobState) {
            DashDownloadState.state.value = f(DashDownloadState.state.value)
        }
        update { DashJobState(running = true, phase = "فحص المفاتيح") }
        try {
            val tracks = listOfNotNull(video) + audios
            require(tracks.isNotEmpty()) { "اختر مسار فيديو أو صوت على الأقل" }
            require(!manifest.hasWidevineOnly) { "هذا البث محمي بـWidevine/PlayReady، التنزيل يدعم ClearKey فقط" }

            // Resolve key pair
            var pair: Pair<ByteArray, ByteArray>? = null
            val parts = kidKey.split(":").map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size == 2) {
                val a = ClearKey.decode(parts[0]); val b = ClearKey.decode(parts[1])
                if (a != null && b != null) pair = a to b // (kid, key) as entered
            }
            if (pair == null && manifest.laurl != null) pair = keyFromLaurl(manifest.laurl, headers)

            val jobId = MessageDigest.getInstance("SHA-256")
                .digest(manifestUrl.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
            val jobDir = File(context.cacheDir, "dashdl/$jobId").apply { mkdirs() }

            // Init segments + key-swap detection (layer 1: KID match, layer 2: trial decrypt)
            var swapped = false
            val initInfos = HashMap<String, CencDecryptor.InitInfo>()
            val cleanInits = HashMap<String, ByteArray>()
            for (track in tracks) {
                val initUrl = track.initUrl ?: continue
                val initFile = File(jobDir, "init_${track.kind}_${track.id}.mp4")
                val init = if (initFile.exists() && initFile.length() > 0) initFile.readBytes()
                    else fetch(initUrl, headers).also { initFile.writeBytes(it) }
                val info = CencDecryptor.inspectInit(init)
                initInfos[track.id + track.kind] = info
                cleanInits[track.id + track.kind] = CencDecryptor.cleanInit(init)
                if (pair != null && info.kidHex != null) {
                    val enteredKid = pair.first.joinToString("") { "%02x".format(it) }
                    val enteredKey = pair.second.joinToString("") { "%02x".format(it) }
                    if (enteredKid != info.kidHex && enteredKey == info.kidHex) {
                        pair = pair.second to pair.first; swapped = true
                    }
                }
            }
            if (pair == null && initInfos.values.any { it.kidHex != null })
                throw IllegalStateException("لا يوجد مفتاح: أدخل kid:key أو تأكد من Laurl في المانيفست")

            // Trial-decrypt first video segment; swap if it looks wrong.
            if (pair != null && video != null && video.segmentUrls.isNotEmpty()) {
                val info = initInfos[video.id + video.kind]
                if (info != null && info.kidHex != null) {
                    val first = fetch(video.segmentUrls.first(), headers)
                    val ok = runCatching {
                        CencDecryptor.looksLikeVideoSample(
                            CencDecryptor.decryptSegment(first, pair.second, info))
                    }.getOrDefault(false)
                    if (!ok) {
                        val okSwapped = runCatching {
                            CencDecryptor.looksLikeVideoSample(
                                CencDecryptor.decryptSegment(first, pair.first, info))
                        }.getOrDefault(false)
                        if (okSwapped) { pair = pair.second to pair.first; swapped = true }
                    }
                }
            }
            if (swapped) update { it.copy(swappedKeys = true, message = "تم تبديل المفاتيح تلقائيًا") }

            // Parallel segment download + decrypt, resumable via files.
            val totalSegs = tracks.sumOf { it.segmentUrls.size } + subtitles.sumOf { it.segmentUrls.size }
            val done = AtomicInteger(0); val bytes = AtomicLong(0)
            update { it.copy(phase = "تنزيل المقاطع", total = totalSegs, done = 0) }
            val semaphore = Semaphore(threads.coerceIn(1, 16))
            val trackFiles = HashMap<String, File>()

            coroutineScope {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                for (track in tracks + subtitles) {
                    val dir = File(jobDir, "${track.kind}_${track.id}").apply { mkdirs() }
                    track.segmentUrls.forEachIndexed { index, segUrl ->
                        jobs.add(async {
                            semaphore.withPermit {
                                val out = File(dir, "%06d.m4s".format(index))
                                if (!out.exists() || out.length() == 0L) {
                                    val raw = fetch(segUrl, headers)
                                    val info = initInfos[track.id + track.kind]
                                    val data = if (pair != null && info != null && info.kidHex != null &&
                                        track.kind != DashTrackKind.SUBTITLE)
                                        CencDecryptor.decryptSegment(raw, pair.second, info) else raw
                                    out.writeBytes(data)
                                }
                                bytes.addAndGet(out.length())
                                val d = done.incrementAndGet()
                                if (d % 4 == 0 || d == totalSegs) update {
                                    it.copy(done = d, bytes = bytes.get())
                                }
                            }
                        })
                    }
                }
                jobs.awaitAll()
            }

            // Concatenate each track: clean init + decrypted segments.
            update { it.copy(phase = "دمج الملف") }
            for (track in tracks) {
                val dir = File(jobDir, "${track.kind}_${track.id}")
                val out = File(jobDir, "track_${track.kind}_${track.id}.mp4")
                out.outputStream().use { os ->
                    cleanInits[track.id + track.kind]?.let { os.write(it) }
                    track.segmentUrls.indices.forEach { i ->
                        val f = File(dir, "%06d.m4s".format(i))
                        if (f.exists()) f.inputStream().use { it.copyTo(os) }
                    }
                }
                trackFiles[track.id + track.kind] = out
            }

            val safeName = fileName.ifBlank { "vplyr-download" }
                .replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
            val muxed = File(jobDir, "$safeName.mp4")
            val muxOk = muxMp4(tracks.mapNotNull { trackFiles[it.id + it.kind] }, muxed)
            val finalFile = if (muxOk) muxed else trackFiles.values.first()

            // Subtitles sidecar (phase 1): extract WebVTT cues to SRT when present.
            var subtitleNote = ""
            for (sub in subtitles) {
                val dir = File(jobDir, "${sub.kind}_${sub.id}")
                val raw = buildString {
                    sub.segmentUrls.indices.forEach { i ->
                        val f = File(dir, "%06d.m4s".format(i))
                        if (f.exists()) append(String(f.readBytes(), Charsets.UTF_8))
                    }
                }
                val srt = vttToSrt(raw)
                if (srt.isNotBlank()) {
                    saveToDownloads("$safeName.${sub.lang.ifBlank { sub.id }}.srt",
                        srt.toByteArray(Charsets.UTF_8), "application/x-subrip")
                    subtitleNote = " + ترجمة SRT منفصلة"
                }
            }

            val saved = saveToDownloads("$safeName.mp4", finalFile.readBytes(), "video/mp4")
            // Clean temp (del-after-done)
            jobDir.deleteRecursively()
            update { it.copy(running = false, phase = "اكتمل", finishedPath = saved,
                message = "تم الحفظ في Download/Vplyr$subtitleNote") }
            saved
        } catch (e: Exception) {
            update { it.copy(running = false, error = e.message ?: "فشل التنزيل") }
            throw e
        }
    }

    private fun vttToSrt(raw: String): String {
        val cues = Regex("""(\d{2}:\d{2}:\d{2})\.(\d{3})\s*-->\s*(\d{2}:\d{2}:\d{2})\.(\d{3})([^\n]*)\n((?:(?!\n\n).)+)""",
            RegexOption.DOT_MATCHES_ALL).findAll(raw)
        val sb = StringBuilder(); var i = 1
        for (c in cues) {
            val text = c.groupValues[6].replace(Regex("<[^>]+>"), "").trim()
            if (text.isBlank()) continue
            sb.append(i++).append('\n')
                .append("${c.groupValues[1]},${c.groupValues[2]} --> ${c.groupValues[3]},${c.groupValues[4]}\n")
                .append(text).append("\n\n")
        }
        return sb.toString()
    }

    /** Stream-copy mux of decrypted track files into one MP4. */
    private fun muxMp4(inputs: List<File>, output: File): Boolean {
        if (inputs.size == 1) { inputs[0].copyTo(output, overwrite = true); return true }
        val extractors = mutableListOf<MediaExtractor>()
        var muxer: MediaMuxer? = null
        return try {
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            data class Src(val ex: MediaExtractor, val trackIndex: Int, val outIndex: Int)
            val sources = mutableListOf<Src>()
            for (file in inputs) {
                val ex = MediaExtractor(); ex.setDataSource(file.absolutePath)
                extractors.add(ex)
                for (t in 0 until ex.trackCount) {
                    val format = ex.getTrackFormat(t)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                    // One video track only; keep all audio tracks.
                    if (mime.startsWith("video/") && sources.any {
                            it.ex.getTrackFormat(it.trackIndex)
                                .getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }) continue
                    val outIndex = runCatching { muxer.addTrack(format) }.getOrNull() ?: continue
                    ex.selectTrack(t)
                    sources.add(Src(ex, t, outIndex))
                }
            }
            if (sources.isEmpty()) return false
            muxer.start()
            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var active = sources.toMutableList()
            while (active.isNotEmpty()) {
                // Write the sample with the smallest timestamp next.
                val next = active.minByOrNull { it.ex.sampleTime } ?: break
                if (next.ex.sampleTime < 0) { active.remove(next); continue }
                buffer.clear()
                val size = next.ex.readSampleData(buffer, 0)
                if (size < 0) { active.remove(next); continue }
                info.offset = 0; info.size = size
                info.presentationTimeUs = next.ex.sampleTime
                info.flags = if (next.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(next.outIndex, buffer, info)
                if (!next.ex.advance()) active.remove(next)
            }
            muxer.stop(); true
        } catch (e: Exception) {
            false
        } finally {
            runCatching { muxer?.release() }
            extractors.forEach { runCatching { it.release() } }
        }
    }

    private fun saveToDownloads(name: String, data: ByteArray, mime: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Vplyr")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("تعذر إنشاء الملف في التنزيلات")
            context.contentResolver.openOutputStream(uri)?.use { it.write(data) }
                ?: throw IllegalStateException("تعذر الكتابة في التنزيلات")
            return uri.toString()
        }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Vplyr")
            .apply { mkdirs() }
        val file = File(dir, name); file.writeBytes(data)
        return file.absolutePath
    }
}
