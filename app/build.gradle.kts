plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("kotlin-kapt")
}
android {
    namespace = "com.siroloki.slmusic"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.siroloki.slmusic"
        minSdk = 24
        targetSdk = 35
        versionCode = 22
        versionName = "1.0.4-test8"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "armeabi-v7a"); isUniversalApk = true } }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true; buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    packaging { resources { excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties") } }
}
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.videolan.android:libvlc-all:3.6.4")
    // 2026-11-02: keep compileSdk 35 compatibility while adding session-based PCM playback.
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("com.hierynomus:smbj:0.13.0")
    implementation("commons-net:commons-net:3.11.1")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.media:media:1.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil:2.6.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2")
}
val copyDebugApk by tasks.registering {
    onlyIf { tasks.named("assembleDebug").get().state.let { it.executed && it.failure == null } }
    doLast {
        mapOf("universal" to "", "arm64-v8a" to "-arm64", "armeabi-v7a" to "-armv7").forEach { (abi, suffix) ->
            val source = layout.buildDirectory.file("outputs/apk/debug/app-$abi-debug.apk").get().asFile
            check(source.isFile) { "Missing $source" }
            // Versioned APK copies go to build/apk at the project root.
            val destination = rootProject.layout.buildDirectory.dir("apk").get().asFile.apply { mkdirs() }
            source.copyTo(destination.resolve("SLmusic-${android.defaultConfig.versionName}$suffix.apk"), overwrite = true)
        }
    }
}
tasks.matching { it.name == "assembleDebug" }.configureEach { finalizedBy(copyDebugApk) }

// 공용 가사 시험은 Desktop과 같은 임시 루트 설정을 사용한다.
tasks.withType<Test>().configureEach {
    providers.systemProperty("slmusic.test.tempRoot").orNull?.let {
        systemProperty("slmusic.test.tempRoot", it)
    }
}
