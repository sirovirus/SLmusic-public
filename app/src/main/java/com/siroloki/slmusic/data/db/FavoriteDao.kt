package com.siroloki.slmusic.data.db

import androidx.room.*
import com.siroloki.slmusic.data.model.FolderFavorite
import kotlinx.coroutines.flow.Flow

internal object FavoriteSql {
    const val SOURCE_EXISTS = "SELECT EXISTS(SELECT 1 FROM servers WHERE id = :serverId)"
    const val RENAME = "UPDATE folder_favorites SET name = :name WHERE id = :id"
    const val DELETE = "DELETE FROM folder_favorites WHERE id = :id"
    const val DELETE_SOURCE = "DELETE FROM folder_favorites WHERE serverId = :serverId"
    const val ORPHANS = "DELETE FROM folder_favorites WHERE serverId != -1 AND serverId NOT IN (SELECT id FROM servers)"
}

@Dao interface FavoriteDao {
    @Query("SELECT * FROM folder_favorites ORDER BY name COLLATE NOCASE, id")
    fun observe(): Flow<List<FolderFavorite>>

    @Query(FavoriteSql.SOURCE_EXISTS)
    suspend fun sourceExists(serverId: Long): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(favorite: FolderFavorite): Long

    // 2026-11-02: serialize source existence and insertion with source deletion; -1 is the built-in local source.
    @Transaction suspend fun add(favorite: FolderFavorite): Long {
        require(favorite.name.isNotBlank()) { "이름을 입력해 주세요." }
        if (favorite.serverId != -1L && !sourceExists(favorite.serverId)) return 0
        return insert(favorite.copy(name = favorite.name.trim()))
    }

    @Query(FavoriteSql.RENAME)
    suspend fun updateName(id: Long, name: String)

    suspend fun rename(id: Long, name: String) {
        require(name.isNotBlank()) { "이름을 입력해 주세요." }
        updateName(id, name.trim())
    }

    @Query(FavoriteSql.DELETE)
    suspend fun delete(id: Long)

    @Query(FavoriteSql.ORPHANS)
    suspend fun removeOrphans()
}
