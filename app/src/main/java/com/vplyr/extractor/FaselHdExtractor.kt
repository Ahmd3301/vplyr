package com.vplyr.extractor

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
        val host = hostOf(pageUrl)
        val name = parseName(html)
        val seasons = parseSeasonList(html)
        val eps = parseEpisodeLinks(html)
        val hasSeasonsInUrl = pageUrl.contains("/seasons/")
        val pageType = if ((hasSeasonsInUrl && seasons.isNotEmpty()) || seasons.size > 1) {
            "seasons"
        } else if (eps.isNotEmpty()) {
            "series"
        } else {
            "movie"
        }
        return when (pageType) {
            "seasons" -> SeriesDescriptor(
                name,
                seasons.map { it.copy(pageUrl = "https://$host/") },
            )
            "series" -> SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
            else -> SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
        }
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        if (season.postId != null && season.postId.isNotBlank()) {
            val host = hostOf(season.pageUrl)
            val html = fetch.get("https://$host/?p=${season.postId}", navHeaders())
            return parseEpisodeLinks(html).mapIndexed { index, url ->
                EpisodeRef(season.num, index + 1, url)
            }
        }
        val html = fetch.get(season.pageUrl, navHeaders())
        val eps = parseEpisodeLinks(html)
        if (eps.isNotEmpty()) {
            return eps.mapIndexed { index, url -> EpisodeRef(season.num, index + 1, url) }
        }
        return listOf(EpisodeRef(season.num, 1, season.pageUrl))
    }

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        val html = fetch.get(ep.pageUrl, navHeaders())
        return playerOptions(html)
    }

    /** Player mirrors found on the episode page as UI options (host as label). */
    private fun playerOptions(html: String): List<ServerOption> =
        parsePlayerUrls(html).mapIndexed { index, url ->
            val label = hostOf(url).ifBlank { "Server ${index + 1}" }
            ServerOption("player:$index", label)
        }

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        return try {
            val html = fetch.get(ep.pageUrl, navHeaders())
            val playerUrls = parsePlayerUrls(html)
            val selectedUrl = if (serverId != null) {
                val index = serverId.removePrefix("player:").toIntOrNull()
                playerUrls.getOrNull(index ?: -1)
            } else {
                playerUrls.firstOrNull()
            }
            // Explicit pick that no longer exists → no fallback (user must pick
            // another); no pick → legacy behavior (first player, else page).
            val first = selectedUrl ?: if (serverId != null) return null else ep.pageUrl
            val playerHtml = if (playerUrls.isNotEmpty()) fetch.get(first, navHeaders()) else html
            val urls = decodeM3u8(playerHtml, first)
            val master = urls.firstOrNull() ?: return null
            StreamRef(master, UA, first)
        } catch (e: ChallengeNeeded) {
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun hostOf(url: String): String = try {
        java.net.URL(url).host
    } catch (e: Exception) {
        ""
    }

    private fun cleanName(name: String): String {
        return name.replace(Regex("&#\\d+;"), "")
            .replace(Regex("<[^>]+>"), "")
            .replace(Regex("مسلسل\\s*"), "")
            .replace(Regex("فيلم\\s*"), "")
            .replace(Regex(" الموسم\\s*\\S+"), "")
            .replace(Regex("[–\\-]\\s*الحلقة\\s*\\d+"), "")
            .replace(Regex("الحلقة\\s*\\d+"), "")
            .replace(Regex("مترجم"), "")
            .replace(Regex("[–\\-]\\s*فاصل إعلاني.*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("فاصل إعلاني.*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("&#8211;"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun parseName(html: String): String {
        Regex("""<h1[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE).find(html)
            ?.let { return cleanName(it.groupValues[1]).ifBlank { "Unknown" } }
        Regex("""<div class="h3"[^>]*>([\s\S]*?)</div>""", RegexOption.IGNORE_CASE).find(html)
            ?.let { return cleanName(it.groupValues[1]).ifBlank { "Unknown" } }
        Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE).find(html)
            ?.let { return cleanName(it.groupValues[1]).ifBlank { "Unknown" } }
        return "Unknown"
    }

    private fun parsePlayerUrls(html: String): List<String> {
        val urls = LinkedHashSet<String>()
        Regex("""player_iframe\.location\.href\s*=\s*'([^']+)'""").findAll(html)
            .forEach { urls.add(java.net.URLDecoder.decode(it.groupValues[1], "UTF-8")) }
        Regex("""(?:data-src|src)\s*=\s*"([^"]*video_player[^"]*)"""").findAll(html)
            .forEach { urls.add(java.net.URLDecoder.decode(it.groupValues[1], "UTF-8")) }
        return urls.toList()
    }

    private fun parseEpisodeLinks(html: String): List<String> {
        val links = mutableListOf<String>()
        Regex("""<a\s+href="([^"]*/episodes/[^"]*)"[^>]*>\s*الحلقة\s*\d+\s*</a>""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { links.add(it.groupValues[1]) }
        if (links.isNotEmpty()) return links
        Regex("""<a\s+href="([^"]*/asian-episodes/[^"]*)"[^>]*>\s*الحلقة\s*\d+\s*</a>""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { links.add(it.groupValues[1]) }
        if (links.isNotEmpty()) return links
        Regex("""<div class="epAll"[^>]*>([\s\S]*?)</div>\s*</div>""", RegexOption.IGNORE_CASE)
            .find(html)?.let { sec ->
                Regex("""<a\s+href="([^"]+)"[^>]*>""").findAll(sec.groupValues[1])
                    .forEach { links.add(it.groupValues[1]) }
            }
        return links
    }

    private fun parseSeasonList(html: String): List<SeasonRef> {
        val nums = Regex("""<div class="title">موسم\s*(\d+)</div>""").findAll(html)
            .map { it.groupValues[1].toInt() }.toList()
        val posts = Regex("""onclick="window\.location\.href\s*=\s*'/\?p=(\d+)'"""").findAll(html)
            .map { it.groupValues[1] }.toList()
        val seasons = mutableListOf<SeasonRef>()
        for (i in 0 until minOf(nums.size, posts.size)) {
            seasons.add(SeasonRef(nums[i], "", posts[i]))
        }
        return seasons
    }

    private suspend fun decodeM3u8(playerHtml: String, playerUrl: String): List<String> {
        val scriptRx = Regex("""<script[^>]*>([\s\S]*?)</script>""")
        var decoder: String? = null
        for (sm in scriptRx.findAll(playerHtml)) {
            val s = sm.groupValues[1]
            if (s.length > 5000 && !s.contains("ChmaorrCfoz") &&
                (s.contains("!![]") || s.contains("function _0x"))
            ) {
                decoder = s
                break // first match only, like the Node script
            }
        }
        if (decoder == null) {
            return emptyList()
        }
        // Season pages built with "/?p=" need the host for later loads; captured is enough here.
        val captured = js?.executeDecoder(decoder!!, playerUrl) ?: return emptyList()
        val urls = LinkedHashSet<String>()
        Regex("""data-url="([^"]*\.m3u8[^"]*)"""").findAll(captured).forEach { urls.add(it.groupValues[1]) }
        Regex("""<video[^>]*src="([^"]*\.m3u8[^"]*)"""").findAll(captured).forEach { urls.add(it.groupValues[1]) }
        Regex("""loadSource\s*\(\s*['"]([^'"]*\.m3u8[^'"]*)['"]""", RegexOption.IGNORE_CASE)
            .findAll(captured).forEach { urls.add(it.groupValues[1]) }
        return urls.toList()
    }

    private companion object {
        const val UA = ExtractorUa.ANDROID
        const val SEC_CH_UA = "\"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\", \"Not=A?Brand\";v=\"99\""
        const val SEC_CH_UA_PLATFORM = "\"Android\""
        const val LOCALE = "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7"
    }
}
