package com.siroloki.slmusic.data.security

import android.content.Context
import com.siroloki.slmusic.data.model.ServerEntity
import java.io.File
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Properties
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.internal.tls.OkHostnameVerifier

class UntrustedCertificateException(
    val serverId: Long,
    val host: String,
    val fingerprint: String,
    val certificate: X509Certificate,
    /** False when the certificate names (SAN) do not cover [host], e.g. a Synology default certificate. */
    val hostnameMatches: Boolean = true,
    /** The fingerprint pinned for this source when the server now presents a different certificate. */
    val previousFingerprint: String? = null
) : IOException(
    if (previousFingerprint != null) "서버 인증서가 바뀌었습니다 ($host)\n이전 SHA-256: $previousFingerprint\n새 SHA-256: $fingerprint"
    else "인증서 확인 필요 ($host)\nSHA-256: $fingerprint"
)

/** 2026-11-01: explicit certificate approval is scoped to this server, endpoint and fingerprint. */
class ServerCertificateStore(private val file: File) {
    private val entries = Properties().apply { if (file.isFile) file.inputStream().use { load(it) } }
    private fun scope(server: ServerEntity, host: String): String {
        val identity = "${server.id}|${server.type}|${server.host.trim().lowercase()}|${server.port}|${server.username}|${host.trim().lowercase()}"
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    @Synchronized fun isTrusted(server: ServerEntity, host: String, certificate: X509Certificate): Boolean =
        entries.getProperty(scope(server, host)) == fingerprint(certificate)
    @Synchronized fun pinnedFingerprint(server: ServerEntity, host: String): String? = entries.getProperty(scope(server, host))

    @Synchronized fun trust(server: ServerEntity, host: String, certificate: X509Certificate, confirmedFingerprint: String) {
        require(confirmedFingerprint == fingerprint(certificate)) { "인증서 지문이 확인한 값과 다릅니다." }
        // 2026-11-01: NAS default certificates (e.g. Synology, issued by a private "Synology Inc. CA")
        // are not self-signed; the exact leaf fingerprint the user confirmed is what gets pinned.
        certificate.checkValidity()
        entries.setProperty(scope(server, host), confirmedFingerprint)
        entries.setProperty("server.${scope(server, host)}", server.id.toString())
        save()
    }
    @Synchronized fun forget(server: ServerEntity) {
        val keys = entries.stringPropertyNames().filter { it.startsWith("server.") && entries.getProperty(it) == server.id.toString() }
        keys.forEach { entries.remove(it.removePrefix("server.")); entries.remove(it) }
        save()
    }
    private fun save() {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.outputStream().use { entries.store(it, "SLmusic server-specific approved certificate fingerprints") }
        if (!temporary.renameTo(file)) { temporary.delete(); throw IOException("인증서 승인 저장 실패") }
    }
    companion object {
        @Volatile private var current: ServerCertificateStore? = null
        fun initialize(context: Context) = initialize(File(context.applicationContext.filesDir, "server-certificates.properties"))
        fun initialize(file: File) { if (current == null) synchronized(this) { if (current == null) current = ServerCertificateStore(file) } }
        fun get(): ServerCertificateStore = current ?: throw IllegalStateException("ServerCertificateStore.initialize(context)가 필요합니다.")
        fun fingerprint(certificate: X509Certificate): String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") { "%02X".format(it.toInt() and 255) }
        internal fun isSelfSigned(certificate: X509Certificate): Boolean = certificate.subjectX500Principal == certificate.issuerX500Principal && runCatching { certificate.verify(certificate.publicKey) }.isSuccess

        internal fun systemTrustManager(): X509TrustManager =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509TrustManager>().single()

        // 2026-11-01: Android's RootTrustManager rejects the two-argument check whenever
        // network_security_config has a domain-config ("Domain specific configurations require
        // that hostname aware checkServerTrusted ... is used"). A plain X509TrustManager wrapper
        // made Conscrypt call only that variant, so every CA-signed chain (Let's Encrypt) failed
        // the handshake. Extending X509ExtendedTrustManager forwards the socket/engine, so the
        // system store checks with the peer host name (the SNI name from the URL).
        internal fun trustManager(server: ServerEntity, host: String, system: X509TrustManager = systemTrustManager(),
                                  store: () -> ServerCertificateStore? = { current }): X509ExtendedTrustManager {
            val extended = system as? X509ExtendedTrustManager
            fun verify(chain: Array<out X509Certificate>, systemCheck: () -> Unit) {
                try { systemCheck(); return } catch (original: CertificateException) {
                    val leaf = chain.firstOrNull() ?: throw original
                    leaf.checkValidity()
                    // 2026-11-01: a system-rejected certificate is accepted only when this source opted in
                    // and the leaf matches the fingerprint pinned for this source; otherwise the UI gets
                    // the fingerprint to confirm (or a "changed" warning when the pin no longer matches).
                    val pinned = if (server.trustPinnedCertificate) store()?.pinnedFingerprint(server, host) else null
                    val actual = fingerprint(leaf)
                    if (pinned == actual) return
                    throw CertificateException(if (pinned != null) "서버 인증서가 바뀌었습니다" else "서버 인증서 확인 필요",
                        UntrustedCertificateException(server.id, host, actual, leaf, OkHostnameVerifier.verify(host, leaf), pinned).apply { initCause(original) })
                }
            }
            return object : X509ExtendedTrustManager() {
                override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) =
                    if (extended != null) extended.checkClientTrusted(chain, authType, socket) else system.checkClientTrusted(chain, authType)
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) =
                    if (extended != null) extended.checkClientTrusted(chain, authType, engine) else system.checkClientTrusted(chain, authType)
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
                    verify(chain) { system.checkServerTrusted(chain, authType) }
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) =
                    verify(chain) { if (extended != null) extended.checkServerTrusted(chain, authType, socket) else system.checkServerTrusted(chain, authType) }
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) =
                    verify(chain) { if (extended != null) extended.checkServerTrusted(chain, authType, engine) else system.checkServerTrusted(chain, authType) }
            }
        }

        /**
         * 2026-11-01: OkHttp's default verifier unless this source allows a name mismatch; even then a
         * mismatch passes only for the certificate pinned for this source, never for any CA-valid one.
         */
        internal fun hostnameVerifier(server: ServerEntity, host: String, store: () -> ServerCertificateStore? = { current }): HostnameVerifier =
            if (!server.trustPinnedCertificate || !server.allowHostnameMismatch) OkHostnameVerifier
            else HostnameVerifier { name, session ->
                OkHostnameVerifier.verify(name, session) || run {
                    val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                    val pinned = store()?.pinnedFingerprint(server, host)
                    leaf != null && pinned != null && pinned == fingerprint(leaf)
                }
            }
    }
}
