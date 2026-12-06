package com.siroloki.slmusic.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// 2026-11-02: keep the resolver's exact path (including SAF tree grants), never an encoded network URL.
@Entity(tableName = "folder_favorites", indices = [Index(value = ["serverId", "path"], unique = true)])
data class FolderFavorite(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val serverId: Long,
    val path: String,
    val name: String
)
