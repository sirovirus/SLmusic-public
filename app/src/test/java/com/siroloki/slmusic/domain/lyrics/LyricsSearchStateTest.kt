package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.DataOutputStream

class LyricsSearchStateTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val query = LyricsQuery.from("040 조째즈 - 모르시나요(PROD.로코베리).flac", artistTag = "조째즈")
    private val lines = listOf(LyricLine(1000, "fixture"))
    @Test fun normalizedThenOriginalTitleAreTriedBeforeNextProviderAndSourceSurvivesRestart() = runBlocking {
        val order = mutableListOf<String>()
        val storage = LyricsStorage(temp.newFolder())
        fun source(label: String, found: Boolean) = object : LyricsSource {
            override val label = label
            override suspend fun fetch(query: LyricsQuery): List<LyricLine> {
                order += "$label:${query.title}"
                return if (found && query.title.contains("PROD")) lines else emptyList()
            }
        }
        val repo = OnlineLyricsRepository(storage, listOf(source("벅스", false), source("알송", true), source("LRCLIB", true)))
        val result = repo.loadResult(query, true)
        assertEquals(lines, result.lines); assertEquals("알송", result.source)
        assertEquals(listOf("벅스:모르시나요", "벅스:모르시나요(PROD.로코베리)", "알송:모르시나요", "알송:모르시나요(PROD.로코베리)"), order)
        assertEquals(result, OnlineLyricsRepository(storage, emptyList()).loadResult(query, false))
    }
    @Test fun retryBypassesMissingAndSuccessfulCacheAndManualFieldsReachProvider() = runBlocking {
        val storage = LyricsStorage(temp.newFolder())
        var received: LyricsQuery? = null
        val repo = OnlineLyricsRepository(storage, listOf(LyricsSource { received = it; lines }))
        storage.write(query, emptyList())
        assertTrue(repo.load(query, true).isEmpty()); assertNull(received)
        assertEquals(lines, repo.loadResult(query, true, force = true).lines)
        received = null
        assertEquals(lines, repo.load(query, true)); assertNull(received)
        val manual = query.copy(artist = "수정 가수", title = "수정 제목")
        assertEquals(lines, repo.loadResult(manual, true, force = true).lines)
        assertEquals(manual, received)
    }
    @Test fun cancelledRetryCannotEraseExistingLyricsOrOverwriteSource() = runBlocking {
        val storage = LyricsStorage(temp.newFolder()).apply { write(query, lines, "벅스") }
        val started = CompletableDeferred<Unit>()
        val repo = OnlineLyricsRepository(storage, listOf(LyricsSource { started.complete(Unit); awaitCancellation() }))
        val job = launch { repo.loadResult(query, true, force = true) }
        started.await(); job.cancelAndJoin()
        assertEquals("벅스", storage.read(query)!!.source); assertEquals(lines, storage.read(query)!!.lines)
    }
    @Test fun v1CacheRemainsReadableAndDoesNotInventAProvider() {
        val dir = temp.newFolder(); val storage = LyricsStorage(dir)
        storage.write(query, lines)
        DataOutputStream(dir.listFiles()!!.single().outputStream()).use {
            it.writeInt(1); it.writeLong(Long.MAX_VALUE); it.writeInt(1)
            it.writeLong(1000); val bytes = "fixture".toByteArray(); it.writeInt(bytes.size); it.write(bytes)
        }
        assertEquals(lines, storage.read(query)!!.lines); assertEquals("", storage.read(query)!!.source)
        DataOutputStream(dir.listFiles()!!.single().outputStream()).use {
            it.writeInt(1); it.writeLong(Long.MAX_VALUE); it.writeInt(0)
        }
        assertNull("test10 false misses must be searched again", storage.read(query))
    }
    @Test fun statusDistinguishesSearchingFoundAndMissingIncludingEmbedded() {
        assertTrue(lyricsStatusText(true, LyricsResult()).contains("찾는 중"))
        for (source in listOf("벅스", "알송", "LRCLIB", "파일 내장", "LRC 파일"))
            assertTrue(lyricsStatusText(false, LyricsResult(lines, source)).contains("가져옴 · 출처: $source"))
        assertTrue(lyricsStatusText(false, LyricsResult()).contains("못 찾음"))
        assertTrue(lyricsStatusText(false, LyricsResult(lines)).contains("출처 미상"))
        assertTrue(lyricsStatusText(false, LyricsResult(), false).contains("음악을 선택"))
    }
    @Test fun reportedFileReturnsTimedLyricsFromRealBugs() = runBlocking {
        org.junit.Assume.assumeTrue(System.getenv("SLMUSIC_TEST11_LIVE") == "1")
        val normalized = query.variants().first()
        assertEquals("모르시나요", normalized.title)
        val result = BugsLyricsClient().fetch(normalized)
        assertTrue("real Bugs has no timed lyrics", result.any { it.timeMs >= 0 && it.text.isNotBlank() })
        println("test11 real Bugs artist=${normalized.artist}, title=${normalized.title}, timedRows=${result.count { it.timeMs >= 0 }}")
    }
}
