// 2026-11-15: 데스크톱 저장·복원과 Android 저장 규칙 검증.
package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.FolderFavorite
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64

class DesktopStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    // Windows에서도 개발용 AES 저장 형식을 검증.
    private fun aes(dir: File): SecretCipher = synchronized(SecretCiphers) {
        val original = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Linux")
            SecretCiphers.platformDefault(dir)
        } finally {
            if (original == null) System.clearProperty("os.name") else System.setProperty("os.name", original)
        }
    }

    private fun open(dir: File) = DesktopStore(dir, aes(dir))

    private fun server(name: String = "서버") = ServerEntity(
        name = name, type = ServerType.FTP, host = "nas.example", port = 2121,
        shareName = "영상", username = "viewer", createdAt = 123456789L,
        encoding = "EUC-KR", internalHost = "192.168.1.10", rootPath = "/원본//경로", secure = true, trustPinnedCertificate = true, allowHostnameMismatch = true
    )

    private fun favorite(serverId: Long, name: String, path: String = "/$name") = FolderFavorite(
        serverId = serverId, path = path, name = name
    )

    @Test fun serversAddUpdateSortAndRestoreEveryField() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val first = store.saveServer(server("zeta").copy(id = -5), "first-password")
        val second = store.saveServer(server("Alpha"), "second-password")
        val third = store.saveServer(server("alpha").copy(type = ServerType.SMB), "third-password")
        assertEquals(1L, first)
        assertEquals(listOf(second, third, first), store.servers().map { it.id })
        val edited = server("Beta").copy(id = first, host = "changed.example", port = 21)
        assertEquals(first, store.saveServer(edited, "changed-password"))
        assertEquals(edited, store.server(first))
        val restored = open(dir)
        assertEquals(store.servers(), restored.servers())
        assertEquals(edited, restored.server(first))
        assertEquals("changed-password", restored.password(first))
        assertNull(restored.server(999))
        assertEquals(3, restored.servers().size)
    }

    @Test fun positiveMissingServerIdUsesUpdateWithoutInsert() {
        val dir = temporary.newFolder()
        val store = open(dir)
        assertEquals(42L, store.saveServer(server().copy(id = 42), "password"))
        assertTrue(store.servers().isEmpty())
        assertNull(open(dir).password(42))
        assertEquals(1L, store.saveServer(server(), ""))
    }

    @Test fun localSourceHasAbsoluteRootAndNoCredentials() {
        val dir = temporary.newFolder()
        val folder = temporary.newFolder("음악 폴더")
        val store = open(dir)
        val local = ServerForm.local(0, folder)
        val id = store.saveServer(local, "must-not-be-stored")
        assertEquals(local.copy(id = id), open(dir).server(id))
        assertTrue(File(open(dir).server(id)!!.rootPath).isAbsolute)
        assertNull(open(dir).password(id))
        assertFalse(JSONObject(File(dir, "credentials.json").readText()).has(id.toString()))
    }

    @Test fun webDavRootAndTrustOptionsRoundTripWithoutChangingPath() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val source = server().copy(type = ServerType.WEBDAV, rootPath = "/dav/음악", port = 5006)
        val id = store.saveServer(source, "")
        assertEquals(source.copy(id = id), open(dir).server(id))
        val updated = store.server(id)!!.copy(secure = false, trustPinnedCertificate = false, allowHostnameMismatch = false)
        store.saveServer(updated, "")
        assertEquals(updated, open(dir).server(id))
    }

    @Test fun exactZipPathsAndAndroidBuiltInLocalFavoriteRule() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val id = store.saveServer(ServerForm.local(0, temporary.newFolder()), "")
        val path = "/음악/앨범.zip!/CD 1/"
        val favorite = store.addFavorite(favorite(id, "ZIP", path))
        assertEquals(path, open(dir).favorite(favorite)!!.path)
        assertEquals(-1L, store.addFavorite(favorite(id, "중복", path)))
        val builtin = store.addFavorite(favorite(-1L, "Android 내장 로컬 규칙", "/local"))
        assertTrue(builtin > 0)
        store.deleteServer(id)
        assertNull(open(dir).favorite(favorite))
        assertNotNull(open(dir).favorite(builtin))
    }

    @Test fun deletedIdsAreNeverReusedAfterRestart() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val first = store.saveServer(server(), "")
        val second = store.saveServer(server(), "")
        val bookmark = store.addFavorite(favorite(first, "북마크"))
        store.deleteFavorite(bookmark)
        store.deleteServer(second)
        val restored = open(dir)
        assertEquals(3L, restored.saveServer(server(), ""))
        assertEquals(bookmark + 1, restored.addFavorite(favorite(first, "다음")))
        restored.deleteServer(first)
        restored.deleteServer(3)
        assertEquals(4L, open(dir).saveServer(server(), ""))
    }

    @Test fun passwordsAreEncryptedRestoredUpdatedAndDeleted() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val password = "매우-비밀-password-123!"
        val id = store.saveServer(server(), password)
        val credentialsFile = File(dir, "credentials.json")
        val credentials = JSONObject(credentialsFile.readText())
        val encrypted = Base64.getDecoder().decode(credentials.getString(id.toString()))
        assertFalse(credentialsFile.readText().contains(password))
        assertFalse(File(dir, "servers.json").readText().contains(password))
        assertFalse(File(dir, "servers.json").readText().contains("password"))
        assertFalse(String(encrypted, Charsets.UTF_8).contains(password))
        assertEquals(password, open(dir).password(id))
        store.saveServer(store.server(id)!!, "")
        assertEquals("", open(dir).password(id))
        store.deleteServer(id)
        assertNull(store.password(id))
        assertNull(open(dir).password(id))
        assertFalse(JSONObject(credentialsFile.readText()).has(id.toString()))
    }

    @Test fun aesUsesFreshNoncesAndOwnerOnlyKeyWhereSupported() {
        val dir = temporary.newFolder()
        val cipher = aes(dir)
        val plain = "동일한 비밀번호".toByteArray(Charsets.UTF_8)
        val first = cipher.encrypt(plain)
        val second = cipher.encrypt(plain)
        assertFalse(first.contentEquals(second))
        assertArrayEquals(plain, aes(dir).decrypt(first))
        val key = File(dir, "secret.key").toPath()
        if (Files.getFileStore(key).supportsFileAttributeView("posix")) {
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(key))
        }
    }

    @Test fun favoriteReturnValuesAndTrimMatchAndroid() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val id = store.saveServer(server(), "")
        val first = store.addFavorite(favorite(id, "  영화  ", "/movies"))
        assertEquals(1L, first)
        assertEquals("영화", store.favorite(first)!!.name)
        assertEquals(-1L, store.addFavorite(favorite(id, "다른 이름", "/movies")))
        assertEquals(0L, store.addFavorite(favorite(999, "없는 서버")))
        val error = assertThrows(IllegalArgumentException::class.java) {
            store.addFavorite(favorite(999, " \t\n"))
        }
        assertEquals("이름을 입력해 주세요.", error.message)
        val otherServer = store.saveServer(server(), "")
        assertEquals(2L, store.addFavorite(favorite(otherServer, "같은 경로", "/movies")))
        assertEquals(store.favorites(), open(dir).favorites())
    }

    @Test fun favoritesSortRenameDeleteAndCascadeSurviveRestart() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val id = store.saveServer(server(), "secret")
        val other = store.saveServer(server(), "keep")
        val zeta = store.addFavorite(favorite(id, "zeta"))
        val upper = store.addFavorite(favorite(id, "Alpha"))
        val lower = store.addFavorite(favorite(other, "alpha"))
        assertEquals(listOf(upper, lower, zeta), store.favorites().map { it.id })
        store.renameFavorite(zeta, "  aardvark  ")
        assertEquals("aardvark", store.favorite(zeta)!!.name)
        assertEquals(listOf(zeta, upper, lower), open(dir).favorites().map { it.id })
        val error = assertThrows(IllegalArgumentException::class.java) { store.renameFavorite(zeta, "  ") }
        assertEquals("이름을 입력해 주세요.", error.message)
        store.renameFavorite(999, "무시")
        store.deleteFavorite(upper)
        assertNull(store.favorite(upper))
        store.deleteServer(id)
        val restored = open(dir)
        assertEquals(listOf(store.favorite(lower)), restored.favorites())
        assertNull(restored.favorite(zeta))
        assertNull(restored.password(id))
        assertEquals("keep", restored.password(other))
        assertNotNull(restored.server(other))
    }

    @Test fun favoriteSortingUsesSqliteAsciiOnlyNoCase() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val id = store.saveServer(server(), "")
        val lower = store.addFavorite(favorite(id, "ä"))
        val upper = store.addFavorite(favorite(id, "Ä"))
        val asciiUpper = store.addFavorite(favorite(id, "A"))
        val asciiLower = store.addFavorite(favorite(id, "a"))
        assertEquals(listOf(asciiUpper, asciiLower, upper, lower), open(dir).favorites().map { it.id })
    }

    @Test fun brokenJsonFilesAreQuarantinedAndStartEmpty() {
        for (name in listOf("servers.json", "favorites.json", "credentials.json")) {
            val dir = temporary.newFolder()
            val store = open(dir)
            val id = store.saveServer(server(), "secret")
            store.addFavorite(favorite(id, "영화"))
            File(dir, name).writeText("{broken json")
            val restored = open(dir)
            assertEquals(1, dir.listFiles()!!.count { it.name.startsWith("$name.broken-") })
            assertFalse(File(dir, name).exists())
            when (name) {
                "servers.json" -> assertTrue(restored.servers().isEmpty())
                "favorites.json" -> {
                    assertTrue(restored.favorites().isEmpty())
                    assertNotNull(restored.server(id))
                }
                else -> {
                    assertNull(restored.password(id))
                    assertNotNull(restored.server(id))
                }
            }
        }
    }

    @Test fun brokenRowDoesNotLoadPartialState() {
        val dir = temporary.newFolder()
        val store = open(dir)
        store.saveServer(server(), "")
        val file = File(dir, "servers.json")
        val json = JSONObject(file.readText())
        json.getJSONArray("servers").put(JSONObject().put("id", 2))
        file.writeText(json.toString())
        assertTrue(open(dir).servers().isEmpty())
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("servers.json.broken-") })
        assertEquals(1L, open(dir).saveServer(server(), ""))
    }

    @Test fun wrongKeyTamperingAndInvalidBase64ReturnNull() {
        val dir = temporary.newFolder()
        val store = open(dir)
        val id = store.saveServer(server(), "secret")
        val wrongCipher = aes(temporary.newFolder())
        assertNull(DesktopStore(dir, wrongCipher).password(id))
        val file = File(dir, "credentials.json")
        val json = JSONObject(file.readText())
        val data = Base64.getDecoder().decode(json.getString(id.toString()))
        data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
        file.writeText(json.put(id.toString(), Base64.getEncoder().encodeToString(data)).toString())
        assertNull(open(dir).password(id))
        file.writeText(json.put(id.toString(), "!invalid-base64!").toString())
        assertNull(open(dir).password(id))
        assertNotNull(open(dir).server(id))
    }
}
