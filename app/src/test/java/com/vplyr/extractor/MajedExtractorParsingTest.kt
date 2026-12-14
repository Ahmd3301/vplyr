package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * Parsing tests for MajedExtractor's pure helpers. Fixtures are generated
 * from the shapes the current regexes expect (same approach as the other
 * extractor tests); they pin current behavior, not live-site HTML.
 */
class MajedExtractorParsingTest {

    // ---- extractMk ----

    @Test
    fun extractMkReadsMkParam() {
        assertEquals("abc123", MajedExtractor.extractMk("https://majed-koora.live/watch?mk=abc123"))
    }

    @Test
    fun extractMkPrefersMkOverLaterParams() {
        assertEquals("zz9", MajedExtractor.extractMk("https://majed-koora.live/watch?x=1&mk=zz9&id=5"))
    }

    @Test
    fun extractMkFallsBackToKeyThenM() {
        assertEquals("k9", MajedExtractor.extractMk("https://majed-koora.live/watch?key=k9&m=m7"))
        assertEquals("m7", MajedExtractor.extractMk("https://majed-koora.live/watch?m=m7"))
    }

    @Test
    fun extractMkThrowsWithoutToken() {
        try {
            MajedExtractor.extractMk("https://majed-koora.live/watch?id=5")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            // expected: no mk/key/m token in the watch url
        }
    }

    // ---- parsePlayerToken ----

    @Test
    fun parsePlayerTokenNameFirstMeta() {
        val html = """<meta name="majed-player-authorization" content="tok-name-first">"""
        assertEquals("tok-name-first", MajedExtractor.parsePlayerToken(html))
    }

    @Test
    fun parsePlayerTokenContentFirstMeta() {
        val html = """<meta content="tok-content-first" name="majed-player-authorization">"""
        assertEquals("tok-content-first", MajedExtractor.parsePlayerToken(html))
    }

    @Test
    fun parsePlayerTokenSingleQuotes() {
        val html = """<meta name='majed-player-authorization' content='tok-single'>"""
        assertEquals("tok-single", MajedExtractor.parsePlayerToken(html))
    }

    @Test
    fun parsePlayerTokenAbsentReturnsNull() {
        assertNull(MajedExtractor.parsePlayerToken("<html><head><title>match</title></head></html>"))
    }

    // ---- streamEndpoint ----

    @Test
    fun streamEndpointVersionedPlayerPath() {
        assertEquals(
            "https://player.majed-koora.live/v2/api/stream.php",
            MajedExtractor.streamEndpoint("https://player.majed-koora.live/v2/"),
        )
        assertEquals(
            "https://player.majed-koora.live/v2/api/stream.php",
            MajedExtractor.streamEndpoint("https://player.majed-koora.live/v2"),
        )
    }

    @Test
    fun streamEndpointRootPlayerPath() {
        assertEquals(
            "https://player.majed-koora.live/api/stream.php",
            MajedExtractor.streamEndpoint("https://player.majed-koora.live/"),
        )
    }

    @Test
    fun streamEndpointFallsBackWhenPlayerUrlMissing() {
        assertEquals(
            "https://player.majed-koora.live/v2/api/stream.php",
            MajedExtractor.streamEndpoint(null),
        )
        assertEquals(
            "https://player.majed-koora.live/v2/api/stream.php",
            MajedExtractor.streamEndpoint(""),
        )
    }
}

class MajedExtractorFixesTest {

    @org.junit.Test
    fun streamEndpoint_playerPhpFileResolvesAgainstDirectory() {
        org.junit.Assert.assertEquals(
            "https://player.majed-koora.live/api/stream.php",
            MajedExtractor.streamEndpoint("https://player.majed-koora.live/player.php?id=9"),
        )
        org.junit.Assert.assertEquals(
            "https://player.majed-koora.live/v2/api/stream.php",
            MajedExtractor.streamEndpoint("https://player.majed-koora.live/v2/player.php"),
        )
    }

    @org.junit.Test
    fun riyadhDateWindow_todayYesterdayTomorrow() {
        // 2026-12-14T21:30:00Z is 2026-12-15 00:30 in Riyadh (UTC+3).
        val nowMs = java.time.Instant.parse("2026-12-14T21:30:00Z").toEpochMilli()
        org.junit.Assert.assertEquals(
            listOf("2026-12-15", "2026-12-14", "2026-12-16"),
            MajedExtractor.riyadhDateWindow(nowMs),
        )
    }

    @org.junit.Test
    fun extractMk_entityAndPercentDecoded() {
        org.junit.Assert.assertEquals(
            "a+b",
            MajedExtractor.extractMk("https://majed-koora.live/watch?x=1&amp;mk=a%2Bb"),
        )
    }
}
