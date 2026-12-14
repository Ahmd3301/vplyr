package com.vplyr.extractor

import kotlinx.coroutines.CancellationException

/** Port of Scripts/exTopCinema.cjs to Kotlin (same steps, same selectors). */
class TopCinemaExtractor : Extractor {
    override val id: String = "topcinema"

    // Pinned host is only a fallback: the origin is derived from the actual
    // page URL so a domain rotation (web.topcinema.io today) does not break
    // every relative link, the Server.php POST and the Origin header (audit 8).
    private val fallbackHost = "https://web.topcinema.io"

    private fun originOf(pageUrl: String): String =
        ExtractorKit.originOf(pageUrl) ?: fallbackHost

    private fun navHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "Accept-Language" to "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "max-age=0",
        "Upgrade-Insecure-Requests" to "1",
        "Referer" to referer,
    )

    private fun xhrHeaders(referer: String, origin: String): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Accept-Language" to "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "max-age=0",
        "Referer" to referer,
        "Origin" to origin,
        "X-Requested-With" to "XMLHttpRequest",
        "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
    )

    override suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor {
        val html = fetch.get(pageUrl, navHeaders(pageUrl))
        val name = parseName(html)
        // Direct watch page → single item.
        if (WATCH_SUFFIX_RX.containsMatchIn(pageUrl)) {
            return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
        }
        val seasons = parseSeasons(html, pageUrl)
        val eps = parseEpisodes(html, pageUrl)
        if (seasons.isEmpty() && eps.isEmpty()) {
            // Single item only with a positive marker (a real watch link, a
            // server list, or a مشاهدة button). Otherwise the template has
            // probably changed — fail classified instead of fabricating a
            // /watch/ URL and pretending it is a movie (audit 11).
            val watchUrl = findWatchLink(html, pageUrl)
            if (watchUrl != null) {
                return SeriesDescriptor(name, listOf(SeasonRef(1, watchUrl)))
            }
            if (hasSingleItemMarker(html)) {
                return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl.trimEnd('/') + "/watch/")))
            }
            throw ExtractionFailure.parseFailed(
                "no seasons/episodes/watch link on ${ExtractorKit.redactUrl(pageUrl)}",
            )
        }
        if (seasons.size > 1 || (seasons.size >= 1 && eps.isEmpty())) {
            return SeriesDescriptor(name, seasons)
        }
        return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        // Direct/watch or single pages resolve as one episode.
        if (WATCH_SUFFIX_RX.containsMatchIn(season.pageUrl)) {
            return listOf(EpisodeRef(season.num, 1, season.pageUrl))
        }
        val html = fetch.get(season.pageUrl, navHeaders(season.pageUrl))
        val eps = parseEpisodeRefs(html, season.pageUrl)
        if (eps.isNotEmpty()) {
            return ExtractorKit.numberEpisodes(eps).map { (num, url) ->
                EpisodeRef(season.num, num, url.replace(WATCH_SUFFIX_RX, "/"))
            }
        }
        val watchUrl = findWatchLink(html, season.pageUrl)
        if (watchUrl != null) return listOf(EpisodeRef(season.num, 1, watchUrl))
        if (hasSingleItemMarker(html)) {
            return listOf(EpisodeRef(season.num, 1, season.pageUrl.trimEnd('/') + "/watch/"))
        }
        throw ExtractionFailure.parseFailed(
            "no episodes/watch link on ${ExtractorKit.redactUrl(season.pageUrl)}",
        )
    }

    /** Positive evidence the page itself is watchable (movie/single episode). */
    private fun hasSingleItemMarker(html: String): Boolean =
        html.contains("data-server", ignoreCase = true) ||
            html.contains("مشاهدة") ||
            html.contains("/watch/", ignoreCase = true)

    private fun findWatchLink(html: String, pageUrl: String): String? {
        for (attrs in ExtractorKit.tagAttrs(html, "a")) {
            val href = ExtractorKit.attr(attrs, "href") ?: continue
            if (WATCH_LINK_RX.containsMatchIn(href)) {
                return ExtractorKit.absUrl(href, pageUrl)
            }
        }
        return null
    }

    /** Normalizes any episode URL to the site's `/watch/` page. */
    private fun watchUrl(pageUrl: String): String =
        if (WATCH_SUFFIX_RX.containsMatchIn(pageUrl)) pageUrl else pageUrl.trimEnd('/') + "/watch/"

    /**
     * Parsed watch-page servers as stable UI options. Ids hash the
     * data-id/data-server pair (audit 16) so a list reorder cannot retarget
     * an explicit pick; labels are de-duplicated and kept stable across
     * episodes of the same site so the saved default keeps matching.
     */
    private fun serverOptions(watchHtml: String): List<Pair<ServerOption, ServerEntry>> {
        val seen = mutableMapOf<String, Int>()
        return parseWatchServers(watchHtml).map { entry ->
            val base = entry.name.ifBlank { "Server" }
            val n = (seen[base.lowercase()] ?: 0) + 1
            seen[base.lowercase()] = n
            val label = if (n == 1) base else "$base $n"
            val id = ExtractorKit.stableId("srv", entry.id + ":" + entry.idx)
            ServerOption(id, label) to entry
        }
    }

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        val watch = watchUrl(ep.pageUrl)
        val watchHtml = fetch.get(watch, navHeaders(watch))
        return serverOptions(watchHtml).map { it.first }
    }

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        val watch = watchUrl(ep.pageUrl)
        val origin = originOf(ep.pageUrl)
        val watchHtml = try {
            fetch.get(watch, navHeaders(watch))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChallengeNeeded) {
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            throw ExtractionFailure.network(ExtractorKit.shortErr(e))
        }
        val servers = serverOptions(watchHtml)
        if (servers.isEmpty()) {
            throw ExtractionFailure.noServers("no li[data-id][data-server] on watch page")
        }
        // Explicit pick → that server only, missing pick is a classified
        // error. No pick → try every candidate (VideoTube first, the old
        // default), collecting failure reasons (audit 12).
        val candidates = if (serverId != null) {
            val picked = servers.firstOrNull { it.first.id == serverId }
                ?: throw ExtractionFailure.selectedServerMissing()
            listOf(picked)
        } else {
            servers.sortedBy { if (it.second.name.equals("videotube", ignoreCase = true)) 0 else 1 }
        }
        val failures = mutableListOf<String>()
        for ((option, entry) in candidates) {
            try {
                resolveServer(entry, watch, watchHtml, origin, fetch)?.let { return it }
                failures += option.label + ": no embed/master"
            } catch (e: CancellationException) {
                throw e
            } catch (e: ChallengeNeeded) {
                throw e
            } catch (e: ChallengeRecurred) {
                throw e
            } catch (e: Exception) {
                failures += option.label + ": " + ExtractorKit.shortErr(e)
            }
        }
        if (serverId != null) {
            throw ExtractionFailure.selectedServerFailed(
                candidates.first().first.label,
                failures.joinToString("\n"),
            )
        }
        throw ExtractionFailure.allServersFailed(failures.joinToString("\n"))
    }

    private suspend fun resolveServer(
        chosen: ServerEntry,
        watch: String,
        watchHtml: String,
        origin: String,
        fetch: Fetcher,
    ): StreamRef? {
        val videoTube = chosen.name.equals("videotube", ignoreCase = true)
        // Direct iframe first (0 extra RTT), but only when it plausibly is
        // this server's embed: a picked non-default server must go through
        // Server.php so we receive ITS iframe, not the default one.
        var embedSrc: String? = null
        if (videoTube) {
            val direct = ExtractorKit.bestIframeSrc(watchHtml)
            if (direct != null && VIDTUBE_RX.containsMatchIn(direct)) embedSrc = direct
        }
        if (embedSrc == null) {
            val srvHtml = fetch.postForm(
                origin + SERVER_PHP_PATH,
                mapOf("id" to chosen.id, "i" to chosen.idx),
                xhrHeaders(watch, origin),
            )
            embedSrc = ExtractorKit.bestIframeSrc(srvHtml)
        }
        val embed = ExtractorKit.absUrl(embedSrc, watch) ?: return null
        // No literal "vidtube" host gate anymore (audit 12): any embed the
        // site hands us is tried; a dead one just fails this candidate.
        val embHtml = fetch.get(embed, navHeaders(watch) + mapOf("Referer" to watch))
        val master = extractMaster(embHtml, embed) ?: return null
        if (!ExtractorKit.isHttpUrl(master)) return null
        return StreamRef(master, UA, embed)
    }

    private fun cleanName(name: String): String =
        ExtractorKit.cleanText(name)
            .replace(SITE_SUFFIX_RX, "")
            .replace(WS_RX, " ")
            .trim()
            .ifBlank { "Unknown" }

    internal fun parseName(html: String): String {
        POST_TITLE_RX.find(html)?.let { return cleanName(it.groupValues[1]) }
        TITLE_RX.find(html)?.let {
            val n = cleanName(it.groupValues[1])
            if (n != "Unknown") return n
        }
        return H1_RX.findAll(html)
            .map { cleanName(it.groupValues[1]) }
            .filter { it != "Unknown" && !it.startsWith("top cinema", ignoreCase = true) && it.length > 3 }
            .maxByOrNull { it.length } ?: "Unknown"
    }

    internal fun parseSeasons(html: String, pageUrl: String = "https://web.topcinema.io"): List<SeasonRef> {
        // Widened container scope (audit 19): not truncated by nested tags.
        val scope = ExtractorKit.containerScope(html, "allseasonss")
        val out = mutableListOf<Pair<Int, String>>()
        val seenUrls = mutableSetOf<String>()
        for ((attrs, inner) in ExtractorKit.tagsWithInner(scope, "a")) {
            val href0 = ExtractorKit.attr(attrs, "href") ?: continue
            if (!href0.contains("/series/")) continue
            val href = ExtractorKit.absUrl(href0, pageUrl) ?: continue
            if (!seenUrls.add(href)) continue
            val epTxt = EPNUM_RX.find(inner)?.groupValues?.get(1)
                ?.let { ExtractorKit.cleanText(it) }
                ?: ExtractorKit.cleanText(inner)
            // Season number from the same anchor (audit 20); a bare year or
            // quality number in the card must not become the season.
            val num = ExtractorKit.episodeNumber(epTxt, href) ?: continue
            out.add(num to href)
        }
        // Dedupe by URL, not by number: a distinct second season card with
        // the same number is kept rather than silently dropped (audit 20).
        return out.sortedBy { it.first }.map { SeasonRef(it.first, it.second) }
    }

    /**
     * Episode (number?, url) pairs in document order. Scans the episode
     * containers widened past nested closing tags, plus a whole-document
     * pass filtered by episode link shape so a truncated container cannot
     * drop later episodes (audit 19). Dedupe is by URL (audit 20).
     */
    internal fun parseEpisodeRefs(html: String, pageUrl: String = "https://web.topcinema.io"): List<Pair<Int?, String>> {
        val found = LinkedHashMap<String, Pair<Int?, String>>()
        fun push(href0: String, labelHtml: String, strongShape: Boolean) {
            if (href0.isBlank() || href0.startsWith("javascript", ignoreCase = true)) return
            val href = ExtractorKit.absUrl(href0, pageUrl) ?: return
            val text = ExtractorKit.cleanText(labelHtml)
            val hasEpMarker = EP_MARKER_RX.containsMatchIn(href + " " + text)
            if (href.contains("/series/") && !hasEpMarker) return
            if (NON_EPISODE_RX.containsMatchIn(href)) return
            if (strongShape && !hasEpMarker) return
            val num = ExtractorKit.episodeNumber(text, href)
            val key = href.replace(WATCH_SUFFIX_RX, "/")
            if (!found.containsKey(key)) found[key] = num to href
        }
        for (marker in listOf("allepcont", "episodes--list--side")) {
            if (!html.contains(marker, ignoreCase = true)) continue
            val scope = ExtractorKit.containerScope(html, marker)
            for ((attrs, inner) in ExtractorKit.tagsWithInner(scope, "a")) {
                ExtractorKit.attr(attrs, "href")?.let { push(it, inner, strongShape = false) }
            }
        }
        // Whole-document safety net (strong link shape only), used only when
        // no container matched — otherwise "related shows" episode links
        // elsewhere on the page would pollute this season.
        if (found.isEmpty()) {
            for ((attrs, inner) in ExtractorKit.tagsWithInner(html, "a")) {
                ExtractorKit.attr(attrs, "href")?.let { push(it, inner, strongShape = true) }
            }
        }
        return found.values.toList()
    }

    internal fun parseEpisodes(html: String, pageUrl: String = "https://web.topcinema.io"): List<String> =
        ExtractorKit.numberEpisodes(parseEpisodeRefs(html, pageUrl)).map { it.second }

    internal data class ServerEntry(val id: String, val idx: String, val name: String)

    internal fun parseWatchServers(watchHtml: String): List<ServerEntry> {
        // Attribute-order independent (audit 18): data-server may come first.
        val out = mutableListOf<ServerEntry>()
        for ((attrs, inner) in ExtractorKit.tagsWithInner(watchHtml, "li")) {
            val id = ExtractorKit.attr(attrs, "data-id")?.takeIf { it.isNotBlank() } ?: continue
            val idx = ExtractorKit.attr(attrs, "data-server")?.takeIf { it.isNotBlank() } ?: continue
            val name = SPAN_RX.find(inner)?.groupValues?.get(1)
                ?.let { ExtractorKit.cleanText(it) }
                ?: ExtractorKit.cleanText(inner)
            out += ServerEntry(id, idx, name)
        }
        return out
    }

    internal fun extractMaster(embedHtml: String, embedUrl: String? = null): String? {
        // Shared radix-62 single-pass unpacker + config-scoped master scan;
        // the file need not literally be master.m3u8 (audit 7/21).
        val hay = ExtractorKit.unpackAll(embedHtml)
        return ExtractorKit.findMaster(hay, embedUrl)
    }

    private companion object {
        const val UA = ExtractorUa.ANDROID
        const val SERVER_PHP_PATH = "/wp-content/themes/movies2023/Ajaxat/Single/Server.php"
        val WATCH_SUFFIX_RX = Regex("""/watch/?$""")
        val WATCH_LINK_RX = Regex("""/watch/?$""", RegexOption.IGNORE_CASE)
        val VIDTUBE_RX = Regex("""vidtube|videotube""", RegexOption.IGNORE_CASE)
        val EP_MARKER_RX = Regex("""الحلقة|الحلقه|episode|حلقة""", RegexOption.IGNORE_CASE)
        val NON_EPISODE_RX = Regex(
            """/category/|/genre/|/release-year/|/language/|/nation/|/director/|/actor/|/Quality/|download|list/?$""",
        )
        val SITE_SUFFIX_RX = Regex("""\s*-\s*توب سينما.*$""", RegexOption.IGNORE_CASE)
        val WS_RX = Regex("""\s+""")
        val POST_TITLE_RX = Regex(
            """<h1[^>]*class="post-title"[^>]*>\s*<a[^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE,
        )
        val TITLE_RX = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
        val H1_RX = Regex(
            """<h1[^>]*>([\s\S]*?)</h1>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val EPNUM_RX = Regex(
            """<div[^>]*class="epnum"[^>]*>([\s\S]*?)</div>""",
            RegexOption.IGNORE_CASE,
        )
        val SPAN_RX = Regex("""<span[^>]*>([\s\S]*?)</span>""", RegexOption.IGNORE_CASE)
    }
}
