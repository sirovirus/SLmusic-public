package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.ServerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ServerFormTest {
    private fun ok(i: ServerForm.Input) = (ServerForm.build(i, -1) as ServerForm.Result.Ok).server
    private fun err(i: ServerForm.Input) = (ServerForm.build(i, -1) as ServerForm.Result.Error).message

    @Test fun defaultPortsMatchAndroid() {
        assertEquals(445, ok(ServerForm.Input(ServerType.SMB, "nas", shareName = "music")).port)
        assertEquals(21, ok(ServerForm.Input(ServerType.FTP, "nas")).port)
        assertEquals(443, ok(ServerForm.Input(ServerType.WEBDAV, "nas.example")).port)
        assertEquals(80, ok(ServerForm.Input(ServerType.WEBDAV, "http://nas.example")).port)
        assertEquals(5006, ok(ServerForm.Input(ServerType.WEBDAV, "https://nas.example", port = "5006")).port)
    }

    @Test fun rejectsBadInput() {
        assertTrue(err(ServerForm.Input(ServerType.SMB, "nas")).contains("공유"))
        assertTrue(err(ServerForm.Input(ServerType.FTP, " ")).contains("주소"))
        assertTrue(err(ServerForm.Input(ServerType.FTP, "nas/music")).contains("도메인/IP"))
        assertTrue(err(ServerForm.Input(ServerType.WEBDAV, "https://nas/dav")).contains("도메인/IP"))
        assertTrue(err(ServerForm.Input(ServerType.FTP, "nas", port = "x")).contains("포트"))
        assertTrue(err(ServerForm.Input(ServerType.FTP, "nas", port = "0")).contains("포트"))
    }

    @Test fun internalHostAloneIsEnoughAndFtpsOnlyForFtp() {
        val s = ok(ServerForm.Input(ServerType.FTP, "", internalHost = "192.168.0.2", secure = true))
        assertEquals("192.168.0.2", s.name); assertTrue(s.secure)
        assertFalse(ok(ServerForm.Input(ServerType.WEBDAV, "nas.example", secure = true)).secure)
    }

    @Test fun localSourceUsesFolderPath() {
        val dir = File(System.getProperty("java.io.tmpdir")).absoluteFile
        val s = ServerForm.local(-5, dir)
        assertEquals(ServerType.LOCAL, s.type); assertEquals(dir.absolutePath, s.rootPath); assertEquals(-5, s.id)
    }

    @Test fun displayTitleFallsBackToFileName() {
        assertEquals("01. 노래", MusicPlayer.displayTitle(null, "01. 노래.mp3"))
        assertEquals("01. 노래", MusicPlayer.displayTitle("stream", "01. 노래.mp3"))
        assertEquals("01. 노래", MusicPlayer.displayTitle("stream?token=x", "01. 노래.mp3"))
        assertEquals("진짜 제목", MusicPlayer.displayTitle(" 진짜 제목 ", "a.mp3"))
        // 2단계: 임시 세션 ID 검증은 DesktopStoreTest의 저장 ID·재시작 검증으로 대체.
        assertEquals("1:02:03", MainWindow.formatTime(3_723_000)); assertEquals("1 KB", MainWindow.sizeText(46))
    }
}
