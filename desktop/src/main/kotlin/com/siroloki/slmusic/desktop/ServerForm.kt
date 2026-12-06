package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.network.NetworkConnection

/**
 * 2026-11-15: 서버 입력값 → ServerEntity. Android SLmusic ServerEditDialog.read()와 같은 규칙
 * (기본 포트·WebDAV http 80/https 443, 주소 칸에는 도메인/IP만, SMB 공유 이름 필수)을 화면과 분리했다.
 * 소스 이름·인증서 옵션은 편집 창에서 설정한다.
 */
object ServerForm {
    data class Input(
        val type: ServerType,
        val host: String,
        val internalHost: String = "",
        val port: String = "",
        val shareName: String = "",
        val rootPath: String = "",
        val username: String = "",
        val secure: Boolean = false,
        val encoding: String = ServerEntity.ENCODING_AUTO,
    )

    sealed class Result {
        data class Ok(val server: ServerEntity) : Result()
        data class Error(val message: String) : Result()
    }

    fun defaultPort(type: ServerType): String = when (type) {
        ServerType.SMB -> "445"; ServerType.FTP -> "21"; ServerType.WEBDAV -> "443"; ServerType.LOCAL -> ""
    }

    fun build(input: Input, id: Long): Result = try { Result.Ok(read(input, id)) } catch (e: IllegalArgumentException) {
        Result.Error(e.message ?: "입력을 확인해 주세요.")
    }

    private fun read(input: Input, id: Long): ServerEntity {
        val selected = input.type
        require(selected != ServerType.LOCAL) { "내 PC 폴더는 [폴더 선택]으로 엽니다." }
        val host = input.host.trim()
        val internal = input.internalHost.trim()
        val webDavHttp = listOf(host, internal).any { NetworkConnection.SCHEME_PREFIX.find(it)?.groupValues?.get(1).equals("http", true) }
        val portText = input.port.trim()
        require(portText.isEmpty() || portText.toIntOrNull() != null) { "포트는 1~65535입니다." }
        val port = portText.toIntOrNull() ?: when (selected) {
            ServerType.SMB -> 445; ServerType.FTP -> 21; ServerType.WEBDAV -> if (webDavHttp) 80 else 443; else -> 0
        }
        require(host.isNotEmpty() || internal.isNotEmpty()) { "서버 주소를 입력해 주세요." }
        require(port in 1..65535) { "포트는 1~65535입니다." }
        require(listOf(host, internal).map { if (selected == ServerType.WEBDAV) NetworkConnection.bareHost(it) else it }
            .none { "://" in it || '/' in it || '@' in it }) { "주소 칸에는 도메인/IP만 입력해 주세요. 폴더는 시작 폴더에 입력합니다." }
        if (selected == ServerType.SMB) require(input.shareName.isNotBlank()) { "SMB 공유 이름을 입력해 주세요." }
        return ServerEntity(id = id, name = host.ifEmpty { internal }, type = selected, host = host, internalHost = internal, port = port,
            shareName = input.shareName.trim(), rootPath = input.rootPath.trim(), username = input.username,
            secure = selected == ServerType.FTP && input.secure, encoding = input.encoding)
    }

    /** 내 PC 폴더 소스. 경로는 선택한 폴더의 절대 경로. */
    fun local(id: Long, folder: java.io.File): ServerEntity =
        ServerEntity(id = id, name = folder.name.ifEmpty { folder.absolutePath }, type = ServerType.LOCAL, host = "", port = 0,
            rootPath = folder.absolutePath)
}
