package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.data.model.ServerEntity
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ProtocolCommandEvent
import org.apache.commons.net.ProtocolCommandListener
import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.security.ServerCertificateStore
import org.apache.commons.net.io.CRLFLineReader
import com.siroloki.slmusic.data.text.TextDecoding
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.InputStream
import java.io.IOException
import java.net.InetAddress

object FtpClientHelper {

    // 2026-11-01: Commons Net fixes the control reader/writer charset at connect time; DSM in "auto"
    // mode sends CP949 names until OPTS UTF8 ON, so the charset must be switchable after FEAT.
    internal class EncodingFtpClient : FTPClient() {
        fun switchControlEncoding(charset: String) {
            if (charset.equals(controlEncoding, ignoreCase = true)) return
            controlEncoding = charset
            _controlInput_ = CRLFLineReader(InputStreamReader(_input_, charset))
            _controlOutput_ = BufferedWriter(OutputStreamWriter(_output_, charset))
        }
    }

    internal class EncodingFtpsClient : FTPSClient(false) {
        override fun _openDataConnection_(command: String?, arg: String?): java.net.Socket? {
            val socket = super._openDataConnection_(command, arg) ?: return null
            try {
                // Commons Net verifies only the control hostname. Bind each data TLS channel to
                // that verified control certificate so another CA-valid endpoint cannot substitute.
                val control = (_socket_ as javax.net.ssl.SSLSocket).session.peerCertificates.first().encoded
                val data = (socket as javax.net.ssl.SSLSocket).session.peerCertificates.first().encoded
                if (!java.security.MessageDigest.isEqual(control, data)) throw javax.net.ssl.SSLPeerUnverifiedException("FTPS 데이터 인증서가 제어 채널과 다릅니다.")
                return socket
            } catch (e: Exception) { runCatching { socket.close() }; throw e }
        }
        fun switchControlEncoding(charset: String) {
            if (charset.equals(controlEncoding, ignoreCase = true)) return
            controlEncoding = charset
            _controlInput_ = CRLFLineReader(InputStreamReader(_input_, charset))
            _controlOutput_ = BufferedWriter(OutputStreamWriter(_output_, charset))
        }
    }

    private fun switchEncoding(client: FTPClient, charset: String) = when (client) {
        is EncodingFtpClient -> client.switchControlEncoding(charset)
        is EncodingFtpsClient -> client.switchControlEncoding(charset)
        else -> error("Unsupported FTP client")
    }

    // 2026-11-01: cache sizes per endpoint to avoid repeating metadata requests during seeks.
    private const val CACHE_TTL_MS = 10 * 60_000L
    private data class Cached<T>(val value: T, val at: Long)
    private val sizeCache = java.util.concurrent.ConcurrentHashMap<String, Cached<Long>>()
    private fun <T> java.util.concurrent.ConcurrentHashMap<String, Cached<T>>.fresh(key: String): T? =
        get(key)?.takeIf { System.currentTimeMillis() - it.at < CACHE_TTL_MS }?.value

    /** AUTO accepts advertised or explicitly enabled UTF8, otherwise preserves legacy CP949 names. */
    internal fun negotiateEncoding(client: FTPClient, setting: String): String {
        val korean = TextDecoding.koreanCharset.name()
        val charset = when (setting) {
            ServerEntity.ENCODING_UTF8 -> {
                client.sendCommand("OPTS", "UTF8 ON")
                "UTF-8"
            }
            ServerEntity.ENCODING_EUC_KR -> korean
            else -> {
                val advertised = client.features() && (client.hasFeature("UTF8") || client.hasFeature("UTF-8"))
                // 2026-11-01: some DSM configurations accept OPTS without advertising UTF8 in FEAT.
                val enabled = FTPReply.isPositiveCompletion(client.sendCommand("OPTS", "UTF8 ON"))
                if (advertised || enabled) "UTF-8" else korean
            }
        }
        switchEncoding(client, charset)
        AppLog.i("FTP", "파일명 인코딩 설정=$setting 적용=$charset")
        return charset
    }

    internal fun loginUser(server: ServerEntity) = server.username.ifEmpty { "anonymous" }

    internal fun login(client: FTPClient, server: ServerEntity, password: String): Boolean {
        val pass = if (server.username.isEmpty() && password.isEmpty()) "anonymous" else password
        return client.login(loginUser(server), pass)
    }

    internal fun configurePassive(client: FTPClient) {
        client.enterLocalPassiveMode()
        // 2026-11-01: Prefer EPSV through NAT; PASV must use the selected control peer.
        client.isUseEPSVwithIPv4 = true
        client.isIpAddressFromPasvResponse = false
    }

