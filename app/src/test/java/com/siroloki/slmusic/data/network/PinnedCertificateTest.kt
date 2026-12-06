package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.security.ServerCertificateStore
import com.siroloki.slmusic.data.security.UntrustedCertificateException
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.internal.tls.OkHostnameVerifier
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import javax.net.ssl.SSLSocketFactory

/** 2026-11-01: per-source certificate pinning for NAS WebDAV (self-signed / private-CA default certificates). */
class PinnedCertificateTest {
    private val host = "nas.example.test"
    private val dir = Files.createTempDirectory("slmusic-pin-test").toFile()
    private val store = ServerCertificateStore(dir.resolve("trust.properties"))
    private val publicRoot = HeldCertificate.Builder().certificateAuthority(0).commonName("public root").build()
    /** The platform store: trusts only the public CA, like Android's system CAs. */
    private val system = HandshakeCertificates.Builder().addTrustedCertificate(publicRoot.certificate).build().trustManager
    // Mirrors the real NAS: leaf "synology" (SAN synology) issued by a private "Synology Inc. CA", served alone.
    private val nasCa = HeldCertificate.Builder().certificateAuthority(0).commonName("Synology Inc. CA").build()
    private val nasLeaf = HeldCertificate.Builder().commonName("synology").addSubjectAlternativeName("synology").signedBy(nasCa).build()
    private val listing = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/a.mp3</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>1</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""

    /** The pin scope includes the port, so one server per test switches the certificate it presents. */
    private class SwitchableFactory : SSLSocketFactory() {
        @Volatile lateinit var delegate: SSLSocketFactory
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean): Socket = delegate.createSocket(s, host, port, autoClose)
        override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port)
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = delegate.createSocket(host, port, local, localPort)
        override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port)
        override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = delegate.createSocket(address, port, local, localPort)
    }
    private val tls = SwitchableFactory()
    private val mock = MockWebServer()

    @Before fun start() { mock.useHttps(tls, false); mock.start() }
    @After fun cleanup() { mock.shutdown(); dir.deleteRecursively() }

    private fun source(id: Long = 31, trust: Boolean = false, mismatch: Boolean = false) =
        ServerEntity(id = id, name = "NAS", type = ServerType.WEBDAV, host = host, port = mock.port, trustPinnedCertificate = trust, allowHostnameMismatch = mismatch)

    private fun list(configured: ServerEntity, served: HeldCertificate, vararg chain: HeldCertificate): List<MediaItem> {
        tls.delegate = HandshakeCertificates.Builder().heldCertificate(served, *chain.map { it.certificate }.toTypedArray()).build().sslSocketFactory()
        mock.enqueue(MockResponse().setResponseCode(207).setBody(listing))
        val http = WebDavClientHelper.client(configured, host, 2_000,
            ServerCertificateStore.trustManager(configured, host, system) { store },
            ServerCertificateStore.hostnameVerifier(configured, host) { store }) { arrayOf(InetAddress.getLoopbackAddress()) }
        try {
            val request = WebDavClientHelper.request(configured, "", WebDavClientHelper.directoryUrl(configured, host, "/dav"))
                .header("Depth", "1").method("PROPFIND", "".toRequestBody()).build()
            return TlsHostFallback.tryHosts(configured, "WebDAV") { _, _ -> WebDavClientHelper.listHttpFiles(http, request) }
        } finally { http.connectionPool.evictAll() }
    }

    private fun approve(server: ServerEntity, served: HeldCertificate): UntrustedCertificateException {
        val prompt = assertThrows(UntrustedCertificateException::class.java) { list(server, served) }
        store.trust(server, prompt.host, prompt.certificate, prompt.fingerprint)
        return prompt
    }

    @Test fun nasDefaultCertificateIsPinnedForThisSourceAndThenConnects() {
        val prompt = assertThrows(UntrustedCertificateException::class.java) { list(source(), nasLeaf) }
        assertEquals(ServerCertificateStore.fingerprint(nasLeaf.certificate), prompt.fingerprint)
        assertEquals(host, prompt.host)
        assertFalse("SAN is 'synology', not the configured host", prompt.hostnameMatches)
        assertNull(prompt.previousFingerprint)
        store.trust(source(), prompt.host, prompt.certificate, prompt.fingerprint)
        // Pinned, but the name still differs: the hostname check stays on until this source allows a mismatch.
        val name = assertThrows(IOException::class.java) { list(source(trust = true), nasLeaf) }
        assertTrue(name.message!!, name.message!!.contains("SSLPeerUnverifiedException"))
        assertTrue(name.message!!, name.message!!.contains("인증서 이름 불일치 허용"))
        assertEquals("a.mp3", list(source(trust = true, mismatch = true), nasLeaf).single().name)
    }

    @Test fun pinnedSelfSignedCertificateWithMatchingNameUsesDefaultHostnameCheck() {
        val selfSigned = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).build()
        val prompt = approve(source(), selfSigned)
        assertTrue(prompt.hostnameMatches)
        assertSame(OkHostnameVerifier, ServerCertificateStore.hostnameVerifier(source(trust = true), host) { store })
        assertEquals("a.mp3", list(source(trust = true), selfSigned).single().name)
    }

    @Test fun changedFingerprintFailsAgainAndReportsBothFingerprints() {
        approve(source(), nasLeaf)
        assertEquals(1, list(source(trust = true, mismatch = true), nasLeaf).size)
        val replaced = HeldCertificate.Builder().commonName("synology").addSubjectAlternativeName("synology").signedBy(nasCa).build()
        val changed = assertThrows(UntrustedCertificateException::class.java) { list(source(trust = true, mismatch = true), replaced) }
        assertEquals(ServerCertificateStore.fingerprint(nasLeaf.certificate), changed.previousFingerprint)
        assertEquals(ServerCertificateStore.fingerprint(replaced.certificate), changed.fingerprint)
        assertTrue(changed.message!!, changed.message!!.contains("바뀌었습니다"))
    }

    @Test fun pinDoesNotLeakToOtherSourcesOrWhenOptionIsOff() {
        approve(source(), nasLeaf)
        // Same host and port, different source: no pin, so it must ask again.
        assertThrows(UntrustedCertificateException::class.java) { list(source(id = 32, trust = true, mismatch = true), nasLeaf) }
        // The pinned source itself with its option turned off: the pin is ignored.
        val off = assertThrows(UntrustedCertificateException::class.java) { list(source(), nasLeaf) }
        assertNull(off.previousFingerprint)
        assertEquals(1, list(source(trust = true, mismatch = true), nasLeaf).size)
    }

    @Test fun publicCaCertificateStillWorksAndMismatchOptionDoesNotOpenOtherCaNames() {
        val good = HeldCertificate.Builder().commonName(host).addSubjectAlternativeName(host).signedBy(publicRoot).build()
        for (server in listOf(source(), source(trust = true), source(trust = true, mismatch = true)))
            assertEquals("a.mp3", list(server, good, publicRoot).single().name)
        // A CA-valid certificate for another name is not pinned, so "allow mismatch" must still reject it.
        val other = HeldCertificate.Builder().commonName("attacker.example").addSubjectAlternativeName("attacker.example").signedBy(publicRoot).build()
        val error = assertThrows(IOException::class.java) { list(source(trust = true, mismatch = true), other, publicRoot) }
        assertTrue(error.message!!, error.message!!.contains("SSLPeerUnverifiedException"))
    }
}
