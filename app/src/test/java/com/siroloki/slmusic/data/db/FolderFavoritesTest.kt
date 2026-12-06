package com.siroloki.slmusic.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import com.siroloki.slmusic.data.model.FolderFavorite
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.network.WebDavClientHelper
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit

class FolderFavoritesTest {
    private fun Connection.exec(sql: String, vararg values: Any): Int = prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }
    private fun Connection.scalar(sql: String): String = createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> check(rows.next()); rows.getString(1) }
    }
    private fun Connection.migrate() {
        val database = Proxy.newProxyInstance(SupportSQLiteDatabase::class.java.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, args ->
            check(method.name == "execSQL"); exec(args!![0] as String); null
        } as SupportSQLiteDatabase
        AppDatabase.MIGRATION_2_3.migrate(database)
    }
    private fun database(test: (Connection, String) -> Unit) {
        val directory = Files.createTempDirectory("slmusic-favorites-").toFile()
        val url = "jdbc:sqlite:${directory.resolve("slmusic.db").absolutePath}"
        try {
            DriverManager.getConnection(url).use { db ->
                db.exec("CREATE TABLE servers (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
                db.exec("INSERT INTO servers VALUES (7, 'NAS'), (8, 'USB')")
                db.exec("CREATE TABLE playlist_fixture (name TEXT)")
                db.exec("INSERT INTO playlist_fixture VALUES ('기존 재생 목록')")
                db.migrate()
                test(db, url)
            }
        } finally { directory.deleteRecursively() }
    }
    // JDBC executes the production migration/queries; Room's Android lifecycle is tested separately on device.
    private fun dao(db: Connection): FavoriteDao = object : FavoriteDao {
        override fun observe() = flowOf(emptyList<FolderFavorite>())
        override suspend fun sourceExists(serverId: Long): Boolean = db.prepareStatement(FavoriteSql.SOURCE_EXISTS).use {
            it.setLong(1, serverId); it.executeQuery().use { rows -> rows.next(); rows.getInt(1) == 1 }
        }
        override suspend fun insert(favorite: FolderFavorite): Long {
            val count = db.exec("INSERT OR IGNORE INTO folder_favorites (serverId,path,name) VALUES (?,?,?)", favorite.serverId, favorite.path, favorite.name)
            return if (count == 0) -1 else db.scalar("SELECT last_insert_rowid()").toLong()
        }
        override suspend fun updateName(id: Long, name: String) { db.exec(FavoriteSql.RENAME, name, id) }
        override suspend fun delete(id: Long) { db.exec(FavoriteSql.DELETE, id) }
        override suspend fun removeOrphans() { db.exec(FavoriteSql.ORPHANS) }
    }
    private fun sources(db: Connection): ServerDao = object : ServerDao {
        override fun observe() = flowOf(emptyList<ServerEntity>())
        override suspend fun get(id: Long): ServerEntity? = if (dao(db).sourceExists(id))
            ServerEntity(id = id, name = "fixture", type = ServerType.LOCAL, host = "", port = 0) else null
        override suspend fun save(server: ServerEntity): Long {
            db.exec("INSERT OR REPLACE INTO servers VALUES (?, ?)", server.id, server.name)
            return server.id
        }
        override suspend fun deleteRow(server: ServerEntity) { db.exec("DELETE FROM servers WHERE id=?", server.id) }
        override suspend fun deleteFavorites(serverId: Long) { db.exec(FavoriteSql.DELETE_SOURCE, serverId) }
    }

    @Test fun migrationPreservesSourcesAndExistingTablesAndCreatesUniqueIdentity() = database { db, _ ->
        assertEquals("NAS", db.scalar("SELECT name FROM servers WHERE id=7"))
        assertEquals("기존 재생 목록", db.scalar("SELECT name FROM playlist_fixture"))
        assertEquals("0", db.scalar("SELECT COUNT(*) FROM folder_favorites"))
        assertEquals("1", db.scalar("SELECT [unique] FROM pragma_index_list('folder_favorites')"))
    }

    @Test fun exactUnicodeNetworkSafAndZipPathsSurviveConnectionReopen() = database { db, url ->
        val paths = listOf("/음악/한글 [앨범] + %20 #?", "음악/상대 폴더", "content://provider/tree/primary%3A%EC%9D%8C%EC%95%85/document/primary%3A%EC%9D%8C%EC%95%85%2F%ED%95%9C%EA%B8%80", "/음악.zip!/한글/")
        runBlocking { paths.forEach { assertTrue(dao(db).add(FolderFavorite(serverId = 7, path = it, name = "한글 이름")) > 0) } }
        DriverManager.getConnection(url).use { reopened ->
            val actual = reopened.createStatement().use { it.executeQuery("SELECT path,name FROM folder_favorites ORDER BY id").use { rows -> buildList {
                while (rows.next()) { add(rows.getString(1)); assertEquals("한글 이름", rows.getString(2)) }
            } } }
            assertEquals(paths, actual)
        }
    }

    @Test fun duplicateKeepsCustomNameAndDifferentSourcesKeepIndependentEntries() = database { db, _ -> runBlocking {
        val favorite = FolderFavorite(serverId = 7, path = "/한글", name = "원래 이름")
        val id = dao(db).add(favorite)
        dao(db).rename(id, "  내 이름  ")
        assertEquals(-1L, dao(db).add(favorite))
        assertTrue(dao(db).add(favorite.copy(serverId = 8)) > 0)
        assertEquals("내 이름", db.scalar("SELECT name FROM folder_favorites WHERE id=$id"))
        assertEquals("2", db.scalar("SELECT COUNT(*) FROM folder_favorites"))
    } }

    @Test fun sourceEditPreservesFavoritesAndDeletionPrunesOnlyAssociatedEntries() = database { db, _ -> runBlocking {
        listOf(7L, 8L, -1L).forEach { dao(db).add(FolderFavorite(serverId = it, path = "/한글", name = "폴더")) }
        sources(db).save(sources(db).get(7)!!.copy(name = "이름 변경"))
        assertEquals("3", db.scalar("SELECT COUNT(*) FROM folder_favorites"))
        db.autoCommit = false
        sources(db).delete(sources(db).get(7)!!)
        db.commit(); db.autoCommit = true
        assertEquals("2", db.scalar("SELECT COUNT(*) FROM folder_favorites"))
        assertEquals(0L, dao(db).add(FolderFavorite(serverId = 7, path = "/새 폴더", name = "삭제 후 추가")))
        db.exec("DELETE FROM servers WHERE id=8")
        dao(db).removeOrphans()
        assertEquals("-1", db.scalar("SELECT serverId FROM folder_favorites"))
    } }

    @Test fun renameAndDeletePersistAndBlankNamesAreRejected() = database { db, url -> runBlocking {
        val id = dao(db).add(FolderFavorite(serverId = 7, path = "/폴더", name = "폴더"))
        try { dao(db).rename(id, "  "); fail("blank name accepted") } catch (_: IllegalArgumentException) { }
        try { dao(db).add(FolderFavorite(serverId = 7, path = "/다른 폴더", name = " ")); fail("blank name accepted") } catch (_: IllegalArgumentException) { }
        dao(db).rename(id, "새 한글 이름")
        DriverManager.getConnection(url).use { assertEquals("새 한글 이름", it.scalar("SELECT name FROM folder_favorites")) }
        dao(db).delete(id)
        DriverManager.getConnection(url).use { assertEquals("0", it.scalar("SELECT COUNT(*) FROM folder_favorites")) }
    } }

    @Test fun savedWebDavFolderOpensAtExactDepthWithoutDoubleEncoding() = database { db, url ->
        val path = "/dav/음악/한글 [앨범] + %20 #?"
        runBlocking { dao(db).add(FolderFavorite(serverId = 7, path = path, name = "깊은 폴더")) }
        val restored = DriverManager.getConnection(url).use { it.scalar("SELECT path FROM folder_favorites") }
        MockWebServer().use { remote ->
            remote.enqueue(MockResponse().setResponseCode(207).setBody("<multistatus xmlns=\"DAV:\"/>"))
            val server = ServerEntity(id = 7, name = "NAS", type = ServerType.WEBDAV, host = "localhost", port = remote.port)
            val target = WebDavClientHelper.directoryUrl(server, server.host, restored).newBuilder().scheme("http").build()
            val request = WebDavClientHelper.request(server, "", target).method("PROPFIND", okhttp3.RequestBody.create(null, "")).build()
            WebDavClientHelper.listHttpFiles(OkHttpClient(), request)
            val received = remote.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PROPFIND", received.method)
            assertEquals("/dav/%EC%9D%8C%EC%95%85/%ED%95%9C%EA%B8%80%20%5B%EC%95%A8%EB%B2%94%5D%20+%20%2520%20%23%3F/", received.path)
            assertEquals(path + "/", target.pathSegments.joinToString("/", prefix = "/"))
        }
    }
}
