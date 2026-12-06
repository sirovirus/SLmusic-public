package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.security.ServerCertificateStore
import com.siroloki.slmusic.data.security.UntrustedCertificateException
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import com.siroloki.slmusic.data.log.AppLog
import okhttp3.Protocol
import okhttp3.internal.tls.OkHostnameVerifier
import java.io.IOException
import java.nio.file.Files
import javax.net.ssl.SSLHandshakeException
import java.net.InetAddress
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIMatcher
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.StandardConstants
import javax.net.ssl.X509ExtendedTrustManager

class WebDavTlsTest {
    private val host = "nas.example.test"
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("fixture root").build()
    private val leaf = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).signedBy(root).build()

    /**
     * Mirrors Android's RootTrustManager when network_security_config has a domain-config: the
     * two-argument check is rejected, only the hostname-aware (socket/engine) checks succeed.
     */
    private class PerDomainSystemTrustManager(private val real: X509ExtendedTrustManager) : X509ExtendedTrustManager() {
        val peerHosts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
            throw CertificateException("Domain specific configurations require that hostname aware checkServerTrusted(X509Certificate[], String, String) is used")
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) {
            peerHosts += (socket as SSLSocket).handshakeSession.peerHost
            real.checkServerTrusted(chain, authType, socket)
        }
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) {
            peerHosts += engine.handshakeSession.peerHost
            real.checkServerTrusted(chain, authType, engine)
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = real.checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) = real.checkClientTrusted(chain, authType, socket)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) = real.checkClientTrusted(chain, authType, engine)
        override fun getAcceptedIssuers(): Array<X509Certificate> = real.acceptedIssuers
    }

    /** Records the SNI host names the server receives in ClientHello. */
    private class SniRecordingFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        val names: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private fun record(socket: Socket): Socket = socket.apply {
            (this as SSLSocket).sslParameters = sslParameters.apply {
                sniMatchers = listOf(object : SNIMatcher(StandardConstants.SNI_HOST_NAME) {
                    override fun matches(name: SNIServerName): Boolean { names += (name as SNIHostName).asciiName; return true }
                })
            }
        }
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean) = record(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int) = record(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = record(delegate.createSocket(host, port, local, localPort))
        override fun createSocket(host: InetAddress, port: Int) = record(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int) = record(delegate.createSocket(address, port, local, localPort))
    }

    private fun listing() = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/a.mp3</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>1</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""

    @Test fun caSignedChainPassesHostnameAwareSystemTrustWithSniForConfiguredHost() {
        val serverTls = HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build()
        val realSystem = HandshakeCertificates.Builder().addTrustedCertificate(root.certificate).build().trustManager as X509ExtendedTrustManager
        val system = PerDomainSystemTrustManager(realSystem)
        val sni = SniRecordingFactory(serverTls.sslSocketFactory())
        MockWebServer().use { mock ->
            mock.useHttps(sni, false)
            mock.enqueue(MockResponse().setResponseCode(207).setBody(listing()))
            mock.start()
            val server = ServerEntity(id = 91, name = "NAS", type = ServerType.WEBDAV, host = host, port = mock.port)
            val trust = ServerCertificateStore.trustManager(server, host, system)
            // Fixture DNS: the configured name resolves to loopback, but TLS still uses the name.
            val http = WebDavClientHelper.client(server, host, 2_000, trust) { arrayOf(InetAddress.getLoopbackAddress()) }
            val password = UUID.randomUUID().toString()
            val request = WebDavClientHelper.request(server, password, WebDavClientHelper.directoryUrl(server, host, "/dav"))
                .header("Depth", "1").method("PROPFIND", "".toRequestBody()).build()
            val items = WebDavClientHelper.listHttpFiles(http, request)
            assertEquals("a.mp3", items.single().name)
            assertEquals(listOf(host), sni.names.distinct())
            assertEquals(listOf(host), system.peerHosts.distinct())
            val received = mock.takeRequest(2, TimeUnit.SECONDS)!!
            // HTTP/2 (ALPN) sends Host as the :authority pseudo-header.
            assertEquals(host, (received.getHeader("Host") ?: received.getHeader(":authority"))!!.substringBefore(':'))
            http.connectionPool.evictAll()
        }
    }

    private fun webdav(host: String, port: Int, internal: String = "") =
        ServerEntity(id = 92, name = "NAS", type = ServerType.WEBDAV, host = host, internalHost = internal, port = port)

    @Test fun port80IsHttpPort443IsHttpsOtherPortsFollowTypedScheme() {
        fun url(host: String, port: Int) = webdav(host, port).let { WebDavClientHelper.directoryUrl(it, NetworkConnection.candidates(it).single().host, "/dav").toString() }
        assertEquals("http://music.example.com/dav/", url("music.example.com", 80))
        assertEquals("http://music.example.com/dav/", url("https://music.example.com", 80))
        assertEquals("https://music.example.com/dav/", url("music.example.com", 443))
        assertEquals("https://music.example.com/dav/", url("http://music.example.com", 443))
        assertEquals("https://music.example.com/dav/", url("music.example.com", 0))
        assertEquals("http://music.example.com/dav/", url("HTTP://music.example.com", 0))
        assertEquals("https://music.example.com:5006/dav/", url("music.example.com", 5006))
        assertEquals("http://music.example.com:5005/dav/", url("http://music.example.com", 5005))
        assertEquals("https://music.example.com:8443/dav/", url("https://music.example.com", 8443))
    }

    @Test fun blankInternalIpIsNeverTriedOrMentioned() {
        for (internal in listOf("", "   ", "https://")) {
            val tried = mutableListOf<String>()
            val error = assertThrows(IOException::class.java) {
                TlsHostFallback.tryHosts(webdav("https://music.example.com", 443, internal), "WebDAV") { host, timeout ->
                    tried += "$host/$timeout"; throw IOException("WebDAV 연결 오류 · fixture")
                }
            }
            assertEquals(listOf("music.example.com/${NetworkConnection.TIMEOUT_MS}"), tried)
            assertFalse(error.message!!, error.message!!.contains("내부"))
            assertFalse(error.message!!, error.message!!.contains("외부"))
            assertFalse(error.message!!, error.message!!.contains("모든 호스트"))
            assertTrue(error.message!!, error.message!!.contains("music.example.com"))
        }
    }

    @Test fun clientUsesSystemTrustDefaultHostnameVerifierAndAlpnDefaults() {
        val server = webdav(host, 443)
        val http = WebDavClientHelper.client(server, host, 2_000)
        assertSame(OkHostnameVerifier, http.hostnameVerifier)
        assertEquals(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1), http.protocols)
        assertEquals(OkHttpDefaults.connectionSpecs, http.connectionSpecs)
        assertTrue(http.x509TrustManager is X509ExtendedTrustManager)
        // The wrapper must delegate to the platform default store, not to a private or empty one.
        val system = ServerCertificateStore.systemTrustManager()
        assertTrue(system.acceptedIssuers.isNotEmpty())
        assertEquals(system.acceptedIssuers.toSet(), http.x509TrustManager!!.acceptedIssuers.toSet())
    }

    @Test fun wrongHostAndUnknownCaFailWithRealExceptionClassesAndNoSecretInLog() {
        val dir = Files.createTempDirectory("slmusic-tls-log").toFile()
        AppLog.init(dir)
        val password = UUID.randomUUID().toString()
        val otherLeaf = HeldCertificate.Builder().commonName("other.example.test").addSubjectAlternativeName("other.example.test").signedBy(root).build()
        val unknownRoot = HeldCertificate.Builder().certificateAuthority(0).build()
        val unknownLeaf = HeldCertificate.Builder().addSubjectAlternativeName(host).signedBy(unknownRoot).build()
        // 2026-11-01: an unknown CA now yields the per-source approval prompt (fingerprint), not a bare TLS error.
        for ((served, expected) in listOf(otherLeaf to root to "SSLPeerUnverifiedException", unknownLeaf to unknownRoot to "UntrustedCertificateException")) MockWebServer().use { mock ->
            mock.useHttps(HandshakeCertificates.Builder().heldCertificate(served.first, served.second.certificate).build().sslSocketFactory(), false)
            mock.start()
            val server = webdav(host, mock.port)
            val system = HandshakeCertificates.Builder().addTrustedCertificate(root.certificate).build().trustManager
            val http = WebDavClientHelper.client(server, host, 2_000, ServerCertificateStore.trustManager(server, host, system)) { arrayOf(InetAddress.getLoopbackAddress()) }
            val request = WebDavClientHelper.request(server.copy(username = "fixture"), password, WebDavClientHelper.directoryUrl(server, host, "/dav"))
                .method("PROPFIND", "".toRequestBody()).build()
            val error = assertThrows(IOException::class.java) {
                TlsHostFallback.tryHosts(server, "WebDAV") { _, _ -> WebDavClientHelper.listHttpFiles(http, request) }
            }
            if (expected == "UntrustedCertificateException") {
                val prompt = error as UntrustedCertificateException
                assertEquals(ServerCertificateStore.fingerprint(unknownLeaf.certificate), prompt.fingerprint)
                assertTrue(prompt.cause is CertificateException)
            } else {
                assertTrue(error.message!!, error.message!!.contains("TLS"))
                assertTrue(error.message!!, error.message!!.contains("예외: $expected"))
            }
            assertFalse(error.message!!.contains(password))
            AppLog.w("Test", "TLS 실패 ${error.message}", error)
            http.connectionPool.evictAll()
        }
        val log = AppLog.readAll()
        assertTrue(log.contains("SSLPeerUnverifiedException"))
        assertTrue(log.contains("UntrustedCertificateException"))
        assertFalse(log.contains(password))
        dir.deleteRecursively()
    }

    @Test fun connectionErrorShowsWholeCauseChainButMasksSecrets() {
        val secret = UUID.randomUUID().toString()
        AppLog.registerSecret(secret)
        val handshake = SSLHandshakeException("handshake failed for Authorization: Basic $secret").apply {
            initCause(CertificateException("Domain specific configurations require that hostname aware checkServerTrusted(X509Certificate[], String, String) is used"))
        }
        val message = WebDavTransport.connectionError(handshake).message!!
        assertTrue(message, message.contains("예외: SSLHandshakeException: handshake failed"))
        assertTrue(message, message.contains("원인: CertificateException: Domain specific configurations"))
        assertFalse(message.contains(secret))
    }
}

private object OkHttpDefaults {
    val connectionSpecs = okhttp3.OkHttpClient().connectionSpecs
}
