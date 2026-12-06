package com.siroloki.slmusic

/**
 * 2026-11-15 Windows판: 공용 가사 코드(LyricsHttp·LrclibClient)가 User-Agent에 쓰는 Android BuildConfig 대체.
 * 값은 jar 매니페스트의 Implementation-Version(build.gradle.kts의 version).
 */
object BuildConfig {
    val VERSION_NAME: String = BuildConfig::class.java.`package`?.implementationVersion ?: "desktop-dev"
}
