package com.vplyr.download

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClearKeyTest {

    private val hexKey = "00112233445566778899aabbccddeeff"
    private val hexKid = "ffeeddccbbaa99887766554433221100"

    @Test
    fun hexDecodesTo16Bytes() {
        val bytes = ClearKey.decode(hexKey)
        assertEquals(16, bytes?.size)
        assertEquals(0x00.toByte(), bytes!![0])
        assertEquals(0xff.toByte(), bytes[15])
    }

    @Test
    fun hexAndBase64Agree() {
        val fromHex = ClearKey.toBase64Url(hexKey)
        val base64 = java.util.Base64.getEncoder().encodeToString(ClearKey.decode(hexKey))
        assertEquals(fromHex, ClearKey.toBase64Url(base64))
        val urlSafeUnpadded = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ClearKey.decode(hexKid))
        assertEquals(ClearKey.toBase64Url(hexKid), ClearKey.toBase64Url(urlSafeUnpadded))
    }

    @Test
    fun uuidDashedKidAccepted() {
        val dashed = "ffeeddcc-bbaa-9988-7766-554433221100"
        assertArrayEquals(ClearKey.decode(hexKid), ClearKey.decode(dashed))
    }

    @Test
    fun oddLengthHexRejectedNotTruncated() {
        assertNull(ClearKey.decode(hexKey + "a"))
        assertNull(ClearKey.decode(hexKey.dropLast(1)))
    }

    @Test
    fun wrongLengthRejected() {
        assertNull(ClearKey.decode("00112233"))
        assertNull(ClearKey.decode(hexKey + hexKey))
        val short64 = java.util.Base64.getEncoder().encodeToString(ByteArray(8))
        assertNull(ClearKey.decode(short64))
        assertNull(ClearKey.decode(""))
        assertNull(ClearKey.decode("not a key!!"))
    }

    @Test
    fun pairValidationAndJwk() {
        assertTrue(ClearKey.isValidPair(hexKey, hexKid))
        assertFalse(ClearKey.isValidPair(hexKey, "xyz"))
        val jwk = ClearKey.jwkJson(hexKey, hexKid)
        assertTrue(jwk!!.contains("\"kty\":\"oct\""))
        assertNull(ClearKey.jwkJson(hexKey, "xyz"))
    }
}
