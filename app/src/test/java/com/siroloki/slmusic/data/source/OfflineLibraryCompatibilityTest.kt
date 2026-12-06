package com.siroloki.slmusic.data.source

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.domain.lyrics.lyricsTestTemporaryFolder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException

/** Default constructor exercises Android's unchanged registry format and atomicText path. */
class OfflineLibraryCompatibilityTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val track = AudioTrack("1|/곡.mp3", 1, "/곡.mp3", "곡.mp3")
    private fun source(size: Long = 3) = object : RangeSource {
        override val length = size
        override fun open(offset: Long) = byteArrayOf(1, 2, 3).inputStream()
    }
    @Test fun defaultAndroidConstructorSavesRestoresAndDeletesExactSameFormat() {
        val dir = temp.newFolder()
        val first = OfflineLibrary(dir)
        first.download(track, source(), { false })
        val file = first.local(track)!!
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
        assertFalse(File(dir, "downloads.json.tmp").exists())
        val second = OfflineLibrary(dir)
        assertEquals(first.entries.value, second.entries.value)
        assertEquals(file, second.local(track))
        second.delete(track)
        assertNull(OfflineLibrary(dir).local(track))
        assertFalse(file.exists())
    }
    @Test fun defaultAndroidRestartMapsOnlyActiveStatusesToInterrupted() {
        val dir = temp.newFolder(); val library = OfflineLibrary(dir)
        val statuses = listOf("대기", "다운로드 중", "폴더 탐색 중", "완료", "취소", "실패")
        statuses.forEachIndexed { i, status -> library.update(DownloadEntry(track.copy(key = "1|$i", path = "$i"), status)) }
        assertEquals(listOf("중단", "중단", "중단", "완료", "취소", "실패"), OfflineLibrary(dir).entries.value.map { it.status })
    }
    @Test fun defaultAndroidRejectsShortAndCancelledDownloadsAndCleansParts() {
        for (cancelled in listOf(false, true)) {
            val dir = temp.newFolder(); val library = OfflineLibrary(dir)
            library.download(track, source(5), { cancelled })
            assertEquals(if (cancelled) "취소" else "실패", library.entries.value.single().status)
            assertNull(library.local(track))
            assertFalse(dir.listFiles()!!.any { it.extension == "part" })
        }
    }
    @Test fun optionalDesktopWriterKeepsSameJsonAndFailedWriteDoesNotPublishState() {
        val androidDir = temp.newFolder(); val desktopDir = temp.newFolder()
        val entry = DownloadEntry(track, "실패", error = "길이 불일치")
        OfflineLibrary(androidDir).update(entry)
        val desktop = OfflineLibrary(desktopDir, { file, text -> file.writeText(text) })
        desktop.update(entry)
        assertEquals(File(androidDir, "downloads.json").readText(), File(desktopDir, "downloads.json").readText())
        val failed = OfflineLibrary(temp.newFolder(), { _, _ -> throw IOException("test") })
        assertThrows(IOException::class.java) { failed.update(entry) }
        assertTrue(failed.entries.value.isEmpty())
    }
    @Test fun defaultAndroidChecksCompletedLengthAgainOnEveryLookup() {
        val library = OfflineLibrary(temp.newFolder())
        library.download(track, source(), { false })
        library.local(track)!!.writeBytes(byteArrayOf(1))
        assertNull(library.local(track))
    }
}
