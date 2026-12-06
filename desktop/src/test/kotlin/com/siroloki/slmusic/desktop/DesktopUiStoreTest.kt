package com.siroloki.slmusic.desktop

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 2026-11-16 가사 칸 글자 크기 저장(ui.json): 기본값, 재시작 복원, 손상 파일 격리 후 기본값, 다른 설정 파일 보존. */
class DesktopUiStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }
    private fun open(dir: File) = DesktopStore(dir, cipher)

    @Test fun missingSettingsUseNormalSize() {
        assertEquals(LyricsFontSize.NORMAL, open(temporary.newFolder()).uiSettings().lyricsFontSize)
    }

    @Test fun everySizeSurvivesRestart() {
        val dir = temporary.newFolder()
        for (size in LyricsFontSize.entries) {
            open(dir).saveUiSettings(DesktopUiSettings(size))
            assertEquals(size, open(dir).uiSettings().lyricsFontSize)
        }
        assertEquals("XLARGE", JSONObject(File(dir, "ui.json").readText()).getString("lyricsFontSize"))
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun brokenFileIsQuarantinedAndOtherSettingsKept() {
        val dir = temporary.newFolder()
        open(dir).savePlaybackSettings(DesktopPlaybackSettings(volume = 42))
        File(dir, "ui.json").writeText("{\"lyricsFontSize\":\"HUGE\"}")
        val store = open(dir)
        assertEquals(LyricsFontSize.NORMAL, store.uiSettings().lyricsFontSize)
        assertEquals(42, store.playbackSettings().volume)
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("ui.json.broken-") })
    }
}
