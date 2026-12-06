package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.source.DownloadEntry
import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.domain.lyrics.lyricsTestTemporaryFolder
import kotlinx.coroutines.swing.Swing
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class DesktopOfflineStorageTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val track = AudioTrack("9|/앨범/곡.mp3", 9, "/앨범/곡.mp3", "곡.mp3")
    private val audio = ByteArray(140_000) { (it * 7).toByte() }
    private fun source(size: Long = audio.size.toLong()) = object : RangeSource {
        override val length = size
        override fun open(offset: Long) = audio.inputStream().apply { skip(offset) }
    }
    private fun save(storage: DesktopOfflineStorage, t: AudioTrack = track) = storage.download(t, source(), { false }, {})

    @Test fun restartPreservesCompletedBytesAndMapsQueuedWorkToInterruptedAndRemovesPartsOnly() {
        val data = temp.newFolder()
        DesktopOfflineStorage.open(data).use { storage ->
            save(storage)
            storage.update(DownloadEntry(track.copy(key = "9|/queued", path = "/queued"), "대기"))
            File(storage.directory, "a".repeat(64) + ".part").writeBytes(audio)
            File(storage.directory, "unrelated.txt").writeText("보존")
        }
        DesktopOfflineStorage.open(data).use { storage ->
            assertArrayEquals(audio, storage.local(track)!!.readBytes())
            assertEquals(listOf("완료", "중단"), storage.entries.value.map { it.status })
            assertEquals(audio.size.toLong(), storage.usedBytes())
            assertFalse(storage.directory.listFiles()!!.any { it.extension == "part" })
            assertEquals("보존", File(storage.directory, "unrelated.txt").readText())
        }
    }
    @Test fun failedReadAndFailedQuarantinePreserveOriginalAndReleaseAllLocks() {
        for (name in listOf("offline-location.json", "downloads.json")) {
            val data = temp.newFolder()
            DesktopOfflineStorage.open(data).use { save(it) }
            val file = if (name == "downloads.json") File(data, "offline/$name") else File(data, name).apply {
                writeText("{\"version\":1,\"directory\":${org.json.JSONObject.quote(File(data, "offline").path)}}")
            }
            val before = file.readBytes()
            assertThrows(IOException::class.java) {
                DesktopOfflineStorage.open(data, read = { if (it == file) throw IOException("read failed") else it.readText() })
            }
            assertArrayEquals(before, file.readBytes())
            file.writeText("{broken")
            assertThrows(IOException::class.java) {
                DesktopOfflineStorage.open(data, quarantine = { _, _ -> throw IOException("quarantine failed") })
            }
            assertEquals("{broken", file.readText())
            DesktopOfflineStorage.open(data).use { }
            assertEquals("{broken", file.parentFile.listFiles()!!.single { it.name.startsWith("$name.broken-") }.readText())
        }
    }
    @Test fun readIsPerformedExactlyOnceBeforeSharedConstructorAndWriteFailureKeepsRegistryBytes() {
        val data = temp.newFolder()
        DesktopOfflineStorage.open(data).use { save(it) }
        val registry = File(data, "offline/downloads.json")
        val before = registry.readBytes()
        var reads = 0
        DesktopOfflineStorage.open(data, read = {
            if (it == registry) { reads++; check(reads == 1) }
            it.readText()
        }, write = { _, _ -> throw IOException("write failed") }).use {
            assertThrows(IOException::class.java) { it.update(DownloadEntry(track, "실패")) }
            assertArrayEquals(before, registry.readBytes())
            assertEquals("완료", it.entries.value.single().status)
        }
        assertEquals(1, reads)
    }
    @Test fun sameLibraryRejectsSecondOwnerIncludingAliasAndAlternateDataRoot() {
        val data = temp.newFolder()
        DesktopOfflineStorage.open(data).use { first ->
            assertThrows(IOException::class.java) { DesktopOfflineStorage.open(data) }
            val other = temp.newFolder()
            File(other, "offline-location.json").writeText(org.json.JSONObject().put("version", 1)
                .put("directory", File(first.directory, ".").path).toString())
            assertThrows(IOException::class.java) { DesktopOfflineStorage.open(other) }
            save(first)
        }
        DesktopOfflineStorage.open(data).use { assertNotNull(it.local(track)) }
    }
    @Test fun completedSongPlaysWithoutServerOrPasswordAndTruncationIsExcluded() {
        val data = temp.newFolder()
        DesktopOfflineStorage.open(data).use { storage ->
            save(storage)
            DesktopSourceResolver(temp.newFolder(), { error("password accessed") }, offline = storage).use { resolver ->
                val deadNas = ServerEntity(id = 9, name = "NAS", type = ServerType.WEBDAV, host = "unreachable.invalid", port = 1)
                resolver.source(deadNas, track.path).open(13).use { assertArrayEquals(audio.copyOfRange(13, audio.size), it.readBytes()) }
                resolver.playbackSource(track, null).open().use { assertArrayEquals(audio, it.readBytes()) }
                storage.local(track)!!.writeBytes(byteArrayOf(1))
                assertNull(storage.local(track))
                assertThrows(IOException::class.java) { resolver.playbackSource(track, null) }
            }
        }
    }
    @Test fun pinsAndOpenReadersPreventDeleteAndOldSourceCannotReopenAfterDelete() {
        DesktopOfflineStorage.open(temp.newFolder()).use { storage ->
            save(storage)
            val source = storage.source(track)!!
            val pin = storage.retain(track.key)
            assertThrows(IllegalStateException::class.java) { storage.delete(track) }
            pin.close(); pin.close()
            val reader = source.open()
            assertThrows(IllegalStateException::class.java) { storage.delete(track) }
            assertThrows(IllegalStateException::class.java) { storage.close() }
            reader.close(); reader.close()
            assertThrows(IllegalArgumentException::class.java) { source.open(-1) }
            assertThrows(IllegalArgumentException::class.java) { source.open(audio.size + 1L) }
            storage.delete(track)
            assertNull(storage.local(track)); assertEquals(0L, storage.usedBytes())
            assertThrows(IllegalStateException::class.java) { source.open() }
        }
    }
    @Test fun shortEmptyCancelledAndDiskFullFilesNeverBecomePlayableAndRetryStartsFresh() {
        val free = AtomicLong(Long.MAX_VALUE)
        DesktopOfflineStorage.open(temp.newFolder(), usableSpace = { free.get() }).use { storage ->
            storage.download(track, source(audio.size + 1L), { false }, {})
            assertEquals("실패", storage.entries.value.single().status)
            storage.download(track, source(0), { false }, {})
            assertNull(storage.local(track))
            free.set(1)
            storage.download(track, source(), { false }, {})
            assertTrue(storage.entries.value.single().error.contains("공간"))
            storage.download(track, source(-1), { false }, {})
            assertNull(storage.local(track))
            free.set(Long.MAX_VALUE)
            storage.download(track, source(), { true }, {})
            assertEquals("취소", storage.entries.value.single().status)
            assertFalse(storage.directory.listFiles()!!.any { it.extension == "part" })
            save(storage)
            assertArrayEquals(audio, storage.local(track)!!.readBytes())
        }
    }
    @Test fun retryReplacesCorruptedPreviousFileAndSerializesConcurrentRegistryWrites() {
        val data = temp.newFolder()
        DesktopOfflineStorage.open(data).use { storage ->
            save(storage)
            storage.local(track)!!.writeBytes(byteArrayOf(1))
            save(storage)
            assertArrayEquals(audio, storage.local(track)!!.readBytes())
            val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
            try {
                val results = (1..40).map { i -> pool.submit {
                    storage.update(DownloadEntry(track.copy(key = "9|/$i", path = "/$i"), "실패"))
                } }
                results.forEach { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }
            } finally { pool.shutdownNow() }
            assertEquals(41, storage.entries.value.size)
        }
        DesktopOfflineStorage.open(data).use { storage ->
            assertEquals(41, storage.entries.value.size)
            assertArrayEquals(audio, storage.local(track)!!.readBytes())
        }
    }
    @Test fun slowRegistryWriteCannotHoldSwingPlaybackPinLock() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        DesktopOfflineStorage.open(temp.newFolder(), write = { file, bytes ->
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            atomicWrite(file, bytes)
        }).use { storage ->
            try {
                val writing = pool.submit { storage.update(DownloadEntry(track, "대기")) }
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeout(1_000) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Swing) {
                            storage.retain(track.key).close()
                        }
                    }
                }
                release.countDown(); writing.get(5, java.util.concurrent.TimeUnit.SECONDS)
            } finally { release.countDown(); pool.shutdownNow(); pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
        }
    }
    @Test fun selectedFolderSurvivesRestartAndOldLibraryAndOtherDesktopJsonStayUntouched() {
        val data = temp.newFolder(); val parent = temp.newFolder()
        val existing = listOf("servers.json", "favorites.json", "credentials.json", "equalizer.json")
        existing.forEach { File(data, it).writeText("기존 내용 $it") }
        val old = DesktopOfflineStorage.open(data).use { storage ->
            save(storage)
            storage.selectDirectoryForNextStart(parent)
            storage.local(track)!!
        }
        assertTrue(old.isFile)
        DesktopOfflineStorage.open(data).use {
            assertEquals(File(parent, "SLmusic-offline").canonicalFile, it.directory)
            assertTrue(it.entries.value.isEmpty())
            assertNull(it.local(track))
            it.useDefaultDirectoryForNextStart()
        }
        DesktopOfflineStorage.open(data).use { assertEquals(old, it.local(track)) }
        existing.forEach { assertEquals("기존 내용 $it", File(data, it).readText()) }
        assertArrayEquals(audio, old.readBytes())
    }
    @Test fun lateOldLocationWriteCannotOverwriteLastUserChoice() {
        val data = temp.newFolder(); val oldParent = temp.newFolder(); val lastParent = temp.newFolder()
        DesktopOfflineStorage.open(data).use { storage ->
            val old = storage.reserveLocationChange()
            val last = storage.reserveLocationChange()
            val chosen = storage.selectDirectoryForNextStart(lastParent, last)
            assertEquals(chosen, storage.selectDirectoryForNextStart(oldParent, old))
            assertFalse(storage.isCurrentLocationChange(old))
            assertTrue(storage.isCurrentLocationChange(last))
        }
        DesktopOfflineStorage.open(data).use { assertEquals(File(lastParent, "SLmusic-offline").canonicalFile, it.directory) }
        assertFalse(File(oldParent, "SLmusic-offline").exists())
    }
}
