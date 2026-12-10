package com.vplyr.extractor

import org.json.JSONObject

/** Specific, diagnosable EgyDead resolution failures (instead of one null). */
sealed class EgyDeadFailure(message: String, val arabic: String) : Exception(message) {
    class Network(detail: String) : EgyDeadFailure(
        "network: $detail",
        "تعذّر الوصول لصفحة الحلقة (شبكة/HTTP). التفاصيل: $detail",
    )

    class NoServers : EgyDeadFailure(
        "watch page has no li[data-link]",
        "وصلت صفحة المشاهدة لكن لا توجد قائمة سيرفرات (زر View=1 لم يكشف السيرفرات).",
    )

    class NoKnownServers(names: List<String>) : EgyDeadFailure(
        "no known server in $names",
        "السيرفر غير متاح — لا يوجد VideoTube/StreamHG/MegaMax بين: " +
            names.take(4).joinToString(", ").ifBlank { "؟" },
    )

    class AllServersFailed(details: String) : EgyDeadFailure(
        "all servers failed:\n$details",
        "السيرفر غير متاح — فشلت كل السيرفرات.",
    )

    class SelectedServerFailed(label: String, details: String) : EgyDeadFailure(
        "selected server $label failed:\n$details",
        "تعذّر تشغيل السيرفر المختار «$label» — جرّب سيرفرًا آخر من قائمة Server's.",
    )
}

/**
 * Port of exEgyDeed-v12.cjs to Kotlin (same steps, same selectors).
 *
 * Site: egydead.live / egydead.com / egydead.cam
 *
 * Flow (mirrors the Node script):
 *  serie/ page  -> seasons-list -> season/ links (skip مدبلج)
 *  season/ page -> EpsList       -> episode/ links (skip مدبلج)
 *  episode/     -> POST View=1   -> li[data-link] servers:
 *      VideoTube | StreamHG (streamhg/streamwish/hgcloud) | MegaMax
 *  VideoTube: fetch embed, unpack Dean Edwards packer, file:"...master.m3u8"
 *  StreamHG : unpack packer, var links={hls2,hls4,hls3} -> master (hls2 first),
 *             main.js interstitial solved via hidden browser, HG mirrors fallback
 *  MegaMax  : /iframe/hashId data-page JSON + Inertia partial (streams),
 *             pick highest-resolution streamhg mirror -> StreamHG decode
 *  Master   : best variant (max resolution/bandwidth), ExoPlayer adapts anyway
 *
 * Cloudflare: identical to FaselHD/TopCinema — raw HTTP via [Fetcher] first,
 * retries, then the shared manual ChallengeWebView (Just a moment page).
 * No extractor-specific UI work is needed.
 */
