package com.siroloki.slmusic.domain.player

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.data.prefs.*
import com.siroloki.slmusic.data.source.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*

class ResumeOfflineArtworkTest {
    @get:Rule val temp = TemporaryFolder()
    private val tracks = listOf(AudioTrack("1|/a.flac", 1, "/a.flac", "a.flac", "가수", 10000),
        AudioTrack("2|/b.mp3", 2, "/b.mp3", "b.mp3", durationMs = 20000))
    private fun library() = OfflineLibrary(temp.newFolder())
    private fun source(data: ByteArray = byteArrayOf(1, 2, 3), size: Long = data.size.toLong()) = object : RangeSource {
        override val length = size
        override fun open(offset: Long) = ByteArrayInputStream(data)
    }
    @Test fun restoresQueueTrackAndPositionTogetherPaused() {
        val file = temp.newFile(); val store = PlaybackSnapshotStore(file)
        store.save(PlaybackSnapshot(tracks, 1, 12345), 1)
        val restored = PlaybackSnapshotStore(file).read()!!
        assertEquals(tracks, restored.tracks); assertEquals(tracks[1], restored.current)
        assertEquals(12345, restored.positionMs); assertFalse(restored.playing)
    }
    @Test fun delayedOlderWriteCannotOverwriteFinalStopPosition() {
        val store = PlaybackSnapshotStore(temp.newFile())
        store.save(PlaybackSnapshot(tracks, 1, 12000), 5)
        store.save(PlaybackSnapshot(tracks, 0, 300), 4)
        assertEquals(12000, store.read()!!.positionMs)
    }
    @Test fun corruptSnapshotIsRejected() {
        val file = temp.newFile(); file.writeText("{broken"); assertNull(PlaybackSnapshotStore(file).read())
    }
    @Test fun abandonedTemporaryWriteDoesNotReplaceCommittedSnapshot() {
        val file = temp.newFile(); val store = PlaybackSnapshotStore(file)
        store.save(PlaybackSnapshot(tracks, 0, 123), 0)
        File(file.parentFile, file.name + ".tmp").writeText("interrupted")
        assertEquals(123, store.read()!!.positionMs)
    }
    @Test fun clampsInvalidSelectionAndPosition() {
        assertEquals(0, PlaybackSnapshot(tracks, -100, -1).normalized().index)
        assertEquals(0, PlaybackSnapshot(tracks, 0, -1).normalized().positionMs)
        assertEquals(20000, PlaybackSnapshot(tracks, 99, Long.MAX_VALUE).normalized().positionMs)
    }
    @Test fun emptyQueuePersistsAndCannotRestoreDeletedTracks() {
        val store = PlaybackSnapshotStore(temp.newFile())
        store.save(PlaybackSnapshot(tracks, 1, 123), 1)
        store.save(PlaybackSnapshot(emptyList(), 0, 123), 2)
        assertNull(store.read()!!.current); assertEquals(0, store.read()!!.positionMs)
    }
    @Test fun identicalPathsOnDifferentServersStayDistinct() {
        val store = PlaybackSnapshotStore(temp.newFile())
        val values = listOf(tracks[0], tracks[0].copy(key = "2|/a.flac", serverId = 2))
        store.save(PlaybackSnapshot(values, 1, 42), 1)
        assertEquals(2, store.read()!!.current!!.serverId)
    }
    @Test fun successfulDownloadSurvivesRestartAndPlaysWithoutNetwork() {
        val lib = library(); lib.download(tracks[0], source(), { false })
        val restarted = OfflineLibrary(lib.directory)
        assertArrayEquals(byteArrayOf(1, 2, 3), restarted.local(tracks[0])!!.readBytes())
        assertEquals("완료", restarted.entries.value.single().status)
    }
    @Test fun shortTransferIsNeverPlayableAndCanRetry() {
        val lib = library(); lib.download(tracks[0], source(size = 8), { false })
        assertEquals("실패", lib.entries.value.single().status); assertNull(lib.local(tracks[0]))
        lib.download(tracks[0], source(), { false })
        assertNotNull(lib.local(tracks[0])); assertEquals(1, lib.entries.value.size)
    }
    @Test fun unknownLengthTransferCompletesAtEof() {
        val lib = library(); lib.download(tracks[0], source(size = -1), { false })
        assertEquals(3, lib.entries.value.single().bytes)
    }
    @Test fun cancelRemovesPartialAndKeepsRetryableRecord() {
        val lib = library(); var cancelled = false
        lib.download(tracks[0], source(), { cancelled }) { if (it != null) cancelled = true }
        assertEquals("취소", lib.entries.value.single().status)
        assertNull(lib.local(tracks[0])); assertFalse(lib.directory.listFiles()!!.any { it.name.endsWith(".part") })
    }
    @Test fun streamClosedOnFailure() {
        var closed = false
        val bad = object : RangeSource {
            override val length = 100L
            override fun open(offset: Long) = object : InputStream() {
                override fun read(): Int = throw IOException("network interrupted")
                override fun close() { closed = true }
            }
        }
        val lib = library(); lib.download(tracks[0], bad, { false })
        assertTrue(closed); assertEquals("실패", lib.entries.value.single().status)
    }
    @Test fun restartedPendingAndRunningDownloadsBecomeInterrupted() {
        val lib = library(); lib.update(DownloadEntry(tracks[0])); lib.update(DownloadEntry(tracks[1], "다운로드 중"))
        lib.update(DownloadEntry(tracks[0].copy(key = "folder", path = "/folder"), "폴더 탐색 중", folder = true))
        assertTrue(OfflineLibrary(lib.directory).entries.value.all { it.status == "중단" })
    }
    @Test fun deleteRemovesBytesAndRegistryAcrossRestart() {
        val lib = library(); lib.download(tracks[0], source(), { false }); val before = lib.usedBytes()
        lib.delete(tracks[0]); assertNull(lib.local(tracks[0]))
        assertEquals(3, before - lib.usedBytes()); assertTrue(OfflineLibrary(lib.directory).entries.value.isEmpty())
    }
    @Test fun externallyMissingOrTruncatedFileIsNotPlayable() {
        val lib = library(); lib.download(tracks[0], source(), { false }); lib.file(tracks[0]).writeBytes(byteArrayOf(1))
        assertNull(lib.local(tracks[0])); lib.file(tracks[0]).delete(); assertNull(lib.local(tracks[0]))
    }
    @Test fun remoteTraversalPathCannotEscapeOfflineDirectory() {
        val lib = library(); val t = tracks[0].copy(key = "1|../../escape.mp3", path = "../../escape.mp3", title = "../../escape.mp3")
        lib.download(t, source(), { false }); assertEquals(lib.directory.canonicalFile, lib.local(t)!!.parentFile!!.canonicalFile)
    }
    @Test fun embeddedArtWinsWithoutFolderOrOnlineRequests() = runBlocking {
        val repo = ArtworkRepository(temp.newFolder()); val bytes = byteArrayOf(1)
        assertArrayEquals(bytes, repo.load("t", "album", bytes, { error("folder") }, { error("online") }))
    }
    @Test fun folderArtWinsAndPersistsOffline() = runBlocking {
        val dir = temp.newFolder(); val bytes = byteArrayOf(2)
        assertArrayEquals(bytes, ArtworkRepository(dir).load("t", "a", null, { bytes }, { error("online") }))
        assertArrayEquals(bytes, ArtworkRepository(dir).load("t", "a", null, { error("offline") }, { error("online") }))
    }
    @Test fun onlineArtAndMissAreCachedAcrossRestart() = runBlocking {
        val dir = temp.newFolder(); var requests = 0
        ArtworkRepository(dir).load("t", "a", null, { null }, { requests++; null })
        ArtworkRepository(dir).load("t", "a", null, { error("folder cached") }, { requests++; byteArrayOf(3) })
        assertEquals(1, requests)
    }
    @Test fun onlineCacheIsSharedByAlbumButEmbeddedHasPriority() = runBlocking {
        val repo = ArtworkRepository(temp.newFolder()); var requests = 0
        repo.load("t1", "a", null, { null }, { requests++; byteArrayOf(3) })
        assertArrayEquals(byteArrayOf(3), repo.load("t2", "a", null, { null }, { error("cached") }))
        assertArrayEquals(byteArrayOf(1), repo.load("t2", "a", byteArrayOf(1), { error("folder") }, { error("online") }))
        assertEquals(1, requests)
    }
    @Test fun negativeCacheExpiresAndRetries() = runBlocking {
        var clock = 0L; val repo = ArtworkRepository(temp.newFolder()) { clock }; var count = 0
        repo.load("t", "a", null, { null }, { count++; null })
        clock = 86400001
        assertArrayEquals(byteArrayOf(4), repo.load("t", "a", null, { null }, { count++; byteArrayOf(4) }))
        assertEquals(2, count)
    }
    @Test fun transientFailureDoesNotPoisonNegativeCache() = runBlocking {
        val repo = ArtworkRepository(temp.newFolder())
        try { repo.load("t", "a", null, { null }, { throw IOException("503") }); fail() } catch (_: IOException) {}
        assertArrayEquals(byteArrayOf(3), repo.load("t", "a", null, { null }, { byteArrayOf(3) }))
    }
    @Test fun folderFailureStillAllowsCachedOnlineArtOffline() = runBlocking {
        val repo = ArtworkRepository(temp.newFolder())
        repo.load("t1", "a", null, { null }, { byteArrayOf(3) })
        assertArrayEquals(byteArrayOf(3), repo.load("t2", "a", null, { throw IOException("NAS offline") }, { error("online") }))
    }
    @Test fun cancellationDoesNotBecomeNegativeArtCache() = runBlocking {
        val repo = ArtworkRepository(temp.newFolder())
        try { repo.load("t", "a", null, { throw CancellationException() }, { null }); fail() } catch (_: CancellationException) {}
        assertArrayEquals(byteArrayOf(2), repo.load("t", "a", null, { byteArrayOf(2) }, { error("online") }))
    }
    @Test fun preloadReservationMatchesShuffleTransitionAndQueueEdits() {
        val q = PlaybackQueueManager(); q.replace(tracks); q.shuffle = true
        val planned = q.peekNextIndex(); repeat(10) { assertEquals(planned, q.peekNextIndex()) }
        assertEquals(tracks[planned!!], q.next(true)); assertNull(q.peekNextIndex())
        q.repeat = PlaybackQueueManager.Repeat.ALL; assertNotNull(q.peekNextIndex())
        q.remove(0); assertEquals(q.current, q.next(true))
    }
    @Test fun repeatOnePreloadsSameTrackAndManualNextStillAdvances() {
        val q = PlaybackQueueManager(); q.replace(tracks); q.repeat = PlaybackQueueManager.Repeat.ONE
        assertEquals(0, q.peekNextIndex()); assertEquals(tracks[0], q.next(true))
        assertEquals(tracks[1], q.next(false))
    }
    @Test fun previewDoesNotResetShuffleCycleWhenRepeatIsThenDisabled() {
        val q = PlaybackQueueManager(); q.replace(tracks); q.shuffle = true; q.repeat = PlaybackQueueManager.Repeat.ALL
        assertEquals(tracks[1], q.next(true)); assertEquals(0, q.peekNextIndex())
        q.repeat = PlaybackQueueManager.Repeat.OFF
        assertNull(q.peekNextIndex()); assertNull(q.next(true))
    }
    @Test fun siblingPathsHandleSmbAndZipRootAndSubfolders() {
        assertEquals("album", ArtworkFiles.parent("album/track.flac"))
        assertEquals("album\\disc1", ArtworkFiles.parent("album\\disc1\\track.mp3"))
        assertEquals("album.zip!/", ArtworkFiles.parent("album.zip!/track.m4a"))
        assertEquals("album.zip!/disc1", ArtworkFiles.parent("album.zip!/disc1/track.m4a"))
    }
    @Test fun folderJpgPrecedesCoverJpgCaseInsensitivelyAndExcludesDirectories() {
        val cover = MediaItem("COVER.JPG", "/cover", false)
        val folder = MediaItem("Folder.jpg", "/folder", false)
        val fake = MediaItem("folder.jpg", "/directory", true)
        assertEquals(listOf(folder, cover), ArtworkFiles.candidates(listOf(cover, fake, folder)))
    }
    @Test fun cancellationAfterProgressClosesAndDiscardsPartialBytes() {
        val lib = library(); var cancelled = false; var sawProgress = false
        val bytes = ByteArray(1024 * 1024) { 42 }
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (lib.entries.value.firstOrNull()?.bytes ?: 0 >= 256 * 1024) { sawProgress = true; cancelled = true }
                return super.read(b, off, len)
            }
        }
        val source = object : RangeSource { override val length = bytes.size.toLong(); override fun open(offset: Long) = input }
        lib.download(tracks[0], source, { cancelled })
        assertTrue(sawProgress); assertEquals("취소", lib.entries.value.single().status); assertNull(lib.local(tracks[0]))
        assertFalse(lib.directory.listFiles()!!.any { it.name.endsWith(".part") })
    }
    @Test fun cancellingFolderCancelsAndClosesChildrenButNotUnrelatedTransfer() {
        val tasks = DownloadTasks(); val folder = Job(); val child = Job(); val other = Job()
        tasks.register("folder", folder); tasks.register("song", child, "folder"); tasks.register("other", other)
        val closed = mutableSetOf<String>(); tasks.cancel("folder") { closed += it }
        assertTrue(folder.isCancelled); assertTrue(child.isCancelled); assertTrue(other.isActive)
        assertEquals(setOf("folder", "song"), closed); other.cancel()
    }
    @Test fun folderCancellationStillFindsChildrenAfterEnumerationFinishes() {
        val tasks = DownloadTasks(); val child = Job()
        tasks.register("folder", Job()); tasks.register("song", child, "folder"); tasks.finish("folder")
        tasks.cancel("folder") {}; assertTrue(child.isCancelled)
    }
    @Test fun cancelCleanupKeepsServiceAliveAfterLastJobRetires() {
        val tasks = DownloadTasks(); tasks.register("song", Job()); tasks.beginOperation("song")
        tasks.finish("song"); assertFalse(tasks.idle)
        assertTrue(tasks.contains("song")); tasks.endOperation("song"); assertTrue(tasks.idle)
    }
    @Test fun overlappingDeleteAndCancelOperationsMustBothFinishBeforeServiceStops() {
        val tasks = DownloadTasks(); tasks.beginOperation("song"); tasks.beginOperation("song")
        tasks.endOperation("song"); assertFalse(tasks.idle)
        tasks.endOperation("song"); assertTrue(tasks.idle)
    }
}
