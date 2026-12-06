package com.siroloki.slmusic.domain.lyrics

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LyricsProvidersLiveTest {
    private val query = LyricsQuery("아이유", "좋은 날", "Real", 233_000)
    @Test fun bugsPublicApiReturnsTimedKoreanLyrics() = runBlocking {
        assumeTrue(System.getenv("SLMUSIC_LYRICS_LIVE") == "1")
        val lines = BugsLyricsClient().fetch(query)
        assertTrue("Bugs returned no timed lyrics", lines.any { it.timeMs >= 0 && it.text.isNotBlank() })
        println("Bugs live: rows=${lines.size}, firstTimeMs=${lines.first().timeMs}")
    }
    @Test fun alsongPublicSoapReturnsTimedKoreanLyrics() = runBlocking {
        assumeTrue(System.getenv("SLMUSIC_LYRICS_LIVE") == "1")
        val lines = AlsongLyricsClient().fetch(query)
        assertTrue("ALSong returned no timed lyrics", lines.any { it.timeMs >= 0 && it.text.isNotBlank() })
        println("ALSong live: rows=${lines.size}, firstTimeMs=${lines.first().timeMs}")
    }
}
