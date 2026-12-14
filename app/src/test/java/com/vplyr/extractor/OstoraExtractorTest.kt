package com.vplyr.extractor

import com.vplyr.player.DeepLinkParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class OstoraExtractorTest {

    @Test
    fun parseOstoraId_acceptsNumericOnly() {
        assertEquals("7083", DeepLinkParser.parseOstoraId("7083"))
        assertEquals("7083", DeepLinkParser.parseOstoraId(" 7083 "))
        assertNull(DeepLinkParser.parseOstoraId(null))
        assertNull(DeepLinkParser.parseOstoraId(""))
        assertNull(DeepLinkParser.parseOstoraId("os-7083"))
        assertNull(DeepLinkParser.parseOstoraId("7083;drop"))
        assertNull(DeepLinkParser.parseOstoraId("1".repeat(33)))
    }

    @Test
    fun mapEpisodes_sortsAscendingAndParsesArabicNumbers() {
        val items = listOf(
            JSONObject("""{"id":"3","name":"الحلقة 3","source":"https://x/3.m3u8","agent":"UA"}"""),
            JSONObject("""{"id":"2","name":"الحلقة 2","source":"https://x/2.m3u8"}"""),
            JSONObject("""{"id":"9","name":"إعلان","source":""}"""),
            JSONObject("""{"id":"1","name":"الحلقة 1","download":"https://x/1.mp4"}"""),
        )
        val eps = OstoraExtractor.mapEpisodes(items)
        assertEquals(listOf(1, 2, 3), eps.map { it.epNum })
        assertEquals("UA", eps[2].agent)
        assertEquals("https://x/1.mp4", eps[0].download)
    }

    @Test
    fun decrypt_roundTripsReferencePadding() {
        val keyHex = "00".repeat(32)
        val ivHex = "11".repeat(16)
        val json = """{"status":"success","data":{"name":"فخر الدلتا","items":[]}}"""
        val plain = json.toByteArray(Charsets.UTF_8)
        val pad = 16 - (plain.size % 16)
        val padded = plain + ByteArray(pad) { pad.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(OstoraCrypto.hexToBytes(keyHex), "AES"),
            IvParameterSpec(OstoraCrypto.hexToBytes(ivHex)),
        )
        val body = Base64.getEncoder().encodeToString(cipher.doFinal(padded))
        val out = OstoraCrypto.decryptToJson(body, keyHex, ivHex)
        assertNotNull(out)
        assertEquals("فخر الدلتا", out!!.getJSONObject("data").getString("name"))
        assertNull(OstoraCrypto.decryptToJson("not-base64!!", keyHex, ivHex))
    }
}
