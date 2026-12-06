package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.domain.lyrics.lyricsTestTemporaryFolder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit

class LyricsTemporaryRootTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()

    @Test fun allThreeSuitesRunInFreshCheckoutWithoutMarkerOrPrecreatedTempParent() {
        val checkout = temp.newFolder()
        val root = File(checkout, "new/nested/test-root")
        assertFalse(root.exists())
        val urls = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<URLClassLoader>().flatMap { it.getURLs().asSequence() }
            .map { File(it.toURI()).absolutePath }.toList()
        val classpath = (System.getProperty("java.class.path").split(File.pathSeparator)
            .map { File(it).absolutePath } + urls).distinct().joinToString(File.pathSeparator)
        val log = File(checkout, "junit.log")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-Xmx256m", "-Djava.awt.headless=true",
            "-Duser.dir=${checkout.path}", "-Dslmusic.test.tempRoot=${root.path}", "-cp", classpath,
            "org.junit.runner.JUnitCore",
            "com.siroloki.slmusic.domain.lyrics.LyricsStorageCompatibilityTest",
            DesktopLyricsFilesTest::class.java.name, MusicPlayerLyricsTest::class.java.name)
            .directory(checkout).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue("별도 JVM 시간 초과", process.waitFor(60, TimeUnit.SECONDS))
            assertEquals(log.readText(), 0, process.exitValue())
            assertTrue(log.readText(), log.readText().contains("OK (23 tests)"))
            assertTrue(root.isDirectory)
            assertTrue("JUnit 임시 하위 폴더 정리", root.listFiles()!!.isEmpty())
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }
}
