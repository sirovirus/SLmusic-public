package com.siroloki.slmusic.domain.lyrics

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class LyricsSearchRegressionTest {
    private val filename = "040 조째즈 - 모르시나요(PROD.로코베리).flac"

    @Test fun reportedFilenameMatchesBugsTitleWithOrWithoutProductionCredit() {
        val query = LyricsQuery.from(filename, artistTag = "조째즈")
        assertEquals("조째즈", query.artist)
        assertTrue(LyricsText.matches(query, "모르시나요", "조째즈"))
        assertTrue(LyricsText.matches(query.copy(title = "모르시나요"), "모르시나요(PROD.로코베리)", "조째즈"))
        assertFalse(LyricsText.matches(query, "모르시나요", "다비치"))
    }

    @Test fun dashSeparatedTrackNumberDoesNotBecomeArtist() {
        assertEquals("조째즈", LyricsQuery.from("01 - 조째즈 - 모르시나요.flac").artist)
        assertEquals("모르시나요", LyricsQuery.from("01 - 조째즈 - 모르시나요.flac").title)
        assertEquals("1975", LyricsQuery.from("1975 - Somebody Else.flac").artist)
    }

    @Test fun decoratedTitlesMatchWithoutAcceptingOtherSongs() {
        val query = LyricsQuery("가수", "노래", "", 0)
        for (title in listOf("01 - 노래.flac", "노래 (feat. 손님) [FLAC]", "노래 (Club Remix)", "노래 - Remix", "노래 Remix"))
            assertTrue(title, LyricsText.matches(query, title, "가수"))
        assertFalse(LyricsText.matches(query, "다른 노래", "가수"))
        assertFalse(LyricsText.matches(query, "노래 (Inst.)", "가수"))
    }

    @Test fun bugsAcceptsProductionSuffixAndSmallDurationDifference() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"list":[{"track_id":"6280276","track_title":"모르시나요(PROD.로코베리)","artists":[{"artist_nm":"조째즈"}],"len":"05:07"}]}"""))
            server.enqueue(MockResponse().setBody("""{"lyrics":"1.25|fixture"}"""))
            val lines = BugsLyricsClient(searchBaseUrl = server.url("/"), lyricsBaseUrl = server.url("/"))
                .fetch(LyricsQuery("조째즈", "모르시나요", "", 312_000))
            assertEquals(1, lines.size)
            assertEquals(1250L, lines.first().timeMs)
        }
    }
}
