package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.domain.lyrics.LyricsStorage
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Android의 가사 파일 형식을 유지하면서 DesktopStore의 원자 교체·손상 격리를 적용한다.
 * 같은 JVM의 여러 인스턴스와 별도 앱 프로세스가 같은 파일을 쓰는 경우도 직렬화한다.
 * 잠금은 네트워크 검색 동안 잡지 않고 파일을 읽고 바꾸는 짧은 구간에만 잡는다.
 */
class DesktopLyricsFiles(
    private val dataDir: File,
    private val quarantine: (File, File) -> Unit = { source, target ->
        Files.move(source.toPath(), target.toPath()); Unit
    },
) : LyricsStorage.FileAccess {
    val storage = LyricsStorage(File(dataDir, "lyrics"), fileAccess = this)
    private val revisions = mutableMapOf<String, Long>()

    override fun beforeRead(file: File) = locked(file) { validateOrQuarantine(file) }

    override fun <T> read(file: File, action: () -> T): T = locked(file) {
        validateOrQuarantine(file)
        action()
    }

    override fun write(file: File, bytes: ByteArray) = locked(file) {
        // 읽기 실패는 손상으로 단정하지 않는다. 예외를 전파하여 원본 교체를 막는다.
        validateOrQuarantine(file)
        atomicWrite(file, bytes)
    }

    fun offset(key: String): Long = storage.offset(key, strict = true)

    fun saveOffset(key: String, value: Long, sequence: Long): Boolean = synchronized(revisions) {
        val revisionKey = "offset:$key"
        if (sequence <= (revisions[revisionKey] ?: -1)) return@synchronized true
        storage.setOffset(key, value).also { if (it) revisions[revisionKey] = sequence }
    }

    fun onlineEnabled(): Boolean {
        val file = File(dataDir, "lyrics-settings.json")
        return locked(file) {
            validateOrQuarantine(file)
            if (Files.notExists(file.toPath())) true else JSONObject(file.readText()).getBoolean("online")
        }
    }

    fun saveOnlineEnabled(enabled: Boolean, sequence: Long) = synchronized(revisions) {
        if (sequence <= (revisions["online"] ?: -1)) return@synchronized
        val file = File(dataDir, "lyrics-settings.json")
        locked(file) {
            validateOrQuarantine(file)
            atomicWrite(file, JSONObject().put("version", 1).put("online", enabled).toString(2).toByteArray(Charsets.UTF_8))
        }
        revisions["online"] = sequence
    }

    private fun validateOrQuarantine(file: File) {
        if (Files.notExists(file.toPath())) return
        // I/O 실패(권한·디렉터리·일시 장애)는 격리하거나 기본값으로 덮지 않는다.
        if (!file.isFile) throw IOException("가사 저장 파일 읽기 실패")
        val limit = when {
            file.name.startsWith("offset-") -> 8
            file.name == "lyrics-settings.json" -> 64 * 1024
            else -> 4 * 1024 * 1024
        }
        val bytes = file.inputStream().use { it.readNBytes(limit + 1) }
        val valid = try {
            bytes.size <= limit && when {
                file.name == "lyrics-settings.json" -> {
                    val json = JSONObject(bytes.toString(Charsets.UTF_8))
                    json.getInt("version") == 1 && json.get("online") is Boolean
                }
                file.name.startsWith("offset-") -> bytes.size == 8
                file.name.startsWith("lyrics-") -> validLyrics(bytes)
                else -> false
            }
        } catch (_: JSONException) { false }
        if (!valid) {
            val broken = File(file.parentFile, "${file.name}.broken-${System.currentTimeMillis()}-${System.nanoTime()}")
            // 격리 실패도 전파한다. 원본을 교체하지 않는다.
            quarantine(file, broken)
        }
    }

    private fun validLyrics(bytes: ByteArray): Boolean {
        if (bytes.size !in 1..4 * 1024 * 1024) return false
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val version = input.readInt()
                if (version !in 1..3) return false
                input.readLong()
                if (version >= 2) input.readUTF()
                val count = input.readInt()
                if (count !in 0..20_000) return false
                repeat(count) {
                    input.readLong()
                    val length = input.readInt()
                    if (length !in 0..input.available()) return false
                    input.skipBytes(length)
                }
                input.available() == 0
            }
        } catch (_: IOException) { false }
    }

    private fun <T> locked(file: File, action: () -> T): T {
        Files.createDirectories(file.parentFile.toPath())
        val path = file.canonicalPath
        return locks.computeIfAbsent(path) { ReentrantLock() }.withLock {
            FileChannel.open(File(file.parentFile, ".${file.name}.lock").toPath(), CREATE, WRITE).use { channel ->
                channel.lock().use { action() }
            }
        }
    }

    private companion object {
        val locks = ConcurrentHashMap<String, ReentrantLock>()
    }
}
