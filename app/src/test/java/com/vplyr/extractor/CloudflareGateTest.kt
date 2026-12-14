package com.vplyr.extractor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for challenge detection (CI, no Android). */
class CloudflareGateTest {

    private val realPage = "<html><head><title>Episode 1</title></head><body>" +
        "x".repeat(5000) + "</body></html>"

    @Test
    fun cfMitigatedChallengeValue_isDecisiveAtAnyCode() {
        assertTrue(CloudflareGate.isChallenge(realPage, 200, "cloudflare", "challenge"))
        assertTrue(CloudflareGate.isChallenge(realPage, 403, null, "challenge"))
        assertTrue(CloudflareGate.isStrongChallenge(200, null, "challenge"))
        // Other values do not prove a challenge on their own.
        assertFalse(CloudflareGate.isChallenge(realPage, 200, "cloudflare", ""))
    }

    @Test
    fun blockedCodeWithCloudflareSignals_isChallenge() {
        assertTrue(CloudflareGate.isChallenge("", 403, "cloudflare", null as String?))
        assertTrue(CloudflareGate.isChallenge(realPage, 503, "cloudflare", null as String?))
        assertTrue(CloudflareGate.isChallenge(realPage, 403, null, ""))
        // A plain origin 403 is not a Cloudflare challenge.
        assertFalse(CloudflareGate.isChallenge(realPage, 403, "nginx", null as String?))
        assertFalse(CloudflareGate.isStrongChallenge(403, "nginx", null))
    }

    @Test
    fun knownTextAndTitleSignals_stillDetected() {
        assertTrue(
            CloudflareGate.isChallenge(
                "<html>Just a moment...</html>", 200, null, null as String?,
            ),
        )
        assertTrue(
            CloudflareGate.isChallenge(
                "<html><head><title>Verify you are human</title></head>" +
                    "<body>" + "x".repeat(5000) + "</body></html>",
                200, null, null as String?,
            ),
        )
        assertTrue(CloudflareGate.titleLooksChallenged("Checking your browser"))
        assertFalse(CloudflareGate.titleLooksChallenged("Episode 1 - Site"))
    }

    @Test
    fun shortLegitPage_isNotChallengeWithoutCorroboration() {
        val short = "<html><head><title>OK</title></head><body>hi</body></html>"
        assertFalse(
            CloudflareGate.isChallenge(
                short, 200, null, null as String?, minExpectedLength = 2000,
            ),
        )
        // Corroboration: Cloudflare server header on a short body.
        assertTrue(
            CloudflareGate.isChallenge(
                short, 200, "cloudflare", null as String?, minExpectedLength = 2000,
            ),
        )
        // Corroboration: challenge-platform marker in a short body.
        assertTrue(
            CloudflareGate.isChallenge(
                "<script src=\"/cdn-cgi/challenge-platform/x.js\"></script>",
                200, null, null as String?, minExpectedLength = 2000,
            ),
        )
        // Corroboration: expected site marker missing from a short body.
        assertTrue(
            CloudflareGate.isChallenge(
                short, 200, null, null as String?,
                minExpectedLength = 2000,
                expectedMarkers = listOf("data-link"),
            ),
        )
        assertFalse(
            CloudflareGate.isChallenge(
                "<ul><li data-link=\"x\"></li></ul>", 200, null, null as String?,
                minExpectedLength = 2000,
                expectedMarkers = listOf("data-link"),
            ),
        )
    }

    @Test
    fun emptyBody_onlyCountsWithFloorOn2xx() {
        assertTrue(
            CloudflareGate.isChallenge("", 200, null, null as String?, minExpectedLength = 2000),
        )
        assertFalse(CloudflareGate.isChallenge("", 200, null, null as String?))
        assertFalse(
            CloudflareGate.isChallenge("", 500, null, null as String?, minExpectedLength = 2000),
        )
    }

    @Test
    fun booleanOverload_keepsLegacySemantics() {
        assertTrue(CloudflareGate.isChallenge(realPage, 403, null, true))
        assertFalse(CloudflareGate.isChallenge(realPage, 200, null, true))
        assertFalse(
            CloudflareGate.isChallenge(
                "<html>short</html>", 200, null, false, minExpectedLength = 2000,
            ),
        )
    }
}
