package com.vplyr.download

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadOptionsTest {

    @Test
    fun qualitySortIsNumericNotLexicographic() {
        val labels = listOf("720p", "1080p", "360p", "2160p", "Video")
        val sorted = labels.sortedByDescending { qualityHeightOf(it) }
        assertEquals(listOf("2160p", "1080p", "720p", "360p", "Video"), sorted)
    }

    @Test
    fun qualityHeightParsing() {
        assertEquals(1080, qualityHeightOf("1080p"))
        assertEquals(720, qualityHeightOf("720P WEBM"))
        assertEquals(0, qualityHeightOf("Video"))
    }
}
