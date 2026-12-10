package com.vplyr.extractor

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Port of krmzy.py to Kotlin (site: krmzy.org).
 *
 * Flow mirrors the Python reference 1:1:
 *  - describe  : series page → <h1> name + all `/episode/…/` links (one season).
 *  - loadSeason: same episode links sorted by their trailing number.
 *  - listServers: episode page → `qesen.net/krmzi?post=<base64 JSON>` →
 *                 (label, embed) per server, exactly like `embed_url()`.
 *  - resolveStream: the picked server only (or all, when serverId is null),
 *                 extracting its master.m3u8 like `resolve_server()`:
 *                   Arab HD / Turk → JW packer `file:"…m3u8"`
 *                   Red HD         → packer `"hls2"…`
 *                   OK             → hlsManifestUrl / mp4 full
 *                   MailRu         → videowl_view url + base64 id
 *                   DailyMotion    → player metadata (auto master)
 *                   Box/Pro/Now    → generic packer/scan
 *  - Direct links only when they are real media URLs: an embed *page* must
 *    never reach ExoPlayer (it would die with a bare ENOENT).
 *
 * The per-episode payload is cached, so the Server's bar and the actual
 * resolve share a single GET (and a single Cloudflare solve).
 */
class KrmzyExtractor : Extractor {
    override val id: String = "krmzy"

    private val trace = StringBuilder()

    private fun t(s: String) {
        trace.append(s).append('\n')
        try {
            android.util.Log.d("Krmzy", s.take(1000))
        } catch (e: Exception) {
            // JVM unit tests: android.util.Log is a stub there.
        }
    }

    override fun lastTrace(): String = trace.toString()

    private fun logFetch(tag: String, fetch: Fetcher) {
        val i = fetch.lastFetch
        t(
            tag + ": http=" + (i?.code?.toString() ?: "?") +
                " browser=" + (i?.viaBrowser?.toString() ?: "?") +
                " len=" + (i?.length?.toString() ?: "?") +
                " challengeSeen=" + fetch.lastNeededSolve +
                " final=..." + (i?.finalUrl ?: "?").takeLast(60),
        )
    }

    private fun shortErr(e: Exception): String {
        val m = (e.message ?: e.javaClass.simpleName).replace(Regex("\\s+"), " ").trim()
        return (e.javaClass.simpleName + ": " + m).take(140)
    }

    // ------------------------------------------------------------------
    // Geometry
    // ------------------------------------------------------------------

    override suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor {
        val html = fetch.get(pageUrl, navHeaders(HOME))
        logFetch("GET series", fetch)
        val name = parseSeriesName(html).ifBlank { "Krmzy" }
        t("series: " + name + " ..." + pageUrl.takeLast(60))
        return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        val html = try {
            fetch.get(season.pageUrl, navHeaders(HOME))
        } catch (e: ChallengeNeeded) {
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            null
        }
        val urls = html?.let { parseEpisodeUrls(it) }.orEmpty()
        if (urls.isEmpty()) {
            // The link was already a single episode → one episode.
            val num = episodeNumber(season.pageUrl).takeIf { it > 0 } ?: 1
            t("episodes: 0 links → single episode e" + num)
            return listOf(EpisodeRef(season.num, num, season.pageUrl))
        }
        val eps = urls.mapIndexed { i, u ->
            val num = episodeNumber(u).takeIf { it > 0 } ?: (i + 1)
            EpisodeRef(season.num, num, u)
        }
        t("episodes: " + eps.size + " (" + eps.first().epNum + ".." + eps.last().epNum + ")")
        return eps
    }

    // ------------------------------------------------------------------
    // Servers (Server's bar)
    // ------------------------------------------------------------------

