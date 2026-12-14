package com.vplyr.extractor

/** Cloudflare challenge signals (ported from exFaselHD isCloudflareChallenge). */
object CloudflareGate {

    /**
     * @param cfMitigatedValue raw `cf-mitigated` response header value, when
     * the caller has response headers. Cloudflare sets `cf-mitigated:
     * challenge` on responses that served an interstitial — the strongest
     * signal available, trusted regardless of status code (managed
     * challenges are not always 403/503). Null when unknown (browser HTML).
     * @param minExpectedLength optional caller-context floor: the caller
     * expects a full site page, never a tiny API/snippet response. A body
     * shorter than this is treated as challenged ONLY with a corroborating
     * signal (Cloudflare server header, any cf-mitigated header, challenge
     * title/text/platform marker, 403/503, or a missing expected marker) —
     * a legitimately short page must not trigger a pointless manual solve.
     * A completely empty body with a floor set still counts: that is a
     * failed load, not a page.
     * @param expectedMarkers substrings a genuine page from this caller
     * always contains (e.g. a server-list marker). When supplied and none
     * is present in a short body, that absence corroborates a challenge
     * even if Cloudflare changed its interstitial wording. Opt-in per call
     * site; existing callers pass none.
     */
    fun isChallenge(
        body: String?,
        code: Int,
        server: String?,
        cfMitigatedValue: String?,
        minExpectedLength: Int? = null,
        expectedMarkers: List<String> = emptyList(),
    ): Boolean {
        if (cfMitigatedValue?.trim()?.equals("challenge", ignoreCase = true) == true) return true
        val cfServer = server?.contains("cloudflare", ignoreCase = true) == true
        val blockedCode = code == 403 || code == 503
        if (blockedCode && (cfServer || cfMitigatedValue != null)) return true
        if (body.isNullOrEmpty()) return minExpectedLength != null && code in 200..299
        if (hasChallengeText(body)) return true
        if (titleLooksChallenged(titleOf(body))) return true
        if (minExpectedLength != null && body.length < minExpectedLength) {
            val corroborated = cfServer || cfMitigatedValue != null || blockedCode ||
                body.contains("/cdn-cgi/challenge-platform/") ||
                (expectedMarkers.isNotEmpty() && expectedMarkers.none { body.contains(it) })
            if (corroborated) return true
        }
        return false
    }

    /**
     * Boolean-flag form kept for existing callers. [cfMitigated] means some
     * cf-mitigated / cf-chl-outcome header was present; without its value it
     * corroborates but does not alone prove a challenge on a 200.
     */
    fun isChallenge(
        body: String?,
        code: Int,
        server: String?,
        cfMitigated: Boolean,
        minExpectedLength: Int? = null,
    ): Boolean = isChallenge(
        body, code, server,
        cfMitigatedValue = if (cfMitigated) "" else null,
        minExpectedLength = minExpectedLength,
    )

    /**
     * True when the response is unambiguously a Cloudflare interstitial, so
     * retrying the identical raw request can only burn IP reputation — the
     * caller should go straight to the browser/manual-solve path. Weak
     * signals (short body, text match on a 200) return false and may earn
     * one backed-off raw retry.
     */
    fun isStrongChallenge(code: Int, server: String?, cfMitigatedValue: String?): Boolean {
        if (cfMitigatedValue?.trim()?.equals("challenge", ignoreCase = true) == true) return true
        if (code != 403 && code != 503) return false
        return server?.contains("cloudflare", ignoreCase = true) == true ||
            cfMitigatedValue != null
    }

    private fun hasChallengeText(body: String): Boolean =
        body.contains("Just a moment") ||
            body.contains("Performing security verification") ||
            body.contains("Attention Required! | Cloudflare") ||
            body.contains("Enable JavaScript and cookies to continue")

    /** First <title> text, bounded scan (titles live in the head). */
    internal fun titleOf(body: String): String? {
        val head = if (body.length > 8192) body.substring(0, 8192) else body
        val open = head.indexOf("<title", ignoreCase = true)
        if (open < 0) return null
        val start = head.indexOf('>', open)
        if (start < 0) return null
        val end = head.indexOf("</title>", start, ignoreCase = true)
        if (end < 0) return null
        return head.substring(start + 1, end).trim()
    }

    fun titleLooksChallenged(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        return title.contains("Just a moment", ignoreCase = true) ||
            title.contains("Attention Required", ignoreCase = true) ||
            title.contains("Verify you are human", ignoreCase = true) ||
            title.contains("Checking your browser", ignoreCase = true)
    }
}
