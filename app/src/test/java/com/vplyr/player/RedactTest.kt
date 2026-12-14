package com.vplyr.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactTest {

    @Test
    fun urlDropsQueryFragmentAndKeySuffix() {
        assertEquals(
            "https://cdn.example.com/hls/master.m3u8",
            Redact.url("https://cdn.example.com/hls/master.m3u8?token=SECRET&exp=1#frag"),
        )
        assertEquals(
            "https://cdn.example.com/m.mpd",
            Redact.url("https://cdn.example.com/m.mpd###keyhex:kidhex"),
        )
    }

    @Test
    fun hostOnly() {
        assertEquals("cdn.example.com", Redact.host("https://cdn.example.com/a?token=x"))
        assertEquals("unknown host", Redact.host("not a url"))
    }

    @Test
    fun textScrubsUrlsCookiesAndKeys() {
        val raw = "failed https://cdn.example.com/v.m3u8?token=SECRET Cookie=session=abc " +
            "Authorization: Bearer xyz src###deadbeef:cafebabe"
        val out = Redact.text(raw)
        assertFalse(out.contains("SECRET"))
        assertFalse(out.contains("session=abc"))
        assertFalse(out.contains("xyz"))
        assertFalse(out.contains("deadbeef"))
        assertTrue(out.contains("cdn.example.com"))
    }

    @Test
    fun directoryPrefixScopesToManifestDirectory() {
        val prefix = UrlShape.directoryPrefix("https://cdn.example.com/hls/abc/master.m3u8?token=x")
        assertEquals("https://cdn.example.com/hls/abc/", prefix)
        assertTrue(UrlShape.isUnderDirectory("https://cdn.example.com/hls/abc/seg1.ts", prefix!!))
        assertFalse(UrlShape.isUnderDirectory("https://cdn.example.com/hls/other/seg1.ts", prefix))
        assertFalse(UrlShape.isUnderDirectory("https://other.example.com/hls/abc/seg1.ts", prefix))
        assertFalse(UrlShape.isUnderDirectory("http://cdn.example.com/hls/abc/seg1.ts", prefix))
    }

    @Test
    fun downgradeAndCrossHostDetection() {
        assertTrue(UrlShape.isDowngrade("https://a.example/x", "http://a.example/x"))
        assertFalse(UrlShape.isDowngrade("http://a.example/x", "https://a.example/x"))
        assertTrue(UrlShape.isCrossHost("https://a.example/x", "https://b.example/x"))
        assertFalse(UrlShape.isCrossHost("https://a.example/x", "https://a.example/y"))
    }

    @Test
    fun withoutCredentialsDropsOnlyCredentialHeaders() {
        val out = UrlShape.withoutCredentials(
            mapOf("Cookie" to "a=b", "Authorization" to "Bearer t", "Referer" to "https://s.example/"),
        )
        assertEquals(mapOf("Referer" to "https://s.example/"), out)
    }

    @Test
    fun trustedYoutubeStreamUrls() {
        assertTrue(YtDlpParser.isTrustedStreamUrl("https://rr1---sn-x.googlevideo.com/videoplayback?expire=1"))
        assertFalse(YtDlpParser.isTrustedStreamUrl("http://rr1.googlevideo.com/videoplayback"))
        assertFalse(YtDlpParser.isTrustedStreamUrl("https://evil.example.com/videoplayback"))
        assertFalse(YtDlpParser.isTrustedStreamUrl("https://googlevideo.com.evil.example/x"))
    }
}
