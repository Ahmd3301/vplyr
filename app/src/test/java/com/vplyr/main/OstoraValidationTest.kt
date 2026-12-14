package com.vplyr.main

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OstoraValidationTest {

    @Test
    fun defaultsAreValid() {
        val d = OstoraConfig()
        assertNull(OstoraValidation.errorFor(OstoraField.BASE, d.base))
        assertNull(OstoraValidation.errorFor(OstoraField.UA, d.ua))
        assertNull(OstoraValidation.errorFor(OstoraField.AES_KEY, d.aesKey))
        assertNull(OstoraValidation.errorFor(OstoraField.AES_IV, d.aesIv))
        assertEquals(64, d.aesKey.length)
        assertEquals(32, d.aesIv.length)
    }

    @Test
    fun baseMustBeHttpsUrl() {
        assertNull(OstoraValidation.errorFor(OstoraField.BASE, "https://example.com/api/v6.2"))
        assertNotNull(OstoraValidation.errorFor(OstoraField.BASE, "http://example.com/api"))
        assertNotNull(OstoraValidation.errorFor(OstoraField.BASE, "not a url"))
        assertNotNull(OstoraValidation.errorFor(OstoraField.BASE, ""))
    }

    @Test
    fun uaMustNotBeBlank() {
        assertNull(OstoraValidation.errorFor(OstoraField.UA, "ostora-5.5"))
        assertNotNull(OstoraValidation.errorFor(OstoraField.UA, "  "))
    }

    @Test
    fun aesKeyMustBe64Hex() {
        assertNull(OstoraValidation.errorFor(OstoraField.AES_KEY, "a".repeat(64)))
        assertNull(OstoraValidation.errorFor(OstoraField.AES_KEY, "0123456789ABCDEF".repeat(4)))
        assertNotNull(OstoraValidation.errorFor(OstoraField.AES_KEY, "a".repeat(63)))
        assertNotNull(OstoraValidation.errorFor(OstoraField.AES_KEY, "g".repeat(64)))
    }

    @Test
    fun aesIvMustBe32Hex() {
        assertNull(OstoraValidation.errorFor(OstoraField.AES_IV, "b".repeat(32)))
        assertNotNull(OstoraValidation.errorFor(OstoraField.AES_IV, "b".repeat(31)))
        assertNotNull(OstoraValidation.errorFor(OstoraField.AES_IV, "z".repeat(32)))
    }
}
