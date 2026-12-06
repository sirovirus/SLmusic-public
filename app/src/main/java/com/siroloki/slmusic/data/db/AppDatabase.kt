package com.siroloki.slmusic.data.db

import android.content.Context
import androidx.room.*
import com.siroloki.slmusic.data.model.*

@Database(entities = [ServerEntity::class, AudioTrack::class, PlayHistory::class, FolderFavorite::class], version = 3, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun servers(): ServerDao
    abstract fun playlists(): PlaylistDao
    abstract fun favorites(): FavoriteDao
    companion object {
        @Volatile private var instance: AppDatabase? = null
        // 2026-11-01: keep saved sources when adding the per-source certificate options.
        internal val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE servers ADD COLUMN trustPinnedCertificate INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE servers ADD COLUMN allowHostnameMismatch INTEGER NOT NULL DEFAULT 0")
            }
        }
        // 2026-11-02: additive migration preserves test4 sources, playlists, credentials and certificate options.
        internal const val CREATE_FAVORITES = "CREATE TABLE IF NOT EXISTS folder_favorites (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, serverId INTEGER NOT NULL, path TEXT NOT NULL, name TEXT NOT NULL)"
        internal const val INDEX_FAVORITES = "CREATE UNIQUE INDEX IF NOT EXISTS index_folder_favorites_serverId_path ON folder_favorites (serverId, path)"
        internal val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(CREATE_FAVORITES)
                db.execSQL(INDEX_FAVORITES)
            }
        }
        fun get(context: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "slmusic.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { instance = it }
        }
    }
}
