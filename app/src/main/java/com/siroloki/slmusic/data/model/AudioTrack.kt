package com.siroloki.slmusic.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "queue")
data class AudioTrack(@PrimaryKey val key: String, val serverId: Long, val path: String, val title: String, val artist: String = "", val durationMs: Long = 0, val position: Int = 0)

@Entity(tableName = "history")
data class PlayHistory(@PrimaryKey val key: String, val serverId: Long, val path: String, val title: String, val positionMs: Long, val playedAt: Long = System.currentTimeMillis())
