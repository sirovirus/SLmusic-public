package com.siroloki.slmusic.desktop

import java.io.File

/** 2026-11-15: 설정·로그·캐시 위치. Windows는 %APPDATA%\SLmusic, 그 밖(개발용 Linux)은 ~/.slmusic-desktop. */
object AppPaths {
    val dataDir: File by lazy {
        val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
        (if (appData != null) File(appData, "SLmusic") else File(System.getProperty("user.home"), ".slmusic-desktop"))
            .also { it.mkdirs() }
    }
    val logDir: File get() = File(dataDir, "logs")
    val cacheDir: File get() = File(dataDir, "cache")
    val certificateFile: File get() = File(dataDir, "server-certificates.properties")
    val home: File? get() = System.getProperty("slmusic.home")?.let { File(it).absoluteFile }
}
