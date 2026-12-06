package com.siroloki.slmusic.data.network

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2GlobalCapability
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SmbConfig
import org.junit.Assert.*
import org.junit.Test
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

class SmbClientHelperTest {
    @Test fun configAdvertisesEncryptionWithDefaultDialectsSigningAndSocketReadTimeout() {
        val defaults = SmbConfig.createDefaultConfig()
        val config = SmbClientHelper.config(1234)
        assertTrue(config.isEncryptData)
        assertTrue(SMB2GlobalCapability.SMB2_GLOBAL_CAP_ENCRYPTION in config.clientCapabilities)
        assertEquals(defaults.supportedDialects, config.supportedDialects)
        assertEquals(defaults.isSigningRequired, config.isSigningRequired)
        assertEquals(defaults.soTimeout, config.soTimeout)
        assertTrue(config.socketFactory is TimedSocketFactory)
    }

    @Test fun accessDeniedDistinguishesSessionSetupFromShareConnect() {
        val status = NtStatus.STATUS_ACCESS_DENIED.value
        val loginDenied = SMBApiException(status, SMB2MessageCommandCode.SMB2_SESSION_SETUP, "fixture", null)
        val shareDenied = SMBApiException(status, SMB2MessageCommandCode.SMB2_TREE_CONNECT, "fixture", null)
        assertEquals("로그인 거부 (계정 또는 서버 보안 정책·암호화 요구 확인)", SmbClientHelper.reason(IOException(loginDenied)))
        assertEquals("접근 권한 없음", SmbClientHelper.reason(shareDenied))
    }

    @Test fun koreanAndPatternCharactersRemainLiteralUnicodePaths() {
        val location = SmbClientHelper.parseLocation("music", "fixture")
        val folder = FtpListingTest.FOLDER.removePrefix("/music/")
        (FtpListingTest.NAMES + "004 + 100%20 #?.FLAC").forEach { name ->
            assertEquals("$folder\\$name", location.remotePath("/$folder/$name"))
            assertTrue(com.siroloki.slmusic.data.model.MediaItem.isAudioFile(name))
        }
        val nested = SmbClientHelper.parseLocation("music/$folder", "fixture")
        assertEquals("$folder\\${FtpListingTest.NAMES.first()}", nested.remotePath(FtpListingTest.NAMES.first()))
    }
    @Test fun shareAndBasePathAreSeparatedWithoutDuplicatingOnNavigation() {
        val location = SmbClientHelper.parseLocation(" \\video\\movies/ ", "nas")
        assertEquals("video", location.shareName)
        assertEquals("movies\\2026\\movie.mp4", location.remotePath("/2026/movie.mp4/"))
        assertEquals("movies", location.remotePath("/"))
    }

    @Test fun uncPathExtractsHostShareAndFolder() {
        val location = SmbClientHelper.parseLocation("\\\\nas\\video\\movies\\", "nas")
        assertEquals("video", location.shareName)
        assertEquals("movies\\sample.mp4", location.remotePath("sample.mp4"))
        assertThrows(IllegalArgumentException::class.java) { SmbClientHelper.parseLocation("//other/video", "nas") }
        assertThrows(IllegalArgumentException::class.java) { SmbClientHelper.parseLocation(" / ", "nas") }
    }

    @Test fun credentialsKeepPasswordAndNormalizeDomain() {
        val domain = SmbClientHelper.authenticationContexts("WORKGROUP\\user", " p ").single()
        assertEquals("WORKGROUP", domain.domain)
        assertEquals("user", domain.username)
        assertArrayEquals(" p ".toCharArray(), domain.password)
        assertNull(SmbClientHelper.authenticationContexts("user", "").single().domain)
        assertNull(SmbClientHelper.authenticationContexts("\\user", "").single().domain)
    }

    @Test fun blankCredentialsUseAnonymousThenGuestAndExplicitGuestIsRecognized() {
        val contexts = SmbClientHelper.authenticationContexts("", "")
        assertTrue(contexts[0].isAnonymous)
        assertTrue(contexts[1].isGuest)
        assertTrue(SmbClientHelper.authenticationContexts("guest", "").single().isGuest)
        assertEquals(1, SmbClientHelper.authenticationContexts("user", "wrong").size)
        // 2026-11-01: A stale password without a user name falls back to anonymous/guest instead of failing.
        val stale = SmbClientHelper.authenticationContexts("", "password")
        assertTrue(stale[0].isAnonymous)
        assertTrue(stale[1].isGuest)
    }

    @Test fun hostConnectionFailureNamesEndpointAndStage() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val server = ServerEntity(name = "fixture", type = ServerType.SMB, host = "127.0.0.1", port = port, shareName = "video")
        val error = assertThrows(IOException::class.java) { SmbClientHelper.listFiles(server, "", "") }
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("호스트 연결"))
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("127.0.0.1:$port"))
    }
}
