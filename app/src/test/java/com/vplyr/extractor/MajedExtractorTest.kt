package com.vplyr.extractor

import com.vplyr.player.DeepLinkParser
import com.vplyr.player.DeepLinkResult
import com.vplyr.player.PlaylistItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MajedExtractorTest {

    @Test
    fun parseDeepLinkWithServerOption() {
        val json = """
            {
                "v": 2,
                "items": [
                    {
                        "extractor": "majed",
                        "pageUrl": "6106401",
                        "title": "Real Madrid vs AEK",
                        "server": "k0F52YlvaTDX"
                    }
                ]
            }
        """.trimIndent()

        val b64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        val result = DeepLinkParser.parse(b64)
        assertNotNull(result)
        assertTrue(result is DeepLinkResult.Success)
        val items = (result as DeepLinkResult.Success).items
        assertEquals(1, items.size)
        val item = items[0]
        assertEquals("majed", item.extractor)
        assertEquals("6106401", item.pageUrl)
        assertEquals("Real Madrid vs AEK", item.title)
        assertEquals("k0F52YlvaTDX", item.server)
    }

    @Test
    fun playlistItemToJsonWithServer() {
        val item = PlaylistItem(
            title = "Test Match",
            src = "",
            extractor = "majed",
            pageUrl = "12345",
            server = "srv_2",
        )
        val json = DeepLinkParser.playlistItemToJson(item)
        assertEquals("majed", json.optString("extractor"))
        assertEquals("12345", json.optString("pageUrl"))
        assertEquals("srv_2", json.optString("server"))
    }
}
