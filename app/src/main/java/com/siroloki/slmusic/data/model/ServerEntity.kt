package com.siroloki.slmusic.data.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "servers")
data class ServerEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val name: String,
    val type: ServerType,
    val host: String,
    val port: Int,
    val shareName: String = "", // Used for SMB (e.g. "video", "share")
    val username: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    // 2026-11-01: FTP file-name encoding (AUTO/UTF-8/EUC-KR). SMB2 names are always UTF-16.
    @ColumnInfo(defaultValue = "AUTO")
    val encoding: String = ENCODING_AUTO,
    // 2026-11-01: Optional LAN address tried first (short timeout); `host` is the external/default address.
    @ColumnInfo(defaultValue = "")
    val internalHost: String = "",
    val rootPath: String = "",
    val secure: Boolean = false,
    // 2026-11-01: per-source opt-in for a user-approved (pinned) certificate such as a NAS
    // self-signed/default certificate. Never global; the pin lives in ServerCertificateStore.
    @ColumnInfo(defaultValue = "0")
    val trustPinnedCertificate: Boolean = false,
    // 2026-11-01: per-source opt-in to accept a host-name mismatch, only for the pinned certificate.
    @ColumnInfo(defaultValue = "0")
    val allowHostnameMismatch: Boolean = false
) {
    companion object {
        const val ENCODING_AUTO = "AUTO"
        const val ENCODING_UTF8 = "UTF-8"
        const val ENCODING_EUC_KR = "EUC-KR"
    }
}
