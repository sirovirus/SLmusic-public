package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.data.source.RangeSource
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class LyricsStartSyncTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val lrc = "[offset:+30000]\n[00:31.25]first\n[00:34.50]second"
    private fun source(bytes: ByteArray) = object : RangeSource {
        override val length = bytes.size.toLong()
        override fun open(offset: Long) = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }
    private fun embedded(text: String): RangeSource {
        val payload = byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(0) + text.toByteArray()
        val frame = "USLT".toByteArray() + ByteBuffer.allocate(4).putInt(payload.size).array() + byteArrayOf(0, 0) + payload
        val n = frame.size
        return source("ID3".toByteArray() + byteArrayOf(3, 0, 0, (n shr 21).toByte(), ((n shr 14) and 127).toByte(), ((n shr 7) and 127).toByte(), (n and 127).toByte()) + frame)
    }
    private fun assertEarlySelection(lines: List<LyricLine>) {
        assertEquals(listOf(LyricLine(1250, "first"), LyricLine(4500, "second")), lines)
        assertEquals(-1, LyricsSynchronizer.indexAt(lines, 1249))
        assertEquals(0, LyricsSynchronizer.indexAt(lines, 1250))
        assertEquals(0, LyricsSynchronizer.indexAt(lines, 3300))
        assertEquals(1, LyricsSynchronizer.indexAt(lines, 4500))
        assertEquals(0, LyricsSynchronizer.indexAt(lines, 1500))
    }
    @Test fun positiveLrcOffsetAdvancesSidecarAndEmbeddedFromFirstLine() {
        assertEarlySelection(LyricsLoader.readSidecar(source(lrc.toByteArray())))
        assertEarlySelection(LyricsExtractor.extract(embedded(lrc)))
    }
    @Test fun alsongCentisecondsAndOffsetUseSamePlaybackClock() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""<root><ST_GET_RESEMBLELYRIC2_RETURN><strTitle>fixture</strTitle><strArtistName>artist</strArtistName><strLyric><![CDATA[[offset:+30000]<br>[00:31.25]first<br>[00:34.50]second]]></strLyric></ST_GET_RESEMBLELYRIC2_RETURN></root>"""))
            assertEarlySelection(AlsongLyricsClient(endpoint = server.url("/")).fetch(LyricsQuery("artist", "fixture", "", 0)))
        }
    }
    @Test fun embeddedSyltMillisecondsRetainAbsoluteStartWithoutInventedAudioDelay() {
        fun be(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
        val payload = byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(2, 1, 0) +
            "first".toByteArray() + byteArrayOf(0) + be(1250) + "second".toByteArray() + byteArrayOf(0) + be(4500)
        val frame = "SYLT".toByteArray() + be(payload.size) + byteArrayOf(0, 0) + payload
        val n = frame.size
        val bytes = "ID3".toByteArray() + byteArrayOf(3, 0, 0, (n shr 21).toByte(), ((n shr 14) and 127).toByte(), ((n shr 7) and 127).toByte(), (n and 127).toByte()) + frame
        assertEarlySelection(LyricsExtractor.extract(source(bytes)))
    }
    @Test fun negativeOffsetDelaysAndExtremeOffsetsSaturate() {
        assertEquals(1500L, LrcParser.parse("[offset:-500]\n[00:01]line").single().timeMs)
        assertEquals(0L, LrcParser.parse("[offset:9223372036854775807]\n[00:01]line").single().timeMs)
        assertEquals(Long.MAX_VALUE, LrcParser.parse("[offset:-9223372036854775808]\n[00:01]line").single().timeMs)
    }
    @Test fun plainEmbeddedIsExplicitlyUnsynchronized() {
        val lines = LyricsExtractor.extract(embedded("first\nsecond"))
        assertTrue(lines.all { it.timeMs == -1L })
        assertEquals(-1, LyricsSynchronizer.indexAt(lines, 33000))
        assertNull(LyricsSynchronizer.seekTime(lines.first(), 500))
        assertTrue(lyricsStatusText(false, LyricsResult(lines, "파일 내장")).contains("시간 정보 없는 가사"))
        assertTrue(lyricsStatusText(true, LyricsResult(lines, "파일 내장")).contains("시간 정보 없는 가사"))
    }
    @Test fun localPlainFallsBackToOnlineTimedButSurvivesMissAndDisabledNetwork() = runBlocking {
        val local = LyricsResult(listOf(LyricLine(-1, "plain")), "파일 내장")
        val online = LyricsResult(listOf(LyricLine(1000, "timed")), "알송")
        assertEquals(online, LyricsLoader.preferTimed(local) { online })
        assertEquals(local, LyricsLoader.preferTimed(local) { LyricsResult() })
        assertEquals(local, LyricsLoader.preferTimed(local) { LyricsResult(listOf(LyricLine(-1, "other")), "벅스") })
        assertEquals(online, LyricsLoader.preferTimed(online) { error("timed local needs no request") })
        val replacement = LyricsResult(listOf(LyricLine(500, "replacement")), "벅스")
        assertEquals(replacement, LyricsLoader.preferTimed(online, forceOnline = true) { replacement })
    }
    @Test fun onlinePriorityCacheDisabledRetryAndSavedSongDelaySurviveLocalFallback() = runBlocking {
        val dir = temp.newFolder()
        val storage = LyricsStorage(dir)
        val query = LyricsQuery("artist", "fixture", "", 0)
        val local = LyricsResult(listOf(LyricLine(-1, "plain")), "파일 내장")
        var calls = 0
        val repo = OnlineLyricsRepository(storage, listOf(
            object : LyricsSource {
                override val label = "벅스"
                override suspend fun fetch(query: LyricsQuery) = listOf(LyricLine(-1, "online plain")).also { calls++ }
            },
            object : LyricsSource {
                override val label = "알송"
                override suspend fun fetch(query: LyricsQuery) = LrcParser.parse(lrc).also { calls++ }
            },
            LyricsSource { error("LRCLIB should not run after timed Alsong") }
        ))
        assertEquals(local, LyricsLoader.preferTimed(local) { repo.loadResult(query, false) })
        assertEquals(0, calls)
        val chosen = LyricsLoader.preferTimed(local) { repo.loadResult(query, true) }
        assertEquals("알송", chosen.source)
        assertEquals(1250L, chosen.lines.first().timeMs)
        assertEquals(2, calls)
        assertEquals(chosen, LyricsLoader.preferTimed(local) { repo.loadResult(query, false) })
        assertEquals(2, calls)
        assertEquals(chosen, repo.loadResult(query, true, force = true))
        assertEquals(4, calls)
        assertTrue(storage.setOffset("song", 500))
        val restored = LyricsStorage(dir).offset("song")
        assertEquals(500L, restored)
        assertEquals(0L, LyricsStorage(dir).offset("other-song"))
        assertEquals(-1, LyricsSynchronizer.indexAt(chosen.lines, 1749, restored))
        assertEquals(0, LyricsSynchronizer.indexAt(chosen.lines, 1750, restored))
    }
    @Test fun realIntroIsNotRemovedAndStatusExplainsWaitingWithUserDelay() {
        val result = LyricsResult(listOf(LyricLine(40000, "first")), "파일 내장")
        assertEquals(-1, LyricsSynchronizer.indexAt(result.lines, 33000))
        assertTrue(lyricsStatusText(false, result, playbackMs = 33000, offsetMs = 500).contains("첫 가사 대기 · 0:40"))
        assertFalse(lyricsStatusText(false, result, playbackMs = 40500, offsetMs = 500).contains("대기"))
    }
    @Test fun userDelayStillDelaysAfterFormatCorrectionAndLongPressAlignsExactly() {
        val lines = LrcParser.parse(lrc)
        assertEquals(1750L, LyricsSynchronizer.seekTime(lines[0], 500))
        assertEquals(-1, LyricsSynchronizer.indexAt(lines, 1749, 500))
        assertEquals(0, LyricsSynchronizer.indexAt(lines, 1750, 500))
        val offset = LyricsSynchronizer.offsetToNow(lines[1], 3300)!!
        assertEquals(-1200L, offset)
        assertEquals(3300L, LyricsSynchronizer.seekTime(lines[1], offset))
        assertEquals(1, LyricsSynchronizer.indexAt(lines, 3300, offset))
    }
}
