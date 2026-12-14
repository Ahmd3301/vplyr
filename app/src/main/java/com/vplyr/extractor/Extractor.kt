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

/**
 * The hidden browser exists but no WebView is attached yet (activity still
 * starting, or the renderer died and is being recreated). This is a
 * transient readiness state, NOT a site/challenge failure: callers wait and
 * retry once instead of surfacing a dead-end "Browser unavailable".
 */
class BrowserNotReadyException :
    Exception("المتصفح الداخلي لسه بيجهز، حاول تاني بعد لحظات")

/** The hidden browser was ready but the page load itself failed/timed out. */
class BrowserLoadException(url: String) :
    Exception("تعذر تحميل الصفحة في المتصفح الداخلي: ${FetchLog.redactUrl(url)}")

/**
 * Pure readiness state machine for the hidden browser: attached generations
 * only ever move forward, a detach of a stale view never clears a newer
 * attachment, and every render-process death requests exactly one recreate.
 * Kept Android-free so it is unit-testable.
 */
class BrowserReadiness {
    private var nextGeneration: Int = 0
    var currentGeneration: Int = 0
        private set
    var recreateRequests: Int = 0
        private set
    val isReady: Boolean get() = currentGeneration > 0

    fun onAttach(): Int {
        currentGeneration = ++nextGeneration
        return currentGeneration
    }

    /** Returns true when [generation] was the live attachment. */
    fun onDetach(generation: Int): Boolean {
        if (generation == 0 || generation != currentGeneration) return false
        currentGeneration = 0
        return true
    }

    fun onRenderProcessGone(generation: Int): Boolean {
        if (!onDetach(generation)) return false
        recreateRequests++
        return true
    }
}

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

/**
 * Classified extraction failure shared by the extractors (audit 9), modelled
 * on EgyDeadFailure. [message] is the user-facing Arabic text: PlayerViewModel
 * already surfaces exception messages in its error UI and catches generic
 * Exception around describe/loadSeason/resolveStream, so throwing this
 * instead of returning null is safe there and far more diagnosable than the
 * old "everything is null" contract. [detail] carries the technical reason
 * (query strings/tokens must already be redacted by the caller).
 */
class ExtractionFailure(
    val kind: Kind,
    message: String,
    val detail: String = "",
) : Exception(message) {
    enum class Kind {
        NETWORK, NO_SERVERS, PARSE_FAILED, ALL_SERVERS_FAILED,
        SELECTED_SERVER_MISSING, SELECTED_SERVER_FAILED, NOT_FOUND,
    }

    companion object {
        fun network(detail: String) = ExtractionFailure(
            Kind.NETWORK,
            "تعذّر الوصول للصفحة (شبكة/HTTP).",
            detail,
        )

        fun noServers(detail: String = "") = ExtractionFailure(
            Kind.NO_SERVERS,
            "لا توجد سيرفرات متاحة في صفحة الحلقة.",
            detail,
        )

        fun parseFailed(detail: String = "") = ExtractionFailure(
            Kind.PARSE_FAILED,
            "تعذّر فهم بنية الصفحة — ربما تغيّر قالب الموقع.",
            detail,
        )

        fun allServersFailed(detail: String) = ExtractionFailure(
            Kind.ALL_SERVERS_FAILED,
            "السيرفر غير متاح — فشلت كل السيرفرات.",
            detail,
        )

        fun selectedServerMissing(label: String = "") = ExtractionFailure(
            Kind.SELECTED_SERVER_MISSING,
            if (label.isBlank()) {
                "السيرفر المختار غير موجود في هذه الحلقة."
            } else {
                "السيرفر المختار «$label» غير موجود في هذه الحلقة."
            },
        )

        fun selectedServerFailed(label: String, detail: String) = ExtractionFailure(
            Kind.SELECTED_SERVER_FAILED,
            "تعذّر تشغيل السيرفر المختار «$label» — جرّب سيرفرًا آخر من قائمة Server's.",
            detail,
        )

        fun notFound(message: String, detail: String = "") =
            ExtractionFailure(Kind.NOT_FOUND, message, detail)
    }
}
