package com.vplyr.player

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

data class YoutubeMediaOption(
    val label: String,
    val videoUrl: String,
    val audioUrl: String? = null,
    val height: Int? = null,
)

data class YoutubeMediaResult(
    val title: String,
    val options: List<YoutubeMediaOption>,
)

class YtDlpClient(private val context: Context) {
    fun fetch(json: String, callback: (String) -> Unit) {
        val appContext = context.applicationContext
        val data = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        // Exactly one callback, whichever path answers first.
        val delivered = AtomicBoolean(false)
        val deliver: (String) -> Unit = { text ->
            if (delivered.compareAndSet(false, true)) {
                mainHandler.post { callback(text) }
            }
        }

        executor.execute {
            if (!verifyPeer(appContext)) {
                deliver("Error: ExYouTube identity check failed")
                return@execute
            }
            // The provider query blocks until extraction finishes; bound it so
            // one hung IPC cannot wedge every later request behind it.
            val query = executor.submit(Callable { queryProvider(appContext, data) })
            val providerText = try {
                query.get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                query.cancel(true)
                ""
            } catch (e: Exception) {
                ""
            }
            if (providerText.isNotBlank()) {
                deliver(providerText)
                return@execute
            }
            broadcastFallback(appContext, data, deliver)
        }
    }

    /**
     * Trust-on-first-use peer check: the package name alone proves nothing
     * (any sideloaded app can claim it if the real one is absent), so pin the
     * signing-certificate digest seen on first use and refuse a later change.
     * There is no published digest to pin against, hence TOFU rather than a
     * hard-coded pin; a missing package simply falls through to the error
     * paths below.
     */
    private fun verifyPeer(context: Context): Boolean {
        val digest = signingDigest(context) ?: return true
        val prefs = context.getSharedPreferences(PEER_PREFS, Context.MODE_PRIVATE)
        val pinned = prefs.getString(PEER_DIGEST_KEY, null)
        if (pinned == null) {
            prefs.edit().putString(PEER_DIGEST_KEY, digest).apply()
            return true
        }
        return pinned == digest
    }

    private fun signingDigest(context: Context): String? = try {
        val pm = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(EXYOUTUBE_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(EXYOUTUBE_PACKAGE, PackageManager.GET_SIGNATURES).signatures
        }
        val first = signatures?.firstOrNull() ?: return null
        MessageDigest.getInstance("SHA-256").digest(first.toByteArray())
            .joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        null
    }

    /**
     * المسار الأساسي الموثوق: يستعلم من ContentProvider الخاص بـ ExYouTube
     * (content://com.exyoutube.app.result/?data=<base64>). الاستعلام ينتظر اكتمال
     * الاستخراج، لذا يُستدعى دائمًا بمهلة في [fetch] حتى لا يحجز ما بعده.
     */
    private fun queryProvider(context: Context, data: String): String {
        return try {
            // appendQueryParameter encodes the base64 payload: a raw '+'
            // would otherwise decode as a space and corrupt the request.
            val uri = Uri.Builder()
                .scheme("content")
                .authority(EXYOUTUBE_AUTHORITY)
                .appendQueryParameter("data", data)
                .build()
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(cursor.getColumnIndexOrThrow("result")).orEmpty()
                } else {
                    ""
                }
            } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * مسار احتياطي للنسخ القديمة من ExYouTube التي لا توفر ContentProvider.
     * يبقى نفس السلوك السابق (ordered broadcast) بنتيجة متزامنة، مع مهلة
     * حتى لا ينتظر المستدعي للأبد إن لم يرد أحد.
     */
    private fun broadcastFallback(context: Context, data: String, callback: (String) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                callback(resultData.orEmpty())
            }
        }

        val uri = Uri.Builder()
            .scheme("ytdlp")
            .authority("open")
            .appendQueryParameter("data", data)
            .build()
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .setPackage(EXYOUTUBE_PACKAGE)
            .setComponent(ComponentName(EXYOUTUBE_PACKAGE, EXYOUTUBE_RECEIVER))

        mainHandler.postDelayed(
            { callback("Error: ExYouTube did not respond") },
            QUERY_TIMEOUT_SECONDS * 1000,
        )
        runCatching {
            context.sendOrderedBroadcast(
                intent,
                null,
                receiver,
                Handler(Looper.getMainLooper()),
                Activity.RESULT_OK,
                "",
                null,
            )
        }.onFailure { error ->
            callback("Error: " + (error.javaClass.simpleName))
        }
    }

    private companion object {
        const val EXYOUTUBE_PACKAGE = "com.exyoutube.app"
        const val EXYOUTUBE_RECEIVER = "com.exyoutube.app.DeeplinkReceiver"
        const val EXYOUTUBE_AUTHORITY = "com.exyoutube.app.result"
        const val QUERY_TIMEOUT_SECONDS = 180L
        const val PEER_PREFS = "vplyr_ytdlp_peer"
        const val PEER_DIGEST_KEY = "signing_digest"

        // Cached pool of daemon threads: a query thread stuck in IPC past its
        // timeout must not block the next request, and must not keep the
        // process alive. Shared for the app's lifetime; clients are cheap.
        val executor: ExecutorService by lazy {
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "vplyr-ytdlp").apply { isDaemon = true }
            }
        }
        val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    }
}

