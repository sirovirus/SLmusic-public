package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class OnlineLyricsTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val query = LyricsQuery("아이유", "밤편지 & 노래 +?", "앨범 / 하나", 240_000)
    private val lines = listOf(LyricLine(1000, "첫 줄"), LyricLine(2000, "다음 줄"))
    private fun record(duration: Double = 240.0, synced: String? = "[00:01]첫 줄\n[00:02]다음 줄", plain: String? = "일반 가사") = JSONObject()
        .put("artistName", query.artist).put("trackName", query.title).put("albumName", query.album)
        .put("duration", duration).put("syncedLyrics", synced ?: JSONObject.NULL).put("plainLyrics", plain ?: JSONObject.NULL).toString()
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Test fun parsesNumberedKoreanFilenameAndRetainsHyphensInTitle() {
        assertEquals(LyricsQuery("아이유", "밤편지 - Live", "", 0), LyricsQuery.from("/음악/001 아이유 - 밤편지 - Live.flac"))
        assertEquals("밤편지", LyricsQuery.from("03. 아이유 - 밤편지.FLAC").title)
        assertEquals("1975", LyricsQuery.from("1975 - Somebody Else.flac").artist)
        assertEquals("1979", LyricsQuery.from("1979.flac").title)
        assertEquals("제목", LyricsQuery.from("004 제목.mp3").title)
    }
    @Test fun tagsOverrideFilenameAndPartialTagsFallBackIndependently() {
        assertEquals(LyricsQuery("태그 가수", "태그 제목", "음반", 5000),
            LyricsQuery.from("001 파일 가수 - 파일 제목.flac", "태그 제목", "태그 가수", "음반", 5000))
        assertEquals(LyricsQuery("아이유", "밤편지", "", 0), LyricsQuery.from("001 아이유 - 밤편지.flac", "001 아이유 - 밤편지.flac", "<unknown>"))
        assertEquals("밤편지", LyricsQuery.from("001 아이유 - 밤편지.flac", "stream").title)
        assertEquals("밤편지", LyricsQuery.from("001 아이유 - 밤편지.flac", "http://127.0.0.1/stream?token=private").title)
        assertEquals("태그 가수", LyricsQuery.from("001 파일 가수 - 제목.flac", artistTag = "태그 가수").artist)
    }
    @Test fun lrcOffsetAndSongOffsetShareHighlightAndSeekClock() {
        val parsed = LrcParser.parse("[offset:200]\n[00:01.25]하나\n[00:03]둘")
        assertEquals(1050L, parsed[0].timeMs)
        assertEquals(-1, LyricsSynchronizer.indexAt(parsed, 1549, 500))
        assertEquals(0, LyricsSynchronizer.indexAt(parsed, 1550, 500))
        assertEquals(1550L, LyricsSynchronizer.seekTime(parsed[0], 500))
        assertEquals(550L, LyricsSynchronizer.seekTime(parsed[0], -500))
        val offset = LyricsSynchronizer.offsetToNow(parsed[1], 7000)!!
        assertEquals(4200L, offset)
        assertEquals(7000L, LyricsSynchronizer.seekTime(parsed[1], offset))
        assertEquals(1, LyricsSynchronizer.indexAt(parsed, 7000, offset))
        assertEquals(1050L, parsed[0].timeMs)
    }
    @Test fun earlierLyricsBeforeZeroStayTimedAndPlainLyricsCannotSeekOrSync() {
        assertEquals(0, LyricsSynchronizer.indexAt(lines, 0, -1500))
        assertEquals(0L, LyricsSynchronizer.seekTime(lines[0], -1500))
        val plain = LyricLine(-1, "plain")
        assertEquals(-1, LyricsSynchronizer.indexAt(listOf(plain), 9000, 500))
        assertNull(LyricsSynchronizer.seekTime(plain, 500))
        assertNull(LyricsSynchronizer.offsetToNow(plain, 9000))
        assertEquals(Long.MAX_VALUE, LyricsSynchronizer.seekTime(lines[0], Long.MAX_VALUE))
    }
    @Test fun successfulCacheAndPerSongOffsetsSurviveStorageRecreation() {
        val dir = temp.newFolder()
        val first = LyricsStorage(dir)
        first.write(query, lines)
        assertTrue(first.setOffset("서버1:/노래.flac", -750))
        assertTrue(first.setOffset("서버2:/노래.flac", 2000))
        val restored = LyricsStorage(dir) { Long.MAX_VALUE - 1 }
        assertEquals(lines, restored.read(query)!!.lines)
        assertEquals(-750L, restored.offset("서버1:/노래.flac"))
        assertEquals(2000L, restored.offset("서버2:/노래.flac"))
        assertEquals(0L, restored.offset("other"))
        assertNull(restored.read(query.copy(album = "다른 앨범")))
    }
    @Test fun cachesLongUtf8LinesWithoutDataOutputUtfLimit() {
        val dir = temp.newFolder()
        val longLine = listOf(LyricLine(-1, "가".repeat(70_000)))
        LyricsStorage(dir).write(query, longLine)
        assertEquals(longLine, LyricsStorage(dir).read(query)!!.lines)
    }
    @Test fun expandedLyricsCannotGrowCachePastItsSizeBound() {
        val dir = temp.newFolder()
        val storage = LyricsStorage(dir)
        storage.write(query, lines)
        storage.write(query, List(20_000) { LyricLine(1000, "x".repeat(1024)) })
        assertEquals(lines, storage.read(query)!!.lines)
        assertTrue(dir.listFiles()!!.all { it.length() <= 4 * 1024 * 1024 })
    }
    @Test fun negativeCacheExpiresAfterFifteenMinutesAndCorruptionIsAMiss() {
        var now = 100L
        val dir = temp.newFolder()
        val storage = LyricsStorage(dir) { now }
        storage.write(query, emptyList())
        assertEquals(emptyList<LyricLine>(), LyricsStorage(dir) { now }.read(query)!!.lines)
        now += LyricsStorage.MISSING_TTL_MS
        assertNull(storage.read(query))
        storage.write(query, lines)
        dir.listFiles()!!.first { it.name.startsWith("lyrics-") }.writeText("broken")
        assertNull(storage.read(query))
    }
    @Test fun cacheWorksOfflineAndDisabledSettingNeverFetches() = runBlocking {
        val dir = temp.newFolder()
        val storage = LyricsStorage(dir)
        var calls = 0
        val repo = OnlineLyricsRepository(storage, listOf(LyricsSource { calls++; lines }))
        assertEquals(emptyList<LyricLine>(), repo.load(query, false))
        assertEquals(0, calls)
        assertEquals(lines, repo.load(query, true))
        assertEquals(lines, OnlineLyricsRepository(LyricsStorage(dir), listOf(LyricsSource { error("offline") })).load(query, false))
        assertEquals(1, calls)
    }
    @Test fun errorsAreQuietAndNegativelyCachedWithoutRepeatedFetches() = runBlocking {
        val storage = LyricsStorage(temp.newFolder())
        var calls = 0
        val repo = OnlineLyricsRepository(storage, listOf(LyricsSource { calls++; throw java.io.IOException("offline") }))
        assertTrue(repo.load(query, true).isEmpty())
        assertTrue(repo.load(query, true).isEmpty())
        assertEquals(1, calls)
    }
    @Test fun repositoryCancellationIsNotCachedAsMissing() = runBlocking {
        val storage = LyricsStorage(temp.newFolder())
        val started = CompletableDeferred<Unit>()
        val job = launch { OnlineLyricsRepository(storage, listOf(LyricsSource { started.complete(Unit); awaitCancellation() })).load(query, true) }
        started.await(); job.cancelAndJoin()
        assertNull(storage.read(query))
    }
    @Test fun getEncodesKoreanAndReservedCharactersAndPrefersSyncedLyrics() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json(record()))
            val client = LrclibClient(baseUrl = server.url("/"))
            assertEquals(lines, client.fetch(query))
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("/api/get", request.requestUrl!!.encodedPath)
            assertEquals(query.artist, request.requestUrl!!.queryParameter("artist_name"))
            assertEquals(query.title, request.requestUrl!!.queryParameter("track_name"))
            assertEquals(query.album, request.requestUrl!!.queryParameter("album_name"))
            assertEquals("240.0", request.requestUrl!!.queryParameter("duration"))
            // 2026-11-02: verify the installed build identity across subsequent test releases.
            assertEquals("SLmusic/${com.siroloki.slmusic.BuildConfig.VERSION_NAME} (Android)", request.getHeader("User-Agent"))
            assertFalse(request.path!!.contains("아이유"))
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun getFailureFallsBackToSearchAndTimedLyricsWinOverCloserPlain() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(json("[${record(200.0)},${record(243.0, null, "가까운 일반 가사")}]"))
            assertEquals(lines, LrclibClient(baseUrl = server.url("/")).fetch(query))
            server.takeRequest()
            val search = server.takeRequest()
            assertEquals("/api/search", search.requestUrl!!.encodedPath)
            assertEquals(query.title, search.requestUrl!!.queryParameter("track_name"))
            assertNull(search.requestUrl!!.queryParameter("duration"))
        }
    }
    @Test fun syncedSearchResultWinsWithinDurationBandAndPlainIsFallback() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json(record(synced = null, plain = null)))
            server.enqueue(json("[${record(240.0, null)},${record(242.0)}]"))
            assertEquals(lines, LrclibClient(baseUrl = server.url("/")).fetch(query))
            server.enqueue(json(record(synced = null)))
            server.enqueue(json("[]"))
            assertEquals(listOf(LyricLine(-1, "일반 가사")), LrclibClient(baseUrl = server.url("/")).fetch(query))
        }
    }
    @Test fun malformedResponseAndBothFailuresReturnEmpty() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json("not json"))
            server.enqueue(MockResponse().setResponseCode(500))
            assertTrue(LrclibClient(baseUrl = server.url("/")).fetch(query).isEmpty())
        }
    }
    @Test fun rateLimitHonorsRetryAfterAcrossTracks() = runBlocking {
        MockWebServer().use { server ->
            var now = 10_000L
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
            val client = LrclibClient(baseUrl = server.url("/"), now = { now })
            assertTrue(client.fetch(query).isEmpty())
            assertTrue(client.fetch(query.copy(title = "other")).isEmpty())
            assertEquals(1, server.requestCount)
            now += 120_000
            server.enqueue(json(record()))
            assertEquals(lines, client.fetch(query))
        }
    }
    @Test fun timeoutFallsBackToSearchAndCancellationStopsBodyRead() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(json("[${record()}]"))
            val http = OkHttpClient.Builder().callTimeout(300, TimeUnit.MILLISECONDS).build()
            assertEquals(lines, LrclibClient(http, server.url("/")).fetch(query))
        }
        MockWebServer().use { server ->
            server.enqueue(json(record()).throttleBody(1, 1, TimeUnit.SECONDS))
            val client = LrclibClient(baseUrl = server.url("/"))
            val job = launch(Dispatchers.IO) { client.fetch(query) }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            withTimeout(1500) { job.cancelAndJoin() }
            assertEquals(1, server.requestCount)
        }
    }
}
