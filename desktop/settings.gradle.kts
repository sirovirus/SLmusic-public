// 2026-11-15: SLmusic Windows판(Kotlin/JVM + Swing + vlcj). Android 빌드와 분리한 독립 빌드.
// 실행: cd SLmusic && ./gradlew -p desktop installDist
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "slmusic-desktop"
