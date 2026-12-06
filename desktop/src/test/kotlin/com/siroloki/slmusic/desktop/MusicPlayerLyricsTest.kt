package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.domain.lyrics.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter

class MusicPlayerLyricsTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val lines = listOf(LyricLine(1000, "첫 줄"), LyricLine(2000, "둘째 줄"))
    private fun track(i: Int) = AudioTrack("1|$i", 1, "/$i.mp3", "$i.mp3", "가수", 60_000)
    private fun ui(action: () -> Unit) = SwingUtilities.invokeAndWait(action)
    private fun await(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) {
            while (true) {
                var done = false
                ui { done = condition() }
                if (done) break
                delay(10)
            }
        }
    }
    private inner class Fixture(source: LyricsSource, local: LyricsResult = LyricsResult(), val dir: File = temp.newFolder(),
                                offsetReadable: Boolean = true) : AutoCloseable {
        val files = DesktopLyricsFiles(dir)
        val resolver = DesktopSourceResolver(File(dir, "cache"), { "" })
        lateinit var player: MusicPlayer
        var state = MusicPlayer.State()
        init {
            ui {
                player = MusicPlayer(null, resolver, {
                    assertTrue("모든 상태 콜백은 EDT", SwingUtilities.isEventDispatchThread())
                    state = it
                }, { _, _, _ -> fail() }, dataDir = dir, lyricsFiles = files, lyricsSources = listOf(source),
                    loadLocalLyrics = { _, _ -> local }, lyricsMetadataWaitMs = 0)
                player.register(ServerForm.local(1, dir))
                player.playTracks(listOf(track(0), track(1)), 0)
            }
            await { if (offsetReadable) state.lyricOffsetReady else state.lyricsMessage?.contains("읽기 실패") == true }
        }
        fun find(artist: String? = null, title: String? = null) { ui { player.findLyrics(artist, title) } }
        fun idle() = await { !state.lyricsLoading }
        override fun close() {
            ui { player.close() }
            runBlocking { withTimeout(5000) { player.awaitClosed() } }
            resolver.close()
        }
    }

    @Test fun pastedFilenameManualSuccessIsAlsoCachedUnderOriginalSongAndExplicitSearchBypassesOffline() {
        val calls = AtomicInteger()
        var requested: LyricsQuery? = null
        Fixture(LyricsSource { requested = it; calls.incrementAndGet(); lines }).use { f ->
            var original: LyricsQuery? = null
            ui { original = f.player.currentLyricsQuery(); f.player.setOnlineLyrics(false) }
            f.idle(); assertEquals(0, calls.get())
            f.find("", "01. 가수 - 노래.mp3"); f.idle()
            assertEquals("가수", requested!!.artist); assertEquals("노래", requested!!.title)
            assertEquals(lines, f.state.lyrics)
            assertEquals(lines, f.files.storage.read(original!!)!!.lines)
            assertFalse(f.state.onlineLyrics)
            f.close()
            assertFalse(DesktopLyricsFiles(f.dir).onlineEnabled())
        }
    }

    @Test fun forceSearchBypassesSuccessfulAndMissingCacheAndLocalTimedLyrics() {
        val calls = AtomicInteger()
        Fixture(LyricsSource { calls.incrementAndGet(); lines }, LyricsResult(listOf(LyricLine(300, "로컬")), "LRC")).use { f ->
            var query: LyricsQuery? = null; ui { query = f.player.currentLyricsQuery() }
            f.files.storage.write(query!!, emptyList(), "실패 캐시")
            f.find(); f.idle(); assertEquals(1, calls.get()); assertEquals(lines, f.state.lyrics)
            f.find(); f.idle(); assertEquals(2, calls.get())
            assertEquals(lines, f.state.lyrics)
            assertFalse(f.state.playing)
        }
    }

    @Test fun disablingOnlineCancelsInFlightSearchAndStillShowsExistingCache() {
        val entered = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>(); val calls = AtomicInteger()
        Fixture(LyricsSource { calls.incrementAndGet(); entered.complete(Unit); withContext(NonCancellable) { gate.await() }; lines }).use { f ->
            var query: LyricsQuery? = null; ui { query = f.player.currentLyricsQuery() }
            val cached = listOf(LyricLine(800, "저장된 가사"))
            f.files.storage.write(query!!, cached, "저장")
            f.find(); runBlocking { withTimeout(5000) { entered.await() } }
            ui { f.player.setOnlineLyrics(false) }
            f.idle(); assertEquals(cached, f.state.lyrics); assertEquals(1, calls.get())
            gate.complete(Unit)
            ui { }
            assertFalse(f.state.lyricsLoading); assertEquals(cached, f.state.lyrics)
        }
    }

    @Test fun lateOldTrackAndLateOldRequestCannotReplaceCurrentLyrics() {
        for (changeTrack in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
            Fixture(LyricsSource { query ->
                if (query.title == "old") {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    finished.complete(Unit)
                    listOf(LyricLine(1, "늦은 결과"))
                } else lines
            }).use { f ->
                f.find("가수", "old"); runBlocking { withTimeout(5000) { entered.await() } }
                ui { if (changeTrack) f.player.select(1); f.player.findLyrics("가수", "new") }
                f.idle(); assertEquals(lines, f.state.lyrics)
                release.complete(Unit)
                runBlocking { withTimeout(5000) { finished.await() } }
                ui { }; ui { }
                assertEquals(if (changeTrack) track(1) else track(0), f.state.track)
                assertEquals(lines, f.state.lyrics)
                assertNull(f.files.storage.read(LyricsQuery.manual("가수", "old")))
            }
        }
    }

    @Test fun pauseCancelsSearchExplicitRetryAndResumeCanSearchAgain() {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val calls = AtomicInteger()
        Fixture(LyricsSource {
            if (calls.incrementAndGet() == 1) { entered.complete(Unit); release.await() }
            lines
        }).use { f ->
            f.find(); runBlocking { withTimeout(5000) { entered.await() } }
            ui { f.player.pause() }
            assertTrue(f.state.lyricsCancelled); assertFalse(f.state.lyricsLoading); assertTrue(f.state.lyrics.isEmpty())
            f.find(); f.idle()
            assertEquals(lines, f.state.lyrics); assertFalse(f.state.lyricsCancelled)
            assertFalse(f.state.playing)
        }
        val again = AtomicInteger()
        Fixture(LyricsSource { again.incrementAndGet(); lines }).use { f ->
            ui { f.player.findLyrics(); f.player.pause() }
            assertTrue(f.state.lyricsCancelled)
            ui {
                MusicPlayer::class.java.getDeclaredMethod("resumeLoadedPlayback").apply { isAccessible = true }.invoke(f.player)
            }
            f.idle(); assertEquals(lines, f.state.lyrics); assertFalse(f.state.lyricsCancelled)
        }
    }

    @Test fun offsetControlsSeekAndSyncUseSameSignValidateSongAndSurviveRestart() {
        val dir = temp.newFolder()
        Fixture(LyricsSource { lines }, dir = dir).use { f ->
            f.find(); f.idle()
            ui { f.player.adjustLyricOffset(500); f.player.seekLyric(track(0).key, lines[0]) }
            assertEquals(500L, f.state.lyricOffsetMs); assertEquals(1500L, f.state.time)
            assertEquals(0, LyricsSynchronizer.indexAt(lines, f.state.time, f.state.lyricOffsetMs))
            ui { f.player.adjustLyricOffset(-500); f.player.seek(5000); f.player.syncLyricToNow(track(0).key, lines[0]) }
            assertEquals(4000L, f.state.lyricOffsetMs)
            ui { f.player.syncLyricToNow(track(1).key, lines[0]); f.player.syncLyricToNow(track(0).key, LyricLine(4, "잘못된 줄")) }
            assertEquals(4000L, f.state.lyricOffsetMs)
            ui { f.player.select(1) }; await { f.state.lyricOffsetReady }
            assertEquals(0L, f.state.lyricOffsetMs)
            ui { f.player.syncLyricToNow(track(0).key, lines[0]); f.player.select(0) }
            await { f.state.lyricOffsetReady }; assertEquals(4000L, f.state.lyricOffsetMs)
        }
        Fixture(LyricsSource { lines }, dir = dir).use { f ->
            assertEquals(4000L, f.state.lyricOffsetMs)
            f.find(); f.idle()
            ui { f.player.adjustLyricOffset(-500) }
            assertEquals(3500L, f.state.lyricOffsetMs)
            ui { f.player.close() }
            val closed = f.state
            ui { f.player.adjustLyricOffset(500); f.player.syncLyricToNow(track(0).key, lines[0]); f.player.seekLyric(track(0).key, lines[1]) }
            assertEquals(closed, f.state)
        }
        assertEquals(3500L, DesktopLyricsFiles(dir).offset(track(0).key))
    }

    @Test fun plainLyricsDisableTimeControlsAndExtremeOffsetsSaturate() {
        Fixture(LyricsSource { listOf(LyricLine(-1, "일반 가사")) }).use { f ->
            f.find(); f.idle()
            ui { f.player.adjustLyricOffset(500); f.player.syncLyricToNow(track(0).key, f.state.lyrics[0]); f.player.seekLyric(track(0).key, f.state.lyrics[0]) }
            assertEquals(0L, f.state.lyricOffsetMs); assertEquals(0L, f.state.time)
        }
        val dir = temp.newFolder(); DesktopLyricsFiles(dir).saveOffset(track(0).key, Long.MAX_VALUE, 1)
        Fixture(LyricsSource { lines }, dir = dir).use { f ->
            f.find(); f.idle()
            ui { f.player.adjustLyricOffset(500) }
            assertEquals(Long.MAX_VALUE, f.state.lyricOffsetMs)
            ui { f.player.seekLyric(track(0).key, lines[0]) }
            assertEquals(60_000L, f.state.time)
        }
    }

    @Test fun failedOffsetAndPreferenceReadsBlockAdjustmentAndClosePreservesOriginalData() {
        val dir = temp.newFolder(); val files = DesktopLyricsFiles(dir)
        files.saveOffset(track(0).key, 1500, 1); files.saveOnlineEnabled(false, 2)
        val offset = File(dir, "lyrics").listFiles()!!.single { it.name.startsWith("offset-") }
        val settings = File(dir, "lyrics-settings.json")
        val offsetBytes = offset.readBytes(); val settingsBytes = settings.readBytes()
        val heldOffset = File(dir, "held-offset"); val heldSettings = File(dir, "held-settings")
        check(offset.renameTo(heldOffset)); check(offset.mkdir())
        check(settings.renameTo(heldSettings)); check(settings.mkdir())
        try {
            Fixture(LyricsSource { lines }, dir = dir, offsetReadable = false).use { f ->
                assertFalse(f.state.lyricOffsetReady)
                f.find(); f.idle()
                ui { f.player.adjustLyricOffset(500); f.player.syncLyricToNow(track(0).key, lines[0]) }
                assertEquals(0L, f.state.lyricOffsetMs)
            }
            assertTrue(offset.isDirectory); assertTrue(settings.isDirectory)
            assertArrayEquals(offsetBytes, heldOffset.readBytes()); assertArrayEquals(settingsBytes, heldSettings.readBytes())
        } finally {
            check(offset.delete()); check(heldOffset.renameTo(offset))
            check(settings.delete()); check(heldSettings.renameTo(settings))
        }
        assertEquals(1500L, files.offset(track(0).key)); assertFalse(files.onlineEnabled())
    }

    @Test fun rapidAdjustmentsAndTrackChangeKeepLatestPerSongValuesOnImmediateClose() {
        val dir = temp.newFolder()
        Fixture(LyricsSource { lines }, dir = dir).use { f ->
            f.find(); f.idle()
            ui { repeat(40) { f.player.adjustLyricOffset(500) }; f.player.select(1) }
            await { f.state.lyricOffsetReady }; f.find(); f.idle()
            ui { repeat(20) { f.player.adjustLyricOffset(-500) }; f.player.close() }
        }
        val reopened = DesktopLyricsFiles(dir)
        assertEquals(20_000L, reopened.offset(track(0).key))
        assertEquals(-10_000L, reopened.offset(track(1).key))
    }

    @Test fun closeDuringSearchDiscardsLateResultAndNeverPublishesOffEdt() {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val finished = CompletableDeferred<Unit>()
        Fixture(LyricsSource {
            entered.complete(Unit); withContext(NonCancellable) { release.await() }; finished.complete(Unit); lines
        }).use { f ->
            f.find(); runBlocking { withTimeout(5000) { entered.await() } }
            ui { f.player.close() }
            val stopped = f.state
            release.complete(Unit); runBlocking { withTimeout(5000) { finished.await() } }
            ui { }; assertEquals(stopped, f.state)
        }
    }

    @Test fun queuedVlcTimeLengthAndPlayingFromOldGenerationCannotChangeNewSongLyricsClock() {
        Fixture(LyricsSource { lines }).use { f ->
            f.find(); f.idle()
            val events = Class.forName("${MusicPlayer::class.java.name}\$PlayerEvents")
                .getDeclaredConstructor(MusicPlayer::class.java).apply { isAccessible = true }
                .newInstance(f.player) as MediaPlayerEventAdapter
            fun field(name: String) = MusicPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }
            ui {
                field("activeGeneration").setLong(f.player, field("generation").getLong(f.player))
                events.timeChanged(null, 55_000); events.lengthChanged(null, 100_000); events.playing(null)
                f.player.select(1)
            }
            ui { }
            assertEquals(track(1), f.state.track); assertEquals(0L, f.state.time)
            assertEquals(60_000L, f.state.duration); assertFalse(f.state.playing)
            assertTrue(f.state.lyrics.isEmpty())
        }
    }

    @Test fun autoScrollStopsForFocusDraggingAndReadingThenResumes() {
        var now = 0L; val follow = LyricsFollowState { now }
        assertTrue(follow.canFollow(false, false))
        assertFalse(follow.canFollow(true, false)); assertFalse(follow.canFollow(false, true))
        follow.userInteraction(); now = 2999
        assertFalse(follow.canFollow(false, false))
        now = 3000; assertTrue(follow.canFollow(false, false))
        follow.userInteraction(); follow.reset(); assertTrue(follow.canFollow(false, false))
    }
}
