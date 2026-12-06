package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.domain.lyrics.lyricsTestTemporaryFolder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

class OfflinePortabilityTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private fun javaCommand(vararg args: String): List<String> {
        val urls = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<URLClassLoader>()
            .flatMap { it.getURLs().asSequence() }.map { File(it.toURI()).absolutePath }.toList()
        val classpath = (System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).absolutePath } + urls)
            .distinct().joinToString(File.pathSeparator)
        return listOf(File(System.getProperty("java.home"), "bin/java").path, "-Xmx256m", "-Djava.awt.headless=true", "-cp", classpath) + args
    }
    private fun runProcess(checkout: File, name: String, args: List<String>): Pair<Int, String> {
        val log = File(checkout, "$name.log")
        val process = ProcessBuilder(args).directory(checkout).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue("별도 JVM 시간 초과", process.waitFor(60, TimeUnit.SECONDS))
            return process.exitValue() to log.readText()
        } finally { if (process.isAlive) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) } }
    }
    @Test fun actualSecondProcessCannotOpenLockedLibraryAndCanOpenAfterRelease() {
        val data = temp.newFolder(); val checkout = temp.newFolder()
        DesktopOfflineStorage.open(data).use {
            val result = runProcess(checkout, "held", javaCommand(OfflineLockProbe::class.java.name, data.path))
            assertEquals(result.second, 2, result.first)
        }
        val result = runProcess(checkout, "released", javaCommand(OfflineLockProbe::class.java.name, data.path))
        assertEquals(result.second, 0, result.first)
    }
    @Test fun allOfflineSuitesRunFromFreshWorkingDirectoryWithNewNestedTempParent() {
        val checkout = temp.newFolder(); val testRoot = File(checkout, "new/nested/temp")
        assertFalse(testRoot.exists())
        val result = runProcess(checkout, "suites", javaCommand(
            "-Duser.dir=${checkout.path}", "-Dslmusic.test.tempRoot=${testRoot.path}",
            "org.junit.runner.JUnitCore",
            "com.siroloki.slmusic.data.source.OfflineLibraryCompatibilityTest",
            DesktopOfflineStorageTest::class.java.name, DesktopDownloadsTest::class.java.name, OfflinePlaybackTest::class.java.name))
        assertEquals(result.second, 0, result.first)
        assertTrue(result.second, result.second.contains("OK ("))
        assertTrue(testRoot.isDirectory)
        assertTrue("JUnit 임시 폴더 정리", testRoot.listFiles()!!.isEmpty())
    }
}

object OfflineLockProbe {
    @JvmStatic fun main(args: Array<String>) {
        try { DesktopOfflineStorage.open(File(args.single())).use { }; exitProcess(0) }
        catch (_: Exception) { exitProcess(2) }
    }
}
