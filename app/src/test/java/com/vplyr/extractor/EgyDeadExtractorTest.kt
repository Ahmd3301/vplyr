package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Regression tests for the relative-master failures seen on real episodes. */
class EgyDeadExtractorTest {

    private val ext = EgyDeadExtractor()

    @Test
    fun absUrl_resolvesRelativeMasterAgainstEmbedDir() {
        // Real case (daha-17-e01): var links/file held a bare relative URI.
        // UniExtract parity: new URL(master, origin).
        assertEquals(
            "https://uqload.vc/index-f3-v1-a1.m3u8?t=abc",
            ext.absUrl("index-f3-v1-a1.m3u8?t=abc", "https://uqload.vc/embed-4frdpy1vjpsj.html"),
        )
    }

    @Test
    fun absUrl_resolvesRootRelative() {
        assertEquals(
            "https://example.com/stream/x.m3u8",
            ext.absUrl("/stream/x.m3u8", "https://example.com/e/abc123"),
        )
    }

    @Test
    fun absUrl_keepsAbsoluteAndProtocolRelative() {
        assertEquals(
            "https://cdn.example.com/a/master.m3u8",
            ext.absUrl("https://cdn.example.com/a/master.m3u8", "https://example.com/e/1"),
        )
        assertEquals(
            "https://cdn.example.com/a/master.m3u8",
            ext.absUrl("//cdn.example.com/a/master.m3u8", "https://example.com/e/1"),
        )
    }

    @Test
    fun absUrl_rejectsBlank() {
        assertNull(ext.absUrl(null, "https://example.com/e/1"))
        assertNull(ext.absUrl("  ", "https://example.com/e/1"))
    }

    @Test
    fun masterFromPlayerHtml_prefersHls2RelativeLink() {
        val html = "<html><body><script>var links={\"hls2\":\"index-f3-v1-a1.m3u8?t=abc\"," +
            "\"hls4\":\"/hls4/x.m3u8\",\"hls3\":\"https://cdn.example.com/hls3.m3u8\"};</script>" +
            "<div id=\"jwplayer\"></div></body></html>"
        assertEquals(
            "https://uqload.vc/index-f3-v1-a1.m3u8?t=abc",
            ext.masterFromPlayerHtml(html, "https://uqload.vc/embed-4frdpy1vjpsj.html"),
        )
    }

    @Test
    fun masterFromPlayerHtml_resolvesRelativeFileMaster() {
        // Relative resolves against the embed DIRECTORY (new URL semantics,
        // identical to the script) — /e/xyz789 + master-720... => /e/master-720...
        val html = "<html><body>jwplayer({file:\"master-720.m3u8?token=abc\"})</body></html>"
        assertEquals(
            "https://hglamioz.com/e/master-720.m3u8?token=abc",
            ext.masterFromPlayerHtml(html, "https://hglamioz.com/e/xyz789"),
        )
    }
}
