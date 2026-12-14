package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for the shared extractor kit (audit 7/16/20/26/28). */
class ExtractorKitTest {

    // ---- Dean-Edwards unpacker ----

    @Test
    fun unpack_radix62Tokens() {
        // Token for index 61 at radix 62 is "Z"; index 62 is "10".
        assertEquals("Z", ExtractorKit.packerToken(61, 62))
        assertEquals("10", ExtractorKit.packerToken(62, 62))
        val dict = MutableList(63) { "" }
        dict[61] = "master"
        dict[62] = "https://cdn.example"
        assertEquals(
            "file:\"https://cdn.example/master.m3u8\"",
            ExtractorKit.unpackDeanEdwards("file:\"10/Z.m3u8\"", 62, 63, dict),
        )
    }

    @Test
    fun unpack_dictionaryWordsWithDollarAndBackslashAreLiteral() {
        // Lambda replacement: $1 / \ in a dictionary word must not be treated
        // as a regex group reference.
        val out = ExtractorKit.unpackDeanEdwards(
            "0 1", 10, 2, listOf("a\$1b", "c\\d"),
        )
        assertEquals("a\$1b c\\d", out)
    }

    @Test
    fun unpackAll_unpacksRadix62Block() {
        val dict = (0 until 62).joinToString("|") { if (it == 61) "master" else "" }
        val html = "<script>eval(function(p,a,c,k,e,d){return p}" +
            "('file:\"https://cdn.example/Z.m3u8\"',62,62,'$dict'.split('|')))</script>"
        assertTrue(ExtractorKit.unpackAll(html).contains("https://cdn.example/master.m3u8"))
    }

    // ---- htmlUnescape ----

    @Test
    fun htmlUnescape_numericHexAndNamed() {
        assertEquals("a & b", ExtractorKit.htmlUnescape("a &amp; b"))
        assertEquals("–", ExtractorKit.htmlUnescape("&#8211;"))
        assertEquals("/", ExtractorKit.htmlUnescape("&#x2F;"))
        assertEquals("\"x\" 'y'", ExtractorKit.htmlUnescape("&quot;x&quot; &#39;y&#39;"))
        assertEquals("a b", ExtractorKit.htmlUnescape("a&nbsp;b"))
        // Unknown entities survive untouched.
        assertEquals("&nosuchentity;", ExtractorKit.htmlUnescape("&nosuchentity;"))
    }

    // ---- stable ids ----

    @Test
    fun stableId_sameKeySameIdDifferentKeyDifferentId() {
        val a = ExtractorKit.stableId("player", "https://x.example/embed/1")
        assertEquals(a, ExtractorKit.stableId("player", "https://x.example/embed/1"))
        assertTrue(a.startsWith("player:"))
        assertTrue(a != ExtractorKit.stableId("player", "https://x.example/embed/2"))
    }

    // ---- episode numbering ----

    @Test
    fun episodeNumber_explicitMarkerBeatsYearAndQuality() {
        assertEquals(
            5,
            ExtractorKit.episodeNumber("مسلسل 2024 الحلقة 5 1080p", "https://x.example/show/"),
        )
        assertEquals(
            12,
            ExtractorKit.episodeNumber("", "https://x.example/episode/show-episode-12/"),
        )
        // A bare year/quality is not an episode number.
        assertNull(ExtractorKit.episodeNumber("2024 1080", "https://x.example/show/"))
        assertEquals(7, ExtractorKit.episodeNumber("7", "https://x.example/show/"))
    }

    @Test
    fun numberEpisodes_unnumberedGetSequentialFallback() {
        val refs = listOf<Pair<Int?, String>>(
            2 to "u2", null to "ux", 1 to "u1",
        )
        assertEquals(
            listOf(1 to "u1", 2 to "u2", 3 to "ux"),
            ExtractorKit.numberEpisodes(refs),
        )
    }

    // ---- URL handling ----

    @Test
    fun absUrl_rejectsNonHttpSchemes() {
        assertNull(ExtractorKit.absUrl("file:///etc/passwd", "https://x.example/"))
        assertNull(ExtractorKit.absUrl("javascript:alert(1)", "https://x.example/"))
        assertNull(ExtractorKit.absUrl("httpevil://x.example/a.m3u8", "https://x.example/"))
        assertEquals(
            "https://cdn.example/a.m3u8",
            ExtractorKit.absUrl("//cdn.example/a.m3u8", "https://x.example/"),
        )
        assertEquals(
            "https://x.example/dir/a.m3u8",
            ExtractorKit.absUrl("a.m3u8", "https://x.example/dir/page"),
        )
    }

    @Test
    fun percentDecode_keepsPlusAndPercentEncodeEscapesQueryChars() {
        assertEquals("a+b c", ExtractorKit.percentDecode("a+b%20c"))
        assertEquals("a%26b%3Dc", ExtractorKit.percentEncode("a&b=c"))
        assertEquals(
            "https://x.example/watch?key=a%26b",
            ExtractorKit.withQueryParam("https://x.example/watch", "key", "a&b"),
        )
    }

    @Test
    fun redactUrl_stripsQueryTokens() {
        assertEquals(
            "https://cdn.example/a/master.m3u8",
            ExtractorKit.redactUrl("https://cdn.example/a/master.m3u8?token=secret#frag"),
        )
    }

    // ---- master scan ----

    @Test
    fun findMaster_prefersFileConfigAndSkipsPreview() {
        val hay = """
            var preview = "https://cdn.example/preview.m3u8";
            jwplayer({file:"https://cdn.example/hls/index.m3u8?t=1"});
        """.trimIndent()
        assertEquals(
            "https://cdn.example/hls/index.m3u8?t=1",
            ExtractorKit.findMaster(hay, "https://embed.example/e/1"),
        )
    }

    @Test
    fun findMaster_relativeFileResolvesAgainstEmbed() {
        assertEquals(
            "https://embed.example/e/stream.m3u8",
            ExtractorKit.findMaster("file:'stream.m3u8'", "https://embed.example/e/abc"),
        )
    }

    // ---- attribute parsing ----

    @Test
    fun attr_anyOrderAnyQuote() {
        val attrs = " data-server='2' class=\"x\" data-id=\"11\" "
        assertEquals("11", ExtractorKit.attr(attrs, "data-id"))
        assertEquals("2", ExtractorKit.attr(attrs, "data-server"))
        assertNull(ExtractorKit.attr(attrs, "data-missing"))
    }
}
