package com.vplyr.extractor

import kotlinx.coroutines.CancellationException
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
 *  - YouTube entries are excluded from the server list: this extractor
 *    cannot resolve them, and listing a server that always fails is worse
 *    than not listing it (audit 22).
 *
 * The per-episode payload is cached (synchronized, TTL — audit 17), so the
 * Server's bar and the actual resolve share a single GET (and a single
 * Cloudflare solve).
 */
class KrmzyExtractor : Extractor {
    override val id: String = "krmzy"

    private val trace = StringBuilder()

    private fun t(s: String) {
        synchronized(trace) { trace.append(s).append('\n') }
        ExtractorKit.debugLog("Krmzy", s)
    }

    override fun lastTrace(): String = synchronized(trace) { trace.toString() }

    private fun clearTrace() = synchronized(trace) { trace.setLength(0) }

    private fun logFetch(tag: String, fetch: Fetcher) {
        val i = fetch.lastFetch
        t(
            tag + ": http=" + (i?.code?.toString() ?: "?") +
                " browser=" + (i?.viaBrowser?.toString() ?: "?") +
                " len=" + (i?.length?.toString() ?: "?") +
                " challengeSeen=" + fetch.lastNeededSolve +
                // Redacted: the query string is where tokens live (audit 28).
                " final=" + ExtractorKit.redactUrl(i?.finalUrl),
        )
    }

    // ------------------------------------------------------------------
    // Geometry
    // ------------------------------------------------------------------

    override suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor {
        val html = fetch.get(pageUrl, navHeaders(homeOf(pageUrl)))
        logFetch("GET series", fetch)
        val name = parseSeriesName(html).ifBlank { "Krmzy" }
        t("series: " + name + " " + ExtractorKit.redactUrl(pageUrl))
        return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        // A network failure is NOT "single episode" (audit 11): it used to
        // be swallowed here and disguised as a one-episode series.
        val html = try {
            fetch.get(season.pageUrl, navHeaders(homeOf(season.pageUrl)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChallengeNeeded) {
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            throw ExtractionFailure.network(ExtractorKit.shortErr(e))
        }
        val urls = parseEpisodeUrls(html, season.pageUrl)
        if (urls.isEmpty()) {
            // Single episode only with positive evidence: the URL itself is
            // an episode URL, or the page carries the qesen server payload.
            val isEpisodeUrl = season.pageUrl.contains("/episode/", ignoreCase = true)
            if (isEpisodeUrl || html.contains("krmzi?post=", ignoreCase = true)) {
                val num = episodeNumber(season.pageUrl).takeIf { it > 0 } ?: 1
                t("episodes: 0 links → single episode e" + num)
                return listOf(EpisodeRef(season.num, num, season.pageUrl))
            }
            throw ExtractionFailure.parseFailed(
                "no episode links on ${ExtractorKit.redactUrl(season.pageUrl)}",
            )
        }
        val refs = urls.map { u -> episodeNumber(u).takeIf { it > 0 } to u }
        val eps = ExtractorKit.numberEpisodes(refs).map { (num, u) ->
            EpisodeRef(season.num, num, u)
        }
        t("episodes: " + eps.size + " (" + eps.first().epNum + ".." + eps.last().epNum + ")")
        return eps
    }

    /** Site home derived from the page URL (mirror hosts keep working). */
    private fun homeOf(pageUrl: String): String =
        (ExtractorKit.originOf(pageUrl) ?: "https://krmzy.org") + "/"

    // ------------------------------------------------------------------
    // Servers (Server's bar)
    // ------------------------------------------------------------------

    private val entriesCache = ExtractorKit.SingleEntryCache<String, List<Entry>>(CACHE_TTL_MS)

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        clearTrace()
        t("listServers: " + ExtractorKit.redactUrl(ep.pageUrl))
        val entries = loadEntries(ep, fetch)
        return entries.map { e -> ServerOption(ExtractorKit.stableId("srv", e.embed), e.label) }
    }

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        clearTrace()
        t("resolve: " + ExtractorKit.redactUrl(ep.pageUrl))
        t("browserMode=" + fetch.browserModeActive())
        val entries = loadEntries(ep, fetch)
        if (entries.isEmpty()) {
            throw ExtractionFailure.noServers("qesen payload missing or no usable servers")
        }
        val chosen = if (serverId != null) {
            val e = entries.firstOrNull { ExtractorKit.stableId("srv", it.embed) == serverId }
                ?: throw ExtractionFailure.selectedServerMissing()
            listOf(e)
        } else {
            entries
        }
        val failures = mutableListOf<String>()
        for (e in chosen) {
            t("try " + e.label + ": " + ExtractorKit.redactUrl(e.embed))
            val master = try {
                resolveEntry(e, fetch)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ce: ChallengeNeeded) {
                t(e.label + ": Cloudflare challenge -> manual page")
                throw ce
            } catch (ce: ChallengeRecurred) {
                throw ce
            } catch (ex: Exception) {
                t(e.label + " ERR: " + ExtractorKit.shortErr(ex))
                null
            }
            if (master != null && ExtractorKit.isHttpUrl(master)) {
                t(e.label + ": OK -> " + ExtractorKit.redactUrl(master))
                return StreamRef(master, UA, e.referer)
            }
            failures.add(e.label)
            t(e.label + ": FAIL (no playable master)")
        }
        if (serverId != null) {
            throw ExtractionFailure.selectedServerFailed(
                chosen.first().label,
                failures.joinToString(", "),
            )
        }
        t("all servers failed: " + failures.joinToString(", "))
        throw ExtractionFailure.allServersFailed(failures.joinToString(", "))
    }

