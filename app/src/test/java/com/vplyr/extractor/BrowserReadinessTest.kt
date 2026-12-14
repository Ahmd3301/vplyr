package com.vplyr.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserReadinessTest {

    @Test
    fun `not ready before first attach`() {
        val r = BrowserReadiness()
        assertFalse(r.isReady)
        assertEquals(0, r.currentGeneration)
    }

    @Test
    fun `attach makes ready and detach of live generation clears`() {
        val r = BrowserReadiness()
        val gen = r.onAttach()
        assertTrue(r.isReady)
        assertTrue(r.onDetach(gen))
        assertFalse(r.isReady)
    }

    @Test
    fun `stale detach never clears a newer attachment`() {
        val r = BrowserReadiness()
        val first = r.onAttach()
        val second = r.onAttach()
        assertFalse(r.onDetach(first))
        assertTrue(r.isReady)
        assertEquals(second, r.currentGeneration)
    }

    @Test
    fun `generations never repeat after detach`() {
        val r = BrowserReadiness()
        val first = r.onAttach()
        r.onDetach(first)
        val second = r.onAttach()
        assertTrue(second > first)
        assertFalse(r.onDetach(first))
        assertTrue(r.isReady)
    }

    @Test
    fun `render process gone requests exactly one recreate`() {
        val r = BrowserReadiness()
        val gen = r.onAttach()
        assertTrue(r.onRenderProcessGone(gen))
        assertFalse(r.isReady)
        assertEquals(1, r.recreateRequests)
        // A second callback for the same dead view must not re-request.
        assertFalse(r.onRenderProcessGone(gen))
        assertEquals(1, r.recreateRequests)
    }

    @Test
    fun `typed errors carry Arabic user messages`() {
        assertTrue(BrowserNotReadyException().message!!.contains("المتصفح"))
        assertTrue(BrowserLoadException("https://example.com/a?token=x").message!!.contains("تعذر"))
        // Query strings (signed URLs) never leak into the message.
        assertFalse(BrowserLoadException("https://example.com/a?token=x").message!!.contains("token=x"))
    }
}
