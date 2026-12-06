package com.siroloki.slmusic.data.db

import androidx.room.*
import com.siroloki.slmusic.data.model.ServerEntity
import kotlinx.coroutines.flow.Flow

@Dao interface ServerDao {
    @Query("SELECT * FROM servers ORDER BY name COLLATE NOCASE") fun observe(): Flow<List<ServerEntity>>
    @Query("SELECT * FROM servers WHERE id = :id") suspend fun get(id: Long): ServerEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun save(server: ServerEntity): Long
    @Delete suspend fun deleteRow(server: ServerEntity)
    @Query(FavoriteSql.DELETE_SOURCE) suspend fun deleteFavorites(serverId: Long)
    // 2026-11-02: explicit deletion avoids REPLACE-on-edit cascading away a source's favorites.
    @Transaction suspend fun delete(server: ServerEntity) {
        deleteFavorites(server.id)
        deleteRow(server)
    }
}
