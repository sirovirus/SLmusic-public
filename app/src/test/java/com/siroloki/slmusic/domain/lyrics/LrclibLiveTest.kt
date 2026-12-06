package com.siroloki.slmusic.domain.lyrics

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LrclibLiveTest {
    @Test fun anonymousPublicApiReturnsLyrics() = runBlocking {
        assumeTrue(System.getenv("SLMUSIC_LRCLIB_LIVE") == "1")
        val lines = LrclibClient().fetch(LyricsQuery("Borislav Slavov", "I Want to Live", "Baldur's Gate 3 (Original Game Soundtrack)", 233_000))
        assertTrue("Public LRCLIB API returned no lyrics", lines.isNotEmpty())
        println("LRCLIB live: rows=${lines.size}, synchronized=${lines.first().timeMs >= 0}")
    }
}
