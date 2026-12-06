// 2026-11-15: SLmusic Windows판 1단계 — 서버·내 PC 폴더 탐색, ZIP 안 음악, 폴더 단위 재생 목록.
// 통신·ZIP·캐시 코드는 Android 앱(../app) 소스를 그대로 함께 컴파일한다(복사본 없음). SLplayer/desktop과 같은 방식.
plugins {
    kotlin("jvm") version "2.0.20"
    application
}

version = "0.7.2-test1"

kotlin { jvmToolchain(21) }

application {
    applicationName = "slmusic-desktop"
    mainClass.set("com.siroloki.slmusic.desktop.MainKt")
}

/** Android 앱에서 그대로 가져오는 공용 소스(안드로이드 API를 쓰지 않는 파일만). */
val sharedSources = listOf(
    "data/model/MediaItem.kt",
    "data/model/ServerType.kt",
    "data/model/ServerEntity.kt",
    "data/model/FolderFavorite.kt",
    "data/model/AudioTrack.kt",
    "data/model/LyricLine.kt",
    "data/log/AppLog.kt",
    "data/text/TextDecoding.kt",
    "data/network/NetworkConnection.kt",
    "data/network/ListingDiagnostics.kt",
    "data/network/SmbClientHelper.kt",
    "data/network/FtpClientHelper.kt",
    "data/network/WebDavClientHelper.kt",
    "data/network/WebDavTransport.kt",
    "data/network/StreamRequestHandler.kt",
    "data/network/LocalStreamServer.kt",
    "data/security/ServerCertificateStore.kt",
    "data/source/ArtworkFiles.kt",
    "data/source/BoundedCache.kt",
    "data/source/RangeSource.kt",
    "data/source/RemoteRangeSource.kt",
    "data/source/SharedRangeCache.kt",
    "data/source/OfflineLibrary.kt",
    "data/source/DownloadTasks.kt",
    "data/prefs/PlaybackSnapshotStore.kt",
    "data/source/ZipStreamResource.kt",
    "data/zip/ZipArchiveParser.kt",
    "data/zip/ZipEntryInfo.kt",
    "data/zip/ZipInflatingInputStream.kt",
    "data/zip/ZipStreamCache.kt",
    "domain/player/PlaybackQueueManager.kt",
    "domain/player/PlaybackRetry.kt",
    "domain/player/AudioInfo.kt",
    "domain/player/EqPreset.kt",
    "ui/browser/BrowserNavigation.kt",
    "domain/lyrics/AlsongLyricsClient.kt",
    "domain/lyrics/BugsLyricsClient.kt",
    "domain/lyrics/LrcParser.kt",
    "domain/lyrics/LrclibClient.kt",
    "domain/lyrics/LyricsExtractor.kt",
    "domain/lyrics/LyricsHttp.kt",
    "domain/lyrics/LyricsLoader.kt",
    "domain/lyrics/LyricsQuery.kt",
    "domain/lyrics/LyricsSource.kt",
    "domain/lyrics/LyricsStorage.kt",
    "domain/lyrics/LyricsSynchronizer.kt",
    "domain/lyrics/LyricsText.kt",
    "domain/lyrics/OnlineLyricsRepository.kt",
).map { "com/siroloki/slmusic/$it" }