object YtDlpParser {
    fun videoRequest(src: String, index: Int? = null): String {
        val array = JSONArray().put(JSONObject().put("src", src))
        if (index != null) {
            array.put(JSONObject().put("nv", index.toString()))
        }
        return array.toString()
    }

    fun playlistTitlesRequest(src: String): String =
        JSONArray().put(JSONObject().put("srcpl", src)).toString()

    fun parsePlaylistItems(src: String, text: String): List<PlaylistItem> {
        requireNoExYoutubeError(text)
        require(text.isNotBlank()) {
            "ExYouTube returned an empty playlist response"
        }
        return text.lineSequence()
            .mapNotNull { line ->
                val match = PLAYLIST_LINE.find(line.trim()) ?: return@mapNotNull null
                val index = parseAsciiOrArabicNumber(match.groupValues[1]) ?: return@mapNotNull null
                val rawTitle = match.groupValues[2].trim().ifBlank { "Video $index" }
                PlaylistItem(title = cleanTitle(rawTitle), src = src, youtubeIndex = index)
            }
            .toList()
    }

    /**
     * ينظف عنوان الفيديو للعرض: يزيل اللاحقة "| ... chapter/part/lesson/lecture/... N"
     * في نهاية العنوان (مثل "| Deep learning Chapter 1") لأنها تفصيل فصل غير مفيد
     * عند تشغيل قائمة.
     */
    fun cleanTitle(title: String): String =
        CHAPTER_SUFFIX_REGEX.replace(title.trim(), "").trim()

