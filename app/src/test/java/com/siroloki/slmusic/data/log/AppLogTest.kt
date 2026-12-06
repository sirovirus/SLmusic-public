package com.siroloki.slmusic.data.log

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class AppLogTest {
    @Test fun playbackRuntimeFailureKeepsCauseMessageAndStackWithoutPretendingVlcRan() {
        val directory = Files.createTempDirectory("slmusic-runtime-log-").toFile()
        try {
            AppLog.init(directory)
            val cause = IllegalArgumentException("fixture invalid configuration https://user:private-pass@nas.example/a?sign=private-token")
            cause.stackTrace = arrayOf(StackTraceElement("fixture.DataSource", "open", "Fixture.kt", 123))
            AppLog.playbackError("ExoPlayer 코드=1004", IllegalStateException("fixture player", cause))
            val recent = AppLog.recentPlaybackErrors()
            assertTrue(recent.contains("fixture invalid configuration"))
            assertTrue(AppLog.readAll().contains("fixture.DataSource.open(Fixture.kt:123)"))
            assertFalse(recent.contains("private-pass")); assertFalse(recent.contains("private-token"))
            AppLog.playbackError("서비스 재시도 종료")
            assertFalse(AppLog.recentPlaybackErrors().contains("LibVLC.EncounteredError"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun playbackFailuresPersistWithStatusAndHostWithoutSignedUrlsOrCredentials() {
        val directory = Files.createTempDirectory("slmusic-playback-log-").toFile()
        try {
            AppLog.init(directory)
            val error = com.siroloki.slmusic.data.network.WebDavHttpException(500, "https://user:private-pass@storage.example/f?sign=private-token", "storage.example")
            repeat(23) { AppLog.playbackError("테스트 $it", error) }
            AppLog.init(directory)
            val text = AppLog.recentPlaybackErrors()
            assertEquals(20, text.lines().size)
            assertTrue(text.startsWith(text.lineSequence().first().substringBefore("테스트") + "테스트 22"))
            assertTrue(text.contains("WebDavHttpException"))
            assertTrue(text.contains("HTTP=500"))
            assertTrue(text.contains("최종 호스트=storage.example"))
            assertFalse(text.contains("private-pass"))
            assertFalse(text.contains("private-token"))
            AppLog.clear()
            assertEquals("", AppLog.recentPlaybackErrors())
        } finally { directory.deleteRecursively() }
    }

    @Test fun oldLogsAndExceptionMessagesRedactSignedUrlsOnReadAndWrite() {
        val directory = Files.createTempDirectory("slmusic-old-log-").toFile()
        try {
            AppLog.init(directory)
            val signed = "https://user:secret-password@cdn.example/private-token/file?sign=secret-sign&key=secret-key"
            java.io.File(directory, "app.log").writeText("old $signed")
            AppLog.w("Test", "error", java.io.IOException(signed))
            val text = AppLog.readAll()
            listOf("secret-password", "private-token", "secret-sign", "secret-key").forEach { assertFalse(it, text.contains(it)) }
            assertTrue(text.contains("cdn.example"))
        } finally { directory.deleteRecursively() }
    }
    @Test fun aSingleCharacterPasswordIsAlsoRedactedInFreeFormServerErrors() {
        AppLog.registerSecret("§")
        assertEquals("server replied: ****", AppLog.redact("server replied: §"))
    }
    @Test fun sharedLogsRedactProtocolPasswordsAndAuthorizationHeaders() {
        val directory = Files.createTempDirectory("slmusic-log-").toFile()
        try {
            AppLog.init(directory)
            AppLog.registerSecret("known-secret")
            AppLog.w("Test", "pass ftp-secret\nAuthorization: Basic YWJjOmRlZg==\nhttps://user:uri-secret@nas.example/path\npassword=setting-secret known-secret")
            val log = AppLog.readAll()
            listOf("ftp-secret", "YWJjOmRlZg==", "uri-secret", "setting-secret", "known-secret").forEach { assertFalse(it, log.contains(it)) }
            assertTrue(log.contains("nas.example"))
        } finally { directory.deleteRecursively() }
    }
}
