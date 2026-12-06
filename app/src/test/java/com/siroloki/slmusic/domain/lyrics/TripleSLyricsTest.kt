package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TripleSLyricsTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val units = listOf("Acid Angel from Asia", "+(KR)ystal Eyes", "LOVElution", "EVOLution", "Aria", "NXT", "Visionary Vision", "Glow")

    @Test fun koreanAndEnglishArtistNamesMatchInBothDirections() {
        for (artist in listOf("tripleS", "triples", "TRIPLES", "트리플에스")) {
            val query = LyricsQuery(artist, "Girls Never Die", "", 0)
            assertTrue(artist, LyricsText.matches(query, query.title, "트리플에스"))
            assertTrue(artist, LyricsText.matches(query, query.title, "tripleS"))
        }
    }

    @Test fun unitQueriesAcceptBugsParentCreditsAndQualifiedAlsongCredits() {
        for (unit in units) {
            val query = LyricsQuery(unit, "fixture title", "", 0)
            assertTrue(unit, LyricsText.matches(query, query.title, "tripleS (트리플에스)"))
            assertTrue(unit, LyricsText.matches(query, query.title, "tripleS $unit"))
            assertTrue(unit, LyricsText.matches(query, query.title, "tripleS(트리플에스) $unit"))
        }
        assertTrue(LyricsText.matches(LyricsQuery("tripleS", "Generation", "", 0), "Generation", "tripleS AAA (Acid Angel from Asia)"))
    }

    @Test fun knownAliasesNeverAcceptDifferentUnitsArtistsOrSongVersions() {
        val query = LyricsQuery("tripleS LOVElution", "Girls’ Capitalism", "", 0)
        assertFalse(LyricsText.matches(query, query.title, "tripleS EVOLution"))
        assertFalse(LyricsText.matches(query, query.title, "unrelated artist"))
        assertFalse(LyricsText.matches(query, "Girls’ Capitalism (Japanese Version)", "tripleS"))
        assertFalse(LyricsText.matches(query, "Girls’ Capitalism (Inst.)", "tripleS"))
        assertFalse(LyricsText.matches(LyricsQuery("+(KR)ystal Eyes", "Cherry Talk", "", 0), "Cherry Talk", "KR"))
        assertFalse(LyricsText.matches(LyricsQuery("tripleS tribute", "Generation", "", 0), "Generation", "tripleS"))
    }

    @Test fun bilingualKoreanTitleAcceptsEnglishSubtitleWithoutAcceptingVersionLabels() {
        val query = LyricsQuery("Glow", "Inner Dance", "", 0)
        assertTrue(LyricsText.matches(query, "내적 댄스 (Inner Dance)", "tripleS (트리플에스)"))
        assertTrue(LyricsText.matches(query.copy(title = "내적 댄스"), "내적 댄스 (Inner Dance)", "tripleS"))
        assertFalse(LyricsText.matches(query, "내적 댄스 (Inner Dance) (Inst.)", "tripleS"))
        assertFalse(LyricsText.matches(query.copy(title = "Japanese Version"), "노래 (Japanese Version)", "tripleS"))
    }

    @Test fun unitAndKoreanQueriesRetryEnglishParentWithoutChangingManualTitle() = runBlocking {
        for (artist in units + "트리플에스") {
            val seen = mutableListOf<LyricsQuery>()
            val source = LyricsSource {
                seen += it
                if (it.artist == "tripleS" && it.title == "manual title") listOf(LyricLine(1000, "fixture")) else emptyList()
            }
            val repo = OnlineLyricsRepository(LyricsStorage(temp.newFolder()), listOf(source))
            val query = LyricsQuery(artist, "manual title", "original album", 180_000)
            val result = repo.loadResult(query, true, force = true)
            assertEquals(artist, 1, result.lines.size)
            assertEquals(query, seen.first())
            assertTrue(seen.all { it.title == "manual title" && it.album == "original album" && it.durationMs == 180_000L })
        }
    }

    @Test fun parentSearchRetainsOriginalUnitWhenFilteringAndCachingBugsResults() = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl!!
                    val body = when {
                        url.encodedPath == "/api/getSearchList" && url.queryParameter("query")!!.startsWith("LOVElution ") -> """{"list":[]}"""
                        url.encodedPath == "/api/getSearchList" -> """{"list":[{"track_id":"1","track_title":"fixture title","artists":[{"artist_nm":"tripleS EVOLution"}]},{"track_id":"2","track_title":"fixture title","artists":[{"artist_nm":"tripleS (트리플에스)"}]}]}"""
                        url.encodedPath.endsWith("/1") -> """{"lyrics":"1|wrong unit"}"""
                        else -> """{"lyrics":"1|parent credit"}"""
                    }
                    return MockResponse().setBody(body)
                }
            }
            val storage = LyricsStorage(temp.newFolder())
            val query = LyricsQuery("LOVElution", "fixture title", "", 0)
            val result = OnlineLyricsRepository(storage, listOf(BugsLyricsClient(searchBaseUrl = server.url("/"), lyricsBaseUrl = server.url("/"))))
                .loadResult(query, true, force = true)
            assertEquals("parent credit", result.lines.single().text)
            assertEquals(result.lines, storage.read(query)!!.lines)
        }
    }

    @Test fun lrclibExactParentLookupCannotBypassOriginalUnitCheck() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"artistName":"tripleS EVOLution","trackName":"fixture title","syncedLyrics":"[00:01.00]wrong unit"}"""))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("[]"))
            val fallback = LyricsQuery("LOVElution", "fixture title", "", 0).variants().first { it.artist == "tripleS" }
            assertTrue(LrclibClient(baseUrl = server.url("/")).fetch(fallback).isEmpty())
        }
    }

    @Test fun realProvidersReturnUnitLyricsThroughRepository() = runBlocking {
        assumeTrue(System.getenv("SLMUSIC_TEST12_LIVE") == "1")
        val cases = listOf("트리플에스" to "Girls Never Die", "Acid Angel from Asia" to "Generation",
            "+(KR)ystal Eyes" to "Cherry Talk", "LOVElution" to "Girls’ Capitalism", "EVOLution" to "Invincible",
            "Aria" to "Door", "NXT" to "Just Do It", "Visionary Vision" to "Hit The Floor", "Glow" to "Inner Dance")
        for ((artist, title) in cases) {
            val result = OnlineLyricsRepository(LyricsStorage(temp.newFolder()), listOf(BugsLyricsClient(), AlsongLyricsClient(), LrclibClient()))
                .loadResult(LyricsQuery(artist, title, "", 0), true, force = true)
            assertTrue("$artist / $title", result.lines.any { it.timeMs >= 0 && it.text.isNotBlank() })
            println("test12 ${result.source}: $artist / $title timedRows=${result.lines.count { it.timeMs >= 0 }}")
        }
    }
}
