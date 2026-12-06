package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.DataOutputStream

class LyricsSearchImprovementTest {
    @get:Rule val temp = TemporaryFolder()
    private val query = LyricsQuery("언타이틀", "책임져", "", 0)
    private val timed = listOf(LyricLine(1250, "fixture"))
    private val plain = listOf(LyricLine(-1, "fixture"))

    @Test fun numberedFilenamesAndWeakTagsUseArtistAndTitle() {
        for (prefix in listOf("051.", "051. ", "051 - ", "051 ")) {
            val filename = "${prefix}언타이틀 - 책임져.mp3"
            for (tag in listOf("", "stream", "stream.mp3", "UNKNOWN", filename, filename.removeSuffix(".mp3"))) {
                assertEquals("$filename / $tag", query, LyricsQuery.from(filename, tag, "<unknown>"))
            }
        }
        assertEquals(query, LyricsQuery.from("051. 언타이틀 - 책임져.mp3", "언타이틀 - 책임져"))
        assertEquals(LyricsQuery("태그 가수", "태그 제목", "앨범", 123),
            LyricsQuery.from("051. 언타이틀 - 책임져.mp3", "태그 제목", "태그 가수", "앨범", 123))
        assertEquals("태그 제목", LyricsQuery.from("051. 언타이틀 - 책임져.mp3", "태그 제목").title)
        assertEquals("태그 가수", LyricsQuery.from("051. 언타이틀 - 책임져.mp3", artistTag = "태그 가수").artist)
    }

    @Test fun manualFilenameAndExplicitFieldsUseSameSearchNormalization() {
        assertEquals(query, LyricsQuery.manual("", "051. 언타이틀 - 책임져.mp3"))
        assertEquals(query, LyricsQuery.manual("언타이틀", "051. 언타이틀 - 책임져.mp3"))
        assertEquals(query, LyricsQuery.manual("언타이틀", "책임져"))
        assertEquals("노래 - Live", LyricsQuery.manual("가수", "노래 - Live").title)
        assertEquals("책임져", LyricsQuery.manual("언타이틀", "051. 책임져 (feat. 손님).mp3").variants().first().title)
    }

    @Test fun pastedManualQueryFallsThroughSourcesAndRetainsOffset() = runBlocking {
        val seen = mutableListOf<String>()
        val storage = LyricsStorage(temp.newFolder())
        storage.setOffset("song", 500)
        val lrc = LrcParser.parse("[offset:30000]\n[00:31.25]fixture")
        val sources = listOf(LyricsSource { seen += "벅스"; assertEquals(query, it); plain },
            LyricsSource { seen += "알송"; lrc }, LyricsSource { seen += "LRCLIB"; timed })
        val result = OnlineLyricsRepository(storage, sources).loadResult(
            LyricsQuery.manual("", "051. 언타이틀 - 책임져.mp3"), true, force = true)
        assertEquals(listOf("벅스", "알송"), seen)
        assertEquals(timed, result.lines)
        assertEquals(500L, storage.offset("song"))
        assertEquals(1750L, LyricsSynchronizer.seekTime(result.lines.single(), storage.offset("song")))
    }

    @Test fun expiredPlainCacheStaysOfflineAndRefreshesOnlineWithoutRepeatedMisses() = runBlocking {
        var now = 100L
        val storage = LyricsStorage(temp.newFolder()) { now }
        storage.write(query, plain, "벅스")
        now += LyricsStorage.MISSING_TTL_MS
        var calls = 0
        val repo = OnlineLyricsRepository(storage, listOf(LyricsSource { calls++; emptyList() }))
        assertEquals(plain, repo.load(query, false))
        assertEquals(0, calls)
        assertEquals(plain, repo.load(query, true))
        assertEquals(1, calls)
        assertEquals(plain, repo.load(query, true))
        assertEquals(1, calls)
        now += LyricsStorage.MISSING_TTL_MS
        assertEquals(timed, OnlineLyricsRepository(storage, listOf(LyricsSource { timed })).load(query, true))
    }

    @Test fun oldVersionTwoMissAndPlainRefreshButTimedCacheAndOffsetsRemain() = runBlocking {
        for (oldLines in listOf(emptyList(), plain, timed)) {
            val folder = temp.newFolder()
            val storage = LyricsStorage(folder) { 100L }
            storage.write(query, oldLines, "旧")
            val file = folder.listFiles()!!.single()
            DataOutputStream(file.outputStream()).use { out ->
                out.writeInt(2); out.writeLong(Long.MAX_VALUE); out.writeUTF("旧"); out.writeInt(oldLines.size)
                for (line in oldLines) {
                    val bytes = line.text.toByteArray()
                    out.writeLong(line.timeMs); out.writeInt(bytes.size); out.write(bytes)
                }
            }
            var calls = 0
            val repo = OnlineLyricsRepository(storage, listOf(LyricsSource { calls++; timed }))
            assertEquals(oldLines, repo.load(query, false))
            assertEquals(0, calls)
            assertEquals(timed, repo.load(query, true))
            assertEquals(if (oldLines == timed) 0 else 1, calls)
            repo.loadResult(query, true, force = true)
            assertEquals(if (oldLines == timed) 1 else 2, calls)
        }
    }

    @Test fun lrclibSearchContinuesPastExactPlainAndRejectsWrongArtist() = runBlocking {
        MockWebServer().use { server ->
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            server.enqueue(json("""{"artistName":"언타이틀","trackName":"책임져","plainLyrics":"fixture"}"""))
            server.enqueue(json("""[{"artistName":"다른 가수","trackName":"책임져","syncedLyrics":"[00:01]wrong"},{"artistName":"언타이틀","trackName":"책임져","syncedLyrics":"[00:01.25]fixture"}]"""))
            assertEquals(timed, LrclibClient(baseUrl = server.url("/")).fetch(query))
            assertEquals(2, server.requestCount)
        }
    }
}
