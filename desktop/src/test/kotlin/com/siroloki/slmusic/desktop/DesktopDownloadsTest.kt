package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.domain.lyrics.lyricsTestTemporaryFolder
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.CRC32
import javax.swing.SwingUtilities

class DesktopDownloadsTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val server = ServerEntity(id = 1, name = "local", type = ServerType.LOCAL, host = "", port = 0)
    private val audio = ByteArray(100_000) { (it * 19).toByte() }
    private fun track(path: String) = AudioTrack("1|$path", 1, path, path.substringAfterLast('/'))
    private fun source() = object : RangeSource {
        override val length = audio.size.toLong()
        override fun open(offset: Long): InputStream { assertFalse(SwingUtilities.isEventDispatchThread()); return audio.inputStream().apply { skip(offset) } }
    }
    private fun <T> ui(action: suspend () -> T): T = runBlocking { withTimeout(15_000) { withContext(Dispatchers.Swing) { action() } } }
    private inner class Fixture(listing: (ServerEntity, String) -> List<MediaItem> = { _, _ -> emptyList() },
        opener: (ServerEntity, String) -> RangeSource = { _, _ -> source() }) : AutoCloseable {
        val storage = DesktopOfflineStorage.open(temp.newFolder())
        val errors = mutableListOf<String>()
        val downloads = DesktopDownloads(storage, { assertTrue(SwingUtilities.isEventDispatchThread()); server },
            { s, p -> assertFalse(SwingUtilities.isEventDispatchThread()); listing(s, p) },
            { s, p -> assertFalse(SwingUtilities.isEventDispatchThread()); opener(s, p) },
            { assertTrue(SwingUtilities.isEventDispatchThread()); errors += it })
        override fun close() { ui { downloads.shutdown() }; storage.close() }
    }
    private class BlockingSource : RangeSource {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val closed = CountDownLatch(1)
        override val length = 10L
        override fun open(offset: Long): InputStream = object : InputStream() {
            override fun read(): Int = error("bulk expected")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                entered.countDown()
                check(released.await(10, TimeUnit.SECONDS))
                throw InterruptedIOException("closed")
            }
            override fun close() { closed.countDown(); released.countDown() }
        }
    }
    @Test fun singleSlotDuplicateCancelAndImmediateRetryRespectOldGenerationBarrier() {
        val slow = BlockingSource(); val opens = AtomicInteger()
        Fixture(opener = { _, _ -> if (opens.incrementAndGet() == 1) slow else source() }).use { f ->
            val t = track("/song.mp3")
            ui { assertNotNull(f.downloads.enqueue(t)); assertNull(f.downloads.enqueue(t)) }
            assertTrue(slow.entered.await(5, TimeUnit.SECONDS))
            ui {
                val cancellation = f.downloads.change(t, false)!!
                assertNull("취소 정리가 끝나기 전 재시도 차단", f.downloads.enqueue(t))
                cancellation.join()
            }
            assertTrue(slow.closed.await(5, TimeUnit.SECONDS))
            assertEquals("취소", f.storage.entries.value.single().status)
            ui { assertNotNull(f.downloads.enqueue(t)); f.downloads.awaitIdle() }
            assertEquals(2, opens.get())
            assertArrayEquals(audio, f.storage.local(t)!!.readBytes())
            ui { f.downloads.enqueue(t); f.downloads.awaitIdle() }
            assertEquals("완료 파일 재전송 방지", 2, opens.get())
        }
    }
    @Test fun cancelAllClosesOnlyActiveStreamAndCancelsQueuedTransfersWithoutOpeningThem() {
        val slow = BlockingSource(); val opens = AtomicInteger()
        Fixture(opener = { _, _ -> opens.incrementAndGet(); slow }).use { f ->
            ui { f.downloads.enqueue(track("/1.mp3")); f.downloads.enqueue(track("/2.mp3")) }
            assertTrue(slow.entered.await(5, TimeUnit.SECONDS))
            ui { f.downloads.cancelAll(); f.downloads.awaitIdle() }
            assertEquals(1, opens.get())
            assertTrue(slow.closed.await(5, TimeUnit.SECONDS))
            assertTrue(f.storage.entries.value.all { it.status == "취소" })
            assertFalse(f.storage.directory.listFiles()!!.any { it.extension == "part" })
        }
    }
    @Test fun deletingActiveTransferJoinsWriterBeforeRemovingEntryAndRetryWorks() {
        val slow = BlockingSource(); val opens = AtomicInteger()
        Fixture(opener = { _, _ -> if (opens.incrementAndGet() == 1) slow else source() }).use { f ->
            val t = track("/song.mp3")
            ui { f.downloads.enqueue(t) }
            assertTrue(slow.entered.await(5, TimeUnit.SECONDS))
            ui { f.downloads.change(t, true)!!.join(); f.downloads.awaitIdle() }
            assertTrue(f.storage.entries.value.isEmpty())
            assertFalse(f.storage.directory.listFiles()!!.any { it.extension == "part" })
            ui { f.downloads.enqueue(t); f.downloads.awaitIdle() }
            assertArrayEquals(audio, f.storage.local(t)!!.readBytes())
        }
    }
    @Test fun recursiveFolderAvoidsCyclesAndDoesNotAutomaticallyExpandZipFiles() {
        Fixture(listing = { _, path -> when (path) {
            "/" -> listOf(MediaItem("a", "/a/", true), MediaItem("root.mp3", "/root.mp3", false, isAudio = true), MediaItem("album.zip", "/album.zip", false))
            "/a/" -> listOf(MediaItem("cycle", "/", true), MediaItem("sub.flac", "/a/sub.flac", false, isAudio = true))
            else -> error("ZIP should not be expanded")
        } }).use { f ->
            ui { f.downloads.enqueue(track("/"), true); f.downloads.awaitIdle() }
            assertEquals(setOf("/root.mp3", "/a/sub.flac"), f.storage.entries.value.map { it.track.path }.toSet())
            assertTrue(f.storage.entries.value.all { it.status == "완료" })
            assertTrue(f.errors.isEmpty())
        }
    }
    @Test fun depth64SucceedsAnd65FailsBeforeListingOutOfBoundsFolder() {
        for (limit in listOf(64, 65)) {
            val visited = AtomicInteger()
            Fixture(listing = { _, path ->
                val depth = path.toInt(); visited.incrementAndGet()
                if (depth < limit) listOf(MediaItem("next", "${depth + 1}", true)) else emptyList()
            }).use { f ->
                ui { f.downloads.enqueue(track("0"), true); f.downloads.awaitIdle() }
                assertEquals(65, visited.get())
                if (limit == 64) { assertTrue(f.storage.entries.value.isEmpty()); assertTrue(f.errors.isEmpty()) }
                else { assertEquals("실패", f.storage.entries.value.single().status); assertEquals(1, f.errors.size) }
            }
        }
    }
    @Test fun tenThousandVisitedFoldersIsAHardLimit() {
        val visited = AtomicInteger()
        Fixture(listing = { _, path ->
            visited.incrementAndGet()
            if (path == "/") (1..10_000).map { MediaItem("$it", "/$it", true) } else emptyList()
        }).use { f ->
            ui { f.downloads.enqueue(track("/"), true); f.downloads.awaitIdle() }
            assertEquals(10_000, visited.get())
            assertEquals("실패", f.storage.entries.value.single().status)
        }
    }
    @Test fun cancellingFolderAndShutdownDiscardLateListingWithoutEnqueuingChildren() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        Fixture(listing = { _, _ ->
            entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            listOf(MediaItem("late.mp3", "/late.mp3", false, isAudio = true))
        }, opener = { _, _ -> error("late source must never open") }).use { f ->
            ui { f.downloads.enqueue(track("/"), true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            ui { f.downloads.cancelAll() }
            release.countDown()
            ui { f.downloads.shutdown() }
            assertEquals("취소", f.storage.entries.value.single().status)
            assertTrue(f.storage.entries.value.single().folder)
            ui { assertNull(f.downloads.enqueue(track("/new.mp3"))) }
        }
    }
    @Test fun bothZipMethodsSaveVirtualSongsAndPlayAfterArchiveDeletion() {
        for (method in listOf(ZipEntry.STORED, ZipEntry.DEFLATED)) {
            val zip = temp.newFile()
            ZipOutputStream(zip.outputStream()).use { out ->
                for (path in listOf("앨범/a.mp3", "앨범/sub/b.flac")) {
                    out.putNextEntry(ZipEntry(path).apply {
                        this.method = method
                        if (method == ZipEntry.STORED) { size = audio.size.toLong(); compressedSize = size; crc = CRC32().apply { update(audio) }.value }
                    })
                    out.write(audio); out.closeEntry()
                }
            }
            DesktopOfflineStorage.open(temp.newFolder()).use { storage ->
                DesktopSourceResolver(temp.newFolder(), { error("local ZIP needs no password") }, offline = storage).use { resolver ->
                    val downloads = DesktopDownloads(storage, { server }, resolver::list, { s, path -> resolver.downloadSource(s, path) })
                    try {
                        ui { downloads.enqueue(track(zip.path + "!/앨범/"), true); downloads.awaitIdle() }
                        assertEquals(2, storage.entries.value.size)
                        assertTrue(storage.entries.value.all { it.status == "완료" })
                        assertTrue(zip.delete())
                        storage.entries.value.forEach { entry ->
                            resolver.playbackSource(entry.track, null).open().use { assertArrayEquals(audio, it.readBytes()) }
                        }
                    } finally { ui { downloads.shutdown() } }
                }
            }
        }
    }
    @Test fun publicDownloadCommandsRejectNonEdtCalls() {
        Fixture().use { f ->
            assertThrows(IllegalStateException::class.java) { f.downloads.enqueue(track("/x.mp3")) }
            assertThrows(IllegalStateException::class.java) { f.downloads.cancelAll() }
            assertThrows(IllegalStateException::class.java) { f.downloads.change(track("/x.mp3"), true) }
        }
    }
    @Test fun cancellingBeforeCoroutineBodyStartsCannotLeaveTaskOrShutdownStuck() {
        Fixture(opener = { _, _ -> error("cancelled before start") }).use { f ->
            ui {
                f.downloads.enqueue(track("/early.mp3"))
                f.downloads.cancelAll()
                f.downloads.awaitIdle()
                assertTrue(f.downloads.idle)
            }
        }
    }
}
