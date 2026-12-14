package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Prepared 2026-12-11 against commit b87d9a5; fixtures verified by regex simulation, not yet run under Gradle.
 *
 * Precondition: KrmzyExtractor.parseSeriesName / parseEpisodeUrls change
 * from `private` to `internal` (same precedent as
 * EgyDeadExtractor.absUrl / masterFromPlayerHtml). No logic changes assumed.
 *
 * Fixtures are synthetic HTML shaped to the regexes the extractor currently
 * expects; every fixture below was checked by simulating those regexes
 * against the fixture before writing the assertion. Replace with saved
 * real pages for stronger regression value.
 *
 * Note for whoever applies this: parseEpisodeUrls currently ends with two
 * consecutive `return` statements (KrmzyExtractor.kt:394-395); the second
 * is unreachable. Harmless, but worth deleting in the same change.
 */
class KrmzyExtractorTest {

    private val ext = KrmzyExtractor()

    @Test
    fun parseSeriesName_stripsTagsAndUnescapesEntities() {
        val html = """<html><body><h1>مسلسل <span>الاختبار</span> &quot;الجزء&quot;</h1></body></html>"""
        assertEquals("مسلسل الاختبار \"الجزء\"", ext.parseSeriesName(html))
    }

    @Test
    fun parseSeriesName_emptyWhenNoHeading() {
        assertEquals("", ext.parseSeriesName("<html><body>no title</body></html>"))
    }

    @Test
    fun parseEpisodeUrls_mergesAbsoluteRelativeAndProxiedSortedByNumber() {
        // The sayyarh url parameter is the base64 of
        // https://krmzy.org/episode/show-episode-3/
        val html = """
            <html><body>
              <a href="https://krmzy.org/episode/show-episode-2/">2</a>
              <a href="/episode/show-episode-1/">1</a>
              <a href="https://krmzy.org/episode/show-episode-1/">duplicate of 1</a>
              <a href="https://sayyarh.com/latest1501?url=aHR0cHM6Ly9rcm16eS5vcmcvZXBpc29kZS9zaG93LWVwaXNvZGUtMy8=">3</a>
            </body></html>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://krmzy.org/episode/show-episode-1/",
                "https://krmzy.org/episode/show-episode-2/",
                "https://krmzy.org/episode/show-episode-3/",
            ),
            ext.parseEpisodeUrls(html),
        )
    }

    @Test
    fun parseEpisodeUrls_emptyWhenNoEpisodeLinks() {
        assertEquals(emptyList<String>(), ext.parseEpisodeUrls("<html><body>none</body></html>"))
    }
}

class KrmzyExtractorFixesTest {

    private val ext = KrmzyExtractor()

    @org.junit.Test
    fun parseEpisodeUrls_mirrorHostAccepted() {
        val html = "<a href=\"https://krmzy-mirror.example/episode/show-episode-2/\">2</a>" +
            "<a href=\"/episode/show-episode-1/\">1</a>"
        org.junit.Assert.assertEquals(
            listOf(
                "https://krmzy-mirror.example/episode/show-episode-1/",
                "https://krmzy-mirror.example/episode/show-episode-2/",
            ),
            ext.parseEpisodeUrls(html, "https://krmzy-mirror.example/series/show/"),
        )
    }

    @org.junit.Test
    fun parseEpisodeUrls_proxiedForeignHostRejected() {
        // base64 of https://evil.example/episode/show-episode-3/
        val b64 = java.util.Base64.getEncoder()
            .encodeToString("https://evil.example/episode/show-episode-3/".toByteArray())
        val html = "<a href=\"https://sayyarh.com/latest1501?url=$b64\">3</a>"
        org.junit.Assert.assertEquals(emptyList<String>(), ext.parseEpisodeUrls(html))
    }

    @org.junit.Test
    fun decodeQesen_urlSafeBase64() {
        val json = "{\"servers\":[],\"codeDaily\":\"x\"}"
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
        val payload = ext.decodeQesen("<a href=\"https://qesen.net/krmzi?post=$b64\">x</a>")
        org.junit.Assert.assertEquals("x", payload?.optString("codeDaily"))
    }
}