    internal fun newClient(connectTimeoutMs: Int, server: ServerEntity? = null, host: String = server?.host.orEmpty()): FTPClient =
        (if (server?.secure == true) EncodingFtpsClient().apply {
            // 2026-11-01: Commons Net otherwise accepts all certificates by default.
            setTrustManager(ServerCertificateStore.trustManager(server, host))
            setEndpointCheckingEnabled(true)
            setEnabledProtocols(javax.net.ssl.SSLContext.getDefault().supportedSSLParameters.protocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray())
        } else EncodingFtpClient()).apply {
        connectTimeout = connectTimeoutMs
        defaultTimeout = 15000
        // 2026-11-01: Login in UTF-8 (ASCII-compatible); the listing charset is negotiated afterwards.
        controlEncoding = "UTF-8"
        autodetectUTF8 = false
        // 2026-11-01: java.time is backported by coreLibraryDesugaring for API 24–25.
        setDataTimeout(java.time.Duration.ofMillis(15000))
    }

    private fun createConnectedClient(server: ServerEntity, password: String, address: InetAddress?, connectTimeoutMs: Int, tlsHost: String? = null): FTPClient {
        AppLog.registerSecret(password)
        val client = newClient(connectTimeoutMs, server, tlsHost ?: server.host)
        val port = ftpPort(server)
        var stage = "호스트 연결"
        try {
            if (tlsHost != null) client.connect(tlsHost, port) else client.connect(address, port)
            client.soTimeout = 15000
            check(FTPReply.isPositiveCompletion(client.replyCode)) { client.replyString }
            stage = "인증"
            check(login(client, server, password)) { client.replyString }
            client.addProtocolCommandListener(object : ProtocolCommandListener {
                override fun protocolCommandSent(event: ProtocolCommandEvent) {
                    // Credentials are excluded even if this listener is reused for another login.
                    if (event.command !in setOf("USER", "PASS", "ACCT")) AppLog.i("FTP", "명령 > ${event.message.trimEnd()}")
                }
                override fun protocolReplyReceived(event: ProtocolCommandEvent) { AppLog.i("FTP", "응답 < 코드=${event.replyCode} ${event.message.trimEnd()}") }
            })
            if (client is FTPSClient) {
                stage = "TLS 데이터 채널 보호"
                client.execPBSZ(0)
                client.execPROT("P")
            }
            stage = "파일 이름 인코딩 설정"
            negotiateEncoding(client, server.encoding)
            // Empty system key preserves SYST detection (default config would force UNIX on IIS).
            client.configure(FTPClientConfig("").apply { setUnparseableEntries(true) })
            configurePassive(client)
            stage = "바이너리 모드 설정"
            check(client.setFileType(FTP.BINARY_FILE_TYPE)) { client.replyString }
        } catch (e: Exception) {
            runCatching { client.disconnect() }
            throw IOException("FTP $stage 실패", e)
        }

        return client
    }

    fun listFiles(server: ServerEntity, password: String, subPath: String): List<MediaItem> {
        if (server.secure) return TlsHostFallback.tryHosts(server, "FTPS") { host, timeout ->
            listFilesAtAddress(server, password, subPath, null, timeout, host)
        }
        return NetworkConnection.tryServer(server, ftpPort(server), "FTP") { address, timeout ->
            listFilesAtAddress(server, password, subPath, address, timeout)
        }
    }

    internal fun ftpPort(server: ServerEntity) = if (server.port > 0) server.port else 21

    private fun listFilesAtAddress(server: ServerEntity, password: String, subPath: String, address: InetAddress?, connectTimeoutMs: Int, tlsHost: String? = null): List<MediaItem> {
        val client = createConnectedClient(server, password, address, connectTimeoutMs, tlsHost)
        try {
            val target = literalPath(subPath)
            return listLiteralDirectory(client, target).map { f ->
                MediaItem(f.name, target.trimEnd('/') + "/" + f.name, f.isDirectory, f.size,
                    !f.isDirectory && MediaItem.isAudioFile(f.name), f.timestamp?.timeInMillis ?: 0)
            }.also { ListingDiagnostics.items("FTP", target, it) }
                .sortedWith(compareBy<MediaItem> { !it.isDirectory }.thenBy { it.name.lowercase(java.util.Locale.ROOT) })
        } finally {
            // 2026-11-01: Disconnect even when logout fails.
            runCatching { if (client.isConnected) client.logout() }
            runCatching { if (client.isConnected) client.disconnect() }
        }
    }

    private fun literalPath(path: String): String {
        require(path.none { it == '\r' || it == '\n' || it == '\u0000' }) { "FTP 경로에 제어 문자를 사용할 수 없습니다." }
        return path.ifEmpty { "/" }
    }

    private fun absoluteFilePath(client: FTPClient, path: String): String {
        if (path.startsWith('/')) return path
        // Relative configured roots are relative to the login directory, not the later metadata CWD.
        val loginDirectory = client.printWorkingDirectory() ?: throw IOException("FTP PWD 실패 코드=${client.replyCode}")
        return loginDirectory.trimEnd('/') + "/" + path
    }

