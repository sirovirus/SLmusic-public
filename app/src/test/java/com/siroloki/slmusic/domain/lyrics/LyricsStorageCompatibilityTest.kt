package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException

/** Windows 파일 보호 주입이 Android 기본 형식·만료 정책·실패 처리에 영향을 주지 않음을 확인한다. */
class LyricsStorageCompatibilityTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()

    @Test fun temporaryRootCreatesMissingParentsWithoutWorkspaceMarkerAndRejectsAFile() {
        val checkout = temp.newFolder()
        val root = File(checkout, "new/nested/test-root")
        assertFalse(root.exists())
        val rule = lyricsTestTemporaryFolder(root)
        try {
            rule.create()
            assertEquals(root.canonicalFile, rule.root.parentFile.canonicalFile)
            assertTrue(rule.newFile("probe").isFile)
        } finally { rule.delete() }
        assertTrue(root.isDirectory)
        val blocked = File(checkout, "blocked").apply { writeText("original") }
        assertThrows(FileAlreadyExistsException::class.java) { lyricsTestTemporaryFolder(blocked) }
        assertEquals("original", blocked.readText())
    }

    @Test fun originalConstructorAndInjectedStorageProduceIdenticalBytesAndExpiry() {
        var now = 100L
        val androidDir = temp.newFolder(); val desktopDir = temp.newFolder()
        // 기존 Android 호출(후행 람다 포함)을 그대로 유지한다.
        val android = LyricsStorage(androidDir) { now }
        val injected = LyricsStorage(desktopDir, object : LyricsStorage.FileAccess {
            override fun beforeRead(file: File) = Unit
            override fun write(file: File, bytes: ByteArray) { file.writeBytes(bytes) }
        }) { now }
        val query = LyricsQuery("가수", "제목", "앨범", 60_000)
        for (lines in listOf(emptyList(), listOf(LyricLine(-1, "일반")), listOf(LyricLine(1000, "싱크")))) {
            android.write(query, lines, "출처"); injected.write(query, lines, "출처")
            assertEquals(androidDir.listFiles()!!.map { it.name }, desktopDir.listFiles()!!.map { it.name })
            androidDir.listFiles()!!.forEach { assertArrayEquals(it.readBytes(), File(desktopDir, it.name).readBytes()) }
            assertEquals(android.read(query), injected.read(query))
            now += LyricsStorage.MISSING_TTL_MS
            assertEquals(android.read(query), injected.read(query))
        }
        for (offset in listOf(-500L, 0L, 500L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertTrue(android.setOffset("song", offset)); assertTrue(injected.setOffset("song", offset))
            assertEquals(offset, android.offset("song")); assertEquals(offset, injected.offset("song"))
            val file = androidDir.listFiles()!!.single { it.name.startsWith("offset-") }
            assertArrayEquals(file.readBytes(), File(desktopDir, file.name).readBytes())
        }
    }

    @Test fun injectedFailuresKeepSharedFallbackContractAndOriginalBytes() {
        val dir = temp.newFolder(); val android = LyricsStorage(dir)
        assertTrue(android.setOffset("song", 500))
        val file = dir.listFiles()!!.single(); val bytes = file.readBytes()
        val failing = LyricsStorage(dir, object : LyricsStorage.FileAccess {
            override fun beforeRead(file: File) { throw IOException("모의 읽기 실패") }
            override fun write(file: File, bytes: ByteArray) { throw IOException("모의 쓰기 실패") }
        })
        assertEquals(0L, failing.offset("song")); assertFalse(failing.setOffset("song", 1000))
        assertThrows(IOException::class.java) { failing.offset("song", strict = true) }
        assertArrayEquals(bytes, file.readBytes()); assertEquals(500L, android.offset("song"))
        assertNull(failing.read(LyricsQuery("", "없음", "", 0)))
    }
}
