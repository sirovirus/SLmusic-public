// 2026-11-15: 데스크톱 서버·즐겨찾기와 암호화 비밀번호 저장.
package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.FolderFavorite
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.prefs.PlaybackSnapshot
import com.siroloki.slmusic.data.prefs.TrackJson
import com.siroloki.slmusic.domain.player.PlaybackQueueManager
import com.siroloki.slmusic.domain.player.EqPreset
import com.sun.jna.platform.win32.Crypt32Util
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 비밀번호 암호화. */
interface SecretCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(data: ByteArray): ByteArray
}

object SecretCiphers {
    @Synchronized
    fun platformDefault(dataDir: File): SecretCipher {
        if (System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)) {
            return object : SecretCipher {
                override fun encrypt(plain: ByteArray): ByteArray = Crypt32Util.cryptProtectData(plain)
                override fun decrypt(data: ByteArray): ByteArray = Crypt32Util.cryptUnprotectData(data)
            }
        }
        Files.createDirectories(dataDir.toPath())
        val keyFile = File(dataDir, "secret.key")
        if (!keyFile.exists()) {
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            atomicWrite(keyFile, key.encoded, privateFile = true)
        }
        restrictToOwner(keyFile.toPath())
        val key = SecretKeySpec(keyFile.readBytes(), "AES")
        return object : SecretCipher {
            override fun encrypt(plain: ByteArray): ByteArray {
                val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
                return nonce + cipher.doFinal(plain)
            }

            override fun decrypt(data: ByteArray): ByteArray {
                require(data.size >= 28) { "잘못된 암호문" }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data.copyOfRange(0, 12)))
                return cipher.doFinal(data, 12, data.size - 12)
            }
        }
    }
}

private fun restrictToOwner(path: Path) {
    try {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
    } catch (_: UnsupportedOperationException) {
        // POSIX 권한이 없는 파일시스템은 기본 권한 사용.
    }
}