    /** Episode page → qesen payload → server entries, cached per episode URL. */
    private suspend fun loadEntries(ep: EpisodeRef, fetch: Fetcher): List<Entry> {
        entriesCache.get(ep.pageUrl)?.takeIf { it.isNotEmpty() }?.let { cached ->
            t("qesen: cached (" + cached.size + " servers)")
            return cached
        }
        val html = fetch.get(ep.pageUrl, navHeaders(homeOf(ep.pageUrl)))
        logFetch("GET episode", fetch)
        val payload = decodeQesen(html)
        val servers = payload?.optJSONArray("servers") ?: JSONArray()
        val codeDaily = payload?.optString("codeDaily", "").orEmpty()
        val out = mutableListOf<Entry>()
        for (i in 0 until servers.length()) {
            val s = servers.optJSONObject(i) ?: continue
            val name = s.optString("name", "").ifBlank { s.optString("nName", "") }
            var sid = s.optString("id", "").ifBlank { s.optString("ID", "") }
            if (hasWord(name.lowercase(), "daily") && sid.isBlank()) sid = codeDaily
            // Blank/unusable ids and unresolvable kinds (YouTube) are
            // skipped instead of fabricating embed-.html URLs (audit 22).
            embedInfo(name, sid, codeDaily)?.let { out += it }
        }
        val deduped = dedupeLabels(out)
        if (deduped.isNotEmpty()) entriesCache.put(ep.pageUrl, deduped)
        t("qesen: " + servers.length() + " server(s) -> " + deduped.size + " options")
        return deduped
    }

    internal fun decodeQesen(html: String): JSONObject? {
        // Base64 may be URL-safe (-_) and/or percent-encoded (audit 18).
        val raw = QESEN_RX.find(html)?.groupValues?.get(1) ?: return null
        val b64 = ExtractorKit.percentDecode(raw)
            .replace('-', '+').replace('_', '/')
            .filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
        val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
        return try {
            JSONObject(String(Base64.getDecoder().decode(padded), Charsets.UTF_8))
        } catch (e: Exception) {
            t("qesen decode failed: " + ExtractorKit.shortErr(e))
            null
        }
    }

    // ------------------------------------------------------------------
    // embed_url() port
    // ------------------------------------------------------------------

    private enum class Kind { JW, RED, OK, MAILRU, DAILY, GENERIC, DIRECT }

    private data class Entry(
        val label: String,
        val embed: String,
        val referer: String,
        val kind: Kind,
    )