    // 2026-11-01: LIST's argument is a server-side pattern, not a literal filename (notably DSM []).
    private fun listLiteralDirectory(client: FTPClient, target: String): List<FTPFile> {
        if (!client.changeWorkingDirectory(target)) throw IOException("FTP CWD 실패 코드=${client.replyCode} ($target)")
        val machine = client.hasFeature("MLST") || client.hasFeature("MLSD")
        var command = if (machine) "MLSD" else "LIST"
        var engine = if (machine) client.initiateMListParsing() else client.initiateListParsing()
        if (machine && client.replyCode in setOf(500, 502, 504)) {
            AppLog.i("FTP", "MLSD 미지원 코드=${client.replyCode}, 인자 없는 LIST로 전환")
            command = "LIST"; engine = client.initiateListParsing()
        }
        if (!FTPReply.isPositiveCompletion(client.replyCode)) throw IOException("FTP $command 실패 코드=${client.replyCode} ($target)")
        val parsed = engine.getFiles { true }
        val files = parsed.filter { f ->
            val reason = when {
                !f.isValid || f.name.isNullOrEmpty() -> "파싱 실패: ${f.rawListing}"
                f.name == "." || f.name == ".." -> "현재/상위 폴더"
                f.name.any { it == '/' || it == '\u0000' || it == '\r' || it == '\n' } -> "유효하지 않은 이름"
                else -> null
            }
            if (reason != null) AppLog.i("FTP", "$command 필터 제외 이름=${f.name} 사유=$reason")
            reason == null
        }
        AppLog.i("FTP", "$command 경로=$target 응답코드=${client.replyCode} 원본=${parsed.size} 유효=${files.size} 제외=${parsed.size - files.size}")
        if (parsed.isNotEmpty() && parsed.all { !it.isValid }) throw IOException("FTP $command 목록을 분석할 수 없습니다. 연결 로그를 확인해 주세요.")
        return files
    }

    private fun fileLength(client: FTPClient, path: String): Long {
        // 2026-11-01: bare listing also proves the passive data channel inside address fallback;
        // SIZE alone would select a LAN host whose control port works but data ports are blocked.
        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
        val name = path.substringAfterLast('/')
        return listLiteralDirectory(client, parent).firstOrNull { it.name == name && !it.isDirectory }?.size
            ?: throw IOException("FTP 파일 정보 없음 ($path)")
    }

    // 2026-11-01: TLS and plain FTP share the size cache, isolated by endpoint, user and transport.
    internal fun cachedFileLength(client: FTPClient, server: ServerEntity, endpoint: String, target: String): Long {
        val key = "${server.secure}|${server.id}|$endpoint|${ftpPort(server)}|${loginUser(server)}|$target"
        sizeCache.fresh(key)?.let { return it }
        val size = fileLength(client, target)
        if (size >= 0) {
            val now = System.currentTimeMillis()
            sizeCache.entries.removeIf { now - it.value.at >= CACHE_TTL_MS }
            if (sizeCache.size >= 256) sizeCache.entries.minByOrNull { it.value.at }?.let { sizeCache.remove(it.key) }
            sizeCache[key] = Cached(size, now)
        }
        return size
    }

    fun openFileStream(
        server: ServerEntity,
        password: String,
        filePath: String,
        startOffset: Long = 0L,
        sidecar: Boolean = false
    ): FtpStreamResource {
        val literal = literalPath(filePath)
        if (server.secure) return TlsHostFallback.tryHosts(server, "FTPS", recordFailure = !sidecar) { host, timeout ->
            val client = createConnectedClient(server, password, null, timeout, host)
            try {
                val target = absoluteFilePath(client, literal)
                FtpStreamResource(client, target, cachedFileLength(client, server, host, target), startOffset)
            } catch (e: Exception) {
                runCatching { client.disconnect() }
                throw IOException("FTPS 파일 정보 조회 실패", e)
            }
        }
        return NetworkConnection.tryServer(server, ftpPort(server), "FTP", recordFailure = !sidecar) { address, timeout ->
            val client = createConnectedClient(server, password, address, timeout)
            try {
                val target = absoluteFilePath(client, literal)
                val totalLength = cachedFileLength(client, server, requireNotNull(address.hostAddress), target)
                FtpStreamResource(client, target, totalLength, startOffset)
            } catch (e: Exception) {
                runCatching { client.disconnect() }
                throw IOException("FTP 수동 데이터 연결/파일 정보 조회 실패 ($filePath)", e)
            }
        }
    }

    class FtpStreamResource(
        val client: FTPClient,
        private val filePath: String,
        override val totalLength: Long,
        val startOffset: Long
    ) : HttpStreamResource {
        private var openedStream: InputStream? = null
        val inputStream: InputStream get() = openedStream ?: openStream(startOffset)
        override fun openStream(offset: Long): InputStream {
            check(openedStream == null)
            require(offset >= 0)
            if (offset > 0) client.setRestartOffset(offset)
            val stream = try {
                client.retrieveFileStream(filePath) ?: throw IOException(client.replyString)
            } catch (e: Exception) {
                throw IOException("FTP 수동 데이터 연결/파일 읽기 실패 (${NetworkConnection.endpoint(client.remoteAddress, client.remotePort)})\n${NetworkConnection.details(e)}", e)
            }
            openedStream = stream
            return stream
        }
        override fun close() {
            try { openedStream?.close() } catch (_: Exception) {}
            // 2026-11-01: Every range owns its connection; close without waiting for transfer completion.
            runCatching { if (client.isConnected) client.disconnect() }
        }
    }
}