    fun parseMediaResult(text: String): YoutubeMediaResult {
        requireNoExYoutubeError(text)
        require(text.isNotBlank()) {
            "ExYouTube returned an empty video response"
        }

        val lines = text.lines()
        val title = lines.firstOrNull { it.startsWith("Title:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.ifBlank { null }
            ?.let { cleanTitle(it) }
            ?: "YouTube video"

        val allFormats = mutableListOf<Pair<String, String>>()
        val videoFormats = mutableListOf<Pair<String, String>>()
        val audioFormats = mutableListOf<Pair<String, String>>()
        var section = ""

        lines.forEach { rawLine ->
            val line = rawLine.trim()
            when {
                isVideoSectionHeader(line) -> section = "video"
                isAudioSectionHeader(line) -> section = "audio"
                else -> parseFormatLine(line)?.let { format ->
                    allFormats += format
                    when {
                        section == "video" -> videoFormats += format
                        section == "audio" -> audioFormats += format
                    }
                }
            }
        }

        val detectedVideos = videoFormats
            .filterNot { (description, _) -> isAudioFormat(description) }
            .ifEmpty {
                allFormats.filterNot { (description, _) -> isAudioFormat(description) }
            }
        val detectedAudios = audioFormats.ifEmpty {
            allFormats.filter { (description, _) -> isAudioFormat(description) }
        }
        val selectedAudio = detectedAudios
            .maxByOrNull { (description, _) -> audioBitrate(description) }
            ?.second

        require(detectedVideos.isNotEmpty()) {
            "No video streams parsed from ExYouTube response"
        }

        val options = detectedVideos.map { (description, videoUrl) ->
            YoutubeMediaOption(
                label = qualityLabel(description),
                videoUrl = videoUrl,
                audioUrl = selectedAudio,
                height = HEIGHT_REGEX.find(description)?.groupValues?.get(1)?.toIntOrNull(),
            )
        }

        return YoutubeMediaResult(title = title, options = options.distinctBy { it.label })
    }

    private fun parseFormatLine(line: String): Pair<String, String>? {
        val urlMatch = URL_REGEX.find(line) ?: return null
        val url = urlMatch.value.trim()
        // Returned stream URLs are played as-is, so only accept https on
        // YouTube/GoogleVideo hosts — a compromised or impersonated peer
        // must not be able to point the player at an arbitrary URL.
        if (!isTrustedStreamUrl(url)) return null
        val description = line.substring(0, urlMatch.range.first)
            .replace(LEADING_NUMBER_REGEX, "")
            .trim()
            .trimEnd('-', '–', '—')
            .trim()
            .ifBlank { inferredDescription(url) }
        return description to url
    }

    private fun requireNoExYoutubeError(text: String) {
        val trimmed = text.trim()
        val message = when {
            trimmed.startsWith("Error:", ignoreCase = true) -> trimmed.substringAfter(':').trim()
            trimmed.startsWith("خطأ:") -> trimmed.substringAfter(':').trim()
            else -> return
        }
        error(normalizeExYoutubeError(message))
    }

    private fun normalizeExYoutubeError(message: String): String {
        val lower = message.lowercase()
        return when {
            "requires signing in" in lower || "signing in" in lower || "sign in" in lower || "login" in lower ->
                "This YouTube video requires signing in, so ExYouTube could not return playable streams"
            message.isBlank() ->
                "ExYouTube returned an error without details"
            // Peer error text can embed signed URLs; scrub before display.
            else -> Redact.text(message).take(200)
        }
    }

    internal fun isTrustedStreamUrl(url: String): Boolean {
        if (UrlShape.schemeOf(url) != "https") return false
        val host = UrlShape.hostOf(url) ?: return false
        return host == "googlevideo.com" || host.endsWith(".googlevideo.com") ||
            host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host.endsWith(".ytimg.com") || host == "ytimg.com"
    }

    private fun isVideoSectionHeader(line: String): Boolean {
        val lower = line.lowercase()
        return lower == "video only" || lower == "video" || lower.contains("video only")
    }

    private fun isAudioSectionHeader(line: String): Boolean {
        val lower = line.lowercase()
        return lower == "voice only" ||
            lower == "audio only" ||
            lower == "audio" ||
            lower == "voice" ||
            lower.contains("voice only") ||
            lower.contains("audio only")
    }

    private fun isAudioFormat(description: String): Boolean {
        val lower = description.lowercase()
        return lower == "audio" ||
            lower.contains("audio") ||
            lower.contains("voice") ||
            lower.contains("kbps") ||
            lower.contains("opus") ||
            lower.contains("m4a") ||
            lower.contains("aac") ||
            lower.contains("mp3")
    }

    private fun audioBitrate(description: String): Int =
        BITRATE_REGEX.find(description)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun qualityLabel(description: String): String {
        val height = HEIGHT_REGEX.find(description)?.groupValues?.get(1)
        val container = when {
            description.contains("WEBM", ignoreCase = true) -> "WEBM"
            description.contains("MP4", ignoreCase = true) -> "MP4"
            else -> ""
        }
        return listOfNotNull(height?.let { "${it}p" }, container.ifBlank { null }).joinToString(" ")
            .ifBlank { description.substringBefore('·').trim() }
    }

    private fun inferredDescription(url: String): String {
        val lower = Uri.decode(url).lowercase()
        return when {
            lower.contains("mime=audio") || lower.contains("type=audio") -> "audio"
            else -> "video"
        }
    }

    private fun parseAsciiOrArabicNumber(value: String): Int? {
        val normalized = value.map { char ->
            when (char) {
                in '0'..'9' -> char
                in '٠'..'٩' -> '0' + (char - '٠')
                in '۰'..'۹' -> '0' + (char - '۰')
                else -> char
            }
        }.joinToString("")
        return normalized.toIntOrNull()
    }

    private val PLAYLIST_LINE = Regex("""^([\d٠-٩۰-۹]+)\.\s*(.+)$""")
    private val URL_REGEX = Regex("""https?://\S+""")
    private val LEADING_NUMBER_REGEX = Regex("""^[\d٠-٩۰-۹]+[.)]\s*""")
    private val HEIGHT_REGEX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
    private val BITRATE_REGEX = Regex("""(\d+)\s*kbps""", RegexOption.IGNORE_CASE)
    private val CHAPTER_SUFFIX_REGEX = Regex(
        """\s+\|\s*[^|]*\b(?:chapter|part|lesson|lecture|episode|section)\b.*$""",
        RegexOption.IGNORE_CASE,
    )
}
