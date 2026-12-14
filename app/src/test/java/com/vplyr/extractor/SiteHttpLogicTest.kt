package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for retry/redirect/cache/header decisions (CI, no Android). */
class SiteHttpLogicTest {

    // --- RetryPolicy ---

    @Test
    fun backoff_growsExponentiallyAndCaps() {
        // random01 = 0.5 -> jitter factor exactly 1.0
        assertEquals(500L, RetryPolicy.backoffMs(0, 0.5))
        assertEquals(1000L, RetryPolicy.backoffMs(1, 0.5))
        assertEquals(2000L, RetryPolicy.backoffMs(2, 0.5))
        assertEquals(RetryPolicy.CAP_MS, RetryPolicy.backoffMs(10, 0.5))
    }

    @Test
    fun backoff_jitterStaysWithinQuarterBand() {
        for (attempt in 0..5) {
            val base = RetryPolicy.backoffMs(attempt, 0.5)
            assertTrue(RetryPolicy.backoffMs(attempt, 0.0) >= base * 3 / 4 - 1)
            assertTrue(RetryPolicy.backoffMs(attempt, 1.0) <= base * 5 / 4 + 1)
        }
    }

    @Test
    fun delay_retryAfterWinsWhenLongerAndIsCapped() {
        assertEquals(30_000L, RetryPolicy.delayMs(0, 30_000L, 0.5))
        assertEquals(500L, RetryPolicy.delayMs(0, 100L, 0.5))
        assertEquals(
            RetryPolicy.RETRY_AFTER_CAP_MS,
            RetryPolicy.delayMs(0, 3_600_000L, 0.5),
        )
        assertEquals(500L, RetryPolicy.delayMs(0, null, 0.5))
    }

    @Test
    fun parseRetryAfter_secondsAndHttpDate() {
        assertEquals(5_000L, RetryPolicy.parseRetryAfterMs("5", 1_000L))
        assertEquals(0L, RetryPolicy.parseRetryAfterMs("-3", 1_000L))
        assertNull(RetryPolicy.parseRetryAfterMs(null, 1_000L))
        assertNull(RetryPolicy.parseRetryAfterMs("soon", 1_000L))
        // Wed, 01 Jan 2025 00:00:10 GMT == 1735689610000 epoch ms
        assertEquals(
            10_000L,
            RetryPolicy.parseRetryAfterMs(
                "Wed, 01 Jan 2025 00:00:10 GMT", 1_735_689_600_000L,
            ),
        )
    }

    // --- Redirects ---

    @Test
    fun redirects_only3xxCount() {
        assertTrue(Redirects.isRedirect(301))
        assertTrue(Redirects.isRedirect(302))
        assertTrue(Redirects.isRedirect(303))
        assertTrue(Redirects.isRedirect(307))
        assertTrue(Redirects.isRedirect(308))
        assertFalse(Redirects.isRedirect(200))
        assertFalse(Redirects.isRedirect(404))
        assertFalse(Redirects.isRedirect(304))
    }

    @Test
    fun redirects_only303ConvertsPostToGet() {
        assertEquals("GET", Redirects.nextMethod(303, "POST"))
        // Server.php flows depend on the form body surviving these.
        assertEquals("POST", Redirects.nextMethod(301, "POST"))
        assertEquals("POST", Redirects.nextMethod(302, "POST"))
        assertEquals("POST", Redirects.nextMethod(307, "POST"))
        assertEquals("POST", Redirects.nextMethod(308, "POST"))
        assertEquals("HEAD", Redirects.nextMethod(303, "HEAD"))
        assertEquals("GET", Redirects.nextMethod(302, "GET"))
    }

    @Test
    fun resolve_relativeReferencesAgainstBase() {
        val base = "https://site.example/watch/ep1?x=1"
        assertEquals(
            "https://site.example/watch/ep2",
            Redirects.resolve(base, "ep2"),
        )
        assertEquals(
            "https://site.example/other",
            Redirects.resolve(base, "/other"),
        )
        assertEquals(
            "https://cdn.example/a",
            Redirects.resolve(base, "//cdn.example/a"),
        )
        assertEquals(
            "https://site.example/watch/ep1?y=2",
            Redirects.resolve(base, "?y=2"),
        )
        assertEquals(
            "https://other.example/z",
            Redirects.resolve(base, "https://other.example/z"),
        )
        assertNull(Redirects.resolve(base, null))
        assertNull(Redirects.resolve(base, "  "))
        assertNull(Redirects.resolve(base, "file:///etc/passwd"))
        assertNull(Redirects.resolve(base, "intent://scan#Intent;scheme=zxing;end"))
    }

    // --- Page cache key ---