    /**
     * Word-boundary routing (audit 22): a server is matched by whole name
     * tokens ("pro", "pro hd", "prohd"), never by substring — "Production"
     * or "BoxOffice" must not route to the Pro/Box embed hosts. The sid is
     * percent-encoded into the template (audit 24).
     */
    private fun hasWord(lowerName: String, word: String): Boolean {
        val tokens = lowerName.split(NON_ALNUM_RX).filter { it.isNotEmpty() }
        return tokens.any { tok ->
            tok == word || tok == word + "hd" ||
                (word.length >= 4 && tok.startsWith(word))
        }
    }

    private fun embedInfo(serverName: String, serverId: String, codeDaily: String): Entry? {
        val n = serverName.trim()
        val nl = n.lowercase()
        val sid = serverId.trim()
        val enc = ExtractorKit.percentEncode(sid)
        // Order matters: "arabveturk" contains "arab", so turk-ish names are
        // checked before the plain "arab" branch (krmzy.py's order would label
        // ArabVeTurk as Arab HD).
        return when {
            hasWord(nl, "estream") || hasWord(nl, "turk") || hasWord(nl, "arabveturk") ->
                if (sid.isBlank()) null
                else Entry("Turk", "https://arabveturk.com/embed-$enc.html", "https://arabveturk.com/", Kind.JW)

            hasWord(nl, "arab") ->
                if (sid.isBlank()) null
                else Entry("Arab HD", "https://arabhd.onl/embed-$enc.html", "https://arabhd.onl/", Kind.JW)

            hasWord(nl, "express") || hasWord(nl, "mail") ||
                sid.startsWith("https://cloud.mail.ru") ->
                if (ExtractorKit.isHttpUrl(sid)) {
                    Entry("MailRu", sid, "https://cloud.mail.ru/", Kind.MAILRU)
                } else {
                    null
                }

            nl == "ok" || hasWord(nl, "ok") || sid.contains("ok.ru") -> {
                val vid = if (DIGITS_RX.matches(sid)) {
                    sid
                } else {
                    LONG_DIGITS_RX.find(sid)?.groupValues?.get(1)
                }
                if (vid.isNullOrBlank()) null
                else Entry("OK", "https://ok.ru/videoembed/$vid", "https://ok.ru/", Kind.OK)
            }

            hasWord(nl, "red") ->
                if (sid.isBlank()) null
                else Entry("Red HD", "https://iplayerhls.com/e/$enc", "https://iplayerhls.com/", Kind.RED)

            hasWord(nl, "pro") ->
                if (sid.isBlank()) null
                else Entry("Pro HD", "https://embedo.co/e/$enc", "https://embedo.co/", Kind.GENERIC)

            hasWord(nl, "box") ->
                if (sid.isBlank()) null
                else Entry("Box", "https://youdboox.com/embed-$enc.html", "https://youdboox.com/", Kind.GENERIC)

            hasWord(nl, "now") ->
                if (sid.isBlank()) null
                else Entry("Now", "https://extreamnow.org/embed-$enc.html", "https://extreamnow.org/", Kind.GENERIC)

            hasWord(nl, "daily") || hasWord(nl, "dailymotion") -> {
                val vid = sid.ifBlank { codeDaily.trim() }
                if (vid.isBlank()) null
                else Entry(
                    "DailyMotion",
                    ExtractorKit.withQueryParam(
                        "https://www.dailymotion.com/video/" + ExtractorKit.percentEncode(vid),
                        "syndication", "273805",
                    ),
                    "https://www.dailymotion.com/",
                    Kind.DAILY,
                )
            }

            // YouTube cannot be resolved by this extractor: exclude it from
            // the list instead of offering a server that always fails.
            hasWord(nl, "youtube") -> null

            ExtractorKit.isHttpUrl(sid) -> Entry(n.ifBlank { "Direct" }, sid, HOME, Kind.DIRECT)

            else -> null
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
        Kind.GENERIC -> genericMaster(e.embed, e.referer, fetch)
        Kind.DIRECT -> if (isMediaUrl(e.embed)) e.embed else null
    }

    private suspend fun jwMaster(embed: String, referer: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders(referer), minExpectedLength = null)
        logFetch("GET jw", fetch)
        // Config-scoped scan first, preview/ad candidates skipped (audit 21).
        return ExtractorKit.findMaster(ExtractorKit.unpackAll(txt), embed)
    }

