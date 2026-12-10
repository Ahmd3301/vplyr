package com.vplyr.player

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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

        executor.execute {
            val providerText = queryProvider(appContext, data)
            if (providerText.isNotBlank()) {
                mainHandler.post { callback(providerText) }
                return@execute
            }
            broadcastFallback(appContext, data, callback)
        }
    }

    /**
     * المسار الأساسي الموثوق: يستعلم من ContentProvider الخاص بـ ExYouTube
     * (content://com.exyoutube.app.result/?data=<base64>). الاستعلام ينتظر اكتمال
     * الاستخراج دون مهلة بث، فلا يعود "Empty response from ExYouTube" حتى لو
     * استغرق الاستخراج وقتًا طويلًا (استخراج أولي بعد التثبيت أو شبكة بطيئة).
     */
    private fun queryProvider(context: Context, data: String): String {
        return try {
            val uri = Uri.parse("content://$EXYOUTUBE_AUTHORITY/?data=$data")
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
     * يبقى نفس السلوك السابق (ordered broadcast) بنتيجة متزامنة.
     */
    private fun broadcastFallback(context: Context, data: String, callback: (String) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                callback(resultData.orEmpty())
            }
        }

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("ytdlp://open?data=$data"))
            .setPackage(EXYOUTUBE_PACKAGE)
            .setComponent(ComponentName(EXYOUTUBE_PACKAGE, EXYOUTUBE_RECEIVER))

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
            callback("Error: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private companion object {
        const val EXYOUTUBE_PACKAGE = "com.exyoutube.app"
        const val EXYOUTUBE_RECEIVER = "com.exyoutube.app.DeeplinkReceiver"
        const val EXYOUTUBE_AUTHORITY = "com.exyoutube.app.result"
        val executor: ExecutorService by lazy { Executors.newSingleThreadExecutor() }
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
            "No video streams parsed from ExYouTube response: ${preview(text)}"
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
            else -> message
        }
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

    private fun preview(text: String): String =
        text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(6)
            .joinToString(" | ")
            .take(500)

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