    @Test
    fun cacheKey_apiHeadersChangeIdentityNavHeadersDoNot() {
        val url = "https://site.example/watch/ep1"
        val nav = mapOf(
            "User-Agent" to "UA",
            "Accept" to "text/html,application/xhtml+xml",
            "Accept-Language" to "ar",
            "Sec-Fetch-Site" to "none",
            "Referer" to "https://site.example/",
        )
        // Seeded solved page (no headers) matches the nav fetch.
        assertEquals(PageCacheKey.of(url, emptyMap()), PageCacheKey.of(url, nav))
        val inertia = nav + mapOf(
            "Accept" to "application/json, text/html, */*",
            "X-Inertia" to "true",
            "X-Inertia-Partial-Data" to "streams",
        )
        assertTrue(PageCacheKey.of(url, inertia) != PageCacheKey.of(url, nav))
        val inertiaOther = inertia + ("X-Inertia-Partial-Data" to "other")
        assertTrue(PageCacheKey.of(url, inertiaOther) != PageCacheKey.of(url, inertia))
        // Header name case does not matter.
        assertEquals(
            PageCacheKey.of(url, mapOf("x-inertia" to "true")),
            PageCacheKey.of(url, mapOf("X-Inertia" to "true")),
        )
    }

    // --- BoundedPageCache ---

    @Test
    fun cache_lruEvictsByEntriesAndBytesAndHonoursTtl() {
        val cache = BoundedPageCache(maxEntries = 2, maxBytes = 1_000_000)
        cache.put("a\nnav", "A", 0L)
        cache.put("b\nnav", "B", 0L)
        assertEquals("A", cache.get("a\nnav", 90_000L, 1_000L)) // a now MRU
        cache.put("c\nnav", "C", 0L)
        assertNull(cache.get("b\nnav", 90_000L, 1_000L))
        assertEquals("A", cache.get("a\nnav", 90_000L, 1_000L))
        assertNull(cache.get("a\nnav", 90_000L, 200_000L)) // TTL expired

        val bytes = BoundedPageCache(maxEntries = 100, maxBytes = 100L)
        bytes.put("a\nnav", "x".repeat(40), 0L) // ~80 bytes
        bytes.put("b\nnav", "y".repeat(40), 0L)
        assertNull(bytes.get("a\nnav", 90_000L, 1_000L))
        assertEquals(1, bytes.size())
        // A single oversize page is never stored.
        bytes.put("big\nnav", "z".repeat(200), 0L)
        assertNull(bytes.get("big\nnav", 90_000L, 1_000L))
    }

    @Test
    fun cache_dropUrlRemovesAllHeaderVariantsOnly() {
        val cache = BoundedPageCache()
        val url = "https://site.example/watch/ep1"
        cache.put(PageCacheKey.of(url, emptyMap()), "page", 0L)
        cache.put(PageCacheKey.of(url, mapOf("X-Inertia" to "true")), "json", 0L)
        cache.put(PageCacheKey.of("$url/2", emptyMap()), "other", 0L)
        cache.dropUrl(url)
        assertNull(cache.get(PageCacheKey.of(url, emptyMap()), 90_000L, 1_000L))
        assertNull(
            cache.get(PageCacheKey.of(url, mapOf("X-Inertia" to "true")), 90_000L, 1_000L),
        )
        assertEquals(
            "other",
            cache.get(PageCacheKey.of("$url/2", emptyMap()), 90_000L, 1_000L),
        )
    }

    // --- FetchHeaders / FetchLog ---

    @Test
    fun secFetchSite_rewrittenFromRefererOnly() {
        val url = "https://site.example/watch/ep1"
        fun site(headers: Map<String, String>) =
            FetchHeaders.adjusted(url, headers)["Sec-Fetch-Site"]
        assertEquals(
            "same-origin",
            site(mapOf("Sec-Fetch-Site" to "none", "Referer" to "https://site.example/")),
        )
        assertEquals(
            "same-site",
            site(mapOf("Sec-Fetch-Site" to "none", "Referer" to "https://www.site.example/")),
        )
        assertEquals(
            "cross-site",
            site(mapOf("Sec-Fetch-Site" to "none", "Referer" to "https://else.example/")),
        )
        // No Referer: typed-URL navigation, "none" is correct.
        assertEquals("none", site(mapOf("Sec-Fetch-Site" to "none")))
        // Already-correct values pass through untouched.
        assertEquals(
            "same-origin",
            site(mapOf("Sec-Fetch-Site" to "same-origin", "Referer" to "https://else.example/")),
        )
    }

    @Test
    fun redactUrl_stripsQueryAndFragment() {
        assertEquals(
            "https://cdn.example/master.m3u8",
            FetchLog.redactUrl("https://cdn.example/master.m3u8?token=secret#frag"),
        )
    }
}