class EgyDeadExtractor(
    private val js: JsExecutor? = null,
) : Extractor {
    override val id: String = "egydead"

    // ---------------- on-screen debug trace ----------------
    private val traceSb = StringBuilder()
    private var uniErr: String? = null

    override fun lastTrace(): String {
        val s = traceSb.toString()
        if (s.length <= 6000) return s
        // Keep the first two lines (resolve URL + UA/mode): they identify the
        // attempt even when the tail is truncated.
        val head = s.lines().take(2).joinToString("\n")
        return head + "\n...[truncated]...\n" + s.takeLast(6000 - head.length - 32)
    }

    private fun t(s: String) {
        traceSb.append(s).append('\n')
        try {
            // Mirror to Logcat: the tester drives the app via adb, so
            // `adb logcat -s EgyDead` shows the same trace as the screen.
            android.util.Log.d("EgyDead", s.take(1000))
        } catch (e: Exception) {
            // JVM unit tests: android.util.Log is a stub there.
        }
    }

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

    private fun navHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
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
        "Referer" to referer,
    )

    private fun postHeaders(referer: String, pageUrl: String): Map<String, String> {
        val origin = try {
            val u = java.net.URL(pageUrl)
            "${u.protocol}://${u.host}"
        } catch (e: Exception) {
            referer
        }
        return mapOf(
            "User-Agent" to UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to LOCALE,
            "Cache-Control" to "max-age=0",
            "Origin" to origin,
            "Referer" to referer,
            "X-Requested-With" to "XMLHttpRequest",
            "Upgrade-Insecure-Requests" to "1",
            "DNT" to "1",
        )
    }

    // ---------------- describe / seasons / episodes ----------------

    override suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor {
        val html = fetch.get(pageUrl, navHeaders(pageUrl))
        val name = parseName(html)
        val seasons = parseSeasons(html, pageUrl)
        if (seasons.isNotEmpty()) {
            return SeriesDescriptor(name, seasons)
        }
        val eps = parseEpisodes(html, pageUrl)
        if (eps.isNotEmpty()) {
            return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
        }
        if (isDubbed(name) || isDubbed(pageUrl)) {
            throw IllegalStateException("Skipped: dubbed content (مدبلج) is not supported.")
        }
        // Movie / single episode page.
        return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        val html = fetch.get(season.pageUrl, navHeaders(season.pageUrl))
        val eps = parseEpisodes(html, season.pageUrl)
        try {
            android.util.Log.d("EgyDead", "season S" + season.num + " eps=" + eps.size)
            eps.forEachIndexed { i, url ->
                android.util.Log.d("EgyDead", "ep " + (i + 1) + ": ..." + url.takeLast(70))
            }
        } catch (e: Exception) {
        }
        if (eps.isNotEmpty()) {
            return eps.mapIndexed { index, url -> EpisodeRef(season.num, index + 1, url) }
        }
        return listOf(EpisodeRef(season.num, 1, season.pageUrl))
    }

    // ---------------- stream resolving ----------------

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        traceSb.clear()
        uniErr = null
        t("resolve: ..." + ep.pageUrl.takeLast(70))
        t("ua=" + UA)
        t("browserMode=" + fetch.browserModeActive())
        try {
            val (_, servers) = fetchWatch(ep, fetch)
            t("servers: " + servers.size + " " + servers.map { it.name.ifBlank { "?" } }.take(6).toString())
            if (servers.isEmpty()) throw EgyDeadFailure.NoServers()
            val known = knownServers(servers)
            if (known.isEmpty()) {
                throw EgyDeadFailure.NoKnownServers(servers.map { it.name.ifBlank { "?" } })
            }
            // User picked one server → only that one is attempted; otherwise the
            // legacy try-all order (VideoTube → StreamHG → MegaMax) is kept.
            val ordered = if (serverId != null) {
                val picked = known.firstOrNull { it.first.id == serverId }
                    ?: throw EgyDeadFailure.AllServersFailed("unknown server id: $serverId")
                listOf(picked)
            } else {
                known
            }
            val failures = mutableListOf<String>()
            for ((option, s) in ordered) {
                uniErr = null
                val label = option.label
                t("try " + label + ": ..." + s.link.takeLast(50))
                val r = try {
                    resolveViaUni(s, ep.pageUrl, fetch)
                } catch (e: ChallengeNeeded) {
                    t(label + ": Cloudflare challenge -> manual page")
                    throw e
                } catch (e: ChallengeRecurred) {
                    throw e
                } catch (e: Exception) {
                    uniErr = shortErr(e)
                    null
                }
                if (r != null && r.url.startsWith("http")) {
                    t(label + ": OK -> ..." + r.url.takeLast(80))
                    return StreamRef(r.url, UA, r.referer)
                }
                // A non-http(s) URL would reach ExoPlayer and die there with
                // "open failed: ENOENT" — reject it here with a clear reason.
                val reason = if (r != null) {
                    "non-http url: " + r.url.take(80)
                } else {
                    uniErr ?: "unknown"
                }
                failures.add(label + ": " + reason)
                t(label + " FAIL: " + reason)
            }
            if (serverId != null) {
                throw EgyDeadFailure.SelectedServerFailed(ordered.first().first.label, failures.joinToString("\n"))
            }
            throw EgyDeadFailure.AllServersFailed(failures.joinToString("\n"))
        } catch (e: ChallengeNeeded) {
            t("ABORT: ChallengeNeeded — manual solve timed out or was dismissed")
            throw e
        } catch (e: ChallengeRecurred) {
            t("ABORT: ChallengeRecurred — IP/network rejected right after solve")
            throw e
        } catch (e: EgyDeadFailure) {
            t("result: FAIL (" + e.javaClass.simpleName + ")")
            throw e
        } catch (e: Exception) {
            t("FAIL exception: " + shortErr(e))
            throw e
        }
    }

    // ---------------- watch page (View=1) + server list ----------------

    private var watchKey: String? = null
    private var watchHtmlCache: String? = null
    private var watchServersCache: List<ServerEntry> = emptyList()

    /**
     * Episode watch page (POST View=1) plus its parsed servers, cached per
     * episode URL so the Server's bar and the actual resolve share ONE network
     * round-trip (and therefore one manual Cloudflare solve).
     */
    private suspend fun fetchWatch(ep: EpisodeRef, fetch: Fetcher): Pair<String, List<ServerEntry>> {
        if (watchKey == ep.pageUrl && watchHtmlCache != null) {
            t("POST View=1: cached (" + watchServersCache.size + " servers)")
            return watchHtmlCache!! to watchServersCache
        }
        val watchHtml = try {
            val h = fetch.postForm(ep.pageUrl, mapOf("View" to "1"), postHeaders(ep.pageUrl, ep.pageUrl))
            logFetch("POST View=1", fetch)
            h
        } catch (e: ChallengeNeeded) {
            t("POST: Cloudflare challenge -> manual page")
            throw e
        } catch (e: ChallengeRecurred) {
            t("POST: challenge recurred after solve")
            throw e
        } catch (e: Exception) {
            t("POST fail: " + shortErr(e))
            // A plain GET cannot reveal servers without View=1, so it is
            // NOT a success path: it is only used when it unexpectedly
            // DOES contain a server list, and the POST error is preserved.
            val g = try {
                fetch.get(ep.pageUrl, navHeaders(ep.pageUrl))
            } catch (ce: ChallengeNeeded) {
                t("GET: Cloudflare challenge -> manual page")
                throw ce
            } catch (ce: ChallengeRecurred) {
                throw ce
            } catch (e2: Exception) {
                throw EgyDeadFailure.Network("POST: " + shortErr(e) + " + GET: " + shortErr(e2))
            }
            logFetch("GET fallback", fetch)
            if (parseServers(g).isNotEmpty()) {
                t("fallback GET unexpectedly has servers — using it")
                g
            } else {
                t("fallback GET: no servers (expected without View=1)")
                throw EgyDeadFailure.Network("POST failed (" + shortErr(e) + ")")
            }
        }
        val servers = parseServers(watchHtml)
        watchKey = ep.pageUrl
        watchHtmlCache = watchHtml
        watchServersCache = servers
        return watchHtml to servers
    }

    /** Known EgyDead servers as (UI option, raw entry), in site preference order. */
    private fun knownServers(servers: List<ServerEntry>): List<Pair<ServerOption, ServerEntry>> {
        val out = mutableListOf<Pair<ServerOption, ServerEntry>>()
        servers.firstOrNull { isVideoTube(it) }?.let { out += ServerOption("videotube", "VideoTube") to it }
        servers.firstOrNull { isStreamHG(it) }?.let { out += ServerOption("streamhg", "StreamHG") to it }
        servers.firstOrNull { isMegaMax(it) }?.let { out += ServerOption("megamax", "MegaMax") to it }
        return out
    }

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        traceSb.clear()
        uniErr = null
        t("listServers: ..." + ep.pageUrl.takeLast(70))
        val (_, servers) = fetchWatch(ep, fetch)
        t("servers: " + servers.size + " " + servers.map { it.name.ifBlank { "?" } }.take(6).toString())
        if (servers.isEmpty()) throw EgyDeadFailure.NoServers()
        return knownServers(servers).map { it.first }
    }

    private data class Resolved(val url: String, val master: String?, val referer: String, val server: String)

    private suspend fun resolveViaUni(server: ServerEntry, epUrl: String, fetch: Fetcher): Resolved? {
        val link = normLink(server.link) ?: run { uniErr = "bad/empty server link"; return null }
        return when {
            isVideoTube(server) -> {
                val embHtml = try {
                    fetch.get(link, navHeaders(epUrl))
                } catch (e: ChallengeNeeded) {
                    t("  embed CF challenge — treated as false positive")
                    uniErr = "embed challenge (false positive)"
                    return null
                } catch (e: ChallengeRecurred) {
                    t("  embed challenge recurred — treated as false positive")
                    uniErr = "embed challenge recurred (false positive)"
                    return null
                }
                t("  embed html=" + embHtml.length + " bytes")
                logFetch("embed", fetch)
                val master = extractVideoTubeMaster(embHtml)
                    ?: run { uniErr = "no master.m3u8 in embed (packer/file)"; return null }
                t("  master=..." + master.takeLast(70))
                val target = pickBestVariant(master, link, fetch) ?: master
                Resolved(target, master, link, "VideoTube")
            }
            isStreamHG(server) -> {
                val dec = try {
                    decodeStreamHG(link, epUrl, fetch)
                } catch (e: ChallengeNeeded) {
                    t("  embed CF challenge — treated as false positive")
                    uniErr = "embed challenge (false positive)"
                    return null
                } catch (e: ChallengeRecurred) {
                    t("  embed challenge recurred — treated as false positive")
                    uniErr = "embed challenge recurred (false positive)"
                    return null
                }
                    ?: run { uniErr = uniErr ?: "StreamHG decode failed"; return null }
                t("  master=..." + dec.master.takeLast(70))
                val target = pickBestVariant(dec.master, dec.finalUrl, fetch) ?: dec.master
                Resolved(target, dec.master, dec.finalUrl, "StreamHG")
            }
            isMegaMax(server) -> {
                val mm = try {
                    extractMegaMax(link, fetch)
                } catch (e: ChallengeNeeded) {
                    t("  embed CF challenge — treated as false positive")
                    uniErr = "embed challenge (false positive)"
                    return null
                } catch (e: ChallengeRecurred) {
                    t("  embed challenge recurred — treated as false positive")
                    uniErr = "embed challenge recurred (false positive)"
                    return null
                }
                    ?: run { uniErr = uniErr ?: "MegaMax failed"; return null }
                t("  master=..." + mm.master.takeLast(70))
                val target = pickBestVariant(mm.master, mm.referer, fetch) ?: mm.master
                Resolved(target, mm.master, mm.referer, "MegaMax")
            }
            else -> null
        }
    }

    // ---------------- StreamHG decode ----------------

    private data class HgDecoded(val master: String, val finalUrl: String)

    private suspend fun decodeStreamHG(embedUrl: String, referer: String, fetch: Fetcher): HgDecoded? {
        // 1) direct raw decode
        try {
            rawDecodeEmbed(embedUrl, referer, fetch)?.let { return it }
            t("  direct: no player config")
        } catch (e: ChallengeNeeded) {
            throw e
        } catch (e: ChallengeRecurred) {
            throw e
        } catch (e: Exception) {
            t("  direct: " + shortErr(e))
        }
        // 2) same file id on rotating HG mirrors (first healthy jwplayer page wins)
        val id = hgFileId(embedUrl)
        if (id != null) {
            var origHost = ""
            try {
                origHost = java.net.URL(embedUrl).host
            } catch (e: Exception) {
            }
            val hosts = (listOf(origHost) + HG_MIRRORS).filter { it.isNotBlank() }.distinct()
            var tried = 0
            for (h in hosts) {
                if (h == origHost) continue // already tried
                val u = "https://$h/e/$id"
                tried++
                try {
                    // Fast failover (no retries): first healthy jwplayer page
                    // wins, like the script's parallel first-win mirror race.
                    val html = fetch.get(u, navHeaders(referer), retries = 0, minExpectedLength = null)
                    if (html.contains("jwplayer", ignoreCase = true) &&
                        html.contains("eval(function(p,a,c,k,e,d)")
                    ) {
                        masterFromPlayerHtml(html, u)?.let {
                            t("  mirror ok: $h")
                            return HgDecoded(it, u)
                        }
                    }
                } catch (e: ChallengeNeeded) {
                    throw e
                } catch (e: ChallengeRecurred) {
                    throw e
                } catch (e: Exception) {
                }
            }
            t("  mirrors: tried=$tried ok=0")
            uniErr = "direct+mirrors($tried) failed"
        }
        // 3) hidden-browser decode (main.js interstitial / JS gate)
        try {
            val browserHtml = js?.loadPage(embedUrl)
            if (!browserHtml.isNullOrBlank() && browserHtml.contains("eval(function(p,a,c,k,e,d)")) {
                masterFromPlayerHtml(browserHtml, embedUrl)?.let {
                    t("  browser: OK")
                    return HgDecoded(it, embedUrl)
                }
            }
            if (!browserHtml.isNullOrBlank()) {
                Regex(""""(https:[^"]*master\.m3u8[^"]*)"""", RegexOption.IGNORE_CASE)
                    .find(browserHtml)?.let {
                        t("  browser: OK (net master)")
                        return HgDecoded(it.groupValues[1].replace("\\", ""), embedUrl)
                    }
            }
            t("  browser: no master (html=" + (browserHtml?.length ?: 0) + ")")
            if (uniErr == null) uniErr = "browser decode: no master"
        } catch (e: Exception) {
            if (uniErr == null) uniErr = "browser: " + shortErr(e)
        }
        return null
    }

    private suspend fun rawDecodeEmbed(embedUrl: String, referer: String, fetch: Fetcher): HgDecoded? {
        // Lenient: embed hosts are video infra, not the CF-guarded site pages.
        val html = fetch.get(embedUrl, navHeaders(referer), minExpectedLength = null)
        logFetch("embed", fetch)
        // Interstitial (main.js gate): the player config is not in this
        // document — resolve via hidden browser or mirrors instead.
        if (Regex("""<script[^>]+src="[^"]*main\.js[^"]*"[^>]*>""").containsMatchIn(html)) {
            val viaBrowser = try {
                js?.loadPage(embedUrl)
            } catch (e: Exception) {
                null
            }
            if (!viaBrowser.isNullOrBlank()) {
                masterFromPlayerHtml(viaBrowser, embedUrl)?.let { return HgDecoded(it, embedUrl) }
                return null
            }
            throw IllegalStateException("StreamHG interstitial")
        }
        masterFromPlayerHtml(html, embedUrl)?.let { return HgDecoded(it, embedUrl) }
        return null
    }

    internal fun masterFromPlayerHtml(html: String, embedUrl: String): String? {        var hay = html
        val packRx = Regex("""eval\(function\(p,a,c,k,e,d\)\{[^}]*\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)""")
        packRx.findAll(html).forEach { pm ->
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
        // var links={hls2:...,hls4:...,hls3:...} — hls2 first (usually healthy urlset)
        val linksBlock = Regex("""var\s+links\s*=\s*\{([^}]*)\}""").find(hay)?.groupValues?.get(1)
        if (linksBlock != null) {
            for (k in listOf("hls2", "hls4", "hls3")) {
                val v = Regex(""""?$k"?"?\s*:\s*"([^"]+)"""").find(linksBlock)?.groupValues?.get(1)
                val abs = absUrl(v, embedUrl)
                if (abs != null) return abs
            }
        }
        Regex(""""(https:[^"]*master\.m3u8[^"]*)"""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return it.groupValues[1].replace("\\", "") }
        Regex("""file\s*:\s*"([^"]*master[^"]*)"""", RegexOption.IGNORE_CASE)
            .find(hay)?.let { return absUrl(it.groupValues[1], embedUrl) }
        return null
    }

    // ---------------- MegaMax ----------------

    private data class MegaMaxOut(val master: String, val referer: String)

    /**
     * Browser-context fallback for the Inertia partial: runs
     * fetch(location.origin + /iframe/hash) with the X-Inertia headers inside
     * the loaded iframe page (real browser TLS + page cookies, same origin so
     * no CORS). Used when raw HTTP cannot pass post-solve.
     */
    private suspend fun browserInertia(
        pageUrl: String,
        hashId: String,
        inertiaHeaders: Map<String, String>,
        fetch: Fetcher,
        why: String,
    ): String? {
        t("  inertia raw failed (" + why + ") -> browser-context fetch")
        if (js == null) {
            uniErr = "no hidden browser available"
            return null
        }
        val body = try {
            js.fetchJsonViaBrowser(pageUrl, "/iframe/$hashId", inertiaHeaders)
        } catch (e: Exception) {
            uniErr = "browser inertia: " + shortErr(e)
            return null
        }
        if (body.isNullOrBlank()) {
            uniErr = "browser inertia: empty (challenge or no li context)"
            return null
        }
        t("  browser inertia len=" + body.length)
        return body
    }

    private suspend fun extractMegaMax(iframeUrl: String, fetch: Fetcher): MegaMaxOut? {
        val parsed = try {
            java.net.URL(iframeUrl)
        } catch (e: Exception) {
            uniErr = "bad iframe url"
            return null
        }
        val m = Regex("""^/(?:iframe|e|embed)/([A-Za-z0-9_-]+)""").find(parsed.path)
            ?: run { uniErr = "not an /iframe|e|embed/ url"; return null }
        val hashId = m.groupValues[1]
        val origin = "${parsed.protocol}://${parsed.host}"
        // Lenient: Inertia JSON is small by design (< 2000 chars often).
        val pageHtml = fetch.get("$origin/iframe/$hashId", navHeaders("https://eg.megamax.cam/"))
        t("  megamax page=" + pageHtml.length + " bytes")
        logFetch("megamax page", fetch)
        val dataJson = Regex("""<script data-page="app" type="application/json">([\s\S]*?)</script>""")
            .find(pageHtml)?.groupValues?.get(1)
            ?: run { uniErr = "no data-page json"; return null }
        val page = try {
            JSONObject(dataJson)
        } catch (e: Exception) {
            uniErr = "data-page json parse fail"
            return null
        }
        val version = page.optString("version", "")
        if (version.isBlank()) {
            uniErr = "no inertia version"
            return null
        }
        val inertiaHeaders = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json, text/html, */*",
            "Accept-Language" to LOCALE,
            "X-Inertia" to "true",
            "X-Inertia-Version" to version,
            "X-Inertia-Partial-Data" to "streams",
            "X-Inertia-Partial-Component" to "files/mirror/video",
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to "$origin/iframe/$hashId",
        )
        val streamsBody = try {
            // Raw-only API call (UniExtract parity): the hidden browser would
            // drop the X-Inertia headers and return full page HTML instead of
            // the JSON partial. No page cache either: this URL already holds
            // the iframe page HTML under the same key.
            fetch.getApi(
                "$origin/iframe/$hashId",
                inertiaHeaders,
            )
        } catch (e: ChallengeNeeded) {
            browserInertia("$origin/iframe/$hashId", hashId, inertiaHeaders, fetch, "raw challenge")
        } catch (e: ChallengeRecurred) {
            browserInertia("$origin/iframe/$hashId", hashId, inertiaHeaders, fetch, "raw challenge recurred post-solve")
        } catch (e: Exception) {
            uniErr = "inertia fetch: " + shortErr(e)
            return null
        } ?: run {
            uniErr = uniErr ?: "inertia empty"
            return null
        }
        logFetch("megamax inertia", fetch)
        val streams = try {
            JSONObject(streamsBody).optJSONObject("props")?.optJSONObject("streams")
        } catch (e: Exception) {
            null
        } ?: run {
            uniErr = "streams json parse fail: " +
                streamsBody.replace(Regex("\\s+"), " ").trim().take(200)
            return null
        }
        if (streams.optString("status") != "success") {
            uniErr = "streams status=" + streams.optString("status")
            return null
        }
        val data = streams.optJSONArray("data") ?: run { uniErr = "no streams data"; return null }
        if (data.length() == 0) {
            uniErr = "no qualities"
            return null
        }
        // Highest resolution first.
        val quals = (0 until data.length()).map { data.getJSONObject(it) }
            .sortedByDescending { heightOf(it.optString("resolution")) }
        t("  quals=" + quals.size + " best=" + quals.firstOrNull()?.optString("resolution"))
        for (q in quals) {
            val mirrors = q.optJSONArray("mirrors") ?: continue
            val list = (0 until mirrors.length()).map { mirrors.getJSONObject(it) }
            // Prefer streamhg driver, else first mirror of the best quality.
            val ordered = list.sortedBy {
                if (it.optString("driver").equals("streamhg", ignoreCase = true)) 0 else 1
            }
            for (mir in ordered) {
                val embed = normLink(mir.optString("link")) ?: continue
                try {
                    val dec = decodeStreamHG(embed, "$origin/iframe/$hashId", fetch)
                    if (dec != null) return MegaMaxOut(dec.master, dec.finalUrl)
                } catch (e: ChallengeNeeded) {
                    throw e
                } catch (e: ChallengeRecurred) {
                    throw e
                } catch (e: Exception) {
                }
            }
        }
        uniErr = "all quality mirrors failed"
        return null
    }

    private fun heightOf(resolution: String): Int {
        Regex("""(\d{3,4})\s*[x×]\s*(\d{3,4})""").find(resolution)?.let {
            return it.groupValues[2].toIntOrNull() ?: 0
        }
        Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(resolution)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }
        return 0
    }

    // ---------------- master variant scan (best quality) ----------------

    private suspend fun pickBestVariant(masterUrl: String, referer: String, fetch: Fetcher): String? {
        return try {
            // Lenient: .m3u8 playlists are legitimately small.
            val body = fetch.get(
                masterUrl,
                mapOf(
                    "User-Agent" to UA,
                    "Accept" to "*/*",
                    "Referer" to referer,
                ),
                minExpectedLength = null,
            )
            logFetch("master scan", fetch)
            if (!body.contains("#EXT-X-STREAM-INF")) return masterUrl
            var pendingH = 0
            var pendingW = 0
            var pendingBw = 0
            var pendingFrame = false
            var best: Triple<Int, Int, String>? = null
            for (raw in body.split('\n')) {
                val t = raw.trim()
                if (t.startsWith("#EXT-X-STREAM-INF") || t.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                    pendingFrame = t.contains("EXT-X-I-FRAME")
                    pendingH = Regex("""RESOLUTION=(\d+)x(\d+)""").find(t)?.groupValues?.get(2)?.toIntOrNull() ?: 0
                    pendingW = Regex("""RESOLUTION=(\d+)x(\d+)""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    pendingBw = Regex("""BANDWIDTH=(\d+)""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val quoted = Regex("""URI="([^"]+)"""").find(t)?.groupValues?.get(1)
                    if (pendingFrame) {
                        pendingH = 0
                    } else if (quoted != null) {
                        val score = pendingH * 100000 + pendingW * 100 + pendingBw
                        val cur = best?.let { it.first * 100000 + it.second * 100 } ?: -1
                        if (score > cur) best = Triple(pendingH, pendingBw, quoted)
                        pendingH = 0
                        pendingW = 0
                        pendingBw = 0
                    }
                } else if (t.isNotEmpty() && !t.startsWith("#") && pendingH + pendingW + pendingBw > 0 && !pendingFrame) {
                    val score = pendingH * 100000 + pendingW * 100 + pendingBw
                    val cur = best?.let { it.first * 100000 + it.second * 100 } ?: -1
                    if (score > cur) best = Triple(pendingH, pendingBw, t)
                    pendingH = 0
                    pendingW = 0
                    pendingBw = 0
                } else if (t.isEmpty()) {
                    pendingH = 0
                    pendingW = 0
                    pendingBw = 0
                    pendingFrame = false
                }
            }
            val uri = best?.third ?: return masterUrl
            absUrl(uri, masterUrl) ?: uri
        } catch (e: ChallengeNeeded) {
            // Variant hosts are never the CF-guarded site; a challenge here is
            // a length-guard false positive — keep the master, no UI popup.
            masterUrl
        } catch (e: Exception) {
            masterUrl
        }
    }

    // ---------------- HTML parsing (script selectors) ----------------

    private fun isDubbed(s: String): Boolean = Regex("مدبلج").containsMatchIn(s)

    private fun cleanName(name: String): String {
        return name.replace(Regex("<[^>]+>"), "")
            .replace(Regex("&#\\d+;"), "")
            .replace(Regex("""\s*\|\s*ايجي ديد.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { "Unknown" }
    }

    private fun parseName(html: String): String {
        Regex(
            """<div[^>]*class="singleTitle"[^>]*>\s*<span>\s*<em>([\s\S]*?)</em>""",
            RegexOption.IGNORE_CASE,
        ).find(html)?.let { return cleanName(it.groupValues[1]) }
        Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.let { return cleanName(it.groupValues[1]) }
        return "Unknown"
    }

    private val arOrdinals = listOf(
        "الاول" to 1, "الأول" to 1,
        "الثاني" to 2, "الثانى" to 2,
        "الثالث" to 3, "الرابع" to 4, "الخامس" to 5,
        "السادس" to 6, "السابع" to 7, "الثامن" to 8,
        "التاسع" to 9, "العاشر" to 10,
    )

    private fun seasonNumFromText(t: String): Int? {
        val s = try {
            java.net.URLDecoder.decode(t, "UTF-8")
        } catch (e: Exception) {
            t
        }
        Regex("""الموسم\s*(\d+)""").find(s)?.let {
            val n = it.groupValues[1].toIntOrNull()
            if (n != null && n in 1..50) return n
        }
        Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE).find(s)?.let {
            val n = it.groupValues[1].toIntOrNull()
            if (n != null && n in 1..50) return n
        }
        Regex("""[^\w]S0*(\d{1,2})(?!\d)""").find(" $s")?.let {
            val n = it.groupValues[1].toIntOrNull()
            if (n != null && n in 1..50) return n
        }
        Regex("""season-0*(\d{1,2})(?!\d)""").find(s)?.let {
            val n = it.groupValues[1].toIntOrNull()
            if (n != null && n in 1..50) return n
        }
        for ((w, n) in arOrdinals) {
            if (s.contains("الموسم $w") || s.contains("الموسم$w")) return n
        }
        return null
    }

    private fun hostOf(url: String): String = try {
        java.net.URL(url).host
    } catch (e: Exception) {
        ""
    }

    private fun resolveHref(href: String, pageUrl: String): String? {
        if (href.isBlank() || href.startsWith("javascript")) return null
        if (href.startsWith("http")) return href
        if (href.startsWith("//")) return "https:$href"
        if (href.startsWith("/")) {
            val h = hostOf(pageUrl)
            if (h.isBlank()) return null
            return "https://$h$href"
        }
        return null
    }

    private fun parseSeasons(html: String, pageUrl: String): List<SeasonRef> {
        val sec = Regex(
            """<div[^>]*class="seasons-list"[^>]*>([\s\S]*?)</ul>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).find(html) ?: return emptyList()
        val scope = sec.groupValues[1]
        data class Raw(val num: Int?, val url: String, val title: String)
        val raws = mutableListOf<Raw>()
        var dubbed = 0
        Regex(
            """<a[^>]+href="([^"]*\/season\/[^"]*)"[^>]*?(?:title="([^"]*)")?[^>]*>([\s\S]{0,3000}?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).findAll(scope).forEach { m ->
            val href0 = m.groupValues[1]
            if (!href0.contains("/season/") || href0.endsWith("/season/")) return@forEach
            val href = resolveHref(href0, pageUrl) ?: return@forEach
            val titleAttr = m.groupValues[2]
            val inner = m.groupValues[3]
            val bt = Regex(
                """<h1[^>]*class="BottomTitle"[^>]*>([\s\S]*?)</h1>""",
                RegexOption.IGNORE_CASE,
            ).find(inner)?.groupValues?.get(1).orEmpty()
            val label = "$titleAttr $bt".trim()
            if (isDubbed(label) || isDubbed(href)) {
                dubbed++
                return@forEach
            }
            val num = seasonNumFromText("$label $href")
            raws.add(Raw(num, href, cleanName(bt.ifBlank { titleAttr.ifBlank { href } })))
        }
        if (raws.isEmpty()) return emptyList()
        val withNum = raws.filter { it.num != null }
        val withoutNum = raws.filter { it.num == null }.reversed()
        val used = withNum.mapNotNull { it.num }.toMutableSet()
        var next = 1
        val numbered = withNum.toMutableList()
        for (r in withoutNum) {
            while (used.contains(next)) next++
            numbered.add(r.copy(num = next))
            used.add(next)
        }
        val seen = mutableSetOf<Int>()
        return numbered.mapNotNull { r -> r.num?.let { it to r } }
            .filter { seen.add(it.first) }
            .sortedBy { it.first }
            .map { SeasonRef(it.first, it.second.url) }
    }

    private fun parseEpisodes(html: String, pageUrl: String): List<String> {
        val sec = Regex(
            """<div[^>]*class="EpsList"[^>]*>([\s\S]*?)</div>\s*</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).find(html) ?: return emptyList()
        val scope = sec.groupValues[1]
        val found = LinkedHashMap<String, Pair<String, Int>>()
        Regex(
            """<a[^>]+href="([^"]*\/episode\/[^"]*)"[^>]*(?:title="([^"]*)")?[^>]*>([\s\S]{0,1500}?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).findAll(scope).forEach { m ->
            val href0 = m.groupValues[1]
            if (href0.endsWith("/episode/")) return@forEach
            val href = resolveHref(href0, pageUrl) ?: return@forEach
            val titleAttr = m.groupValues[2]
            val innerText = m.groupValues[3].replace(Regex("<[^>]+>"), " ")
            val label = "$titleAttr $innerText".replace(Regex("\\s+"), " ").trim()
            if (isDubbed(label) || isDubbed(href)) return@forEach
            var num: Int? = Regex("""حلقه?\s*(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull()
            if (num == null) num = Regex("""(\d+)""").find(innerText)?.groupValues?.get(1)?.toIntOrNull()
            if (num == null) {
                num = Regex("""-e0*(\d+)/?$""", RegexOption.IGNORE_CASE).find(href)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("الحلقة-0*(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull()
            }
            if (num == null) return@forEach
            val key = href.replace(Regex("/+$"), "/")
            if (!found.containsKey(key)) found[key] = href to num
        }
        return found.values.sortedBy { it.second }.map { it.first }
    }

    private data class ServerEntry(val link: String, val name: String)

    private fun parseServers(watchHtml: String): List<ServerEntry> {
        return Regex(
            """<li[^>]*data-link="([^"]+)"[^>]*>([\s\S]*?)</li>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        ).findAll(watchHtml).map { m ->
            val name = m.groupValues[2].replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ").trim()
            ServerEntry(m.groupValues[1], name)
        }.toList()
    }

    private fun isVideoTube(s: ServerEntry): Boolean =
        Regex("vidtube|videotube", RegexOption.IGNORE_CASE).containsMatchIn(s.name + " " + s.link)

    private fun isStreamHG(s: ServerEntry): Boolean =
        Regex("streamhg|streamwish|hgcloud", RegexOption.IGNORE_CASE).containsMatchIn(s.name + " " + s.link)

    private fun isMegaMax(s: ServerEntry): Boolean =
        Regex("megamax", RegexOption.IGNORE_CASE).containsMatchIn(s.name + " " + s.link)

    // ---------------- small helpers ----------------

    private fun normLink(link: String): String? {
        val t = link.trim()
        if (t.isBlank()) return null
        if (t.startsWith("//")) return "https:$t"
        if (t.startsWith("http")) return t
        return null
    }

    internal fun absUrl(f: String?, base: String): String? {
        if (f.isNullOrBlank()) return null
        val s = f.replace("\\", "")
        if (s.startsWith("//")) return "https:$s"
        if (s.startsWith("http")) return s
        // Relative or root-relative reference (UniExtract parity: new
        // URL(master, origin)) — e.g. index-f3-v1-a1.m3u8?... against the
        // embed directory. Never return it unresolved: ExoPlayer would die
        // with "open failed: ENOENT" on a bare relative path.
        return try {
            java.net.URL(java.net.URL(base), s).toString()
        } catch (e: Exception) {
            null
        }
    }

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

    private fun extractVideoTubeMaster(embedHtml: String): String? {
        var hay = embedHtml
        val packRx = Regex("""eval\(function\(p,a,c,k,e,d\)\{[^}]*\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)""")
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

    private fun hgFileId(embedUrl: String): String? {
        return try {
            val path = java.net.URL(embedUrl).path
            Regex("""/e/([A-Za-z0-9]+)""").find(path)?.groupValues?.get(1)
                ?: Regex("""embed-([A-Za-z0-9]+)\.html""", RegexOption.IGNORE_CASE).find(path)?.groupValues?.get(1)
        } catch (e: Exception) {
            null
        }
    }

    private companion object {
        const val UA = ExtractorUa.ANDROID
        const val SEC_CH_UA = "\"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\", \"Not=A?Brand\";v=\"99\""
        const val SEC_CH_UA_PLATFORM = "\"Android\""
        const val LOCALE = "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7"
        val HG_MIRRORS = listOf(
            "audinifer.com", "hanerix.com", "hglamioz.com", "niramirus.com",
            "playnixes.com", "medixiru.com", "vibuxer.com",
        )
    }
}
