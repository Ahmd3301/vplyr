package com.vplyr.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for WebView navigation restriction (CI, no Android). */
class WebViewNavPolicyTest {

    @Test
    fun schemeAllowlist_httpsAndAboutBlankOnly() {
        assertTrue(WebViewNavPolicy.isSchemeAllowed("https://site.example/watch"))
        assertTrue(WebViewNavPolicy.isSchemeAllowed("about:blank"))
        assertFalse(WebViewNavPolicy.isSchemeAllowed("http://site.example/watch"))
        assertFalse(WebViewNavPolicy.isSchemeAllowed("file:///etc/passwd"))
        assertFalse(WebViewNavPolicy.isSchemeAllowed("content://com.example/x"))
        assertFalse(WebViewNavPolicy.isSchemeAllowed("intent://scan#Intent;scheme=zxing;end"))
        assertFalse(WebViewNavPolicy.isSchemeAllowed("javascript:alert(1)"))
        assertFalse(WebViewNavPolicy.isSchemeAllowed("data:text/html,hi"))
        assertFalse(WebViewNavPolicy.isSchemeAllowed(null))
        assertFalse(WebViewNavPolicy.isSchemeAllowed(""))
    }

    @Test
    fun challengePolicy_pinsHostAndAllowsCloudflare() {
        val host = "topcinema.io"
        assertTrue(
            WebViewNavPolicy.isAllowedForChallenge("https://topcinema.io/watch", host),
        )
        assertTrue(
            WebViewNavPolicy.isAllowedForChallenge("https://web.topcinema.io/watch", host),
        )
        // Sibling subdomain via same registrable domain (canonical redirects).
        assertTrue(
            WebViewNavPolicy.isAllowedForChallenge(
                "https://www.topcinema.io/watch", "web.topcinema.io",
            ),
        )
        assertTrue(
            WebViewNavPolicy.isAllowedForChallenge(
                "https://challenges.cloudflare.com/cdn-cgi/challenge-platform/x", host,
            ),
        )
        assertFalse(
            WebViewNavPolicy.isAllowedForChallenge("https://evil.example/phish", host),
        )
        assertFalse(
            WebViewNavPolicy.isAllowedForChallenge("https://topcinema.io.evil.example/", host),
        )
        assertFalse(
            WebViewNavPolicy.isAllowedForChallenge("http://topcinema.io/watch", host),
        )
        assertTrue(WebViewNavPolicy.isAllowedForChallenge("about:blank", host))
    }
}
