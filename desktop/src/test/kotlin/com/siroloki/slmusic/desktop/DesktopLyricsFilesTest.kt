package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.domain.lyrics.LyricsQuery
import com.siroloki.slmusic.domain.lyrics.LyricsStorage
import com.siroloki.slmusic.domain.lyrics.lyricsTestTemporaryFolder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException

class DesktopLyricsFilesTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val query = LyricsQuery("가수", "제목", "", 60_000)
    private val lines = listOf(LyricLine(1000, "첫 줄"), LyricLine(2000, "다음 줄"))

    @Test fun cacheAndOffsetKeepFileLockUntilActualReadCompletes() {
        for (offset in listOf(false, true)) {
            val dir = temp.newFolder()
            val files = DesktopLyricsFiles(dir)
            files.storage.write(query, lines)
            assertTrue(files.saveOffset("song", 500, 1))
            val enteredRead = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val writerStarted = CountDownLatch(1)
            val access = object : LyricsStorage.FileAccess {
                override fun beforeRead(file: File) = files.beforeRead(file)
                override fun write(file: File, bytes: ByteArray) = files.write(file, bytes)
                override fun <T> read(file: File, action: () -> T): T = files.read(file) {
                    enteredRead.countDown()
                    check(releaseRead.await(5, TimeUnit.SECONDS))
                    action()
                }
            }
            val storage = LyricsStorage(File(dir, "lyrics"), access)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val reader = pool.submit<Any?> {
                    if (offset) storage.offset("song", strict = true) else storage.read(query)?.lines
                }
                assertTrue("실제 읽기 진입", enteredRead.await(5, TimeUnit.SECONDS))
                val writer = pool.submit {
                    writerStarted.countDown()
                    val other = DesktopLyricsFiles(dir)
                    if (offset) check(other.saveOffset("song", 1500, 2))
                    else other.storage.write(query, lines.reversed())
                }
                assertTrue(writerStarted.await(5, TimeUnit.SECONDS))
                assertThrows(TimeoutException::class.java) { writer.get(200, TimeUnit.MILLISECONDS) }
                releaseRead.countDown()
                assertEquals(if (offset) 500L else lines, reader.get(5, TimeUnit.SECONDS))
                writer.get(5, TimeUnit.SECONDS)
                if (offset) assertEquals(1500L, files.offset("song"))
                else assertEquals(lines.reversed(), files.storage.read(query)?.lines)
            } finally {
                releaseRead.countDown()
                pool.shutdownNow()
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun cacheAndExtremeOffsetsRoundTripWithExistingAndroidBinaryFormat() {
        val dir = temp.newFolder(); val files = DesktopLyricsFiles(dir)
        val original = LyricsStorage(File(dir, "lyrics"))
        original.write(query, lines, "기존 캐시")
        assertEquals(lines, files.storage.read(query)!!.lines)
        for ((index, offset) in listOf(0, -500, 500, Long.MIN_VALUE, Long.MAX_VALUE).withIndex()) {
            assertTrue(files.saveOffset("1|앨범.zip!/곡.mp3", offset, index.toLong()))
            assertEquals(offset, original.offset("1|앨범.zip!/곡.mp3"))
            // 개별 저장의 순서는 별도 시험. 기본 공용 저장소에서도 같은 파일을 읽을 수 있다.
        }
        assertTrue(files.saveOffset("new", Long.MIN_VALUE, 1))
        assertEquals(Long.MIN_VALUE, original.offset("new"))
        assertTrue(files.saveOffset("new", Long.MAX_VALUE, 2))
        assertEquals(Long.MAX_VALUE, DesktopLyricsFiles(dir).offset("new"))
        files.storage.write(query, lines.reversed(), "새 캐시")
        assertEquals(lines.reversed(), original.read(query)!!.lines)
        assertTrue(dir.walk().none { it.name.endsWith(".tmp") || it.name.endsWith(".pending") })
    }

    @Test fun latestSequenceWinsAndOnlineSettingSurvivesRestart() {
        val dir = temp.newFolder(); val files = DesktopLyricsFiles(dir)
        assertTrue(files.onlineEnabled())
        files.saveOnlineEnabled(false, 10); files.saveOnlineEnabled(true, 9)
        assertFalse(DesktopLyricsFiles(dir).onlineEnabled())
        assertTrue(files.saveOffset("song", 1500, 10))
        assertTrue(files.saveOffset("song", -500, 9))
        assertEquals(1500L, DesktopLyricsFiles(dir).offset("song"))
        assertTrue(files.saveOffset("other", -500, 1))
        assertEquals(-500L, files.offset("other"))
    }

    @Test fun repeatedCloseFlushCannotOverwriteAnotherInstancesLaterEditAndOtherDataIsUntouched() {
        val dir = temp.newFolder()
        val originals = listOf("servers.json", "favorites.json", "credentials.json", "equalizer.json", "playback-queue.json")
            .associateWith { name -> File(dir, name).apply { writeText("existing-$name") }.readBytes() }
        val first = DesktopLyricsFiles(dir); val second = DesktopLyricsFiles(dir)
        first.saveOffset("song", 500, 1); first.saveOnlineEnabled(false, 2)
        second.saveOffset("song", 1500, 1); second.saveOnlineEnabled(true, 2)
        // 종료 시 이미 성공한 같은 저장 번호를 다시 보내도 다른 실행의 최신 값을 되돌리지 않는다.
        first.saveOffset("song", 500, 1); first.saveOnlineEnabled(false, 2)
        assertEquals(1500L, DesktopLyricsFiles(dir).offset("song"))
        assertTrue(DesktopLyricsFiles(dir).onlineEnabled())
        originals.forEach { (name, bytes) -> assertArrayEquals(name, bytes, File(dir, name).readBytes()) }
    }

    @Test fun brokenFilesAreQuarantinedAndReadFailuresPreserveOriginal() {
        val dir = temp.newFolder(); val files = DesktopLyricsFiles(dir)
        files.saveOffset("song", 500, 1)
        val offset = File(dir, "lyrics").listFiles()!!.single { it.name.startsWith("offset-") }
        offset.writeBytes(byteArrayOf(1, 2))
        assertEquals(0L, files.offset("song"))
        assertTrue(offset.parentFile.listFiles()!!.any { it.name.startsWith("${offset.name}.broken-") })
        val settings = File(dir, "lyrics-settings.json").apply { writeText("{broken") }
        val failed = DesktopLyricsFiles(dir) { _, _ -> throw IOException("격리 실패") }
        assertThrows(IOException::class.java) { failed.onlineEnabled() }
        assertThrows(IOException::class.java) { failed.saveOnlineEnabled(false, 1) }
        assertEquals("{broken", settings.readText())
        assertTrue(files.onlineEnabled())
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("lyrics-settings.json.broken-") })
        // 디렉터리/장치 읽기 실패를 손상 파일로 이동하거나 덮어쓰지 않는다.
        settings.mkdir()
        assertThrows(IOException::class.java) { files.saveOnlineEnabled(false, 2) }
        assertTrue(settings.isDirectory)
        settings.delete()
        files.saveOnlineEnabled(false, 2)
        assertFalse(files.onlineEnabled())
    }

    @Test fun unreadableOffsetIsNotReplacedAndFailedSaveDoesNotAdvanceSequence() {
        val dir = temp.newFolder(); val files = DesktopLyricsFiles(dir)
        files.saveOffset("song", 500, 1)
        val offset = File(dir, "lyrics").listFiles()!!.single { it.name.startsWith("offset-") }
        val original = offset.readBytes()
        offset.delete(); offset.mkdir()
        assertThrows(IOException::class.java) { files.offset("song") }
        assertFalse(files.saveOffset("song", 1000, 10))
        assertTrue(offset.isDirectory)
        offset.delete(); offset.writeBytes(original)
        assertTrue(files.saveOffset("song", 1500, 9))
        assertEquals(1500L, files.offset("song"))
    }

    @Test fun concurrentInstancesPreserveOtherSongsAndNeverLeavePartialCache() {
        val dir = temp.newFolder()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs = (0..3).map { worker -> pool.submit {
                val files = DesktopLyricsFiles(dir)
                repeat(25) { index ->
                    check(files.saveOffset("song$worker", index.toLong(), index.toLong()))
                    files.storage.write(query, lines, "동시 저장")
                    check(files.storage.read(query)?.lines == lines)
                    files.saveOnlineEnabled(index % 2 == 0, index.toLong())
                }
            } }
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
        val reopened = DesktopLyricsFiles(dir)
        (0..3).forEach { assertEquals(24L, reopened.offset("song$it")) }
        assertEquals(lines, reopened.storage.read(query)!!.lines)
        assertTrue(dir.walk().none { it.name.contains(".broken-") || it.name.endsWith(".tmp") })
    }

    @Test fun separateProcessesSerializeFileReplacement() {
        val dir = temp.newFolder()
        val urls = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<URLClassLoader>().flatMap { it.getURLs().asSequence() }
            .map { File(it.toURI()).path }.toList()
        val classpath = (System.getProperty("java.class.path").split(File.pathSeparator) + urls).distinct().joinToString(File.pathSeparator)
        val java = File(System.getProperty("java.home"), "bin/java").path
        val processes = (0..1).map { worker ->
            ProcessBuilder(java, "-cp", classpath, LyricsProcessWriter::class.java.name, dir.path, worker.toString())
                .redirectErrorStream(true).redirectOutput(File(dir, "worker$worker.log")).start()
        }
        try {
            processes.forEachIndexed { i, process ->
                assertTrue("별도 프로세스 시간 초과", process.waitFor(20, TimeUnit.SECONDS))
                assertEquals(File(dir, "worker$i.log").readText(), 0, process.exitValue())
            }
        } finally { processes.forEach { if (it.isAlive) it.destroyForcibly() } }
        val files = DesktopLyricsFiles(dir)
        (0..1).forEach { assertEquals(39L, files.offset("worker$it")) }
        assertTrue(dir.walk().none { it.name.contains(".broken-") || it.name.endsWith(".tmp") })
    }
}

object LyricsProcessWriter {
    @JvmStatic fun main(args: Array<String>) {
        val files = DesktopLyricsFiles(File(args[0]))
        val query = LyricsQuery("가수", "동시", "", 0)
        repeat(40) { index ->
            check(files.saveOffset("worker${args[1]}", index.toLong(), index.toLong()))
            files.storage.write(query, listOf(LyricLine(1000, args[1])), "동시")
            check(files.storage.read(query)?.lines?.size == 1)
            files.saveOnlineEnabled(index % 2 == 0, index.toLong())
        }
    }
}
