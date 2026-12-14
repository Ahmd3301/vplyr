package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for persisted Cloudflare sessions (run in CI, no Android). */
class CfSessionTest {

    private val now = 1_700_000_000_000L

    private fun session(
        host: String = "example.com",
        cookies: List<CfCookie> = listOf(CfCookie("cf_clearance", "abc")),
        savedAt: Long = now,
    ) = CfSession(host = host, cookies = cookies, userAgent = "UA", savedAtMs = savedAt)

    @Test
    fun codec_roundTripsSession() {
        val original = session(
            cookies = listOf(
                CfCookie("cf_clearance", "tok.en-1", domain = "example.com", expiresAtMs = now + 60_000, secure = true, httpOnly = true),
                CfCookie("login", "xyz", path = "/account"),
            ),
        )
        val decoded = CfSessionCodec.decode(CfSessionCodec.encode(original))
        assertEquals(original, decoded)
    }

    @Test
    fun codec_corruptInputReturnsNull() {
        assertNull(CfSessionCodec.decode(null))
        assertNull(CfSessionCodec.decode(""))
        assertNull(CfSessionCodec.decode("not json"))
        assertNull(CfSessionCodec.decode("""{"version":99,"host":"example.com","cookies":[]}"""))
        assertNull(CfSessionCodec.decode("""{"version":1,"cookies":[]}"""))
    }

    @Test
    fun validity_knownExpiryInPastIsInvalid() {
        val s = session(cookies = listOf(CfCookie("cf_clearance", "a", expiresAtMs = now - 1)))
        assertFalse(s.isValidAt(now))
    }

    @Test
    fun validity_unknownExpiryReusedUntilCap() {
        val s = session(savedAt = now)
        assertTrue(s.isValidAt(now + 60 * 60 * 1000L)) // 1h later: still reused
        assertFalse(s.isValidAt(now + CfSession.DEFAULT_UNKNOWN_EXPIRY_CAP_MS + 1))
    }

    @Test
    fun validity_knownFutureExpiryOutlivesCap() {
        val s = session(
            cookies = listOf(CfCookie("cf_clearance", "a", expiresAtMs = now + 7 * 24 * 3600_000L)),
            savedAt = now,
        )
        assertTrue(s.isValidAt(now + 2 * 24 * 3600_000L))
    }

    @Test
    fun validity_emptyCookiesInvalid() {
        assertFalse(session(cookies = emptyList()).isValidAt(now))
    }

    @Test
    fun hosts_normalizeAndCandidates() {
        assertEquals("example.com", CfSessionHosts.normalize("WWW.Example.COM."))
        assertEquals("example.com", CfSessionHosts.normalize(".example.com"))
        assertNull(CfSessionHosts.normalize("not a host"))
        assertEquals(
            listOf("web.example.com", "example.com"),
            CfSessionHosts.candidateKeys("web.example.com"),
        )
        assertEquals(listOf("example.com"), CfSessionHosts.candidateKeys("www.example.com"))
    }

    @Test
    fun hosts_sessionServesVariantsButNotStrangers() {
        assertTrue(CfSessionHosts.sessionServes("example.com", "www.example.com"))
        assertTrue(CfSessionHosts.sessionServes("example.com", "web.example.com"))
        assertTrue(CfSessionHosts.sessionServes("web.example.com", "web.example.com"))
        assertFalse(CfSessionHosts.sessionServes("web.example.com", "example.com"))
        assertFalse(CfSessionHosts.sessionServes("example.com", "example.com.evil.com"))
        assertFalse(CfSessionHosts.sessionServes("example.com", "other.com"))
    }

    @Test
    fun parser_cookieHeader() {
        val cookies = CfCookieParser.parseCookieHeader("cf_clearance=abc; session=1=2;  broken; x=")
        assertEquals(3, cookies.size)
        assertEquals("abc", cookies[0].value)
        assertEquals("1=2", cookies[1].value)
    }

    @Test
    fun parser_setCookieAttributesAndMaxAgeWins() {
        val c = CfCookieParser.parseSetCookie(
            "cf_clearance=tok; Domain=.example.com; Path=/; Max-Age=1800; " +
                "Expires=Wed, 01 Jan 2020 00:00:00 GMT; Secure; HttpOnly",
            now,
        )!!
        assertEquals("example.com", c.domain)
        assertEquals(now + 1800_000L, c.expiresAtMs)
        assertTrue(c.secure)
        assertTrue(c.httpOnly)
    }

    @Test
    fun parser_setCookieExpiresDate() {
        val c = CfCookieParser.parseSetCookie(
            "a=b; Expires=Wed, 21 Oct 2099 07:28:00 GMT",
            now,
        )!!
        assertTrue(c.expiresAtMs!! > now)
    }

    @Test
    fun merge_freshWinsAndExpiredDeletes() {
        val s = session(cookies = listOf(CfCookie("cf_clearance", "old"), CfCookie("keep", "1")))
        val merged = s.mergedWith(
            listOf(
                CfCookie("cf_clearance", "new"),
                CfCookie("keep", "", expiresAtMs = now - 1),
            ),
            now,
        )
        assertEquals(listOf("cf_clearance"), merged.cookies.map { it.name })
        assertEquals("new", merged.clearance()?.value)
    }

    @Test
    fun header_domainScopedCookiesOnlySentToMatchingHosts() {
        val s = session(
            cookies = listOf(
                CfCookie("cf_clearance", "a", domain = "example.com"),
                CfCookie("hostonly", "b"),
            ),
        )
        assertEquals("cf_clearance=a; hostonly=b", s.cookieHeaderFor("web.example.com", now))
        // Domain cookie must not leak to a look-alike host.
        val leaked = s.cookieHeaderFor("example.com.evil.com", now)
        assertFalse(leaked.orEmpty().contains("cf_clearance"))
    }

    @Test
    fun header_expiredCookiesDropped() {
        val s = session(
            cookies = listOf(
                CfCookie("cf_clearance", "a", expiresAtMs = now - 1),
                CfCookie("alive", "b"),
            ),
        )
        assertEquals("alive=b", s.cookieHeaderFor("example.com", now))
    }
}
