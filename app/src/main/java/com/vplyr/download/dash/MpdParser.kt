package com.vplyr.download.dash

import java.net.URI

enum class DashTrackKind { VIDEO, AUDIO, SUBTITLE, OTHER }

data class DashTrack(
    val kind: DashTrackKind,
    val id: String,
    val lang: String = "",
    val codecs: String = "",
    val mimeType: String = "",
    val bandwidth: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val frameRate: String = "",
    val channels: String = "",
    val initUrl: String? = null,
    val segmentUrls: List<String> = emptyList(),
) {
    val label: String get() = when (kind) {
        DashTrackKind.VIDEO -> buildString {
            if (width > 0) append("${width}×$height") else append(id)
            if (bandwidth > 0) append(" · ${bandwidth / 1000} kbps")
            if (codecs.isNotBlank()) append(" · $codecs")
        }
        DashTrackKind.AUDIO -> buildString {
            append(lang.ifBlank { id })
            if (channels.isNotBlank()) append(" · $channels ch")
            if (bandwidth > 0) append(" · ${bandwidth / 1000} kbps")
            if (codecs.isNotBlank()) append(" · $codecs")
        }
        else -> buildString {
            append(lang.ifBlank { id })
            if (codecs.isNotBlank()) append(" · $codecs")
            if (mimeType.isNotBlank()) append(" · $mimeType")
        }
    }
    val estimatedBytes: Long get() =
        if (bandwidth > 0 && segmentUrls.isNotEmpty()) bandwidth / 8 * segmentUrls.size * 4 else 0
}

data class DashManifest(
    val isLive: Boolean,
    val durationMs: Long,
    val video: List<DashTrack>,
    val audio: List<DashTrack>,
    val subtitles: List<DashTrack>,
    val defaultKidHex: String? = null,
    val laurl: String? = null,
    val hasWidevineOnly: Boolean = false,
)

/**
 * Lightweight regex MPD parser for the download feature. Handles
 * SegmentTemplate (+SegmentTimeline), SegmentList, BaseURL stacking at
 * MPD/AdaptationSet level, ContentProtection default_KID and Laurl.
 * No external dependencies, unit-testable on the JVM.
 */
object MpdParser {

