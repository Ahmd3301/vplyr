package com.vplyr.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepLinkParserTest {

    private fun encode(json: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))

    private fun items(json: String): List<PlaylistItem> {
        val result = DeepLinkParser.parse(encode(json))
        assertTrue("expected Success, got $result", result is DeepLinkResult.Success)
        return (result as DeepLinkResult.Success).items
    }

    private fun error(json: String): String {
        val result = DeepLinkParser.parse(encode(json))
        assertTrue("expected Error, got $result", result is DeepLinkResult.Error)
        return (result as DeepLinkResult.Error).message
    }

    @Test
    fun validHttpsItemWithRefererAndUaHeaders() {
        val item = items(
            """{"v":2,"items":[{"title":"Film","src":"https://cdn.example.com/a/master.m3u8?token=x",
               "headers":{"Referer":"https://site.example/","User-Agent":"UA"}}]}""",
        ).single()
        assertEquals("https://cdn.example.com/a/master.m3u8?token=x", item.src)
        assertEquals("https://site.example/", item.headers["Referer"])
        assertEquals("UA", item.headers["User-Agent"])
    }

    @Test
    fun dangerousHeadersAreDropped() {
        val item = items(
            """[{"title":"x","src":"https://cdn.example.com/v.mp4","headers":{
               "Cookie":"session=abc","Authorization":"Bearer t","Host":"evil.example",
               "Content-Length":"5","Connection":"close","Referer":"https://site.example/"}}]""",
        ).single()
        assertEquals(setOf("Referer"), item.headers.keys)
    }

    @Test
    fun unknownExtractorIsExplicitError() {
        val message = error(
            """{"items":[{"title":"x","extractor":"nope","pageUrl":"https://site.example/p"}]}""",
        )
        assertTrue(message.contains("Unknown extractor"))
    }

    @Test
    fun knownExtractorsAcceptedAndNormalized() {
        val item = items(
            """{"items":[{"title":"x","extractor":"TopCinema","pageUrl":"https://site.example/p"}]}""",
        ).single()
        assertEquals("topcinema", item.extractor)
    }

    @Test
    fun majedNumericPageUrlAccepted() {
        val item = items(
            """{"items":[{"title":"match","extractor":"majed","pageUrl":"6106401"}]}""",
        ).single()
        assertEquals("6106401", item.pageUrl)
    }

    @Test
    fun nonHttpSchemesRejected() {
        error("""[{"title":"x","src":"file:///etc/passwd"}]""")
        error("""[{"title":"x","src":"content://media/external/video/1"}]""")
        error("""[{"title":"x","src":"javascript:alert(1)"}]""")
    }

    @Test
    fun privateHostsRejected() {
        error("""[{"title":"x","src":"http://127.0.0.1:8080/admin"}]""")
        error("""[{"title":"x","src":"https://192.168.1.1/stream.m3u8"}]""")
        error("""[{"title":"x","src":"https://10.0.0.5/stream.m3u8"}]""")
        error("""[{"title":"x","src":"http://localhost/stream.m3u8"}]""")
        error("""[{"title":"x","src":"http://2130706433/stream.m3u8"}]""")
        assertTrue(DeepLinkParser.isPrivateHost("172.16.0.1"))
        assertFalse(DeepLinkParser.isPrivateHost("172.32.0.1"))
        assertFalse(DeepLinkParser.isPrivateHost("cdn.example.com"))
    }

    @Test
    fun oversizedPayloadRejected() {
        val big = "A".repeat(600 * 1024)
        val result = DeepLinkParser.parse(big)
        assertTrue(result is DeepLinkResult.Error)
    }

    @Test
    fun tooManyItemsRejected() {
        val many = (1..201).joinToString(",") {
            """{"title":"x$it","src":"https://cdn.example.com/v$it.mp4"}"""
        }
        error("""{"items":[$many]}""")
    }

    @Test
    fun tooManyHeadersRejected() {
        val headers = (1..17).joinToString(",") { "\"X-H-$it\":\"v\"" }
        error("""[{"title":"x","src":"https://cdn.example.com/v.mp4","headers":{$headers}}]""")
    }

    @Test
    fun headerValueWithCrLfRejected() {
        error(
            """[{"title":"x","src":"https://cdn.example.com/v.mp4",
               "headers":{"Referer":"https://a.example/\r\nInjected: 1"}}]""",
        )
    }

    @Test
    fun legacyClearKeySuffixSrcAccepted() {
        val item = items(
            """[{"title":"x","src":"https://cdn.example.com/m.mpd###00112233445566778899aabbccddeeff:ffeeddccbbaa99887766554433221100"}]""",
        ).single()
        assertTrue(item.src.startsWith("https://cdn.example.com/m.mpd###"))
    }
}