internal fun atomicWrite(file: File, data: ByteArray, privateFile: Boolean = false) {
    val dir = file.parentFile.toPath()
    val attributes = if (privateFile && Files.getFileStore(dir).supportsFileAttributeView("posix"))
        arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    else emptyArray()
    val temp = Files.createTempFile(dir, ".${file.name}-", ".tmp", *attributes)
    try {
        Files.write(temp, data)
        try {
            Files.move(temp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, file.toPath(), REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }
}

class DesktopStore(
    private val dataDir: File,
    private val cipher: SecretCipher = SecretCiphers.platformDefault(dataDir),
    private val quarantineFile: (File, File) -> Unit = { source, target ->
        Files.move(source.toPath(), target.toPath())
        Unit
    },
) {
    private var serverRows = linkedMapOf<Long, ServerEntity>()
    private var favoriteRows = linkedMapOf<Long, FolderFavorite>()
    private var credentialRows = linkedMapOf<Long, String>()
    private var nextServerId = 1L
    private var nextFavoriteId = 1L
    private var eqSettings = DesktopEqSettings()
    private var playbackSettings = DesktopPlaybackSettings()
    private var uiSettings = DesktopUiSettings()
    private var playbackRevision = -1L

    init {
        Files.createDirectories(dataDir.toPath())
        read("servers.json") { json ->
            val rows = json.getJSONArray("servers").objects().map { row ->
                ServerEntity(
                    id = row.getLong("id"), name = row.getString("name"),
                    type = serverType(row.getString("type")), host = row.getString("host"),
                    port = row.getInt("port"), shareName = row.getString("shareName"),
                    username = row.getString("username"), createdAt = row.getLong("createdAt"),
                    encoding = row.getString("encoding"), internalHost = row.getString("internalHost"),
                    rootPath = row.getString("rootPath"), secure = row.optBoolean("secure"),
                    trustPinnedCertificate = row.optBoolean("trustPinnedCertificate"),
                    allowHostnameMismatch = row.optBoolean("allowHostnameMismatch")
                )
            }
            val next = maxOf(json.getLong("nextServerId"), (rows.maxOfOrNull { it.id } ?: 0) + 1, 1)
            serverRows = rows.associateByTo(linkedMapOf()) { it.id }
            nextServerId = next
        }
        read("favorites.json") { json ->
            val rows = json.getJSONArray("favorites").objects().map { row ->
                FolderFavorite(
                    id = row.getLong("id"), serverId = row.getLong("serverId"),
                    path = row.getString("path"), name = row.getString("name")
                )
            }
            val next = maxOf(json.getLong("nextFavoriteId"), (rows.maxOfOrNull { it.id } ?: 0) + 1, 1)
            favoriteRows = rows.filter { it.serverId == -1L || it.serverId in serverRows }.associateByTo(linkedMapOf()) { it.id }
            nextFavoriteId = next
        }
        read("credentials.json") { json ->
            val rows = linkedMapOf<Long, String>()
            for (key in json.keys()) {
                val id = key.toLongOrNull() ?: throw JSONException("잘못된 서버 id")
                rows[id] = json.getString(key)
            }
            credentialRows = rows
        }
        read("playback-settings.json") { json ->
            val volume = json.getInt("volume")
            val repeat = PlaybackQueueManager.Repeat.entries.firstOrNull { it.name == json.getString("repeat") }
                ?: throw JSONException("잘못된 반복 설정")
            if (volume !in 0..100) throw JSONException("잘못된 음량")
            playbackSettings = DesktopPlaybackSettings(json.getBoolean("shuffle"), repeat, volume)
        }
        // 2026-11-16: 화면 설정(가사 글자 크기). 손상이면 기존 read 규칙으로 격리하고 기본값.
        read("ui.json") { json ->
            val size = LyricsFontSize.entries.firstOrNull { it.name == json.getString("lyricsFontSize") }
                ?: throw JSONException("잘못된 가사 글자 크기")
            uiSettings = DesktopUiSettings(size)
        }
        read("equalizer.json") { json ->
            val id = json.getString("preset")
            val preset = EqPreset.entries.firstOrNull { it.id == id } ?: throw JSONException("잘못된 EQ 종류")
            val array = json.getJSONArray("customGains")
            val gains = (0 until array.length()).map { array.getDouble(it).toFloat() }
            if (gains.size != EqPreset.frequencies.size || gains.any { !it.isFinite() || it !in -12f..12f }) {
                throw JSONException("잘못된 EQ 밴드 값")
            }
            // 모든 필드를 확인한 뒤 반영한다. 손상이면 기존 read 규칙으로 격리하고 기본값(OFF)을 쓴다.
            eqSettings = DesktopEqSettings(preset, gains)
        }
    }

    @Synchronized
    fun playbackSettings(): DesktopPlaybackSettings = playbackSettings

    @Synchronized
    fun uiSettings(): DesktopUiSettings = uiSettings

    @Synchronized
    fun saveUiSettings(settings: DesktopUiSettings) {
        write("ui.json", JSONObject().put("lyricsFontSize", settings.lyricsFontSize.name))
        uiSettings = settings
    }

    @Synchronized
    fun savePlaybackSettings(settings: DesktopPlaybackSettings) {
        require(settings.volume in 0..100)
        write("playback-settings.json", JSONObject().put("shuffle", settings.shuffle)
            .put("repeat", settings.repeat.name).put("volume", settings.volume))
        playbackSettings = settings
    }

    // Android의 스냅샷 모델·트랙 직렬화를 공유하되, Windows 파일 교체/격리는 DesktopStore 규칙을 쓴다.
    @Synchronized
    fun playbackSnapshot(): PlaybackSnapshot? {
        var result: PlaybackSnapshot? = null
        read("playback-queue.json", failOnQuarantineError = true) { json ->
            if (json.getInt("version") != 1) throw JSONException("잘못된 스냅샷 버전")
            val tracks = json.getJSONArray("tracks").objects().map(TrackJson::decode)
            result = PlaybackSnapshot(tracks, json.getInt("index"), json.getLong("position")).normalized()
        }
        return result
    }

    @Synchronized
    fun savePlaybackSnapshot(value: PlaybackSnapshot, sequence: Long) {
        if (sequence < playbackRevision) return
        val snapshot = value.normalized()
        write("playback-queue.json", JSONObject().put("version", 1)
            .put("tracks", JSONArray(snapshot.tracks.map(TrackJson::encode)))
            .put("index", snapshot.index).put("position", snapshot.positionMs))
        playbackRevision = sequence
    }

    @Synchronized
    fun equalizer(): DesktopEqSettings = eqSettings.copy(customGains = eqSettings.customGains.toList())

    @Synchronized
    fun saveEqualizer(settings: DesktopEqSettings) {
        val snapshot = settings.copy(customGains = settings.customGains.toList())
        write("equalizer.json", JSONObject().put("preset", snapshot.preset.id)
            .put("customGains", JSONArray(snapshot.customGains)))
        eqSettings = snapshot
    }

    @Synchronized
    fun servers(): List<ServerEntity> = serverRows.values.sortedWith(
        compareBy<ServerEntity, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id }
    )

    @Synchronized
    fun server(id: Long): ServerEntity? = serverRows[id]

    @Synchronized
    fun saveServer(server: ServerEntity, password: String): Long {
        val normalized = server
        if (server.id > 0 && server.id !in serverRows) return server.id
        AppLog.registerSecret(password)
        val encrypted = if (server.type == ServerType.LOCAL) null else
            Base64.getEncoder().encodeToString(cipher.encrypt(password.toByteArray(Charsets.UTF_8)))
        val id = if (normalized.id <= 0) nextServerId else normalized.id
        val rows = LinkedHashMap(serverRows)
        // Android UPDATE처럼 없는 양수 id는 추가하지 않음.
        if (normalized.id <= 0 || id in rows) rows[id] = normalized.copy(id = id)
        val next = if (normalized.id <= 0) Math.addExact(id, 1) else nextServerId
        writeServers(rows, next)
        serverRows = rows
        nextServerId = next
        val credentials = LinkedHashMap(credentialRows).apply { if (encrypted == null) remove(id) else put(id, encrypted) }
        writeCredentials(credentials)
        credentialRows = credentials
        return id
    }

    @Synchronized
    fun deleteServer(id: Long) {
        val favorites = favoriteRows.filterValues { it.serverId != id }
        writeFavorites(favorites, nextFavoriteId)
        favoriteRows = LinkedHashMap(favorites)
        val credentials = credentialRows.filterKeys { it != id }
        writeCredentials(credentials)
        credentialRows = LinkedHashMap(credentials)
        val servers = serverRows.filterKeys { it != id }
        writeServers(servers, nextServerId)
        serverRows = LinkedHashMap(servers)
    }

    @Synchronized
    fun password(id: Long): String? {
        val encrypted = credentialRows[id] ?: return null
        return try {
            String(cipher.decrypt(Base64.getDecoder().decode(encrypted)), Charsets.UTF_8)
                .also { AppLog.registerSecret(it) }
        } catch (_: Exception) {
            AppLog.w("DesktopStore", "비밀번호 복호화 실패: 서버 $id")
            null
        }
    }

    @Synchronized
    fun favorites(): List<FolderFavorite> = favoriteRows.values.sortedWith(
        compareBy<FolderFavorite, String>(favoriteNameOrder) { it.name }.thenBy { it.id }
    )

    @Synchronized
    fun favorite(id: Long): FolderFavorite? = favoriteRows[id]

    @Synchronized
    fun addFavorite(favorite: FolderFavorite): Long {
        require(favorite.name.isNotBlank()) { "이름을 입력해 주세요." }
        if (favorite.serverId != -1L && favorite.serverId !in serverRows) return 0
        if (favoriteRows.values.any { it.serverId == favorite.serverId && it.path == favorite.path } ||
            favorite.id > 0 && favorite.id in favoriteRows) return -1
        val id = if (favorite.id <= 0) nextFavoriteId else favorite.id
        val next = maxOf(nextFavoriteId, Math.addExact(id, 1))
        val rows = LinkedHashMap(favoriteRows).apply { put(id, favorite.copy(id = id, name = favorite.name.trim())) }
        writeFavorites(rows, next)
        favoriteRows = rows
        nextFavoriteId = next
        return id
    }

    @Synchronized
    fun renameFavorite(id: Long, name: String) {
        require(name.isNotBlank()) { "이름을 입력해 주세요." }
        val favorite = favoriteRows[id] ?: return
        val rows = LinkedHashMap(favoriteRows).apply { put(id, favorite.copy(name = name.trim())) }
        writeFavorites(rows, nextFavoriteId)
        favoriteRows = rows
    }

    @Synchronized
    fun deleteFavorite(id: Long) {
        val rows = LinkedHashMap(favoriteRows).apply { remove(id) }
        writeFavorites(rows, nextFavoriteId)
        favoriteRows = rows
    }

    private fun writeServers(rows: Map<Long, ServerEntity>, next: Long) {
        val array = JSONArray()
        for (s in rows.values) array.put(JSONObject()
            .put("id", s.id).put("name", s.name).put("type", s.type.name)
            .put("host", s.host).put("port", s.port).put("shareName", s.shareName)
            .put("username", s.username).put("createdAt", s.createdAt).put("encoding", s.encoding)
            .put("internalHost", s.internalHost).put("rootPath", s.rootPath)
            .put("secure", s.secure).put("trustPinnedCertificate", s.trustPinnedCertificate)
            .put("allowHostnameMismatch", s.allowHostnameMismatch))
        write("servers.json", JSONObject().put("nextServerId", next).put("servers", array))
    }

    private fun writeFavorites(rows: Map<Long, FolderFavorite>, next: Long) {
        val array = JSONArray()
        for (f in rows.values) array.put(JSONObject()
            .put("id", f.id).put("serverId", f.serverId).put("path", f.path)
            .put("name", f.name))
        write("favorites.json", JSONObject().put("nextFavoriteId", next).put("favorites", array))
    }

    private fun writeCredentials(rows: Map<Long, String>) {
        val json = JSONObject()
        rows.forEach { (id, encrypted) -> json.put(id.toString(), encrypted) }
        write("credentials.json", json)
    }

    private fun write(name: String, json: JSONObject) =
        atomicWrite(File(dataDir, name), json.toString(2).toByteArray(Charsets.UTF_8))

    private fun read(name: String, failOnQuarantineError: Boolean = false, load: (JSONObject) -> Unit) {
        val file = File(dataDir, name)
        if (Files.notExists(file.toPath())) return
        try {
            load(JSONObject(file.readText(Charsets.UTF_8)))
        } catch (_: JSONException) {
            // 오류 내용에는 비밀번호가 섞일 수 있어 기록하지 않음.
            val broken = File(dataDir, "$name.broken-${System.currentTimeMillis()}-${System.nanoTime()}")
            try {
                quarantineFile(file, broken)
                AppLog.w("DesktopStore", "$name 손상: ${broken.name}으로 보관")
            } catch (_: Exception) {
                AppLog.w("DesktopStore", "$name 손상 파일 보관 실패")
                if (failOnQuarantineError) throw IOException("이어듣기 손상 파일 보관 실패")
            }
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun serverType(value: String): ServerType = try {
        ServerType.valueOf(value)
    } catch (_: IllegalArgumentException) {
        throw JSONException("잘못된 서버 종류")
    }

    private companion object {
        // SQLite NOCASE는 ASCII 대문자만 접고 UTF-8 순서로 비교.
        val favoriteNameOrder = Comparator<String> { first, second ->
            fun foldedBytes(name: String) = name.map {
                if (it in 'A'..'Z') it.lowercaseChar() else it
            }.joinToString("").toByteArray(Charsets.UTF_8)
            val left = foldedBytes(first)
            val right = foldedBytes(second)
            var result = 0
            for (i in 0 until minOf(left.size, right.size)) {
                result = (left[i].toInt() and 255) - (right[i].toInt() and 255)
                if (result != 0) break
            }
            if (result != 0) result else left.size.compareTo(right.size)
        }
    }
}

/** 기존 Windows 사용자의 시작 음량 80을 보존한다. Android는 기본값 100. */
/** 2026-11-16 가사 칸 글자 크기(사용자 요청: 가사 창을 크게). 현재 줄은 여기에 +3pt 더 굵게. */
enum class LyricsFontSize(val label: String, val deltaPt: Float) {
    SMALL("작게", -1f), NORMAL("보통", 0f), LARGE("크게", 3f), XLARGE("아주 크게", 6f)
}

data class DesktopUiSettings(val lyricsFontSize: LyricsFontSize = LyricsFontSize.NORMAL)

data class DesktopPlaybackSettings(
    val shuffle: Boolean = false,
    val repeat: PlaybackQueueManager.Repeat = PlaybackQueueManager.Repeat.OFF,
    val volume: Int = 80,
)