    private fun attr(tag: String, name: String): String? =
        Regex("""$name\s*=\s*"([^"]*)"""").find(tag)?.groupValues?.get(1)
            ?: Regex("""$name\s*=\s*'([^']*)'""").find(tag)?.groupValues?.get(1)

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&apos;", "'")

    private fun resolve(base: String, ref: String): String = try {
        URI(base).resolve(unescape(ref.trim())).toString()
    } catch (e: Exception) { unescape(ref.trim()) }

    fun parseDurationMs(v: String?): Long {
        if (v.isNullOrBlank()) return 0
        val m = Regex("""P(?:(\d+)D)?T(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?""").find(v) ?: return 0
        val d = m.groupValues[1].toLongOrNull() ?: 0
        val h = m.groupValues[2].toLongOrNull() ?: 0
        val min = m.groupValues[3].toLongOrNull() ?: 0
        val s = m.groupValues[4].toDoubleOrNull() ?: 0.0
        return (((d * 24 + h) * 60 + min) * 60_000) + (s * 1000).toLong()
    }

    private data class Template(
        val initialization: String?, val media: String?,
        val startNumber: Long, val timescale: Long, val duration: Long,
        val timeline: List<Pair<Long, Long>>, // (time, duration) in timescale units
    )

    private fun parseTemplate(block: String): Template? {
        val tag = Regex("""<SegmentTemplate\b[^>]*>""").find(block)?.value ?: return null
        val timeline = mutableListOf<Pair<Long, Long>>()
        val tlBlock = Regex("""<SegmentTimeline>(.*?)</SegmentTimeline>""", RegexOption.DOT_MATCHES_ALL)
            .find(block)?.groupValues?.get(1)
        if (tlBlock != null) {
            var cur = 0L
            for (s in Regex("""<S\b[^>]*/>""").findAll(tlBlock)) {
                val t = attr(s.value, "t")?.toLongOrNull()
                val d = attr(s.value, "d")?.toLongOrNull() ?: continue
                val r = attr(s.value, "r")?.toLongOrNull() ?: 0
                if (t != null) cur = t
                val count = if (r < 0) 1 else r + 1 // r=-1 live: bounded by caller for VOD
                repeat(count.toInt().coerceAtMost(100000)) {
                    timeline.add(cur to d); cur += d
                }
            }
        }
        return Template(
            initialization = attr(tag, "initialization"),
            media = attr(tag, "media"),
            startNumber = attr(tag, "startNumber")?.toLongOrNull() ?: 1,
            timescale = attr(tag, "timescale")?.toLongOrNull() ?: 1,
            duration = attr(tag, "duration")?.toLongOrNull() ?: 0,
            timeline = timeline,
        )
    }

    private fun fillTemplate(tpl: String, repId: String, bandwidth: Long, number: Long, time: Long): String {
        var out = tpl.replace("\$RepresentationID\$", repId)
            .replace("\$Bandwidth\$", bandwidth.toString())
            .replace("\$Time\$", time.toString())
        out = Regex("""\${'$'}Number%(0\d+)d\${'$'}""").replace(out) {
            number.toString().padStart(it.groupValues[1].toInt(), '0')
        }
        return out.replace("\$Number\$", number.toString()).replace("\$\$", "\$")
    }

    fun parse(xml: String, manifestUrl: String): DashManifest {
        val mpdTag = Regex("""<MPD\b[^>]*>""").find(xml)?.value ?: ""
        val isLive = attr(mpdTag, "type") == "dynamic"
        val durationMs = parseDurationMs(attr(mpdTag, "mediaPresentationDuration"))
        // MPD-level BaseURL: first BaseURL before first Period/AdaptationSet
        val head = xml.substringBefore("<Period").substringBefore("<AdaptationSet")
        val mpdBase = Regex("""<BaseURL>([^<]*)</BaseURL>""").find(head)?.groupValues?.get(1)
        val baseUrl = if (mpdBase != null) resolve(manifestUrl, mpdBase) else manifestUrl

        val kid = Regex("""default_KID\s*=\s*"([^"]*)"""").find(xml)?.groupValues?.get(1)
            ?.replace("-", "")?.lowercase()
        val laurl = Regex("""<[^>]*Laurl[^>]*>([^<]*)<""").find(xml)?.groupValues?.get(1)?.trim()
            ?.let { resolve(baseUrl, it) }
        val schemes = Regex("""schemeIdUri\s*=\s*"([^"]*)"""").findAll(xml).map { it.groupValues[1].lowercase() }.toList()
        val hasClearKey = schemes.any { it.contains("clearkey") || it.contains("mp4protection") }
        val hasWidevine = schemes.any { it.contains("edef8ba9") || it.contains("widevine") }
        val hasPlayReady = schemes.any { it.contains("9a04f079") || it.contains("playready") }

        val video = mutableListOf<DashTrack>()
        val audio = mutableListOf<DashTrack>()
        val subs = mutableListOf<DashTrack>()

        val asBlocks = Regex("""<AdaptationSet\b[^>]*(?:/>|>.*?</AdaptationSet>)""", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.value }.toList()
        for (block in asBlocks) {
            val asTag = Regex("""<AdaptationSet\b[^>]*>""").find(block)?.value ?: continue
            val asMime = attr(asTag, "mimeType") ?: ""
            val asContent = attr(asTag, "contentType") ?: ""
            val lang = attr(asTag, "lang") ?: ""
            val asBase = Regex("""<BaseURL>([^<]*)</BaseURL>""").find(block.substringBefore("<Representation"))
                ?.groupValues?.get(1)
            val trackBase = if (asBase != null) resolve(baseUrl, asBase) else baseUrl
            val asTemplate = parseTemplate(block.substringBefore("<Representation"))
            // SegmentList at AdaptationSet level
            val segListInit = Regex("""<Initialization\b[^>]*sourceURL\s*=\s*"([^"]*)"""").find(block)?.groupValues?.get(1)
            val segListUrls = Regex("""<SegmentURL\b[^>]*media\s*=\s*"([^"]*)"""").findAll(block)
                .map { it.groupValues[1] }.toList()

            val reps = Regex("""<Representation\b[^>]*(?:/>|>.*?</Representation>)""", RegexOption.DOT_MATCHES_ALL)
                .findAll(block).map { it.value }.toList()
            for (rep in reps) {
                val rTag = Regex("""<Representation\b[^>]*>""").find(rep)?.value ?: continue
                val id = attr(rTag, "id") ?: "0"
                val mime = attr(rTag, "mimeType") ?: asMime
                val codecs = attr(rTag, "codecs") ?: attr(asTag, "codecs") ?: ""
                val bandwidth = attr(rTag, "bandwidth")?.toLongOrNull() ?: 0
                val width = attr(rTag, "width")?.toIntOrNull() ?: attr(asTag, "width")?.toIntOrNull() ?: 0
                val height = attr(rTag, "height")?.toIntOrNull() ?: attr(asTag, "height")?.toIntOrNull() ?: 0
                val channels = Regex("""AudioChannelConfiguration[^>]*value\s*=\s*"([^"]*)"""")
                    .find(rep)?.groupValues?.get(1) ?: ""
                val kind = when {
                    asContent == "video" || mime.startsWith("video") -> DashTrackKind.VIDEO
                    asContent == "audio" || mime.startsWith("audio") -> DashTrackKind.AUDIO
                    asContent == "text" || mime.startsWith("text") || mime.contains("ttml") ||
                        codecs.startsWith("wvtt") || codecs.startsWith("stpp") -> DashTrackKind.SUBTITLE
                    width > 0 -> DashTrackKind.VIDEO
                    else -> DashTrackKind.OTHER
                }
                if (kind == DashTrackKind.OTHER) continue
                val tpl = parseTemplate(rep) ?: asTemplate
                var initUrl: String? = null
                var segments: List<String> = emptyList()
                if (tpl != null && tpl.media != null) {
                    initUrl = tpl.initialization?.let {
                        resolve(trackBase, fillTemplate(it, id, bandwidth, tpl.startNumber, 0))
                    }
                    segments = when {
                        tpl.timeline.isNotEmpty() -> tpl.timeline.mapIndexed { i, (t, _) ->
                            resolve(trackBase, fillTemplate(tpl.media, id, bandwidth, tpl.startNumber + i, t))
                        }
                        tpl.duration > 0 && durationMs > 0 -> {
                            val segDurMs = tpl.duration * 1000 / tpl.timescale.coerceAtLeast(1)
                            val count = if (segDurMs > 0) ((durationMs + segDurMs - 1) / segDurMs).toInt() else 0
                            (0 until count).map { i ->
                                resolve(trackBase, fillTemplate(tpl.media, id, bandwidth,
                                    tpl.startNumber + i, i * tpl.duration))
                            }
                        }
                        else -> emptyList()
                    }
                } else if (segListUrls.isNotEmpty()) {
                    initUrl = segListInit?.let { resolve(trackBase, it) }
                    segments = segListUrls.map { resolve(trackBase, it) }
                }
                val track = DashTrack(kind, id, lang, codecs, mime, bandwidth, width, height,
                    attr(rTag, "frameRate") ?: "", channels, initUrl, segments)
                when (kind) {
                    DashTrackKind.VIDEO -> video.add(track)
                    DashTrackKind.AUDIO -> audio.add(track)
                    DashTrackKind.SUBTITLE -> subs.add(track)
                    else -> {}
                }
            }
        }
        return DashManifest(isLive, durationMs,
            video.sortedByDescending { it.bandwidth }, audio, subs, kid, laurl,
            hasWidevineOnly = (hasWidevine || hasPlayReady) && !hasClearKey && kid == null)
    }
}
