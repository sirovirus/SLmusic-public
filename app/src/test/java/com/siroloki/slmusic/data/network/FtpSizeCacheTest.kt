package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPListParseEngine
import org.apache.commons.net.ftp.parser.UnixFTPEntryParser
import org.junit.Assert.*
import org.junit.Test

class FtpSizeCacheTest {
    private class ListingClient : FTPClient() {
        var listings = 0
        var fail = false
        override fun changeWorkingDirectory(path: String) = true
        override fun hasFeature(feature: String) = false
        override fun initiateListParsing(): FTPListParseEngine {
            listings++
            if (fail) throw java.io.IOException("data connection unavailable")
            _replyCode = 226
            return FTPListParseEngine(UnixFTPEntryParser()).apply {
                readServerList("-rw-r--r-- 1 owner users 1234 Sep 30 12:00 song.flac\r\n".byteInputStream(), "UTF-8")
            }
        }
    }
    @Test fun ftpsRepeatedSeeksReuseMetadataAndEndpointsUsersAndTransportStaySeparate() {
        val client = ListingClient()
        val server = ServerEntity(id = 771234, name = "fixture", type = ServerType.FTP, host = "fixture", port = 21, secure = true)
        repeat(3) { assertEquals(1234L, FtpClientHelper.cachedFileLength(client, server, "lan.fixture", "/music/song.flac")) }
        assertEquals(1, client.listings)
        FtpClientHelper.cachedFileLength(client, server, "wan.fixture", "/music/song.flac")
        FtpClientHelper.cachedFileLength(client, server.copy(username = "other"), "lan.fixture", "/music/song.flac")
        FtpClientHelper.cachedFileLength(client, server.copy(secure = false), "lan.fixture", "/music/song.flac")
        assertEquals(4, client.listings)
    }
    @Test fun failedMetadataIsNotCachedAndTheNextAttemptCanRetry() {
        val client = ListingClient().apply { fail = true }
        val server = ServerEntity(id = 771235, name = "fixture", type = ServerType.FTP, host = "fixture", port = 21, secure = true)
        assertThrows(java.io.IOException::class.java) { FtpClientHelper.cachedFileLength(client, server, "lan.fixture", "/music/song.flac") }
        client.fail = false
        assertEquals(1234L, FtpClientHelper.cachedFileLength(client, server, "lan.fixture", "/music/song.flac"))
        assertEquals(2, client.listings)
    }
}
