package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prepared 2026-12-11 against commit b87d9a5; fixtures verified by regex simulation, not yet run under Gradle.
 *
 * Precondition: FaselHdExtractor.parseName / parsePlayerUrls /
 * parseEpisodeLinks / parseSeasonList change from `private` to `internal`
 * (same precedent as EgyDeadExtractor.absUrl / masterFromPlayerHtml).
 * No logic changes are assumed.
 *
 * Fixtures are synthetic HTML shaped to the regexes the extractor currently
 * expects; replace with saved real pages for stronger regression value.
 */
class FaselHdExtractorTest {

    private val ext = FaselHdExtractor()

    @Test
    fun parseEpisodeLinks_readsStandardEpisodesPath() {
        val html = """
            <html><body>
              <a href="https://faselhd.example/episodes/show-ep1/">الحلقة 1</a>
              <a href="https://faselhd.example/episodes/show-ep2/">الحلقة 2</a>
            </body></html>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://faselhd.example/episodes/show-ep1/",
                "https://faselhd.example/episodes/show-ep2/",
            ),
            ext.parseEpisodeLinks(html),
        )
    }

    @Test
    fun parseEpisodeLinks_fallsBackToAsianEpisodesPath() {
        val html = """
            <html><body>
              <a href="https://faselhd.example/asian-episodes/show-ep1/">الحلقة 1</a>
            </body></html>
        """.trimIndent()
        assertEquals(
            listOf("https://faselhd.example/asian-episodes/show-ep1/"),
            ext.parseEpisodeLinks(html),
        )
    }

    @Test
    fun parseEpisodeLinks_emptyWhenNoEpisodeAnchors() {
        assertTrue(ext.parseEpisodeLinks("<html><body>no links</body></html>").isEmpty())
    }

    @Test
    fun parseSeasonList_pairsSeasonNumbersWithPostIds() {
        val html = """
            <html><body>
              <div class="title">موسم 1</div>
              <div onclick="window.location.href='/?p=101'">x</div>
              <div class="title">موسم 2</div>
              <div onclick="window.location.href='/?p=202'">x</div>
            </body></html>
        """.trimIndent()
        val seasons = ext.parseSeasonList(html)
        assertEquals(2, seasons.size)
        assertEquals(1, seasons[0].num)
        assertEquals("101", seasons[0].postId)
        assertEquals(2, seasons[1].num)
        assertEquals("202", seasons[1].postId)
    }

    @Test
    fun parsePlayerUrls_readsIframeAssignmentAndVideoPlayerSrc() {
        val html = """
            <html><body>
              <script>player_iframe.location.href = 'https://player.example/embed/1';</script>
              <iframe data-src="https://player.example/video_player/2"></iframe>
            </body></html>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://player.example/embed/1",
                "https://player.example/video_player/2",
            ),
            ext.parsePlayerUrls(html),
        )
    }

    @Test
    fun parseName_cleansArabicTitleNoise() {
        val html = "<html><body><h1>مسلسل الاختبار الحلقة 3 مترجم</h1></body></html>"
        assertEquals("الاختبار", ext.parseName(html))
    }

    @Test
    fun parseName_unknownWhenNoTitlePresent() {
        assertEquals("Unknown", ext.parseName("<html><body></body></html>"))
    }
}

class FaselHdExtractorFixesTest {

    private val ext = FaselHdExtractor()

    @org.junit.Test
    fun parseSeasonList_strayTitleDoesNotShiftPairing() {
        // A stray "موسم 9" heading far from any card must not pair with the
        // first onclick and shift every season (audit 20).
        val filler = "x".repeat(5000)
        val html = "<div class=\"title\">موسم 9</div>$filler" +
            "<div onclick=\"window.location.href='/?p=999'\">stray</div>" +
            "<div class=\"title\">موسم 1</div>" +
            "<div onclick=\"window.location.href='/?p=101'\">x</div>" +
            "<div class=\"title\">موسم 2</div>" +
            "<div onclick='window.location.href=\"/?p=202\"'>x</div>"
        val seasons = ext.parseSeasonList(html)
        org.junit.Assert.assertEquals(listOf(1, 2), seasons.map { it.num })
        org.junit.Assert.assertEquals(listOf("101", "202"), seasons.map { it.postId })
    }

    @org.junit.Test
    fun parsePlayerUrls_signedUrlPlusPreserved() {
        val html = "<script>player_iframe.location.href = " +
            "'https://player.example/embed/1?sig=a+b%2Fc';</script>"
        org.junit.Assert.assertEquals(
            listOf("https://player.example/embed/1?sig=a+b%2Fc"),
            ext.parsePlayerUrls(html),
        )
    }

    @org.junit.Test
    fun parseEpisodeLinks_numberFromAnchorNotPosition() {
        val html = "<a href=\"https://faselhd.example/episodes/show-ep10/\">الحلقة 10</a>" +
            "<a href=\"https://faselhd.example/episodes/show-ep2/\">الحلقة 2</a>"
        org.junit.Assert.assertEquals(
            listOf(
                "https://faselhd.example/episodes/show-ep2/",
                "https://faselhd.example/episodes/show-ep10/",
            ),
            ext.parseEpisodeLinks(html),
        )
    }
}
