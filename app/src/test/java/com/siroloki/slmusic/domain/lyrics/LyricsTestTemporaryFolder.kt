package com.siroloki.slmusic.domain.lyrics

import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** 작업 날짜·체크아웃 위치와 무관하다. 설정이 없으면 JVM의 임시 경로를 쓴다. */
fun lyricsTestTemporaryFolder(
    root: File = File(System.getProperty("slmusic.test.tempRoot", System.getProperty("java.io.tmpdir"))),
): TemporaryFolder {
    Files.createDirectories(root.toPath())
    return TemporaryFolder(root)
}
