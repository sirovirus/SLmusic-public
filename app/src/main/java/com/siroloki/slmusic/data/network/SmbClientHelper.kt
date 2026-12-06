package com.siroloki.slmusic.data.network

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.log.AppLog
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet

object SmbClientHelper {
    internal data class Location(val shareName: String, private val basePath: String) {
        fun remotePath(path: String): String = listOf(basePath, normalizePath(path)).filter { it.isNotEmpty() }.joinToString("\\")
    }

    private fun normalizePath(path: String) = path.replace('\\', '/').split('/').filter { it.isNotEmpty() }.joinToString("\\")

    // 2026-11-01: SMB tree-connect takes only the share; folders belong to subsequent file requests.
    internal fun parseLocation(value: String, host: String): Location {
        val raw = value.trim().replace('\\', '/')
        val parts = raw.split('/').filter { it.isNotEmpty() }.toMutableList()
        if (raw.startsWith("//")) {
            require(parts.isNotEmpty() && parts.removeAt(0).equals(host.trim(), ignoreCase = true)) {
                "SMB 공유 경로의 호스트가 서버 호스트와 다릅니다."
            }
        }
        require(parts.isNotEmpty()) { "SMB 공유 이름이 비어 있습니다. 공유 이름을 입력해 주세요." }
        require(parts.none { it == "." || it == ".." }) { "SMB 공유 경로에 . 또는 ..를 사용할 수 없습니다." }
        return Location(parts.first(), parts.drop(1).joinToString("\\"))
    }

    // 2026-11-01: Empty credentials are anonymous; guest is an explicit second attempt only in this case.
    // A password saved without a user name (older app versions allowed it) is ignored instead of failing.
    internal fun authenticationContexts(username: String, password: String): List<AuthenticationContext> {
        val user = username.trim()
        if (user.isEmpty()) return listOf(AuthenticationContext.anonymous(), AuthenticationContext.guest())
        if (user.equals("guest", ignoreCase = true) && password.isEmpty()) return listOf(AuthenticationContext.guest())
        val domain = if ('\\' in user) user.substringBefore('\\').ifEmpty { null } else null
        val account = user.substringAfter('\\', user)
        require(account.isNotEmpty()) { "SMB 사용자 이름이 비어 있습니다." }
        return listOf(AuthenticationContext(account, password.toCharArray(), domain))
    }

    internal const val LOGIN_HINT = "익명/게스트 접속이 거부되었습니다. 서버 편집에서 사용자 이름과 비밀번호를 입력해 주세요."

