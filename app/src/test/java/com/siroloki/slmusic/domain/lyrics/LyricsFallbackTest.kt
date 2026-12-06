package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LyricsFallbackTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val query = LyricsQuery("가수", "노래", "앨범", 200_000)
    private val timed = listOf(LyricLine(500, "첫 줄"), LyricLine(1250, "다음 줄"))
    private val plain = listOf(LyricLine(-1, "일반 가사"))

    @Test fun emptyAndErrorAdvanceInOrderToThirdSourceAndPersist() = runBlocking {
        val order = mutableListOf<Int>()
        val dir = temp.newFolder()
        val repo = OnlineLyricsRepository(LyricsStorage(dir), listOf(
            LyricsSource { order += 1; emptyList() },
            LyricsSource { order += 2; throw IOException("blocked") },
            LyricsSource { order += 3; timed }
        ))
        assertEquals(timed, repo.load(query, true))
        assertEquals(listOf(1, 2, 3), order)
        val offline = OnlineLyricsRepository(LyricsStorage(dir), listOf(LyricsSource { error("network used") }))
        assertEquals(timed, offline.load(query, true))
        assertEquals(timed, offline.load(query, false))
    }
    @Test fun firstSyncedSuccessStopsLowerSources() = runBlocking {
        var lowerCalls = 0
        val repo = OnlineLyricsRepository(LyricsStorage(temp.newFolder()), listOf(
            LyricsSource { timed }, LyricsSource { lowerCalls++; emptyList() }, LyricsSource { lowerCalls++; emptyList() }
        ))
        assertEquals(timed, repo.load(query, true)); assertEquals(0, lowerCalls)
    }
    @Test fun secondSuccessStopsThirdSource() = runBlocking {
        var lastCalled = false
        val repo = OnlineLyricsRepository(LyricsStorage(temp.newFolder()), listOf(
            LyricsSource { emptyList() }, LyricsSource { timed }, LyricsSource { lastCalled = true; emptyList() }
        ))
        assertEquals(timed, repo.load(query, true)); assertFalse(lastCalled)
    }
    @Test fun sourceTimeoutAdvancesWithoutCancellingParent() = runBlocking {
        var sourceCancelled = false
        val repo = OnlineLyricsRepository(LyricsStorage(temp.newFolder()), listOf(
            LyricsSource { try { awaitCancellation() } finally { sourceCancelled = true } }, LyricsSource { timed }
        ), sourceTimeoutMs = 50)
        assertEquals(timed, withTimeout(2000) { repo.load(query, true) })
        assertTrue(sourceCancelled)
        ensureActive()
    }
    @Test fun laterSyncedLyricsBeatEarlierPlainLyrics() = runBlocking {
        val repo = OnlineLyricsRepository(LyricsStorage(temp.newFolder()), listOf(
            LyricsSource { plain }, LyricsSource { emptyList() }, LyricsSource { timed }
        ))
        assertEquals(timed, repo.load(query, true))
    }
    @Test fun firstPlainLyricsSurviveLaterFailureAndAreReusedOffline() = runBlocking {
        val dir = temp.newFolder()
        val repo = OnlineLyricsRepository(LyricsStorage(dir), listOf(
            LyricsSource { plain }, LyricsSource { listOf(LyricLine(-1, "다른 일반 가사")) }, LyricsSource { throw IOException() }
        ))
        assertEquals(plain, repo.load(query, true))
        assertEquals(plain, OnlineLyricsRepository(LyricsStorage(dir), emptyList()).load(query, false))
    }
    @Test fun missingResultIsSharedAcrossRepositoryRecreationThenExpires() = runBlocking {
        var now = 100L
        var calls = 0
        val dir = temp.newFolder()
        val sources = List(3) { LyricsSource { calls++; emptyList() } }
        assertTrue(OnlineLyricsRepository(LyricsStorage(dir) { now }, sources).load(query, true).isEmpty())
        assertTrue(OnlineLyricsRepository(LyricsStorage(dir) { now }, sources).load(query, true).isEmpty())
        assertEquals(3, calls)
        now += 15 * 60 * 1000
        assertTrue(OnlineLyricsRepository(LyricsStorage(dir) { now }, sources).load(query, true).isEmpty())
        assertEquals(6, calls)
    }
    @Test fun externalCancellationStopsFallbackAndDoesNotCacheEvenPartialPlain() = runBlocking {
        val storage = LyricsStorage(temp.newFolder())
        val started = CompletableDeferred<Unit>()
        var thirdCalled = false
        val repo = OnlineLyricsRepository(storage, listOf(
            LyricsSource { plain }, LyricsSource { started.complete(Unit); awaitCancellation() },
            LyricsSource { thirdCalled = true; timed }
        ))
        val job = launch { repo.load(query, true) }
        started.await(); job.cancelAndJoin()
        assertNull(storage.read(query)); assertFalse(thirdCalled)
    }
    @Test fun disabledWithoutCacheNeverFetches() = runBlocking {
        var calls = 0
        val repo = OnlineLyricsRepository(LyricsStorage(temp.newFolder()), listOf(LyricsSource { calls++; timed }))
        assertTrue(repo.load(query, false).isEmpty()); assertEquals(0, calls)
    }
    @Test fun existingV1LyricsAndOffsetsAreKeptWithoutNetwork() = runBlocking {
        val dir = temp.newFolder()
        LyricsStorage(dir).apply { write(query, timed); setOffset("song", -500) }
        val storage = LyricsStorage(dir)
        assertEquals(timed, OnlineLyricsRepository(storage, listOf(LyricsSource { error("network") })).load(query, true))
        assertEquals(-500L, storage.offset("song"))
    }

    @Test fun realClientsFallBackAcrossHttpResponsesThenReuseDiskWithoutAnotherRequest() = runBlocking {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            fun json(body: String) = okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            server.enqueue(json("{\"list\":[]}"))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(503))
            server.enqueue(json("{\"artistName\":\"가수\",\"trackName\":\"노래\",\"syncedLyrics\":\"[00:00.500]첫 줄\\n[00:01.250]다음 줄\"}"))
            val dir = temp.newFolder()
            val sources = listOf(BugsLyricsClient(searchBaseUrl = server.url("/"), lyricsBaseUrl = server.url("/")),
                AlsongLyricsClient(endpoint = server.url("/soap")), LrclibClient(baseUrl = server.url("/")))
            assertEquals(timed, OnlineLyricsRepository(LyricsStorage(dir), sources).load(query, true))
            val paths = List(3) { server.takeRequest().requestUrl!!.encodedPath }
            assertEquals(listOf("/api/getSearchList", "/soap", "/api/get"), paths)
            assertEquals(timed, OnlineLyricsRepository(LyricsStorage(dir), sources).load(query, true))
            assertEquals(3, server.requestCount)
        }
    }
}
