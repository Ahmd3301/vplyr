package com.vplyr.extractor

import kotlinx.coroutines.CancellationException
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

    class SelectedServerMissing : EgyDeadFailure(
        "selected server id not on this episode",
        "السيرفر المختار غير موجود في هذه الحلقة.",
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
        val s = synchronized(traceSb) { traceSb.toString() }
        if (s.length <= 6000) return s
        // Keep the first two lines (resolve URL + UA/mode): they identify the
        // attempt even when the tail is truncated.
        val head = s.lines().take(2).joinToString("\n")
        return head + "\n...[truncated]...\n" + s.takeLast(6000 - head.length - 32)
    }

    private fun t(s: String) {
        synchronized(traceSb) { traceSb.append(s).append('\n') }
        // Debug builds only (audit 28): traces must not reach release Logcat.
        ExtractorKit.debugLog("EgyDead", s)
    }

    private fun clearTrace() = synchronized(traceSb) { traceSb.clear() }

    private fun logFetch(tag: String, fetch: Fetcher) {
        val i = fetch.lastFetch
        t(
            tag + ": http=" + (i?.code?.toString() ?: "?") +
                " browser=" + (i?.viaBrowser?.toString() ?: "?") +
                " len=" + (i?.length?.toString() ?: "?") +
                " challengeSeen=" + fetch.lastNeededSolve +
                " final=" + ExtractorKit.redactUrl(i?.finalUrl),
        )
    }

    private fun shortErr(e: Exception): String = ExtractorKit.shortErr(e)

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
        val origin = ExtractorKit.originOf(pageUrl) ?: referer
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
        val eps = parseEpisodeRefs(html, pageUrl)
        if (eps.isNotEmpty()) {
            return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
        }
        if (isDubbed(name) || isDubbed(pageUrl)) {
            throw IllegalStateException("Skipped: dubbed content (مدبلج) is not supported.")
        }
        // A seasons/episodes container that parsed to nothing means the
        // template changed — classified failure, not a fake movie (audit 11).
        if (html.contains("seasons-list", ignoreCase = true) ||
            html.contains("EpsList", ignoreCase = true)
        ) {
            throw ExtractionFailure.parseFailed(
                "season/episode container present but empty on " +
                    ExtractorKit.redactUrl(pageUrl),
            )
        }
        // Movie / single episode page.
        return SeriesDescriptor(name, listOf(SeasonRef(1, pageUrl)))
    }

    override suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef> {
        val html = fetch.get(season.pageUrl, navHeaders(season.pageUrl))
        val eps = parseEpisodeRefs(html, season.pageUrl)
        ExtractorKit.debugLog("EgyDead", "season S" + season.num + " eps=" + eps.size)
        if (eps.isNotEmpty()) {
            // Real episode numbers from the anchors; unnumbered episodes get
            // a sequential fallback instead of being dropped (audit 20).
            return ExtractorKit.numberEpisodes(eps).map { (num, url) ->
                EpisodeRef(season.num, num, url)
            }
        }
        if (html.contains("EpsList", ignoreCase = true)) {
            throw ExtractionFailure.parseFailed(
                "EpsList present but empty on " + ExtractorKit.redactUrl(season.pageUrl),
            )
        }
        return listOf(EpisodeRef(season.num, 1, season.pageUrl))
    }

    // ---------------- stream resolving ----------------

    override suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String?): StreamRef? {
        clearTrace()
        uniErr = null
        t("resolve: " + ExtractorKit.redactUrl(ep.pageUrl))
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
                    ?: throw EgyDeadFailure.SelectedServerMissing()
                listOf(picked)
            } else {
                known
            }
            val failures = mutableListOf<String>()
            for ((option, s) in ordered) {
                uniErr = null
                val label = option.label
                t("try " + label + ": " + ExtractorKit.redactUrl(s.link))
                val r = try {
                    resolveViaUni(s, ep.pageUrl, fetch)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ChallengeNeeded) {
                    t(label + ": Cloudflare challenge -> manual page")
                    throw e
                } catch (e: ChallengeRecurred) {
                    throw e
                } catch (e: Exception) {
                    uniErr = shortErr(e)
                    null
                }
                if (r != null && ExtractorKit.isHttpUrl(r.url)) {
                    t(label + ": OK -> " + ExtractorKit.redactUrl(r.url))
                    return StreamRef(r.url, UA, r.referer)
                }
                // A non-http(s) URL would reach ExoPlayer and die there with
                // "open failed: ENOENT" — reject it here with a clear reason.
                val reason = if (r != null) {
                    "non-http url: " + ExtractorKit.redactUrl(r.url)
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
        } catch (e: CancellationException) {
            throw e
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

    // Synchronized + TTL (audit 17): concurrent list/resolve must not read
    // another episode's servers, and a rotated embed must expire.
    private val watchCache =
        ExtractorKit.SingleEntryCache<String, Pair<String, List<ServerEntry>>>(CACHE_TTL_MS)

    /**
     * Episode watch page (POST View=1) plus its parsed servers, cached per
     * episode URL so the Server's bar and the actual resolve share ONE network
     * round-trip (and therefore one manual Cloudflare solve).
     */
    private suspend fun fetchWatch(ep: EpisodeRef, fetch: Fetcher): Pair<String, List<ServerEntry>> {
        watchCache.get(ep.pageUrl)?.let { cached ->
            t("POST View=1: cached (" + cached.second.size + " servers)")
            return cached
        }
        val watchHtml = try {
            val h = fetch.postForm(ep.pageUrl, mapOf("View" to "1"), postHeaders(ep.pageUrl, ep.pageUrl))
            logFetch("POST View=1", fetch)
            h
        } catch (e: CancellationException) {
            throw e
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
            } catch (ce: CancellationException) {
                throw ce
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
        if (servers.isNotEmpty()) watchCache.put(ep.pageUrl, watchHtml to servers)
        return watchHtml to servers
    }

    /**
     * Known EgyDead servers as (UI option, raw entry), in site preference
     * order. Duplicate-type servers are ALL kept (audit 14) with numbered
     * labels; ids hash the embed link under the old type prefix (audit 16),
     * so an explicit pick survives a list reorder.
     */
    private fun knownServers(servers: List<ServerEntry>): List<Pair<ServerOption, ServerEntry>> {
        val out = mutableListOf<Pair<ServerOption, ServerEntry>>()
        val groups = listOf(
            Triple("videotube", "VideoTube", servers.filter { isVideoTube(it) }),
            Triple("streamhg", "StreamHG", servers.filter { isStreamHG(it) }),
            Triple("megamax", "MegaMax", servers.filter { isMegaMax(it) }),
        )
        val seenLinks = mutableSetOf<String>()
        for ((prefix, label, entries) in groups) {
            entries.filter { seenLinks.add(it.link) }.forEachIndexed { index, entry ->
                val name = if (index == 0) label else "$label ${index + 1}"
                out += ServerOption(ExtractorKit.stableId(prefix, entry.link), name) to entry
            }
        }
        return out
    }

    override suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> {
        clearTrace()
        uniErr = null
        t("listServers: " + ExtractorKit.redactUrl(ep.pageUrl))
        val (_, servers) = fetchWatch(ep, fetch)
        t("servers: " + servers.size + " " + servers.map { it.name.ifBlank { "?" } }.take(6).toString())
        if (servers.isEmpty()) throw EgyDeadFailure.NoServers()
        // Consistent with resolveStream (audit 14): servers present but none
        // known is a classified failure, not a silently empty list.
        val known = knownServers(servers)
        if (known.isEmpty()) {
            throw EgyDeadFailure.NoKnownServers(servers.map { it.name.ifBlank { "?" } })
        }
        return known.map { it.first }
    }

    private data class Resolved(val url: String, val master: String?, val referer: String, val server: String)

    private suspend fun resolveViaUni(server: ServerEntry, epUrl: String, fetch: Fetcher): Resolved? {
        val link = normLink(server.link) ?: run { uniErr = "bad/empty server link"; return null }
        return when {
            isVideoTube(server) -> {
                val embHtml = try {
                    fetch.get(link, navHeaders(epUrl))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ChallengeNeeded) {
                    // Embed hosts are not the CF-guarded site: a challenge
                    // here is a length-guard false positive, so this server
                    // fails and the next candidate is tried (by design).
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
                    ?: run { uniErr = "no .m3u8 in embed (packer/file)"; return null }
                t("  master=" + ExtractorKit.redactUrl(master))
                val target = pickBestVariant(master, link, fetch) ?: master
                Resolved(target, master, link, "VideoTube")
            }
            isStreamHG(server) -> {
                val dec = try {
                    decodeStreamHG(link, epUrl, fetch)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ChallengeNeeded) {
                    // Embed hosts are not the CF-guarded site: a challenge
                    // here is a length-guard false positive, so this server
                    // fails and the next candidate is tried (by design).
                    t("  embed CF challenge — treated as false positive")
                    uniErr = "embed challenge (false positive)"
                    return null
                } catch (e: ChallengeRecurred) {
                    t("  embed challenge recurred — treated as false positive")
                    uniErr = "embed challenge recurred (false positive)"
                    return null
                }
                    ?: run { uniErr = uniErr ?: "StreamHG decode failed"; return null }
                t("  master=" + ExtractorKit.redactUrl(dec.master))
                val target = pickBestVariant(dec.master, dec.finalUrl, fetch) ?: dec.master
                Resolved(target, dec.master, dec.finalUrl, "StreamHG")
            }
            isMegaMax(server) -> {
                val mm = try {
                    extractMegaMax(link, fetch)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ChallengeNeeded) {
                    // Embed hosts are not the CF-guarded site: a challenge
                    // here is a length-guard false positive, so this server
                    // fails and the next candidate is tried (by design).
                    t("  embed CF challenge — treated as false positive")
                    uniErr = "embed challenge (false positive)"
                    return null
                } catch (e: ChallengeRecurred) {
                    t("  embed challenge recurred — treated as false positive")
                    uniErr = "embed challenge recurred (false positive)"
                    return null
                }
                    ?: run { uniErr = uniErr ?: "MegaMax failed"; return null }
                t("  master=" + ExtractorKit.redactUrl(mm.master))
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
        } catch (e: CancellationException) {
            throw e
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
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ChallengeNeeded) {
                    throw e
                } catch (e: ChallengeRecurred) {
                    throw e
                } catch (e: Exception) {
                    // Dead mirror: try the next one.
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
                ExtractorKit.findMaster(browserHtml, embedUrl)?.let {
                    t("  browser: OK (net master)")
                    return HgDecoded(it, embedUrl)
                }
            }
            t("  browser: no master (html=" + (browserHtml?.length ?: 0) + ")")
            if (uniErr == null) uniErr = "browser decode: no master"
        } catch (e: CancellationException) {
            throw e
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
        if (MAIN_JS_RX.containsMatchIn(html)) {
            val viaBrowser = try {
                js?.loadPage(embedUrl)
            } catch (e: CancellationException) {
                throw e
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

    internal fun masterFromPlayerHtml(html: String, embedUrl: String): String? {
        // Shared radix-62 single-pass unpacker (audit 7/37).
        val hay = ExtractorKit.unpackAll(html)
        // var links={hls2:...,hls4:...,hls3:...} — hls2 first (usually healthy urlset)
        val linksBlock = LINKS_BLOCK_RX.find(hay)?.groupValues?.get(1)
        if (linksBlock != null) {
            for (rx in LINKS_KEY_RXS) {
                val v = rx.find(linksBlock)?.groupValues?.get(1)
                val abs = absUrl(v, embedUrl)
                if (abs != null) return abs
            }
        }
        // Config-scoped scan; the file need not be named master.m3u8 (21).
        return ExtractorKit.findMaster(hay, embedUrl)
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
        } catch (e: CancellationException) {
            throw e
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
        val origin = ExtractorKit.originOf(iframeUrl) ?: "${parsed.protocol}://${parsed.host}"
        // Lenient: Inertia JSON is small by design (< 2000 chars often).
        val pageHtml = fetch.get("$origin/iframe/$hashId", navHeaders("https://eg.megamax.cam/"))
        t("  megamax page=" + pageHtml.length + " bytes")
        logFetch("megamax page", fetch)
        // Attribute-order independent (audit 18): type may precede data-page.
        val dataJson = ExtractorKit.tagsWithInner(pageHtml, "script")
            .firstOrNull { (attrs, _) ->
                ExtractorKit.attr(attrs, "data-page") == "app" &&
                    (ExtractorKit.attr(attrs, "type")?.contains("json", ignoreCase = true) == true)
            }?.second
            ?: run { uniErr = "no data-page json"; return null }
        val page = try {
            JSONObject(dataJson)
        } catch (e: Exception) {
            try {
                JSONObject(ExtractorKit.htmlUnescape(dataJson))
            } catch (e2: Exception) {
                uniErr = "data-page json parse fail"
                return null
            }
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
        } catch (e: CancellationException) {
            throw e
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
            // Length only — never the response body (audit 28).
            uniErr = "streams json parse fail (len=" + streamsBody.length + ")"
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
                } catch (e: CancellationException) {
                    throw e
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
        DIMENSIONS_RX.find(resolution)?.let {
            return it.groupValues[2].toIntOrNull() ?: 0
        }
        HEIGHT_P_RX.find(resolution)?.let {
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
            // (score, uri): the score compared is the score stored — the old
            // code compared score-with-bandwidth against a stored value
            // without it, biasing every later variant (audit 37).
            var best: Pair<Long, String>? = null
            for (raw in body.split('\n')) {
                val t = raw.trim()
                if (t.startsWith("#EXT-X-STREAM-INF") || t.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                    pendingFrame = t.contains("EXT-X-I-FRAME")
                    val res = RESOLUTION_RX.find(t)
                    pendingW = res?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    pendingH = res?.groupValues?.get(2)?.toIntOrNull() ?: 0
                    pendingBw = BANDWIDTH_RX.find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val quoted = VARIANT_URI_RX.find(t)?.groupValues?.get(1)
                    if (pendingFrame) {
                        pendingH = 0
                    } else if (quoted != null) {
                        val score = pendingH * 100000L + pendingW * 100L + pendingBw
                        if (score > (best?.first ?: -1L)) best = score to quoted
                        pendingH = 0
                        pendingW = 0
                        pendingBw = 0
                    }
                } else if (t.isNotEmpty() && !t.startsWith("#") && pendingH + pendingW + pendingBw > 0 && !pendingFrame) {
                    val score = pendingH * 100000L + pendingW * 100L + pendingBw
                    if (score > (best?.first ?: -1L)) best = score to t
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
            val uri = best?.second ?: return masterUrl
            absUrl(uri, masterUrl) ?: uri
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChallengeNeeded) {
            // Variant hosts are never the CF-guarded site; a challenge here is
            // a length-guard false positive — keep the master, no UI popup.
            masterUrl
        } catch (e: Exception) {
            masterUrl
        }
    }

    // ---------------- HTML parsing (script selectors) ----------------

    private fun isDubbed(s: String): Boolean = s.contains("مدبلج")

    private fun cleanName(name: String): String =
        ExtractorKit.cleanText(name)
            .replace(SITE_SUFFIX_RX, "")
            .replace(WS_RX, " ")
            .trim()
            .ifBlank { "Unknown" }

    private fun parseName(html: String): String {
        SINGLE_TITLE_RX.find(html)?.let { return cleanName(it.groupValues[1]) }
        TITLE_RX.find(html)?.let { return cleanName(it.groupValues[1]) }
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
        val s = ExtractorKit.percentDecode(t)
        for (rx in SEASON_NUM_RXS) {
            rx.find(" " + s)?.groupValues?.get(1)?.toIntOrNull()
                ?.let { if (it in 1..50) return it }
        }
        for ((w, n) in arOrdinals) {
            if (s.contains("الموسم $w") || s.contains("الموسم$w")) return n
        }
        return null
    }

    private fun resolveHref(href: String, pageUrl: String): String? =
        ExtractorKit.absUrl(href, pageUrl)

    private fun parseSeasons(html: String, pageUrl: String): List<SeasonRef> {
        // Widened container scope (audit 19); whole-document fallback is
        // filtered by the /season/ link shape.
        val scope = ExtractorKit.containerScope(html, "seasons-list")
        data class Raw(val num: Int?, val url: String)
        val raws = mutableListOf<Raw>()
        val seenUrls = mutableSetOf<String>()
        for ((attrs, inner) in ExtractorKit.tagsWithInner(scope, "a")) {
            val href0 = ExtractorKit.attr(attrs, "href") ?: continue
            if (!href0.contains("/season/") || href0.endsWith("/season/")) continue
            val href = resolveHref(href0, pageUrl) ?: continue
            if (!seenUrls.add(href)) continue
            val titleAttr = ExtractorKit.attr(attrs, "title").orEmpty()
            val bt = BOTTOM_TITLE_RX.find(inner)?.groupValues?.get(1).orEmpty()
            val label = "$titleAttr $bt".trim()
            if (isDubbed(label) || isDubbed(href)) continue
            raws.add(Raw(seasonNumFromText("$label $href"), href))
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
        // Dedupe by URL (above), not by number: a distinct season card with
        // a repeated number is kept rather than dropped (audit 20).
        return numbered.mapNotNull { r -> r.num?.let { SeasonRef(it, r.url) } }
            .sortedBy { it.num }
    }

    /**
     * Episode (number?, url) pairs in document order. Unnumbered episodes
     * are kept with a null number (sequential fallback upstream) instead of
     * being dropped (audit 20); dedupe is by URL.
     */
    internal fun parseEpisodeRefs(html: String, pageUrl: String): List<Pair<Int?, String>> {
        val scope = ExtractorKit.containerScope(html, "EpsList")
        val found = LinkedHashMap<String, Pair<Int?, String>>()
        for ((attrs, inner) in ExtractorKit.tagsWithInner(scope, "a")) {
            val href0 = ExtractorKit.attr(attrs, "href") ?: continue
            if (!href0.contains("/episode/") || href0.endsWith("/episode/")) continue
            val href = resolveHref(href0, pageUrl) ?: continue
            val titleAttr = ExtractorKit.attr(attrs, "title").orEmpty()
            val innerText = ExtractorKit.cleanText(inner)
            val label = "$titleAttr $innerText".replace(WS_RX, " ").trim()
            if (isDubbed(label) || isDubbed(href)) continue
            var num = EP_LABEL_RX.find(label)?.groupValues?.get(1)?.toIntOrNull()
            if (num == null) num = ExtractorKit.episodeNumber(innerText, href)
            val key = href.replace(TRAILING_SLASHES_RX, "/")
            if (!found.containsKey(key)) found[key] = num to href
        }
        return found.values.toList()
    }

    private data class ServerEntry(val link: String, val name: String)

    private fun parseServers(watchHtml: String): List<ServerEntry> {
        // Attribute-order independent (audit 18).
        val out = mutableListOf<ServerEntry>()
        for ((attrs, inner) in ExtractorKit.tagsWithInner(watchHtml, "li")) {
            val link = ExtractorKit.attr(attrs, "data-link")?.takeIf { it.isNotBlank() }
                ?: continue
            out += ServerEntry(link, ExtractorKit.cleanText(inner))
        }
        return out
    }

    private fun isVideoTube(s: ServerEntry): Boolean =
        VIDTUBE_RX.containsMatchIn(s.name + " " + s.link)

    private fun isStreamHG(s: ServerEntry): Boolean =
        STREAMHG_RX.containsMatchIn(s.name + " " + s.link)

    private fun isMegaMax(s: ServerEntry): Boolean =
        s.name.contains("megamax", ignoreCase = true) ||
            s.link.contains("megamax", ignoreCase = true)

    // ---------------- small helpers ----------------

    private fun normLink(link: String): String? {
        val t = ExtractorKit.cleanUrl(link)
        if (t.isBlank()) return null
        if (t.startsWith("//")) return "https:$t"
        // Real scheme check: "httpevil…" and file:/content: are rejected.
        return if (ExtractorKit.isHttpUrl(t)) t else null
    }

    internal fun absUrl(f: String?, base: String): String? =
        ExtractorKit.absUrl(f, base)

    private fun extractVideoTubeMaster(embedHtml: String): String? =
        ExtractorKit.findMaster(ExtractorKit.unpackAll(embedHtml))

    private fun hgFileId(embedUrl: String): String? {
        return try {
            val path = java.net.URL(embedUrl).path
            HG_E_RX.find(path)?.groupValues?.get(1)
                ?: HG_EMBED_RX.find(path)?.groupValues?.get(1)
        } catch (e: Exception) {
            null
        }
    }

    private companion object {
        const val UA = ExtractorUa.ANDROID
        const val SEC_CH_UA = "\"Chromium\";v=\"126\", \"Google Chrome\";v=\"126\", \"Not=A?Brand\";v=\"99\""
        const val SEC_CH_UA_PLATFORM = "\"Android\""
        const val LOCALE = "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7"
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        val WS_RX = Regex("""\s+""")
        val SITE_SUFFIX_RX = Regex("""\s*\|\s*ايجي ديد.*$""", RegexOption.IGNORE_CASE)
        val SINGLE_TITLE_RX = Regex(
            """<div[^>]*class="singleTitle"[^>]*>\s*<span>\s*<em>([\s\S]*?)</em>""",
            RegexOption.IGNORE_CASE,
        )
        val TITLE_RX = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
        val BOTTOM_TITLE_RX = Regex(
            """<h1[^>]*class="BottomTitle"[^>]*>([\s\S]*?)</h1>""",
            RegexOption.IGNORE_CASE,
        )
        val EP_LABEL_RX = Regex("""حلقه?\s*(\d+)""")
        val TRAILING_SLASHES_RX = Regex("""/+$""")
        val VIDTUBE_RX = Regex("""vidtube|videotube""", RegexOption.IGNORE_CASE)
        val STREAMHG_RX = Regex("""streamhg|streamwish|hgcloud""", RegexOption.IGNORE_CASE)
        val MAIN_JS_RX = Regex(
            """<script[^>]+src=["'][^"']*main\.js[^"']*["'][^>]*>""",
            RegexOption.IGNORE_CASE,
        )
        val LINKS_BLOCK_RX = Regex("""var\s+links\s*=\s*\{([^}]*)\}""")
        val LINKS_KEY_RXS = listOf("hls2", "hls4", "hls3").map { k ->
            Regex("\"?$k\"?\\s*:\\s*[\"']([^\"']+)[\"']")
        }
        val RESOLUTION_RX = Regex("""RESOLUTION=(\d+)x(\d+)""")
        val DIMENSIONS_RX = Regex("""(\d{3,4})\s*[x×]\s*(\d{3,4})""")
        val BANDWIDTH_RX = Regex("""(?<![A-Z-])BANDWIDTH=(\d+)""")
        val VARIANT_URI_RX = Regex("""URI="([^"]+)"""")
        val HEIGHT_P_RX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
        val HG_E_RX = Regex("""/e/([A-Za-z0-9]+)""")
        val HG_EMBED_RX = Regex("""embed-([A-Za-z0-9]+)\.html""", RegexOption.IGNORE_CASE)
        val SEASON_NUM_RXS = listOf(
            Regex("""الموسم\s*(\d+)"""),
            Regex("""Season\s*(\d+)""", RegexOption.IGNORE_CASE),
            Regex("""[^\w]S0*(\d{1,2})(?!\d)"""),
            Regex("""season-0*(\d{1,2})(?!\d)"""),
        )
        val HG_MIRRORS = listOf(
            "audinifer.com", "hanerix.com", "hglamioz.com", "niramirus.com",
            "playnixes.com", "medixiru.com", "vibuxer.com",
        )
    }
}