    private class ShareResource(
        val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare
    ) : AutoCloseable {
        override fun close() {
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client.close() }
        }
    }

    internal fun reason(error: Throwable): String? {
        val apiError = generateSequence(error) { it.cause }.filterIsInstance<SMBApiException>().firstOrNull()
        return when (apiError?.status?.name) {
            "STATUS_BAD_NETWORK_NAME" -> "공유 없음 (share 이름 확인)"
            "STATUS_ACCESS_DENIED" -> if (apiError.failedCommand == SMB2MessageCommandCode.SMB2_SESSION_SETUP)
                "로그인 거부 (계정 또는 서버 보안 정책·암호화 요구 확인)"
                else "접근 권한 없음"
            "STATUS_LOGON_FAILURE", "STATUS_WRONG_PASSWORD", "STATUS_NO_SUCH_USER" -> "인증 실패 (계정/비밀번호/domain 확인)"
            "STATUS_ACCOUNT_DISABLED", "STATUS_ACCOUNT_LOCKED_OUT" -> "계정 비활성화/잠김"
            "STATUS_OBJECT_NAME_NOT_FOUND", "STATUS_OBJECT_PATH_NOT_FOUND", "STATUS_NO_SUCH_FILE" -> "파일/폴더 없음"
            null -> null
            else -> apiError.status.name
        }
    }

    private fun stageError(stage: String, error: Exception): IOException {
        return IOException("SMB $stage: ${reason(error) ?: error.message ?: "실패"}", error)
    }

    // 2026-11-01: Only the TCP connect is bounded. The former 15 s soTimeout/transact timeout dropped
    // idle connections during a long pause and failed reads while a NAS disk spun up; keep SMBJ read defaults.
    // SMBJ 0.13.0 must advertise encryption for Samba servers that require it during SESSION_SETUP.
    internal fun config(connectTimeoutMs: Int): SmbConfig =
        SmbConfig.builder()
            .withEncryptData(true)
            .withSocketFactory(TimedSocketFactory(connectTimeoutMs))
            .build()

    private fun connectShare(server: ServerEntity, password: String, address: java.net.InetAddress, location: Location, connectTimeoutMs: Int): ShareResource {
        val authContexts = authenticationContexts(server.username, password)
        val config = config(connectTimeoutMs)
        // 2026-11-01: Each listing/stream owns its client, so closing one cannot invalidate another lease.
        val client = SMBClient(config)
        var connection: Connection? = null
        var session: Session? = null
        var connectedShare: com.hierynomus.smbj.share.Share? = null
        var stage = "호스트 연결/SMB 협상"
        try {
            val port = if (server.port > 0) server.port else 445
            connection = client.connect(address.hostAddress, port)
            val dialect = connection.negotiatedProtocol.dialect
            val cipher = connection.connectionContext.cipherId?.name ?: "사용 안 함"
            AppLog.i("SMB", "SMB 협상 성공 ${NetworkConnection.endpoint(address, port)} · $dialect · 암호화: $cipher")
            stage = "인증"
            val authFailures = mutableListOf<Exception>()
            for (auth in authContexts) {
                try {
                    session = connection.authenticate(auth)
                    break
                } catch (e: Exception) {
                    val account = when {
                        auth.isAnonymous -> "익명"
                        auth.isGuest -> "게스트"
                        else -> "사용자"
                    }
                    authFailures.add(IOException("$account 인증 실패 — ${reason(e) ?: NetworkConnection.reason(e)}", e))
                }
            }
            if (session == null) {
                val hint = if (server.username.isBlank()) "$LOGIN_HINT\n" else ""
                throw IOException(hint + authFailures.joinToString("\n") { it.message.orEmpty() }).apply {
                    authFailures.forEach { addSuppressed(it) }
                }
            }
            stage = "공유 '${location.shareName}' 연결"
            connectedShare = session.connectShare(location.shareName)
            val share = connectedShare as? DiskShare ?: throw IOException("디스크 공유가 아닙니다.")
            return ShareResource(client, connection, session, share)
        } catch (e: Exception) {
            runCatching { connectedShare?.close() }
            runCatching { session?.close() }
            runCatching { connection?.close() }
            runCatching { client.close() }
            throw stageError(stage, e)
        }
    }

    fun listFiles(server: ServerEntity, password: String, subPath: String): List<MediaItem> {
        val location = parseLocation(server.shareName, server.host)
        authenticationContexts(server.username, password)
        return NetworkConnection.tryServer(server, if (server.port > 0) server.port else 445, "SMB") { address, timeout ->
            connectShare(server, password, address, location, timeout).use { remote ->
                val path = normalizePath(subPath)
                try {
                    // 2026-11-01: SMBJ opens the Unicode directory literally; only the separate search pattern is '*'.
                    AppLog.i("SMB", "명령 > QUERY_DIRECTORY 경로=${location.remotePath(path)} pattern=*")
                    val entries = remote.share.list(location.remotePath(path))
                    AppLog.i("SMB", "QUERY_DIRECTORY 응답코드=STATUS_SUCCESS 항목=${entries.size}")
                    entries.filter {
                        val keep = it.fileName != "." && it.fileName != ".."
                        if (!keep) AppLog.i("SMB", "필터 제외 이름=${it.fileName} 사유=현재/상위 폴더")
                        keep
                    }.map { entry ->
                        val isDir = (entry.fileAttributes and 0x10L) != 0L
                        MediaItem(name = entry.fileName, path = if (path.isEmpty()) entry.fileName else "$path\\${entry.fileName}",
                            isDirectory = isDir, size = entry.endOfFile, isAudio = !isDir && MediaItem.isAudioFile(entry.fileName),
                            modified = runCatching { entry.lastWriteTime.toEpochMillis() }.getOrDefault(0L))
                    }.also { ListingDiagnostics.items("SMB", subPath, it) }.sortedWith(compareBy<MediaItem> { !it.isDirectory }.thenBy { it.name.lowercase(java.util.Locale.ROOT) })
                } catch (e: Exception) {
                    AppLog.w("SMB", "QUERY_DIRECTORY 실패 응답=${reason(e) ?: e.javaClass.simpleName}")
                    throw stageError("폴더 목록 조회 (${location.remotePath(path)})", e)
                }
            }
        }
    }

    fun openFileStream(server: ServerEntity, password: String, filePath: String, startOffset: Long = 0L, sidecar: Boolean = false): SmbStreamResource {
        val location = parseLocation(server.shareName, server.host)
        authenticationContexts(server.username, password)
        return NetworkConnection.tryServer(server, if (server.port > 0) server.port else 445, "SMB", recordFailure = !sidecar) { address, timeout ->
            val remote = connectShare(server, password, address, location, timeout)
            var file: File? = null
            try {
                file = remote.share.openFile(location.remotePath(filePath), EnumSet.of(AccessMask.GENERIC_READ), null,
                    SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
                SmbStreamResource(remote.connection, remote.session, remote.share, file,
                    file.fileInformation.standardInformation.endOfFile, startOffset, remote.client)
            } catch (e: Exception) {
                runCatching { file?.close() }
                remote.close()
                throw stageError("파일 열기 (${location.remotePath(filePath)})", e)
            }
        }
    }

    class SmbStreamResource(
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
        val file: File,
        override val totalLength: Long,
        val startOffset: Long,
        private val client: SMBClient? = null
    ) : HttpStreamResource {
        private var openedStream: InputStream? = null
        val inputStream: InputStream get() = openedStream ?: openStream(startOffset)
        override fun openStream(offset: Long): InputStream {
            check(openedStream == null)
            require(offset >= 0)
            val stream = file.getInputStream()
            openedStream = stream
            // 2026-11-01: SMBJ 0.13.0 skip before the first read directly sets its remote offset.
            check(stream.skip(offset) == offset)
            return stream
        }
        override fun close() {
            runCatching { openedStream?.close() }
            runCatching { file.close() }
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client?.close() }
        }
    }
}
