package com.vplyr.extractor

import kotlinx.coroutines.CancellationException

/** Port of Scripts/exFaselHD.cjs to Kotlin (raw HTTP first, hidden WebView for JS decoding). */
class FaselHdExtractor(
    private val js: JsExecutor? = null,
) : Extractor {
    override val id: String = "faselhd"

    private fun navHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
        "Accept-Language" to LOCALE,
        "Cache-Control" to "max-age=0",
        "Sec-Ch-Ua" to SEC_CH_UA,
        "Sec-Ch-Ua-Mobile" to "?1",
        "Sec-Ch-Ua-Platform" to SEC_CH_UA_PLATFORM,
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none",
        "Sec-Fetch-User" to "?1",
        "Upgrade-Insecure-Requests" to "1",
        "DNT" to "1",
    )

    override suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor {
        val html = fetch.get(pageUrl, navHeaders())
        val origin = ExtractorKit.originOf(pageUrl) ?: ""
        val name = parseName(html)
        val seasons = parseSeasonList(html)
        val eps = parseEpisodeLinks(html, pageUrl)
        val hasSeasonsInUrl = pageUrl.contains("/seasons/")
        val pageType = if ((hasSeasonsInUrl && seasons.isNotEmpty()) || seasons.size > 1) {
            "seasons"
        } else if (eps.isNotEmpty()) {
            "series"
        } else {
            "movie"
        }
        return when (pageType) {
            // Season pages are loaded via /?p=<postId> on the page's own
            // origin (scheme/host/port preserved, audit 23).
            "seasons" -> SeriesDescriptor(
                name,
                seasons.map { it.copy(pageUrl = if (origin.isBlank()) pageUrl else "$origin/") },
            )
            "series" -> SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
            else -> {
                // Single item only with a positive marker; an unrecognised
                // page is a parse failure, not a fake movie (audit 11).
                if (!hasSingleItemMarker(html)) {
                    throw ExtractionFailure.parseFailed(
                        "no seasons/episodes/player on ${ExtractorKit.redactUrl(pageUrl)}",
                    )
                }
                SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
            }
        }
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        val postId = season.postId
        if (!postId.isNullOrBlank()) {
            val origin = ExtractorKit.originOf(season.pageUrl)
                ?: throw ExtractionFailure.parseFailed("season page has no origin")
            val url = ExtractorKit.withQueryParam("$origin/", "p", postId)
            val html = fetch.get(url, navHeaders())
            val eps = parseEpisodeRefs(html, url)
            if (eps.isEmpty()) {
                throw ExtractionFailure.parseFailed("season post $postId has no episodes")
            }
            return ExtractorKit.numberEpisodes(eps).map { (num, u) ->
                EpisodeRef(season.num, num, u)
            }
        }
        val html = fetch.get(season.pageUrl, navHeaders())
        val eps = parseEpisodeRefs(html, season.pageUrl)
        if (eps.isNotEmpty()) {
            return ExtractorKit.numberEpisodes(eps).map { (num, u) ->
                EpisodeRef(season.num, num, u)
            }
        }
        if (hasSingleItemMarker(html)) {
            return listOf(EpisodeRef(season.num, 1, season.pageUrl))
        }
        throw ExtractionFailure.parseFailed(
            "no episodes/player on ${ExtractorKit.redactUrl(season.pageUrl)}",
        )
    }

    /** Positive evidence the page itself is watchable (movie/single episode). */
    private fun hasSingleItemMarker(html: String): Boolean =
        html.contains("player_iframe", ignoreCase = true) ||
            html.contains("video_player", ignoreCase = true) ||
            html.contains("مشاهدة")

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        val html = fetch.get(ep.pageUrl, navHeaders())
        return playerOptions(html, ep.pageUrl)
    }

    /** Player mirrors as UI options; id hashes the embed URL (audit 16). */
    private fun playerOptions(html: String, pageUrl: String): List<ServerOption> =
        parsePlayerUrls(html, pageUrl).mapIndexed { index, url ->
            val label = ExtractorKit.hostOf(url).ifBlank { "Server ${index + 1}" }
            ServerOption(ExtractorKit.stableId("player", url), label)
        }

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        val html = try {
            fetch.get(ep.pageUrl, navHeaders())
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChallengeNeeded) {
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            throw ExtractionFailure.network(ExtractorKit.shortErr(e))
        }
        val playerUrls = parsePlayerUrls(html, ep.pageUrl)
        // Explicit pick → that player only (missing pick is classified, no
        // fallback). No pick → try every candidate, then the page itself,
        // collecting failure reasons (audit 12).
        val candidates: List<String> = if (serverId != null) {
            val picked = playerUrls.firstOrNull {
                ExtractorKit.stableId("player", it) == serverId
            } ?: throw ExtractionFailure.selectedServerMissing()
            listOf(picked)
        } else if (playerUrls.isNotEmpty()) {
            playerUrls
        } else {
            listOf(ep.pageUrl)
        }
        val failures = mutableListOf<String>()
        for (candidate in candidates) {
            try {
                val playerHtml = if (candidate == ep.pageUrl && playerUrls.isEmpty()) {
                    html
                } else {
                    fetch.get(candidate, navHeaders())
                }
                val master = decodeM3u8(playerHtml, candidate).firstOrNull()
                if (master != null && ExtractorKit.isHttpUrl(master)) {
                    return StreamRef(master, UA, candidate)
                }
                failures += ExtractorKit.hostOf(candidate).ifBlank { "player" } +
                    ": no .m3u8 (direct scan + decoder)"
            } catch (e: CancellationException) {
                throw e
            } catch (e: ChallengeNeeded) {
                throw e
            } catch (e: ChallengeRecurred) {
                throw e
            } catch (e: Exception) {
                failures += ExtractorKit.hostOf(candidate).ifBlank { "player" } +
                    ": " + ExtractorKit.shortErr(e)
            }
        }
        if (serverId != null) {
            throw ExtractionFailure.selectedServerFailed(
                ExtractorKit.hostOf(candidates.first()).ifBlank { "player" },
                failures.joinToString("\n"),
            )
        }
        throw ExtractionFailure.allServersFailed(failures.joinToString("\n"))
    }

    private fun cleanName(name: String): String =
        // Entity-decode first (&#8211; → –) instead of deleting entities,
        // then the site-specific noise rules (audit 26).
        ExtractorKit.cleanText(name)
            .replace(SERIES_WORD_RX, "")
            .replace(MOVIE_WORD_RX, "")
            .replace(SEASON_WORD_RX, "")
            .replace(EP_DASH_RX, "")
            .replace(EP_WORD_RX, "")
            .replace(SUBBED_RX, "")
            .replace(SITE_DASH_RX, "")
            .replace(SITE_RX, "")
            .replace(WS_RX, " ")
            .trim()

    internal fun parseName(html: String): String {
        H1_RX.find(html)?.let { return cleanName(it.groupValues[1]).ifBlank { "Unknown" } }
        H3_DIV_RX.find(html)?.let { return cleanName(it.groupValues[1]).ifBlank { "Unknown" } }
        TITLE_RX.find(html)?.let { return cleanName(it.groupValues[1]).ifBlank { "Unknown" } }
        return "Unknown"
    }

    internal fun parsePlayerUrls(html: String, pageUrl: String = ""): List<String> {
        val urls = LinkedHashSet<String>()
        fun add(raw: String) {
            // No URLDecoder.decode on the whole URL: '+' would become a
            // space and corrupt signed links (audit 25). Only a fully
            // percent-encoded URL (encoded scheme) is decoded once.
            var v = ExtractorKit.cleanUrl(raw)
            if (v.contains("%3A%2F%2F", ignoreCase = true)) {
                v = ExtractorKit.percentDecode(v)
            }
            val abs = if (pageUrl.isNotBlank()) ExtractorKit.absUrl(v, pageUrl) else v
            if (abs != null && ExtractorKit.isHttpUrl(abs)) urls.add(abs)
        }
        PLAYER_IFRAME_RX.findAll(html).forEach { add(it.groupValues[2]) }
        for (attrs in ExtractorKit.tagAttrs(html, "iframe")) {
            val src = ExtractorKit.attr(attrs, "data-src") ?: ExtractorKit.attr(attrs, "src")
            if (src != null && src.contains("video_player", ignoreCase = true)) add(src)
        }
        // data-src/src on non-iframe elements, either quote style.
        VIDEO_PLAYER_SRC_RX.findAll(html).forEach { add(it.groupValues[2]) }
        return urls.toList()
    }

    /**
     * Episode (number?, url) pairs. Whole-document anchor scan filtered by
     * episode link shape (/episodes/, /asian-episodes/, or an epAll block),
     * attribute-order independent, number from the same anchor (audit
     * 18/19/20). Dedupe by URL.
     */
    internal fun parseEpisodeRefs(html: String, pageUrl: String = ""): List<Pair<Int?, String>> {
        val found = LinkedHashMap<String, Pair<Int?, String>>()
        fun push(href0: String, labelHtml: String) {
            val href = if (pageUrl.isNotBlank()) {
                ExtractorKit.absUrl(href0, pageUrl) ?: return
            } else {
                href0
            }
            if (!ExtractorKit.isHttpUrl(href) && !href.startsWith("/")) return
            if (href !in found) {
                val num = ExtractorKit.episodeNumber(ExtractorKit.cleanText(labelHtml), href)
                found[href] = num to href
            }
        }
        for ((attrs, inner) in ExtractorKit.tagsWithInner(html, "a")) {
            val href = ExtractorKit.attr(attrs, "href") ?: continue
            if (href.contains("/episodes/") || href.contains("/asian-episodes/")) {
                push(href, inner)
            }
        }
        if (found.isNotEmpty()) return found.values.toList()
        // epAll container, widened past nested closing tags (audit 19).
        if (html.contains("epAll", ignoreCase = true)) {
            val scope = ExtractorKit.containerScope(html, "epAll")
            for ((attrs, inner) in ExtractorKit.tagsWithInner(scope, "a")) {
                ExtractorKit.attr(attrs, "href")?.let { push(it, inner) }
            }
        }
        return found.values.toList()
    }

    internal fun parseEpisodeLinks(html: String, pageUrl: String = ""): List<String> =
        ExtractorKit.numberEpisodes(parseEpisodeRefs(html, pageUrl)).map { it.second }

    /**
     * Season cards: each onclick/?p= post id is paired with the nearest
     * preceding unpaired "موسم N" title in the same card region, instead of
     * zipping two independent regex lists by index — one stray title used
     * to shift every pairing (audit 20). Attribute order/quote style free.
     */
    internal fun parseSeasonList(html: String): List<SeasonRef> {
        data class Mark(val pos: Int, val seasonNum: Int?, val postId: String?)
        val marks = mutableListOf<Mark>()
        SEASON_TITLE_RX.findAll(html).forEach { m ->
            marks += Mark(m.range.first, m.groupValues[1].toIntOrNull(), null)
        }
        ONCLICK_RX.findAll(html).forEach { m ->
            val post = POST_PARAM_RX.find(m.groupValues[2])?.groupValues?.get(1)
            if (post != null) marks += Mark(m.range.first, null, post)
        }
        // Anchor form: <a href="/?p=123">…موسم 2…</a> (number in same anchor).
        for ((attrs, inner) in ExtractorKit.tagsWithInner(html, "a")) {
            val href = ExtractorKit.attr(attrs, "href") ?: continue
            val post = POST_PARAM_RX.find(href)?.groupValues?.get(1) ?: continue
            val num = SEASON_TITLE_RX.find(inner)?.groupValues?.get(1)?.toIntOrNull()
                ?: ExtractorKit.episodeNumber(ExtractorKit.cleanText(inner), href)
            if (num != null) marks += Mark(html.indexOf(href), num, post)
        }
        marks.sortBy { it.pos }
        val seasons = mutableListOf<SeasonRef>()
        val seenPosts = mutableSetOf<String>()
        var pendingNum: Int? = null
        var pendingPos = -1
        for (mark in marks) {
            if (mark.postId != null && mark.seasonNum != null) {
                if (seenPosts.add(mark.postId)) {
                    seasons += SeasonRef(mark.seasonNum, "", mark.postId)
                }
                pendingNum = null
            } else if (mark.seasonNum != null) {
                pendingNum = mark.seasonNum
                pendingPos = mark.pos
            } else if (mark.postId != null) {
                val num = pendingNum
                // Pair only within a plausible card distance; a far-away
                // title is not this card's season.
                if (num != null && mark.pos - pendingPos in 0..4000 &&
                    seenPosts.add(mark.postId)
                ) {
                    seasons += SeasonRef(num, "", mark.postId)
                }
                pendingNum = null
            }
        }
        return seasons.sortedBy { it.num }
    }

    /**
     * .m3u8 URLs from a player page. Direct scan first (config file:/hls,
     * data-url, video src, loadSource — either quote style); only when that
     * finds nothing are decoder scripts run in the hidden WebView, trying
     * each plausible candidate instead of one magic first match (audit 13).
     */
    private suspend fun decodeM3u8(playerHtml: String, playerUrl: String): List<String> {
        val direct = LinkedHashSet<String>()
        ExtractorKit.findMaster(ExtractorKit.unpackAll(playerHtml), playerUrl)
            ?.let { direct.add(it) }
        DATA_URL_RX.findAll(playerHtml).forEach { m ->
            ExtractorKit.absUrl(m.groupValues[2], playerUrl)?.let { direct.add(it) }
        }
        for (attrs in ExtractorKit.tagAttrs(playerHtml, "video")) {
            ExtractorKit.attr(attrs, "src")?.takeIf { it.contains(".m3u8") }
                ?.let { src -> ExtractorKit.absUrl(src, playerUrl)?.let { direct.add(it) } }
        }
        LOAD_SOURCE_RX.findAll(playerHtml).forEach { m ->
            ExtractorKit.absUrl(m.groupValues[1], playerUrl)?.let { direct.add(it) }
        }
        if (direct.isNotEmpty()) return direct.toList()

        val executor = js ?: return emptyList()
        for (script in decoderCandidates(playerHtml)) {
            val captured = try {
                executor.executeDecoder(script, playerUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ChallengeNeeded) {
                throw e
            } catch (e: ChallengeRecurred) {
                throw e
            } catch (e: Exception) {
                null
            } ?: continue
            val urls = LinkedHashSet<String>()
            ExtractorKit.findMaster(captured, playerUrl)?.let { urls.add(it) }
            DATA_URL_RX.findAll(captured).forEach { m ->
                ExtractorKit.absUrl(m.groupValues[2], playerUrl)?.let { urls.add(it) }
            }
            LOAD_SOURCE_RX.findAll(captured).forEach { m ->
                ExtractorKit.absUrl(m.groupValues[1], playerUrl)?.let { urls.add(it) }
            }
            if (urls.isNotEmpty()) return urls.toList()
        }
        return emptyList()
    }

    /**
     * Obfuscated decoder scripts, best first. The old heuristic took the
     * first >5000-char script with !![]/function _0x and without the magic
     * literal "ChmaorrCfoz"; now that literal is only a negative score and
     * several candidates are tried (audit 13).
     */
    internal fun decoderCandidates(playerHtml: String): List<String> =
        ExtractorKit.tagsWithInner(playerHtml, "script")
            .map { it.second }
            .map { script ->
                var score = 0
                if (script.contains("function _0x")) score += 3
                if (script.contains("!![]")) score += 2
                if (script.contains("_0x")) score += 1
                if (script.length > 5000) score += 1
                if (script.contains("ChmaorrCfoz")) score -= 2
                score to script
            }
            .filter { it.first > 0 && it.second.length > 500 }
            .sortedByDescending { it.first }
            .take(3)
            .map { it.second }

    private companion object {
        const val UA = ExtractorUa.ANDROID
        const val SEC_CH_UA = "\"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\", \"Not=A?Brand\";v=\"99\""
        const val SEC_CH_UA_PLATFORM = "\"Android\""
        const val LOCALE = "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7"
        val WS_RX = Regex("""\s+""")
        val SERIES_WORD_RX = Regex("""مسلسل\s*""")
        val MOVIE_WORD_RX = Regex("""فيلم\s*""")
        val SEASON_WORD_RX = Regex(""" الموسم\s*\S+""")
        val EP_DASH_RX = Regex("""[–\-]\s*الحلقة\s*\d+""")
        val EP_WORD_RX = Regex("""الحلقة\s*\d+""")
        val SUBBED_RX = Regex("""مترجم""")
        val SITE_DASH_RX = Regex("""[–\-]\s*فاصل إعلاني.*$""", RegexOption.IGNORE_CASE)
        val SITE_RX = Regex("""فاصل إعلاني.*$""", RegexOption.IGNORE_CASE)
        val H1_RX = Regex("""<h1[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE)
        val H3_DIV_RX = Regex("""<div class="h3"[^>]*>([\s\S]*?)</div>""", RegexOption.IGNORE_CASE)
        val TITLE_RX = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
        val PLAYER_IFRAME_RX = Regex(
            """player_iframe\.location\.href\s*=\s*(['"])([^'"]+)\1""",
        )
        val VIDEO_PLAYER_SRC_RX = Regex(
            """(?:data-src|src)\s*=\s*(['"])([^'"]*video_player[^'"]*)\1""",
            RegexOption.IGNORE_CASE,
        )
        val SEASON_TITLE_RX = Regex("""موسم\s*(\d+)""")
        val ONCLICK_RX = Regex(
            """onclick\s*=\s*(['"])([\s\S]*?)\1""",
            RegexOption.IGNORE_CASE,
        )
        val POST_PARAM_RX = Regex("""[?&]p=(\d+)""")
        val DATA_URL_RX = Regex(
            """data-url\s*=\s*(['"])([^'"]*\.m3u8[^'"]*)\1""",
            RegexOption.IGNORE_CASE,
        )
        val LOAD_SOURCE_RX = Regex(
            """loadSource\s*\(\s*['"]([^'"]*\.m3u8[^'"]*)['"]""",
            RegexOption.IGNORE_CASE,
        )
    }
}
