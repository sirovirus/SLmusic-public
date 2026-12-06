package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import org.apache.commons.net.ftp.FTPSClient
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FtpTlsTest {
    @Test fun rejectedTlsNeverSendsPlaintextCredentials() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val transcript = executor.submit<List<String>> {
                    listener.accept().use { socket ->
                        socket.soTimeout = 3000
                        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val writer = socket.getOutputStream().bufferedWriter(Charsets.US_ASCII)
                        writer.write("220 fixture\r\n"); writer.flush()
                        val commands = mutableListOf<String>()
                        commands += reader.readLine()
                        writer.write("500 TLS unavailable\r\n"); writer.flush()
                        while (true) commands += reader.readLine() ?: break
                        commands
                    }
                }
                val server = ServerEntity(id = 45, name = "fixture", type = ServerType.FTP, host = "127.0.0.1", port = listener.localPort, username = "private-user", secure = true)
                assertThrows(IOException::class.java) { FtpClientHelper.listFiles(server, "private-password", "/") }
                assertEquals(listOf("AUTH TLS"), transcript.get(5, TimeUnit.SECONDS))
            } finally { executor.shutdownNow() }
        }
    }
    @Test fun explicitTlsRequiresEndpointVerificationAndPlainFtpStaysPlain() {
        val server = ServerEntity(name = "NAS", type = ServerType.FTP, host = "nas.example", port = 21, secure = true)
        val secure = FtpClientHelper.newClient(2000, server, "nas.example")
        assertTrue(secure is FTPSClient)
        assertTrue((secure as FTPSClient).isEndpointCheckingEnabled)
        assertFalse(FtpClientHelper.newClient(2000) is FTPSClient)
    }
}
