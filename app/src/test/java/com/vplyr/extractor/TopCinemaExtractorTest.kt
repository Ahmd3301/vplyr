package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prepared 2026-12-11 against commit b87d9a5; fixtures verified by regex simulation, not yet run under Gradle.
 *
 * Preconditions (visibility only, no logic changes):
 *  - TopCinemaExtractor.parseName / parseSeasons / parseEpisodes /
 *    parseWatchServers / extractMaster change from `private` to `internal`
 *    (same precedent as EgyDeadExtractor.absUrl / masterFromPlayerHtml).
 *  - The nested `ServerEntry` data class also becomes `internal`, because
 *    parseWatchServers returns it; an internal function cannot expose a
 *    private return type.
 *
 * Fixtures are synthetic HTML shaped to the regexes the extractor currently
 * expects; every fixture below was checked by simulating those regexes
 * against the fixture before writing the assertion. Replace with saved
 * real pages for stronger regression value.
 */
class TopCinemaExtractorTest {

    private val ext = TopCinemaExtractor()

    @Test
    fun parseName_readsPostTitleAndStripsSiteSuffix() {
        val html = """
            <html><body>
              <h1 class="post-title"><a href="https://topcinema.io/series/x/">الاختبار - توب سينما</a></h1>
            </body></html>
        """.trimIndent()
        assertEquals("الاختبار", ext.parseName(html))
    }

    @Test
    fun parseSeasons_sortsByNumberAndDedupesByUrlNotNumber() {
        val html = """
            <html><body>
              <section class="allseasonss">
                <a href="https://topcinema.io/series/show-season-2/"><div class="epnum">2</div><h3 class="title">الموسم الثاني</h3></a>
                <a href="https://topcinema.io/series/show-season-1/"><div class="epnum">1</div><h3 class="title">الموسم الأول</h3></a>
                <a href="https://topcinema.io/series/show-season-1-alt/"><div class="epnum">1</div></a>
              </section>
            </body></html>
        """.trimIndent()
        val seasons = ext.parseSeasons(html)
        // Dedupe is by URL: the distinct season-1-alt card is kept (audit 20).
        assertEquals(listOf(1, 1, 2), seasons.map { it.num })
        assertEquals("https://topcinema.io/series/show-season-1/", seasons[0].pageUrl)
        assertEquals("https://topcinema.io/series/show-season-2/", seasons[2].pageUrl)
    }

    @Test
    fun parseEpisodes_sortsByNumberAndExcludesCategoryAndSeriesLinks() {
        val html = """
            <html><body>
              <section class="allepcont">
                <a href="https://topcinema.io/episode/show-episode-2/">الحلقة 2</a>
                <a href="/episode/show-episode-1/">الحلقة 1</a>
                <a href="https://topcinema.io/category/drama/">دراما</a>
                <a href="https://topcinema.io/series/other-show/">مسلسل آخر</a>
                <a href="https://topcinema.io/episode/show-episode-3/">الحلقة 3</a>
              </section>
            </body></html>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://web.topcinema.io/episode/show-episode-1/",
                "https://topcinema.io/episode/show-episode-2/",
                "https://topcinema.io/episode/show-episode-3/",
            ),
            ext.parseEpisodes(html),
        )
    }

    @Test
    fun parseEpisodes_emptyWhenNoEpisodeSection() {
        assertTrue(ext.parseEpisodes("<html><body>no episodes</body></html>").isEmpty())
    }

    @Test
    fun parseWatchServers_readsIdIndexAndName() {
        val watchHtml = """
            <ul>
              <li data-id="11" data-server="1"><span>سيرفر 1</span></li>
              <li data-id="22" data-server="2"><span> سيرفر 2 </span></li>
            </ul>
        """.trimIndent()
        val servers = ext.parseWatchServers(watchHtml)
        assertEquals(2, servers.size)
        assertEquals("11", servers[0].id)
        assertEquals("1", servers[0].idx)
        assertEquals("سيرفر 1", servers[0].name)
        assertEquals("22", servers[1].id)
        assertEquals("2", servers[1].idx)
        assertEquals("سيرفر 2", servers[1].name)
    }

    @Test
    fun extractMaster_readsPlainFileMaster() {
        val embed = """<script>var cfg = { file:"https://cdn.example/master.m3u8?t=1" };</script>"""
        assertEquals("https://cdn.example/master.m3u8?t=1", ext.extractMaster(embed))
    }

    @Test
    fun extractMaster_unpacksDeanEdwardsPackedScript() {
        // Packed payload unpacks to: file:"https://cdn.example/master.m3u8"
        val embed = """<script>eval(function(p,a,c,k,e,d){return p}('file:"1/0.m3u8"',10,2,'master|https://cdn.example'.split('|')))</script>"""
        assertEquals("https://cdn.example/master.m3u8", ext.extractMaster(embed))
    }

    @Test
    fun extractMaster_nullWhenNoMasterPresent() {
        assertNull(ext.extractMaster("<html><body>no stream here</body></html>"))
    }
}

class TopCinemaExtractorFixesTest {

    private val ext = TopCinemaExtractor()

    @org.junit.Test
    fun parseWatchServers_attributeOrderIndependent() {
        val html = "<ul><li data-server=\"2\" class=\"srv\" data-id='22'><span>سيرفر 2</span></li></ul>"
        val servers = ext.parseWatchServers(html)
        org.junit.Assert.assertEquals(1, servers.size)
        org.junit.Assert.assertEquals("22", servers[0].id)
        org.junit.Assert.assertEquals("2", servers[0].idx)
    }

    @org.junit.Test
    fun parseEpisodes_relativeResolvesAgainstPageOriginMirror() {
        val html = "<section class=\"allepcont\">" +
            "<a href=\"/episode/show-episode-1/\">الحلقة 1</a></section>"
        org.junit.Assert.assertEquals(
            listOf("https://mirror.example/episode/show-episode-1/"),
            ext.parseEpisodes(html, "https://mirror.example/series/show/"),
        )
    }

    @org.junit.Test
    fun extractMaster_nonMasterFileNameAccepted() {
        val embed = "<script>jwplayer({file:\"https://cdn.example/hls/index.m3u8\"})</script>"
        org.junit.Assert.assertEquals(
            "https://cdn.example/hls/index.m3u8",
            ext.extractMaster(embed),
        )
    }
}
