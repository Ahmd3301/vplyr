package com.vplyr.extractor

/** Cloudflare challenge signals (ported from exFaselHD isCloudflareChallenge). */
object CloudflareGate {
    /**
     * @param minExpectedLength optional caller-context floor: when the caller
     * expects a full site page (never a tiny API/snippet response), a body
     * shorter than this is treated as an incomplete/rejected response even if
     * it matches no known text. This guards against silent failures when
     * Cloudflare changes its interstitial wording. It is deliberately opt-in
     * per call site (NOT a global rule) to avoid returning to the old
     * false-positive problem on legitimately small responses.
     */
    fun isChallenge(
        body: String?,
        code: Int,
        server: String?,
        cfMitigated: Boolean,
        minExpectedLength: Int? = null,
    ): Boolean {
        if (code == 403 || code == 503) {
            if (server?.contains("cloudflare", ignoreCase = true) == true) return true
            if (cfMitigated) return true
        }
        if (body.isNullOrEmpty()) return false
        if (minExpectedLength != null && body.length < minExpectedLength) return true
        return body.contains("Just a moment") ||
            body.contains("Performing security verification") ||
            body.contains("Attention Required! | Cloudflare") ||
            body.contains("Enable JavaScript and cookies to continue")
    }

    fun titleLooksChallenged(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        return title.contains("Just a moment", ignoreCase = true) ||
            title.contains("Attention Required", ignoreCase = true) ||
            title.contains("Verify you are human", ignoreCase = true)
    }
}
