package com.vplyr.extractor

data class SeasonRef(
    val num: Int,
    val pageUrl: String,
    val postId: String? = null,
)

data class EpisodeRef(
    val seasonNum: Int,
    val epNum: Int,
    val pageUrl: String,
)

data class SeriesDescriptor(
    val name: String,
    val seasons: List<SeasonRef>,
)

data class StreamRef(
    val url: String,
    val userAgent: String?,
    val referer: String?,
)

/**
 * One selectable playable server for a single episode (site-internal mirror).
 *
 * [id] is stable within the current episode and is what the UI passes back to
 * [Extractor.resolveStream]; [label] is the human-readable chip text and is
 * also the key used for the saved per-site default (labels are stable across
 * episodes on the same site).
 */
data class ServerOption(
    val id: String,
    val label: String,
)

/** Thrown when the Cloudflare gate was not cleared in time. */
class ChallengeNeeded(val url: String) : Exception("Cloudflare challenge: $url")

/**
 * Thrown when protection re-appears on the very next request right after a
 * successful manual solve — diagnostically different from a plain network
 * error or an unsolved challenge (points at IP/reputation, not the flow).
 */
class ChallengeRecurred(val url: String) : Exception("Cloudflare returned immediately after solve: $url")

/** Executes page-embedded decoder scripts (hidden WebView, wired by the UI layer). */
interface JsExecutor {
    suspend fun executeDecoder(script: String, pageUrl: String): String?

    /** Loads a full page in the hidden browser and returns its HTML (browser-mode fetch). */
    suspend fun loadPage(url: String): String? = null

    /**
     * Browser-mode watch-page fetch: loads the episode page in the hidden
     * browser, submits its View/Watch form (a real browser POST, like the
     * Node script's browser postView), and returns the resulting HTML.
     */
    suspend fun loadWatchPage(url: String): String? = null

    /**
     * Same-origin JSON fetch inside the hidden browser: loads [pageUrl], then
     * runs fetch([apiPath] resolved against location.origin) with [headers]
     * in that page's context (real browser TLS + page cookies) and returns
     * the response body on HTTP 2xx, else null. For header-dependent API
     * endpoints (MegaMax Inertia) that raw HTTP cannot reach post-solve.
     */
    suspend fun fetchJsonViaBrowser(pageUrl: String, apiPath: String, headers: Map<String, String>): String? = null
}

interface Extractor {
    val id: String
    suspend fun describe(pageUrl: String, fetch: Fetcher): SeriesDescriptor
    suspend fun loadSeason(season: SeasonRef, fetch: Fetcher): List<EpisodeRef>

    /**
     * Lists the playable servers/mirrors this site offers for one episode,
     * in the site's preferred order. Empty means "no selector": the UI hides
     * its Server's bar and [resolveStream] keeps its legacy try-all behavior.
     */
    suspend fun listServers(ep: EpisodeRef, fetch: Fetcher): List<ServerOption> = emptyList()

    /**
     * Resolves the stream for one episode. When [serverId] is null the
     * extractor keeps its original contract (try every known server in order);
     * when set, only that server is attempted (the user picked it explicitly).
     */
    suspend fun resolveStream(ep: EpisodeRef, fetch: Fetcher, serverId: String? = null): StreamRef?

    /**
     * Step-by-step trace of the last resolveStream call, for on-screen
     * debugging (empty when the extractor does not support it).
     */
    fun lastTrace(): String = ""
}

fun seasonLabel(name: String, seasonNum: Int): String =
    "$name S" + seasonNum.toString().padStart(2, '0')

fun episodeLabel(name: String, seasonNum: Int, epNum: Int): String =
    seasonLabel(name, seasonNum) + "E" + epNum.toString().padStart(2, '0')

/**
 * Single Android identity for the whole extraction stack (fetch + challenge
 * WebView + playback). A desktop Windows UA from an Android phone is an
 * instant bot signal for Cloudflare — everything must match the real device.
 *
 * TODO(ua-identity): evaluated deriving this UA from the real WebView engine
 * (WebSettings.getDefaultUserAgent, cleaned of "; wv") so Sec-Ch-Ua matches
 * the engine version exactly. NOT applied: it must change the UA expectation
 * in every extractor at once (TopCinema/FaselHD/EgyDead headers + Sec-Ch-Ua +
 * playback UA + both WebViews), otherwise half the stack mismatches and
 * Cloudflare flags the session. Revisit only as one atomic change.
 */
object ExtractorUa {
    const val ANDROID =
        "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/126.0.0.0 Mobile Safari/537.36"
}