    private suspend fun redMaster(embed: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders("https://iplayerhls.com/"), minExpectedLength = null)
        logFetch("GET red", fetch)
        val hay = ExtractorKit.unpackAll(txt)
        for (rx in RED_HLS_RXS) {
            rx.find(hay)?.let { return ExtractorKit.absUrl(it.groupValues[1], embed) }
        }
        return ExtractorKit.findMaster(hay, embed)
    }

    private suspend fun okMaster(embed: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders(HOME), minExpectedLength = null)
        logFetch("GET ok", fetch)
        val unesc = ExtractorKit.htmlUnescape(txt)
        HLS_MANIFEST_RX.find(unesc)?.let {
            return ExtractorKit.absUrl(it.groupValues[1], embed)
        }
        ESCAPED_M3U8_RX.find(txt)?.let { return ExtractorKit.absUrl(it.groupValues[1], embed) }
        // mp4 fallback: a "full"/"hd" rendition URL.
        var mp4: String? = null
        OK_MP4_RX.findAll(unesc).forEach { mp4 = ExtractorKit.cleanUrl(it.groupValues[2]) }
        val direct = mp4
        if (direct != null && isMediaUrl(direct) && ExtractorKit.isHttpUrl(direct)) return direct
        return null
    }

    private suspend fun mailruMaster(embed: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders("https://cloud.mail.ru/"), minExpectedLength = null)
        logFetch("GET mailru", fetch)
        val m = VIDEOWL_RX.find(txt) ?: return null
        val base = m.groupValues[1]
        val vidId = embed.substringAfter("public/", "").trim('/')
        if (vidId.isBlank()) return null
        val vidEnc = Base64.getEncoder().encodeToString(vidId.toByteArray())
        return ExtractorKit.cleanUrl("$base/0p/$vidEnc.m3u8?double_encode=1")
    }

    private suspend fun dailymotionMaster(embed: String, fetch: Fetcher): String? {
        val vid = DM_VIDEO_RX.find(embed)?.groupValues?.get(1) ?: return null
        val metaUrl = ExtractorKit.withQueryParam(
            "https://www.dailymotion.com/player/metadata/video/" +
                ExtractorKit.percentEncode(ExtractorKit.percentDecode(vid)),
            "app", "com.dailymotion.neon",
        )
        val json = try {
            JSONObject(fetch.get(metaUrl, jsonHeaders(), minExpectedLength = null))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChallengeNeeded) {
            // Was swallowed here (audit 10): a challenge must reach the UI.
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            t("dm metadata: " + ExtractorKit.shortErr(e))
            return null
        }
        val auto = json.optJSONObject("qualities")?.optJSONArray("auto")
        return auto?.optJSONObject(0)?.optString("url", "")
            ?.takeIf { ExtractorKit.isHttpUrl(it) }
    }

    private suspend fun genericMaster(embed: String, referer: String, fetch: Fetcher): String? {
        val txt = fetch.get(embed, navHeaders(referer), minExpectedLength = null)
        logFetch("GET embed", fetch)
        val hay = ExtractorKit.unpackAll(txt)
        FILE_MEDIA_RX.find(hay)?.let { return ExtractorKit.absUrl(it.groupValues[1], embed) }
        return ExtractorKit.findMaster(hay, embed)
    }

    // ------------------------------------------------------------------
    // Parsing / helpers
    // ------------------------------------------------------------------

    internal fun parseSeriesName(html: String): String {
        val m = H1_RX.find(html) ?: return ""
        return ExtractorKit.cleanText(m.groupValues[1])
    }

    /**
     * Episode URLs from a series page. Absolute links on ANY host are
     * accepted (mirror domains — audit 23), relative links resolve against
     * [pageUrl], and sayyarh-proxied links are decoded but validated
     * against the site host before being trusted (audit 27).
     */
    internal fun parseEpisodeUrls(html: String, pageUrl: String = "https://krmzy.org/"): List<String> {
        val siteHost = ExtractorKit.hostOf(pageUrl).lowercase()
        val abs = ABS_EPISODE_RX.findAll(html)
            .map { it.value.replace("\\/", "/") }
            .toList()
        val rel = REL_EPISODE_RX.findAll(html)
            .mapNotNull { ExtractorKit.absUrl(it.groupValues[1], pageUrl) }
            .toList()
        // The mobile template wraps every episode behind an outbound proxy:
        // https://sayyarh.com/latest1501?url=<base64 of the episode URL>.
        // Decode it so series work on ANY template (also the desktop one).
        val proxied = SAYYARH_RX.findAll(html)
            .mapNotNull { decodeProxiedUrl(it.groupValues[1], siteHost) }
            .toList()
        return (abs + rel + proxied).distinct()
            .sortedBy { episodeNumber(it).takeIf { n -> n > 0 } ?: Int.MAX_VALUE }
    }

    private fun episodeNumber(url: String): Int =
        EP_TRAILING_RX.find(url.trim().trimEnd('/'))?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** `sayyarh.com/…?url=<b64>` → the real episode URL, host-validated. */
    private fun decodeProxiedUrl(raw: String, siteHost: String): String? = try {
        val b64 = ExtractorKit.percentDecode(raw)
            .replace('-', '+').replace('_', '/')
        val s = String(
            Base64.getDecoder().decode(b64 + "=".repeat((4 - b64.length % 4) % 4)),
            Charsets.UTF_8,
        )
        val host = ExtractorKit.hostOf(s).lowercase()
        val trusted = host.isNotBlank() && (
            host == siteHost || host == "krmzy.org" || host.endsWith(".krmzy.org")
            )
        // This URL is later fetched with the app's headers/cookies: never
        // accept an arbitrary host from a proxy parameter (audit 27).
        if (ExtractorKit.isHttpUrl(s) && trusted) s else null
    } catch (e: Exception) {
        null
    }

    private fun isMediaUrl(url: String): Boolean {
        val s = url.lowercase()
        return s.contains(".m3u8") || s.contains(".mp4")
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
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        // Desktop UA on purpose (see navHeaders): krmzy.org's mobile template
        // proxies episode links, the desktop one lists them plainly — and that
        // is exactly what krmzy.py does.
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        val NON_ALNUM_RX = Regex("""[^a-z0-9]+""")
        val DIGITS_RX = Regex("""^\d+$""")
        val LONG_DIGITS_RX = Regex("""(\d{6,})""")
        val QESEN_RX = Regex("""krmzi\?post=([A-Za-z0-9+/=_%-]+)""")
        val H1_RX = Regex("""<h1[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE)
        val ABS_EPISODE_RX = Regex("""https?://[^"'\\\s]+?/episode/[^"'\\]+?/""")
        val REL_EPISODE_RX = Regex("""["'](/episode/[^"'\\]+?/)["']""")
        val SAYYARH_RX = Regex("""sayyarh\.com/\S*?[?&]url=([A-Za-z0-9%+/=_-]+)""")
        val EP_TRAILING_RX = Regex("""-(\d+)/?$""")
        val HLS_MANIFEST_RX = Regex("""hlsManifestUrl"?\s*:\s*"([^"]+?\.m3u8[^"]*)"""")
        val ESCAPED_M3U8_RX = Regex("""(https?:\\/\\/[^"']+?\.m3u8[^"']*)""")
        val OK_MP4_RX = Regex(""""name"\s*:\s*"(full|hd)"[^}]*?"url"\s*:\s*"([^"]+)"""")
        val VIDEOWL_RX = Regex("""videowl_view[\s\S]*?url[\s\S]*?"(https://[^"]+)"""")
        val DM_VIDEO_RX = Regex("""/video/([^_?/]+)""")
        val RED_HLS_RXS = listOf("hls2", "hls3", "hls4", "hls").map { key ->
            Regex(
                "\"" + key + "\"\\s*:\\s*\"([^\"]+?\\.m3u8[^\"]*)\"",
                RegexOption.IGNORE_CASE,
            )
        }
        val FILE_MEDIA_RX = Regex(
            """file\s*:\s*"([^"]+?\.(?:m3u8|mp4)[^"]*)"""",
            RegexOption.IGNORE_CASE,
        )
    }
}
