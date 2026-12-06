package com.siroloki.slmusic.data.security

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory

class ServerCertificateStoreTest {
    @Test fun unapprovedSelfSignedCertificateRequiresExplicitApprovalAndStaysServerScoped() {
        val file = Files.createTempDirectory("slmusic-trust-manager-test").resolve("trust.properties").toFile()
        ServerCertificateStore.initialize(file)
        val server = ServerEntity(id = 81, name = "NAS", type = ServerType.WEBDAV, host = "nas.example", port = 5006)
        val certificate = javaClass.getResourceAsStream("/certificates/nas-self-signed.crt")!!.use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        val manager = ServerCertificateStore.trustManager(server, "nas.example")
        val failure = assertThrows(CertificateException::class.java) { manager.checkServerTrusted(arrayOf(certificate), "RSA") }
        val approval = failure.cause as UntrustedCertificateException
        assertEquals("nas.example", approval.host)
        assertEquals(ServerCertificateStore.fingerprint(certificate), approval.fingerprint)
        ServerCertificateStore.get().trust(server, approval.host, approval.certificate, approval.fingerprint)
        // 2026-11-01: the pin applies only when this source opted in ("이 서버 인증서 믿기").
        assertThrows(CertificateException::class.java) { manager.checkServerTrusted(arrayOf(certificate), "RSA") }
        val optedIn = server.copy(trustPinnedCertificate = true)
        ServerCertificateStore.trustManager(optedIn, "nas.example").checkServerTrusted(arrayOf(certificate), "RSA")
        assertThrows(CertificateException::class.java) { ServerCertificateStore.trustManager(optedIn.copy(id = 82), "nas.example").checkServerTrusted(arrayOf(certificate), "RSA") }
        assertThrows(CertificateException::class.java) { ServerCertificateStore.trustManager(optedIn, "other.example").checkServerTrusted(arrayOf(certificate), "RSA") }
        file.parentFile?.deleteRecursively()
    }
    private fun certificate(): X509Certificate {
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        java.io.File(System.getProperty("java.home"), "lib/security/cacerts").inputStream().use { store.load(it, "changeit".toCharArray()) }
        return store.aliases().toList().mapNotNull { store.getCertificate(it) as? X509Certificate }.first { it.subjectX500Principal == it.issuerX500Principal && runCatching { it.checkValidity() }.isSuccess }
    }
    @Test fun confirmedFingerprintPersistsOnlyForExactServerHostAndPort() {
        val file = Files.createTempDirectory("slmusic-cert-test").resolve("trust.properties").toFile()
        val server = ServerEntity(id = 7, name = "NAS", type = ServerType.WEBDAV, host = "nas.example", port = 5006)
        val certificate = certificate()
        val fingerprint = ServerCertificateStore.fingerprint(certificate)
        val store = ServerCertificateStore(file)
        assertThrows(IllegalArgumentException::class.java) { store.trust(server, "nas.example", certificate, "WRONG") }
        assertFalse(store.isTrusted(server, "nas.example", certificate))
        store.trust(server, "nas.example", certificate, fingerprint)
        val reopened = ServerCertificateStore(file)
        assertTrue(reopened.isTrusted(server, "NAS.EXAMPLE", certificate))
        assertFalse(reopened.isTrusted(server.copy(id = 8), "nas.example", certificate))
        assertFalse(reopened.isTrusted(server.copy(port = 443), "nas.example", certificate))
        assertFalse(reopened.isTrusted(server, "lan.example", certificate))
        reopened.forget(server)
        assertFalse(ServerCertificateStore(file).isTrusted(server, "nas.example", certificate))
        file.parentFile?.deleteRecursively()
    }
}
