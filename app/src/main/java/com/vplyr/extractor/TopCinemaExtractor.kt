package com.vplyr.extractor

/** Port of Scripts/exTopCinema.cjs to Kotlin (same steps, same selectors). */
class TopCinemaExtractor : Extractor {
    override val id: String = "topcinema"

    private val host = "https://topcinema.io"

    private fun navHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "Accept-Language" to "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "max-age=0",
        "Upgrade-Insecure-Requests" to "1",
        "Referer" to referer,
    )

    private fun xhrHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Accept-Language" to "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7",
        "Cache-Control" to "max-age=0",
        "Referer" to referer,
        "Origin" to host,
        "X-Requested-With" to "XMLHttpRequest",
        "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
    )

    override suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor {
        val html = fetch.get(pageUrl, navHeaders(pageUrl))
        val name = parseName(html)
        // Direct watch page → single item.
        if (Regex("""/watch/?$""").containsMatchIn(pageUrl)) {
            return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
        }
        val seasons = parseSeasons(html)
        val eps = parseEpisodes(html)
        if (seasons.isEmpty() && eps.isEmpty()) {
            // Single episode/movie page with a watch button.
            val wm = Regex("""<a[^>]+href="([^"]*/watch/?)"[^>]*>""", RegexOption.IGNORE_CASE).find(html)
            val watchUrl = wm?.groupValues?.get(1)?.let {
                if (it.startsWith("http")) it else host + it
            } ?: (pageUrl.trimEnd('/') + "/watch/")
            return SeriesDescriptor(name, listOf(SeasonRef(1, watchUrl)))
        }
        if (seasons.size > 1 || (seasons.size >= 1 && eps.isEmpty())) {
            return SeriesDescriptor(name, seasons)
        }
        return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        // Direct/watch or single pages resolve as one episode.
        if (Regex("""/watch/?$""").containsMatchIn(season.pageUrl)) {
            return listOf(EpisodeRef(season.num, 1, season.pageUrl))
        }
        val html = fetch.get(season.pageUrl, navHeaders(season.pageUrl))
        val eps = parseEpisodes(html)
        if (eps.isNotEmpty()) {
            return eps.mapIndexed { index, url ->
                EpisodeRef(season.num, index + 1, url.replace(Regex("""/watch/?$"""), "/"))
            }
        }
        // Fallback: treat as single watchable page.
        val wm = Regex("""<a[^>]+href="([^"]*/watch/?)"[^>]*>""", RegexOption.IGNORE_CASE).find(html)
        val watchUrl = wm?.groupValues?.get(1)?.let {
            if (it.startsWith("http")) it else host + it
        } ?: (season.pageUrl.trimEnd('/') + "/watch/")
        return listOf(EpisodeRef(season.num, 1, watchUrl))
    }

    /** Normalizes any episode URL to the site's `/watch/` page. */
    private fun watchUrl(pageUrl: String): String =
        if (Regex("""/watch/?$""").containsMatchIn(pageUrl)) pageUrl else pageUrl.trimEnd('/') + "/watch/"

    /**
     * Parsed watch-page servers as stable UI options. Ids are per-episode
     * (data-id/data-server), labels are de-duplicated and kept stable across
     * episodes of the same site so the saved default keeps matching.
     */
    private fun serverOptions(watchHtml: String): List<Pair<ServerOption, ServerEntry>> {
        val seen = mutableMapOf<String, Int>()
        return parseWatchServers(watchHtml).map { entry ->
            val base = entry.name.ifBlank { "Server" }
            val n = (seen[base.lowercase()] ?: 0) + 1
            seen[base.lowercase()] = n
            val label = if (n == 1) base else "$base $n"
            ServerOption("srv:" + entry.id + ":" + entry.idx, label) to entry
        }
    }

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        val watch = watchUrl(ep.pageUrl)
        val watchHtml = fetch.get(watch, navHeaders(watch))
        return serverOptions(watchHtml).map { it.first }
    }

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        return try {
            val watch = watchUrl(ep.pageUrl)
            val watchHtml = fetch.get(watch, navHeaders(watch))
            val servers = serverOptions(watchHtml)
            // No explicit pick → legacy behavior (VideoTube only). An explicit
            // pick resolves that server, falling back to nothing.
            val chosen = if (serverId != null) {
                servers.firstOrNull { it.first.id == serverId }?.second
            } else {
                servers.firstOrNull { it.second.name.lowercase() == "videotube" }?.second
            } ?: return null
            val videoTube = chosen.name.lowercase() == "videotube"
            // Direct iframe first (0 extra RTT), but only when we actually want
            // the page's default server: a picked server must go through
            // Server.php so we receive ITS iframe, not the default one.
            var embedSrc: String? = if (videoTube) parseIframeSrc(watchHtml) else null
            if (embedSrc == null) {
                try {
                    val srvHtml = fetch.postForm(
                        SERVER_PHP,
                        mapOf("id" to chosen.id, "i" to chosen.idx),
                        xhrHeaders(watch),
                    )
                    embedSrc = parseIframeSrc(srvHtml)
                } catch (e: Exception) {
                }
            }
            if (embedSrc == null) return null
            if (embedSrc.startsWith("//")) embedSrc = "https:$embedSrc"
            if (embedSrc.startsWith("/")) embedSrc = host + embedSrc
            if (videoTube && !Regex("vidtube", RegexOption.IGNORE_CASE).containsMatchIn(embedSrc)) return null
            val embHtml = fetch.get(
                embedSrc,
                navHeaders(watch) + mapOf("Referer" to watch),
            )
            val master = extractMaster(embHtml) ?: return null
            StreamRef(master, UA, embedSrc)
        } catch (e: ChallengeNeeded) {
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun cleanName(name: String): String {
        return name.replace(Regex("<[^>]+>"), "")
            .replace(Regex("&#\\d+;"), "")
            .replace(Regex("""\s*-\s*توب سينما.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { "Unknown" }
    }

    private fun parseName(html: String): String {
        Regex("""<h1[^>]*class="post-title"[^>]*>\s*<a[^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
            .find(html)?.let { return cleanName(it.groupValues[1]) }
        Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.let { if (cleanName(it.groupValues[1]) != "Unknown") return cleanName(it.groupValues[1]) }
        return Regex("""<h1[^>]*>([\s\S]*?)</h1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html)
            .map { cleanName(it.groupValues[1]) }
            .filter { it != "Unknown" && !it.startsWith("top cinema", ignoreCase = true) && it.length > 3 }
            .maxByOrNull { it.length } ?: "Unknown"
    }

    private fun parseSeasons(html: String): List<SeasonRef> {
        val out = mutableListOf<Triple<Int, String, String>>()
        val sec = Regex(
            """<section[^>]*class="[^"]*allseasonss[^"]*"[^>]*>([\s\S]*?)</section>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).find(html)
        val scope = sec?.groupValues?.get(1) ?: html
        val rx = Regex(
            """<a[^>]+href="([^"]*/series/[^"]*)"[^>]*>([\s\S]{0,2500}?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        rx.findAll(scope).forEach { m ->
            val href = m.groupValues[1]
            val inner = m.groupValues[2]
            if (!href.contains("/series/")) return@forEach
            val nm = Regex("""<div[^>]*class="epnum"[^>]*>([\s\S]*?)</div>""", RegexOption.IGNORE_CASE).find(inner)
            val epTxt = if (nm != null) {
                nm.groupValues[1].replace(Regex("<[^>]+>"), " ")
            } else {
                inner.replace(Regex("<[^>]+>"), " ")
            }
            val sNum = Regex("""(\d+)""").find(epTxt)?.groupValues?.get(1) ?: return@forEach
            val title = Regex("""<h3[^>]*class="title"[^>]*>([\s\S]*?)</h3>""", RegexOption.IGNORE_CASE)
                .find(inner)?.groupValues?.get(1)?.let { cleanName(it) }.orEmpty()
            out.add(Triple(sNum.toInt(), href, title))
        }
        val seen = mutableSetOf<Int>()
        return out.filter { seen.add(it.first) }.sortedBy { it.first }
            .map { SeasonRef(it.first, it.second) }
    }

    private fun epNumFromText(t: String): Int =
        Regex("""(\d+)""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 9999

    private fun parseEpisodes(html: String): List<String> {
        val found = LinkedHashMap<String, Pair<String, Int>>()
        fun push(href0: String, labelHtml: String) {
            var href = href0
            if (href.isBlank() || href.startsWith("javascript")) return
            if (href.startsWith("/")) href = host + href
            if (!href.startsWith("http")) return
            if (Regex("""/series/""").containsMatchIn(href) &&
                !Regex("""الحلقة|الحلقه|episode|حلقة""", RegexOption.IGNORE_CASE).containsMatchIn(href + " " + labelHtml)
            ) {
                if (!Regex("""حلقة|episode""", RegexOption.IGNORE_CASE).containsMatchIn(labelHtml)) return
            }
            if (Regex("""/category/|/genre/|/release-year/|/language/|/nation/|/director/|/actor/|/Quality/|download|list/?$""").containsMatchIn(href)) return
            val txt = labelHtml.replace(Regex("<[^>]+>"), " ")
            val urlNum = Regex("""الحلقة-(\d+)|episode-(\d+)|حلقة-(\d+)""", RegexOption.IGNORE_CASE)
                .find(href)?.value
            val num = epNumFromText("$txt ${urlNum.orEmpty()}")
            val key = href.replace(Regex("""/watch/?$"""), "/")
            if (!found.containsKey(key)) found[key] = href to num
        }
        Regex(
            """<section[^>]*class="[^"]*allepcont[^"]*"[^>]*>([\s\S]*?)</section>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).find(html)?.let { sec ->
            Regex("""<a[^>]+href="([^"]+)"[^>]*>([\s\S]*?)</a>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(sec.groupValues[1]).forEach { push(it.groupValues[1], it.groupValues[2]) }
        }
        Regex(
            """<div[^>]*class="episodes--list--side"[^>]*>([\s\S]*?)</div>\s*</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).find(html)?.let { side ->
            Regex("""<a[^>]+href="([^"]+)"[^>]*>([\s\S]*?)</a>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(side.groupValues[1]).forEach { push(it.groupValues[1], it.groupValues[2]) }
        }
        return found.values.sortedBy { it.second }.map { it.first }
    }

    private data class ServerEntry(val id: String, val idx: String, val name: String)

    private fun parseWatchServers(watchHtml: String): List<ServerEntry> {
        return Regex(
            """<li[^>]*data-id="([^"]+)"[^>]*data-server="([^"]+)"[^>]*>([\s\S]*?)</li>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).findAll(watchHtml).map { m ->
            val name = Regex("""<span[^>]*>([\s\S]*?)</span>""", RegexOption.IGNORE_CASE)
                .find(m.groupValues[3])?.groupValues?.get(1)
                ?.replace(Regex("<[^>]+>"), "")?.trim().orEmpty()
            ServerEntry(m.groupValues[1], m.groupValues[2], name)
        }.toList()
    }

    private fun parseIframeSrc(html: String): String? =
        Regex("""<iframe[^>]+src="([^"]+)"""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)

    private fun unpackDeanEdwards(p: String, a: Int, c: Int, k: List<String>): String {
        var out = p
        var i = c
        while (i-- > 0) {
            val key = k.getOrNull(i).orEmpty()
            if (key.isNotEmpty()) {
                out = out.replace(Regex("\\b" + i.toString(a) + "\\b"), key)
            }
        }
        return out
    }

    private fun extractMaster(embedHtml: String): String? {
        var hay = embedHtml
        val packRx = Regex(
            """eval\(function\(p,a,c,k,e,d\)\{[^}]*\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)"""
        )
        packRx.findAll(embedHtml).forEach { pm ->
            try {
                hay += "\n" + unpackDeanEdwards(
                    pm.groupValues[1],
                    pm.groupValues[2].toInt(),
                    pm.groupValues[3].toInt(),
                    pm.groupValues[4].split('|'),
                )
            } catch (e: Exception) {
            }
        }
        Regex("""file\s*:\s*"([^"]*master\.m3u8[^"]*)"""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return it.groupValues[1] }
        Regex(""""(https:[^"]*master\.m3u8[^"]*)"""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return it.groupValues[1].replace("\\", "") }
        return null
    }

    private companion object {
        const val UA = ExtractorUa.ANDROID
        const val SERVER_PHP = "https://topcinema.io/wp-content/themes/movies2023/Ajaxat/Single/Server.php"
    }
}
