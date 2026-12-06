package com.siroloki.slmusic.data.db

import androidx.room.*
import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.PlayHistory

@Dao interface PlaylistDao {
    @Query("SELECT * FROM queue ORDER BY position") suspend fun queue(): List<AudioTrack>
    @Query("DELETE FROM queue") suspend fun clearQueue()
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertQueue(tracks: List<AudioTrack>)
    @Transaction suspend fun replaceQueue(tracks: List<AudioTrack>) { clearQueue(); insertQueue(tracks.mapIndexed { i, t -> t.copy(position = i) }) }
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun history(value: PlayHistory)
    @Query("SELECT * FROM history ORDER BY playedAt DESC LIMIT 100") suspend fun history(): List<PlayHistory>
}