/** 같은 패키지 이름을 쓰는 공용 테스트(안드로이드·Robolectric 없이 도는 것만). 실서버 테스트(*Live*)는 뺀다. */
val sharedTests = listOf(
    "data/log/AppLogTest.kt",
    "data/network/BoundedWebDavPlaybackTest.kt",
    "data/network/FtpListingTest.kt",
    "data/network/FtpSizeCacheTest.kt",
    "data/network/FtpTlsTest.kt",
    "data/network/NetworkConnectionTest.kt",
    "data/network/PinnedCertificateTest.kt",
    "data/network/SmbClientHelperTest.kt",
    "data/network/StreamRequestHandlerTest.kt",
    "data/network/WebDavClientHelperTest.kt",
    "data/network/WebDavPlaybackTest.kt",
    "data/network/WebDavTlsTest.kt",
    "data/network/WebDavTransportTest.kt",
    "data/security/ServerCertificateStoreTest.kt",
    "data/source/BoundedCacheTest.kt",
    "data/source/OfflineLibraryCompatibilityTest.kt",
    "data/source/RemoteRangeSourceTest.kt",
    "data/source/SharedRangeCacheTest.kt",
    "data/zip/ZipVfsTest.kt",
    "domain/player/PlaybackQueueManagerTest.kt",
    "domain/player/PlaybackRetryTest.kt",
    "domain/player/AudioInfoTest.kt",
    "ui/browser/BrowserNavigationTest.kt",
    "domain/lyrics/LyricsCancellationTest.kt",
    "domain/lyrics/LyricsCoreTest.kt",
    "domain/lyrics/LyricsFallbackTest.kt",
    "domain/lyrics/LyricsLoaderTest.kt",
    "domain/lyrics/LyricsProvidersTest.kt",
    "domain/lyrics/LyricsSearchImprovementTest.kt",
    "domain/lyrics/LyricsSearchRegressionTest.kt",
    "domain/lyrics/LyricsSearchStateTest.kt",
    "domain/lyrics/LyricsStartSyncTest.kt",
    "domain/lyrics/LyricsStorageCompatibilityTest.kt",
    "domain/lyrics/LyricsTestTemporaryFolder.kt",
    "domain/lyrics/OnlineLyricsTest.kt",
    "domain/lyrics/TripleSLyricsTest.kt",
    "domain/lyrics/LyricsAlbumFilenameTest.kt",
).map { "com/siroloki/slmusic/$it" }

val sharedMain = layout.projectDirectory.dir("../app/src/main/java")
val sharedTest = layout.projectDirectory.dir("../app/src/test/java")

// 공용 파일을 build/shared로 동기화해 소스 폴더로 쓴다(원본은 Android 쪽 한 곳).
val syncShared by tasks.registering(Sync::class) {
    from(sharedMain) { include(sharedSources) }
    into(layout.buildDirectory.dir("shared/main"))
}
val syncSharedTests by tasks.registering(Sync::class) {
    from(sharedTest) { include(sharedTests) }
    into(layout.buildDirectory.dir("shared/test"))
}
sourceSets {
    main { kotlin.srcDir(syncShared) }
    test {
        kotlin.srcDir(syncSharedTests)
        resources.srcDir("../app/src/test/resources")  // 공용 테스트용 인증서 등
    }
}

dependencies {
    // 공용 통신 코드(Android 앱과 같은 버전)
    implementation("com.hierynomus:smbj:0.13.0")
    implementation("commons-net:commons-net:3.11.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")
    // 모델의 Room 표시(@Entity 등)만 컴파일에 필요. 실행에는 쓰지 않는다.
    compileOnly("androidx.room:room-common:2.6.1")
    // 재생: VLC 3.x를 Java에서 쓰는 vlcj 4.x(JNA 포함)
    implementation("uk.co.caprica:vlcj:4.8.3")
    // 공용 OfflineLibrary·PlaybackSnapshotStore가 쓰는 JSON(Android 기본 내장 org.json과 같은 API)
    implementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.room:room-common:2.6.1")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}

tasks.register("printVersion") {
    doLast { println(project.version) }
}

tasks.jar {
    manifest { attributes("Implementation-Version" to project.version, "Implementation-Title" to "SLmusic") }
}

// 명령행 -Dslmusic.test.tempRoot를 실제 테스트 JVM에도 전달한다.
tasks.withType<Test>().configureEach {
    providers.systemProperty("slmusic.test.tempRoot").orNull?.let {
        systemProperty("slmusic.test.tempRoot", it)
    }
}
