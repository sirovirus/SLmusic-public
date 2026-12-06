package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.prefs.PlaybackSnapshot
import com.siroloki.slmusic.domain.player.PlaybackQueueManager
import com.siroloki.slmusic.domain.player.PlaybackQueueManager.Repeat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter

/** 실제 Windows/VLC 없이 Swing의 복원·큐 명령과 실제 디스크 저장을 함께 검증한다. */
class MusicPlayerSessionTest {
    @get:Rule val temp = TemporaryFolder()
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }
    private fun onUi(action: () -> Unit) = SwingUtilities.invokeAndWait(action)
    private fun track(i: Int, server: Long = 1) = AudioTrack("$server|$i", server, "/없는폴더/$i.mp3", "$i.mp3", "가수", 60_000)
    private fun field(player: MusicPlayer, name: String) = MusicPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun awaitSaves(player: MusicPlayer) = runBlocking {
        val scope = field(player, "saveScope").get(player) as CoroutineScope
        withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }
    }
    // VLC 없이 실제 이벤트 리스너와 Swing 예약 순서를 검증한다.
    private fun loadedEvents(f: Fixture): MediaPlayerEventAdapter {
        val events = Class.forName("${MusicPlayer::class.java.name}\$PlayerEvents")
            .getDeclaredConstructor(MusicPlayer::class.java).apply { isAccessible = true }
            .newInstance(f.player) as MediaPlayerEventAdapter
        onUi {
            f.player.playTracks(listOf(track(0), track(1)), 0)
            field(f.player, "loadedKey").set(f.player, track(0).key)
            field(f.player, "activeGeneration").setLong(f.player, field(f.player, "generation").getLong(f.player))
            events.playing(null)
        }
        onUi { }
        assertTrue(f.state.playing)
        return events
    }
    private inner class Fixture(
        quarantine: (File, File) -> Unit = { source, target -> Files.move(source.toPath(), target.toPath()); Unit },
        val read: (suspend () -> PlaybackSnapshot?)? = null,
    ) : AutoCloseable {
        val dir = temp.newFolder()
        val store = DesktopStore(dir, cipher, quarantine)
        val states = LinkedBlockingQueue<MusicPlayer.State>()
        val resolver = DesktopSourceResolver(File(dir, "cache"), { "" })
        lateinit var player: MusicPlayer
        var state = MusicPlayer.State()
        init {
            store.saveServer(ServerForm.local(0, dir), "")
            onUi {
                player = MusicPlayer(null, resolver, { state = it; states.add(it) }, { _, _, _ -> fail("인증서 요청 없음") },
                    store, dir, read ?: { store.playbackSnapshot() })
                player.register(store.server(1)!!)
            }
        }
        fun awaitRestored() {
            // 복원 콜백은 큐 상태와 함께 한 번 더 온다.
            assertNotNull(states.poll(5, TimeUnit.SECONDS))
            assertNotNull(states.poll(5, TimeUnit.SECONDS))
            onUi { }
        }
        override fun close() { onUi { player.close() }; resolver.close() }
    }

    @Test fun restartRestoresQueuePositionModesVolumePausedWithoutOpeningMissingFile() {
        Fixture().use { f ->
            val saved = PlaybackSnapshot(listOf(track(0), track(1)), 1, 23_456)
            f.store.savePlaybackSnapshot(saved, 0)
            // 설정은 MusicPlayer 생성 시 읽으므로, 재시작 인스턴스로 확인한다.
            onUi { f.player.close() }
            f.store.savePlaybackSettings(DesktopPlaybackSettings(true, Repeat.ONE, 17))
            onUi {
                f.player = MusicPlayer(null, f.resolver, { f.state = it; f.states.add(it) }, { _, _, _ -> fail() }, f.store, f.dir)
                f.player.register(f.store.server(1)!!)
                f.player.restore()
            }
            f.awaitRestored()
            assertEquals(saved.tracks, f.state.queue)
            assertEquals(track(1), f.state.track)
            assertEquals(23_456L, f.state.time)
            assertEquals(60_000L, f.state.duration)
            assertEquals(1, f.state.index)
            assertTrue(f.state.shuffle); assertEquals(Repeat.ONE, f.state.repeat); assertEquals(17, f.state.volume)
            assertFalse(f.state.playing); assertFalse(f.state.loading); assertNull(f.state.error)
            onUi { f.player.seek(100_000) }
            assertEquals(60_000L, f.state.time)
            onUi { f.player.seek(-1) }
            assertEquals(0L, f.state.time)
        }
    }

    @Test fun lateRestoreDoesNotOverwriteNewQueueOrPosition() {
        val delayed = CompletableDeferred<PlaybackSnapshot?>()
        Fixture { delayed.await() }.use { f ->
            var restoring: Job? = null
            onUi { restoring = f.player.restore(); f.player.playTracks(listOf(track(5)), 0); f.player.seek(4321) }
            delayed.complete(PlaybackSnapshot(listOf(track(0)), 0, 900))
            runBlocking { withTimeout(5000) { restoring!!.join() } }
            assertEquals(track(5), f.state.track)
            assertEquals(4321L, f.state.time)
            // 완료 여부를 디스크까지 확인한다. 닫기 직전 저장도 새 선택이어야 한다.
            onUi { f.player.close() }
            assertEquals(listOf(track(5)), f.store.playbackSnapshot()!!.tracks)
            assertEquals(4321L, f.store.playbackSnapshot()!!.positionMs)
        }
    }

    @Test fun closeBeforeRestoreFinishesPreservesExistingDiskSnapshot() {
        val delayed = CompletableDeferred<PlaybackSnapshot?>()
        Fixture { delayed.await() }.use { f ->
            val saved = PlaybackSnapshot(listOf(track(0)), 0, 900)
            f.store.savePlaybackSnapshot(saved, 0)
            onUi { f.player.restore(); f.player.close() }
            delayed.complete(null)
            assertEquals(saved, f.store.playbackSnapshot())
        }
    }

    @Test fun readFailurePreservesOriginalBytesAfterRestorePauseAndClose() {
        lateinit var f: Fixture
        f = Fixture {
            val file = File(f.dir, "playback-queue.json")
            val held = File(f.dir, "held-queue.json")
            check(file.renameTo(held)); check(file.mkdir())
            try { f.store.playbackSnapshot() }
            finally { check(file.delete()); check(held.renameTo(file)) }
        }
        f.use {
            f.store.savePlaybackSnapshot(PlaybackSnapshot(listOf(track(0)), 0, 23_456), 0)
            val file = File(f.dir, "playback-queue.json")
            val original = file.readBytes()
            var job: Job? = null
            onUi { job = f.player.restore() }
            runBlocking { withTimeout(5000) { job!!.join() } }
            awaitSaves(f.player)
            assertArrayEquals("복원 직후", original, file.readBytes())
            onUi { f.player.pause(); f.player.toggleShuffle(); f.player.cycleRepeat() }
            awaitSaves(f.player)
            assertArrayEquals("새 큐 선택 없이 정지·설정 변경", original, file.readBytes())
            onUi { f.player.close() }
            assertArrayEquals("정상 종료 뒤", original, file.readBytes())
        }
    }

    @Test fun readFailureAllowsExplicitNewQueueToReplaceOriginalSnapshot() {
        Fixture { throw java.io.IOException("모의 읽기 실패") }.use { f ->
            f.store.savePlaybackSnapshot(PlaybackSnapshot(listOf(track(0)), 0, 23_456), 0)
            var job: Job? = null
            onUi { job = f.player.restore() }
            runBlocking { withTimeout(5000) { job!!.join() } }
            onUi { f.player.playTracks(listOf(track(5)), 0); f.player.seek(4_321) }
            awaitSaves(f.player)
            assertEquals(PlaybackSnapshot(listOf(track(5)), 0, 4_321), f.store.playbackSnapshot())
            onUi { f.player.close() }
            assertEquals(PlaybackSnapshot(listOf(track(5)), 0, 4_321), f.store.playbackSnapshot())
        }
    }

    @Test fun failedQuarantinePreservesBrokenBytesAfterRestoreAndClose() {
        Fixture(quarantine = { _, _ -> throw java.io.IOException("모의 격리 실패") }).use { f ->
            val file = File(f.dir, "playback-queue.json")
            file.writeText("{broken queue")
            val original = file.readBytes()
            var job: Job? = null
            onUi { job = f.player.restore() }
            runBlocking { withTimeout(5000) { job!!.join() } }
            awaitSaves(f.player)
            assertArrayEquals("격리 실패 직후", original, file.readBytes())
            onUi { f.player.close() }
            assertArrayEquals("격리 실패 후 정상 종료", original, file.readBytes())
        }
    }

    @Test fun pauseBeforeSuccessfulRestoreStillRestoresPausedQueue() {
        val delayed = CompletableDeferred<PlaybackSnapshot?>()
        Fixture { delayed.await() }.use { f ->
            var job: Job? = null
            onUi { job = f.player.restore(); f.player.pause() }
            delayed.complete(PlaybackSnapshot(listOf(track(0)), 0, 23_456))
            runBlocking { withTimeout(5000) { job!!.join() } }
            assertEquals(track(0), f.state.track)
            assertEquals(23_456L, f.state.time)
            assertFalse(f.state.playing)
        }
    }

    @Test fun missingSnapshotAllowsSavingANewQueue() {
        Fixture().use { f ->
            assertNull(f.store.playbackSnapshot())
            var job: Job? = null
            onUi { job = f.player.restore() }
            runBlocking { withTimeout(5000) { job!!.join() } }
            onUi { f.player.playTracks(listOf(track(5)), 0); f.player.close() }
            assertEquals(PlaybackSnapshot(listOf(track(5)), 0, 0), f.store.playbackSnapshot())
        }
    }

    @Test fun queuedFinishedBeforePauseCannotAdvanceButResumeAcceptsNewFinished() {
        Fixture().use { f ->
            val events = loadedEvents(f)
            onUi { events.finished(null); f.player.pause() }
            onUi { }
            assertEquals(track(0), f.state.track)
            assertFalse(f.state.playing)
            onUi {
                MusicPlayer::class.java.getDeclaredMethod("resumeLoadedPlayback").apply { isAccessible = true }.invoke(f.player)
                events.playing(null)
            }
            onUi { }
            assertTrue(f.state.playing)
            onUi { events.finished(null) }
            onUi { }
            assertEquals(track(1), f.state.track)
        }
    }

    @Test fun queuedErrorBeforePauseCannotScheduleRetryButResumeAcceptsNewError() {
        Fixture().use { f ->
            val events = loadedEvents(f)
            onUi { events.error(null); f.player.pause() }
            onUi { }
            assertEquals(0, field(f.player, "retryCount").getInt(f.player))
            val stoppedGeneration = field(f.player, "generation").getLong(f.player)
            Thread.sleep(1_000)
            onUi { }
            assertEquals(stoppedGeneration, field(f.player, "generation").getLong(f.player))
            assertEquals(track(0), f.state.track)
            assertFalse(f.state.playing)
            assertNull(f.state.error)
            onUi {
                MusicPlayer::class.java.getDeclaredMethod("resumeLoadedPlayback").apply { isAccessible = true }.invoke(f.player)
                events.playing(null)
                events.error(null)
            }
            onUi { }
            assertTrue(f.state.playing)
            assertEquals(1, field(f.player, "retryCount").getInt(f.player))
        }
    }

    @Test fun pauseCancelsRetryAlreadyScheduledByError() {
        Fixture().use { f ->
            val events = loadedEvents(f)
            onUi { events.error(null) }
            onUi { }
            assertEquals(1, field(f.player, "retryCount").getInt(f.player))
            onUi { f.player.pause() }
            val stoppedGeneration = field(f.player, "generation").getLong(f.player)
            Thread.sleep(1_000)
            onUi { }
            assertEquals(stoppedGeneration, field(f.player, "generation").getLong(f.player))
            assertFalse(f.state.playing)
            assertNull(f.state.error)
        }
    }

    @Test fun pauseAndResumeBeforeQueuedEventsRunStillRejectsOldIntent() {
        Fixture().use { f ->
            val events = loadedEvents(f)
            onUi {
                events.finished(null)
                events.error(null)
                f.player.pause()
                MusicPlayer::class.java.getDeclaredMethod("resumeLoadedPlayback").apply { isAccessible = true }.invoke(f.player)
                events.playing(null)
            }
            onUi { }
            assertEquals(track(0), f.state.track)
            assertEquals(0, field(f.player, "retryCount").getInt(f.player))
            assertTrue(f.state.playing)
            onUi { events.timeChanged(null, 12_345) }
            onUi { }
            assertEquals(12_345L, f.state.time)
        }
    }

    @Test fun deletedServersAreFilteredKeepingOriginalSelectedTrackAndPosition() {
        Fixture().use { f ->
            f.store.savePlaybackSnapshot(PlaybackSnapshot(listOf(track(0, 99), track(1)), 1, 7_000), 0)
            onUi { f.player.restore() }; f.awaitRestored()
            assertEquals(listOf(track(1)), f.state.queue)
            assertEquals(0, f.state.index); assertEquals(7_000L, f.state.time)
        }
    }

    @Test fun deletedSelectedServerFallsForwardAndResetsPositionOrBecomesEmpty() {
        for (allDeleted in listOf(false, true)) Fixture().use { f ->
            val tracks = if (allDeleted) listOf(track(0, 99)) else listOf(track(0), track(1, 99), track(2))
            f.store.savePlaybackSnapshot(PlaybackSnapshot(tracks, if (allDeleted) 0 else 1, 7_000), 0)
            onUi { f.player.restore() }; f.awaitRestored()
            assertEquals(if (allDeleted) null else track(2), f.state.track)
            assertEquals(0L, f.state.time)
            assertFalse(f.state.playing)
        }
    }

    @Test fun shuffleMoveRemovalHistoryAndLastRemovalPersistConsistently() {
        Fixture().use { f ->
            onUi {
                f.player.playTracks((0..3).map { track(it) }, 1)
                f.player.seek(8_000)
                f.player.toggleShuffle()
                f.player.move(1, 3)
            }
            assertEquals(track(1), f.state.track); assertEquals(3, f.state.index); assertEquals(8_000L, f.state.time)
            onUi { f.player.remove(0) }
            assertEquals(track(1), f.state.track); assertEquals(2, f.state.index); assertEquals(8_000L, f.state.time)
            onUi { f.player.remove(2) }
            assertEquals(track(3), f.state.track); assertEquals(1, f.state.index); assertEquals(0L, f.state.time)
            onUi { f.player.previous() }
            assertTrue(f.state.track in listOf(track(2), track(3)))
            onUi { f.player.remove(-1); f.player.move(99, 0); f.player.remove(99) }
            assertEquals(2, f.state.queue.size)
            onUi { f.player.remove(0); f.player.remove(0); f.player.close() }
            assertTrue(f.state.queue.isEmpty()); assertNull(f.state.track); assertEquals(-1, f.state.index)
            assertFalse(f.state.playing); assertFalse(f.state.loading)
            assertEquals(PlaybackSnapshot(emptyList(), -1, 0), f.store.playbackSnapshot())
        }
    }


    @Test fun deletingOtherServerKeepsCurrentPositionAndDeletingCurrentServerLeavesPausedConsistentQueue() {
        Fixture().use { f ->
            onUi {
                f.player.register(f.store.server(1)!!.copy(id = 2))
                f.player.playTracks(listOf(track(0), track(1, 2), track(2)), 1)
                f.player.seek(7_000)
                f.player.unregister(1)
            }
            assertEquals(listOf(track(1, 2)), f.state.queue)
            assertEquals(track(1, 2), f.state.track); assertEquals(0, f.state.index); assertEquals(7_000L, f.state.time)
            onUi { f.player.unregister(2); f.player.close() }
            assertNull(f.state.track); assertEquals(-1, f.state.index)
            assertEquals(PlaybackSnapshot(emptyList(), -1, 0), f.store.playbackSnapshot())
        }
        Fixture().use { f ->
            onUi {
                f.player.register(f.store.server(1)!!.copy(id = 2))
                f.player.playTracks(listOf(track(0), track(1, 2)), 0)
                f.player.unregister(1)
            }
            assertEquals(track(1, 2), f.state.track)
            assertEquals(0, f.state.index); assertEquals(0L, f.state.time); assertFalse(f.state.playing)
        }
    }

    @Test fun shuffleReservationAndHistoryAreRecomputedAfterMovesAndDeletion() {
        val queue = PlaybackQueueManager()
        queue.replace((0..2).map { track(it) })
        queue.shuffle = true
        val planned = queue.peekNextIndex()!!
        val plannedKey = queue.tracks[planned].key
        queue.move(planned, 0)
        assertEquals(track(0), queue.current)
        assertEquals(plannedKey, queue.tracks[0].key)
        val next = queue.peekNextIndex()!!
        assertNotEquals(queue.current!!.key, queue.tracks[next].key)
        val removedKey = queue.tracks[next].key
        queue.remove(next)
        assertNotEquals(removedKey, queue.next()!!.key)
        assertEquals(track(0), queue.previous())
        queue.remove(queue.index)
        assertNotEquals(track(0), queue.previous())
    }

    @Test fun previousAtOverThreeSecondsSeeksToStartAndPauseAndEndNextSavePosition() {
        Fixture().use { f ->
            onUi { f.player.playTracks(listOf(track(0), track(1)), 1); f.player.seek(3_001); f.player.previous() }
            assertEquals(track(1), f.state.track); assertEquals(0L, f.state.time)
            onUi { f.player.previous() }
            assertEquals(track(0), f.state.track)
            onUi { f.player.next(); f.player.seek(1_234); f.player.next(); f.player.pause(); f.player.close() }
            assertEquals(track(1), f.state.track); assertEquals(1_234L, f.state.time); assertFalse(f.state.playing)
            assertEquals(1_234L, f.store.playbackSnapshot()!!.positionMs)
        }
    }

    @Test fun volumeClampsAndModeEditsSurviveRestart() {
        Fixture().use { f ->
            onUi { f.player.toggleShuffle(); f.player.cycleRepeat(); f.player.cycleRepeat(); f.player.setVolume(500) }
            assertEquals(100, f.state.volume)
            onUi { f.player.setVolume(-30) }
            assertEquals(DesktopPlaybackSettings(true, Repeat.ONE, 0), DesktopStore(f.dir, cipher).playbackSettings())
        }
    }
}