    private var cacheUrl: String? = null
    private var cacheEntries: List<Entry> = emptyList()

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        trace.setLength(0)
        t("listServers: ..." + ep.pageUrl.takeLast(70))
        val entries = loadEntries(ep, fetch)
        return entries.mapIndexed { i, e -> ServerOption("srv:$i", e.label) }
    }

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        trace.setLength(0)
        t("resolve: ..." + ep.pageUrl.takeLast(70))
        t("ua=" + UA.take(60) + "...")
        t("browserMode=" + fetch.browserModeActive())
        val entries = loadEntries(ep, fetch)
        if (entries.isEmpty()) {
            throw IllegalStateException("لا توجد سيرفرات في صفحة الحلقة (payload qesen مفقود).")
        }
        val chosen = if (serverId != null) {
            val index = serverId.removePrefix("srv:").toIntOrNull()
            val e = entries.getOrNull(index ?: -1)
                ?: throw IllegalStateException("السيرفر المختار غير موجود في هذه الحلقة.")
            listOf(e)
        } else {
            entries
        }
        val failures = mutableListOf<String>()
        for (e in chosen) {
            t("try " + e.label + ": ..." + e.embed.takeLast(60))
            val master = try {
                resolveEntry(e, fetch)
            } catch (ce: ChallengeNeeded) {
                t(e.label + ": Cloudflare challenge -> manual page")
                throw ce
            } catch (ce: ChallengeRecurred) {
                throw ce
            } catch (ex: Exception) {
                t(e.label + " ERR: " + shortErr(ex))
                null
            }
            if (master != null && master.startsWith("http")) {
                t(e.label + ": OK -> ..." + master.takeLast(80))
                return StreamRef(master, UA, e.referer)
            }
            failures.add(e.label)
            t(e.label + ": FAIL (no playable master)")
        }
        if (serverId != null) {
            throw IllegalStateException(
                "تعذّر تشغيل السيرفر المختار «${chosen.first().label}» — جرّب سيرفرًا آخر من قائمة Server's.",
            )
        }
        t("all servers failed: " + failures.joinToString(", "))
        return null
    }

    /** Episode page → qesen payload → server entries, cached per episode URL. */
    private suspend fun loadEntries(ep: EpisodeRef, fetch: Fetcher): List<Entry> {
        if (cacheUrl == ep.pageUrl && cacheEntries.isNotEmpty()) {
            t("qesen: cached (" + cacheEntries.size + " servers)")
            return cacheEntries
        }
        val html = fetch.get(ep.pageUrl, navHeaders(HOME))
        logFetch("GET episode", fetch)
        val payload = decodeQesen(html)
        val servers = payload?.optJSONArray("servers") ?: JSONArray()
        val codeDaily = payload?.optString("codeDaily", "").orEmpty()
        val out = mutableListOf<Entry>()
        for (i in 0 until servers.length()) {
            val s = servers.optJSONObject(i) ?: continue
            val name = s.optString("name", "").ifBlank { s.optString("nName", "") }
            var sid = s.optString("id", "").ifBlank { s.optString("ID", "") }
            if (name.contains("daily", ignoreCase = true) && sid.isBlank()) sid = codeDaily
            out += embedInfo(name, sid, codeDaily)
        }
        val deduped = dedupeLabels(out)
        if (cacheUrl != ep.pageUrl) {
            cacheUrl = ep.pageUrl
            cacheEntries = deduped
        }
        t("qesen: " + servers.length() + " server(s) -> " + deduped.size + " options")
        return deduped
    }

    private fun decodeQesen(html: String): JSONObject? {
        val b64raw = Regex("""qesen\.net/krmzi\?post=([A-Za-z0-9+/=]+)""")
            .find(html)?.groupValues?.get(1) ?: return null
        val b64 = b64raw + "=".repeat((4 - b64raw.length % 4) % 4)
        return try {
            JSONObject(String(Base64.getDecoder().decode(b64), Charsets.UTF_8))
        } catch (e: Exception) {
            t("qesen decode failed: " + shortErr(e))
            null
        }
    }

    // ------------------------------------------------------------------
    // embed_url() port
    // ------------------------------------------------------------------

    private enum class Kind { JW, RED, OK, MAILRU, DAILY, YOUTUBE, GENERIC, DIRECT }

    private data class Entry(
        val label: String,
        val embed: String,
        val referer: String,
        val kind: Kind,
    )

    private fun embedInfo(serverName: String, serverId: String, codeDaily: String): Entry {
        val n = serverName.trim()
        val nl = n.lowercase()
        val sid = serverId.trim()
        // Order matters: "arabveturk" contains "arab", so turk-ish names are
        // checked before the plain "arab" branch (krmzy.py's order would label
        // ArabVeTurk as Arab HD).
        return when {
            nl.contains("estream") || nl.contains("turk") || nl.contains("arabveturk") ->
                Entry("Turk", "https://arabveturk.com/embed-$sid.html", "https://arabveturk.com/", Kind.JW)

            nl.contains("arab") ->
                Entry("Arab HD", "https://arabhd.onl/embed-$sid.html", "https://arabhd.onl/", Kind.JW)

            nl.contains("express") || nl.contains("mail") || sid.startsWith("https://cloud.mail.ru") ->
                Entry("MailRu", sid, "https://cloud.mail.ru/", Kind.MAILRU)

            nl == "ok" || sid.contains("ok.ru") -> {
                val vid = if (Regex("""^\d+$""").matches(sid)) {
                    sid
                } else {
                    Regex("""(\d{6,})""").find(sid)?.groupValues?.get(1) ?: sid
                }
                Entry("OK", "https://ok.ru/videoembed/$vid", "https://ok.ru/", Kind.OK)
            }

            nl.contains("red") ->
                Entry("Red HD", "https://iplayerhls.com/e/$sid", "https://iplayerhls.com/", Kind.RED)

            nl.contains("pro") ->
                Entry("Pro HD", "https://embedo.co/e/$sid", "https://embedo.co/", Kind.GENERIC)

            nl.contains("box") ->
                Entry("Box", "https://youdboox.com/embed-$sid.html", "https://youdboox.com/", Kind.GENERIC)

            nl.contains("now") ->
                Entry("Now", "https://extreamnow.org/embed-$sid.html", "https://extreamnow.org/", Kind.GENERIC)

            nl.contains("daily") -> {
                val vid = sid.ifBlank { codeDaily }
                Entry(
                    "DailyMotion",
                    "https://www.dailymotion.com/video/$vid?syndication=273805",
                    "https://www.dailymotion.com/",
                    Kind.DAILY,
                )
            }

            nl.contains("youtube") ->
                Entry("YouTube", "https://www.youtube.com/watch?v=$sid", "https://www.youtube.com/", Kind.YOUTUBE)

            sid.startsWith("http") -> Entry(n.ifBlank { "Direct" }, sid, HOME, Kind.DIRECT)

            else -> Entry(n.ifBlank { "Unknown" }, sid, HOME, Kind.DIRECT)
        }
    }

    /** Keeps the site order but makes repeated labels unique and stable. */
    private fun dedupeLabels(entries: List<Entry>): List<Entry> {
        val counts = HashMap<String, Int>()
        return entries.map { e ->
            val n = (counts[e.label] ?: 0) + 1
            counts[e.label] = n
            if (n == 1) e else e.copy(label = e.label + " " + n)
        }
    }

    // ------------------------------------------------------------------
    // resolve_server() port
    // ------------------------------------------------------------------

    private suspend fun resolveEntry(e: Entry, fetch: Fetcher): String? = when (e.kind) {
        Kind.JW -> jwMaster(e.embed, e.referer, fetch)
        Kind.RED -> redMaster(e.embed, fetch)
        Kind.OK -> okMaster(e.embed, fetch)
        Kind.MAILRU -> mailruMaster(e.embed, fetch)
        Kind.DAILY -> dailymotionMaster(e.embed, fetch)
        Kind.YOUTUBE -> null
        Kind.GENERIC -> genericMaster(e.embed, e.referer, fetch)
        Kind.DIRECT -> if (isMediaUrl(e.embed)) e.embed else null
    }

    private suspend fun jwMaster(embed: String, referer: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders(referer), minExpectedLength = null)
        logFetch("GET jw", fetch)
        val hay = unpackAll(txt)
        Regex("""file\s*:\s*"([^"]+?\.m3u8[^"]*)"""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return cleanUrl(it.groupValues[1]) }
        Regex("""https?://[^"']+?\.m3u8[^"']*""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return cleanUrl(it.value) }
        return null
    }

    private suspend fun redMaster(embed: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders("https://iplayerhls.com/"), minExpectedLength = null)
        logFetch("GET red", fetch)
        val hay = unpackAll(txt)
        for (key in listOf("hls2", "hls3", "hls4", "hls")) {
            Regex("\"" + key + "\"\\s*:\\s*\"([^\"]+?\\.m3u8[^\"]*)\"", RegexOption.IGNORE_CASE)
                .find(hay)?.let { return cleanUrl(it.groupValues[1]) }
        }
        Regex("""https?://[^\s"']+?\.m3u8[^\s"']*""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return cleanUrl(it.value) }
        return null
    }

    private suspend fun okMaster(embed: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders(HOME), minExpectedLength = null)
        logFetch("GET ok", fetch)
        val unesc = htmlUnescape(txt)
        Regex("""hlsManifestUrl"?\s*:\s*"([^"]+?\.m3u8[^"]*)"""").find(unesc)?.let {
            var m = cleanUrl(it.groupValues[1])
            if (m.startsWith("//")) m = "https:$m"
            return m
        }
        Regex("""(https?:\\/\\/[^"']+?\.m3u8[^"']*)""").find(txt)?.let { return cleanUrl(it.groupValues[1]) }
        // mp4 fallback: a "full"/"hd" rendition URL.
        var mp4: String? = null
        Regex(""""name"\s*:\s*"(full|hd)"[^}]*?"url"\s*:\s*"([^"]+)"""").findAll(unesc).forEach {
            mp4 = cleanUrl(it.groupValues[2])
        }
        val direct = mp4
        if (direct != null && isMediaUrl(direct)) return direct
        return null
    }

    private suspend fun mailruMaster(embed: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders("https://cloud.mail.ru/"), minExpectedLength = null)
        logFetch("GET mailru", fetch)
        val m = Regex("""videowl_view[\s\S]*?url[\s\S]*?"(https://[^"]+)"""").find(txt) ?: return null
        val base = m.groupValues[1]
        val vidId = embed.substringAfter("public/", "").trim('/')
        if (vidId.isBlank()) return null
        val vidEnc = Base64.getEncoder().encodeToString(vidId.toByteArray())
        return cleanUrl("$base/0p/$vidEnc.m3u8?double_encode=1")
    }

    private suspend fun dailymotionMaster(embed: String, fetch: Fetcher): String? {
        val vid = Regex("""/video/([^_?/]+)""").find(embed)?.groupValues?.get(1) ?: return null
        val metaUrl = "https://www.dailymotion.com/player/metadata/video/$vid?app=com.dailymotion.neon"
        val json = try {
            JSONObject(fetch.get(metaUrl, jsonHeaders(), minExpectedLength = null))
        } catch (e: Exception) {
            t("dm metadata: " + shortErr(e))
            return null
        }
        val auto = json.optJSONObject("qualities")?.optJSONArray("auto")
        return auto?.optJSONObject(0)?.optString("url", "")?.takeIf { it.isNotBlank() }
    }

    private suspend fun genericMaster(embed: String, referer: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders(referer), minExpectedLength = null)
        logFetch("GET embed", fetch)
        val hay = unpackAll(txt)
        Regex("""file\s*:\s*"([^"]+?\.(?:m3u8|mp4)[^"]*)"""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return cleanUrl(it.groupValues[1]) }
        Regex("""https?://[^\s"']+?\.(?:m3u8|mp4)[^\s"']*""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return cleanUrl(it.value) }
        return null
    }

    // ------------------------------------------------------------------
    // Parsing / helpers
    // ------------------------------------------------------------------

    private fun parseSeriesName(html: String): String {
        val m = Regex("""<h1[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE).find(html) ?: return ""
        return htmlUnescape(m.groupValues[1].replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim())
    }

    private fun parseEpisodeUrls(html: String): List<String> {
        val abs = Regex("""https?://krmzy\.org/episode/[^"'\\]+?/""").findAll(html)
            .map { it.value.replace("\\/", "/") }
            .toList()
        val rel = Regex("""["'](/episode/[^"'\\]+?/)["']""").findAll(html)
            .map { "https://krmzy.org" + it.groupValues[1] }
            .toList()
        // The mobile template wraps every episode behind an outbound proxy:
        // https://sayyarh.com/latest1501?url=<base64 of the krmzy episode URL>.
        // Decode it so series work on ANY template (also the desktop one).
        val proxied = Regex("""sayyarh\.com/\S*?[?&]url=([A-Za-z0-9%+/=]+)""").findAll(html)
            .mapNotNull { decodeProxiedUrl(it.groupValues[1]) }
        return (abs + rel + proxied).distinct().sortedBy { episodeNumber(it) }
        return (abs + rel).distinct().sortedBy { episodeNumber(it) }
    }

    private fun episodeNumber(url: String): Int =
        Regex("""-(\d+)/?$""").find(url.trim().trimEnd('/'))?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** `sayyarh.com/latest1501?url=<b64>` → the real krmzy episode URL. */
    private fun decodeProxiedUrl(raw: String): String? = try {
        val b64 = java.net.URLDecoder.decode(raw, "UTF-8")
            .replace('-', '+').replace('_', '/')
        val s = String(Base64.getDecoder().decode(b64 + "=".repeat((4 - b64.length % 4) % 4)), Charsets.UTF_8)
        if (s.startsWith("http")) s else null
    } catch (e: Exception) {
        null
    }

    private fun isMediaUrl(url: String): Boolean {
        val s = url.lowercase()
        return s.contains(".m3u8") || s.contains(".mp4")
    }

    private fun cleanUrl(u: String): String = u
        .replace("\\/", "/")
        .replace("\\u0026", "&")
        .replace("&#x2F;", "/")
        .replace("&amp;", "&")
        .trim()

    private fun htmlUnescape(s: String): String = s
        .replace("&quot;", "\"")
        .replace("&#34;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#x2F;", "/")
        .replace("&#47;", "/")
        .replace("&amp;", "&")

    /** Applies every Dean-Edwards block found in the page and appends the
     *  unpacked text to the haystack (krmzy.py's `unpack_packer`). */
    private fun unpackAll(html: String): String {
        var hay = html
        PACK_RX.findAll(html).forEach { m ->
            try {
                hay += "\n" + unpackPacker(
                    m.groupValues[1],
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                    m.groupValues[4].split('|'),
                )
            } catch (e: Exception) {
                // Malformed block: keep the raw text, it may already contain a URL.
            }
        }
        return hay
    }

    private fun unpackPacker(p: String, a: Int, c: Int, k: List<String>): String {
        var out = p
        var i = c
        while (i-- > 0) {
            val key = k.getOrNull(i).orEmpty()
            if (key.isNotEmpty()) {
                out = out.replace(Regex("\\b" + Regex.escape(base(i, a)) + "\\b")) { key }
            }
        }
        return out
    }

    /** Base conversion with the packer alphabet (0-9, a-z, A-Z), base up to 62. */
    private fun base(n: Int, b: Int): String {
        if (n == 0) return "0"
        if (b < 2 || b > 62) return n.toString(36)
        var x = n
        val sb = StringBuilder()
        while (x > 0) {
            sb.insert(0, PACK_ALPHABET[x % b])
            x /= b
        }
        return sb.toString()
    }

    private fun navHeaders(referer: String): Map<String, String> = mapOf(
        // krmzy.py parity: a DESKTOP User-Agent is required. The site's mobile
        // template hides episode links behind a base64 sayyarh.com proxy, while
        // the desktop one lists plain krmzy.org/episode/…/ links.
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Cache-Control" to "max-age=0",
        "Upgrade-Insecure-Requests" to "1",
        "Referer" to referer,
        // NO "Accept-Language" on purpose: the artrk.online stream edges bind
        // the m3u8 token they mint to the Accept-Language value of THIS embed
        // request; the player then plays the master without the header and gets
        // 403 (verified: same language -> 200, different/absent -> 403). Sending
        // no Accept-Language anywhere keeps mint and playback in the same shape
        // — exactly what krmzy.py does.
    )

    private fun jsonHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Referer" to "https://www.dailymotion.com/",
    )

    private companion object {
        const val HOME = "https://krmzy.org/"
        // Desktop UA on purpose (see navHeaders): krmzy.org's mobile template
        // proxies episode links, the desktop one lists them plainly — and that
        // is exactly what krmzy.py does.
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        const val PACK_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val PACK_RX = Regex(
            """eval\(function\(p,a,c,k,e,d\)[\s\S]*?\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split""",
        )
    }
}
