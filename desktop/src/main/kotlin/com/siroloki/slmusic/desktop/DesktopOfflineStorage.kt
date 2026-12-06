package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.prefs.TrackJson
import com.siroloki.slmusic.data.source.DownloadEntry
import com.siroloki.slmusic.data.source.OfflineLibrary
import com.siroloki.slmusic.data.source.RangeSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.atomic.AtomicLong

/** One writer owns both the location setting and library until every transfer/reader has retired. */
class DesktopOfflineStorage private constructor(
    val directory: File,
    private val dataDir: File,
    private val locks: List<DirectoryLock>,
    read: (File) -> String,
    private val write: (File, ByteArray) -> Unit,
    quarantine: (File, File) -> Unit,
    private val usableSpace: (File) -> Long,
) : AutoCloseable {
    @Volatile private var closed = false
    private val leases = Any()
    private val readers = mutableMapOf<String, Int>()
    private val pins = mutableMapOf<String, Int>()
    private val transfers = mutableSetOf<String>()
    private val locationRequests = AtomicLong()
    private var nextDirectory = directory
    private val library: OfflineLibrary
    val entries get() = library.entries

    init {
        val registry = File(directory, "downloads.json")
        // Read errors are fatal to this session. Only malformed JSON may be quarantined.
        val snapshot = validatedJson(registry, "[]", read, quarantine) { text ->
            val array = JSONArray(text)
            val keys = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val row = array.getJSONObject(i)
                val track = TrackJson.decode(row.getJSONObject("track"))
                if (track.key != "${track.serverId}|${track.path}" || !keys.add(track.key) ||
                    row.getString("status").isBlank() || row.optLong("bytes") < 0 || row.optLong("total", -1) < -1)
                    throw JSONException("Invalid offline registry")
            }
        }
        library = OfflineLibrary(directory, { file, text -> write(file, text.toByteArray(Charsets.UTF_8)) }, { snapshot }, { part, target ->
            try { Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(part.toPath(), target.toPath(), REPLACE_EXISTING) }
            Unit
        })
        // Holding the OS lock makes these remnants exclusively ours. Never touch complete audio files.
        files().filter { it.name.matches(Regex("[a-f0-9]{64}\\.part")) }.forEach {
            if (!it.delete()) throw IOException("중단된 임시 파일을 지우지 못했습니다.")
        }
        // Persist the shared Android active -> interrupted restoration without inventing a second schema.
        library.entries.value.firstOrNull { it.status == "중단" }?.let { library.update(it) }
    }

    @Synchronized fun update(entry: DownloadEntry) { checkOpen(); library.update(entry) }
    @Synchronized fun local(track: AudioTrack): File? {
        checkOpen()
        val entry = entries.value.firstOrNull { it.track.key == track.key && it.status == "완료" } ?: return null
        if (entry.bytes <= 0 || entry.total >= 0 && entry.total != entry.bytes) return null
        return library.local(track)
    }

    /** A source owns a lease only while its actual file stream is open, including artwork/lyrics readers. */
    @Synchronized fun source(track: AudioTrack): RangeSource? {
        val file = local(track) ?: return null
        val size = file.length()
        return object : RangeSource {
            override val length = size
            override fun open(offset: Long): InputStream = synchronized(this@DesktopOfflineStorage) {
                checkOpen()
                require(offset in 0..size)
                check(local(track) == file && file.length() == size) { "오프라인 파일이 변경되었습니다." }
                val input = file.inputStream()
                try { input.channel.position(offset) } catch (e: Exception) { input.close(); throw e }
                synchronized(leases) { readers[track.key] = (readers[track.key] ?: 0) + 1 }
                object : FilterInputStream(input) {
                    private var released = false
                    override fun close() = synchronized(leases) {
                        if (!released) {
                            released = true
                            try { super.close() } finally { decrement(readers, track.key) }
                        }
                    }
                }
            }
        }
    }

    /** Selected playback stays pinned while paused too, since VLC may reopen the file for seeking. */
    fun retain(key: String): AutoCloseable = synchronized(leases) {
        checkOpen()
        pins[key] = (pins[key] ?: 0) + 1
        var released = false
        AutoCloseable { synchronized(leases) {
            if (!released) { released = true; decrement(pins, key) }
        } }
    }
    private fun decrement(map: MutableMap<String, Int>, key: String) {
        val count = (map[key] ?: 1) - 1
        if (count <= 0) map.remove(key) else map[key] = count
    }

    @Synchronized fun delete(track: AudioTrack) {
        checkOpen()
        check(track.key !in transfers) { "전송 정리가 아직 끝나지 않았습니다." }
        synchronized(leases) {
            check(track.key !in readers && track.key !in pins) { "재생하거나 읽는 중인 곡입니다. 다른 곡을 선택한 뒤 삭제해 주세요." }
        }
        library.delete(track)
    }

    fun download(track: AudioTrack, source: RangeSource, cancelled: () -> Boolean, stream: (InputStream?) -> Unit) {
        synchronized(this) { checkOpen(); check(transfers.add(track.key)) { "이미 저장 중인 곡입니다." } }
        // Use exactly the source used for playback (including SharedRangeCache and ZIP extraction).
        val checked = object : RangeSource {
            override val length: Long get() = source.length.also { size ->
                if (size > 0 && usableSpace(directory) < size) throw IOException("저장 공간이 부족합니다.")
            }
            override fun open(offset: Long): InputStream = object : FilterInputStream(source.open(offset)) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    val count = super.read(bytes, off, len)
                    if (count > 0 && usableSpace(directory) < count) throw IOException("저장 공간이 부족합니다.")
                    return count
                }
            }
        }
        try { library.download(track, checked, cancelled, stream) }
        finally { synchronized(this) { transfers.remove(track.key) } }
    }

    @Synchronized fun usedBytes(): Long {
        checkOpen()
        return files().filter { it.isFile && it.name.matches(Regex("[a-f0-9]{64}\\.(?:[\\p{L}\\p{N}]{0,8}|part)")) }
            .sumOf { it.length() }
    }
    private fun files(): List<File> = Files.newDirectoryStream(directory.toPath()).use { paths -> paths.map { it.toFile() } }

    /** Changing location never moves/deletes existing songs. A restart opens the selected library. */
    fun reserveLocationChange(): Long { checkOpen(); return locationRequests.incrementAndGet() }
    fun isCurrentLocationChange(request: Long): Boolean = locationRequests.get() == request
    @Synchronized fun selectDirectoryForNextStart(parent: File, request: Long = reserveLocationChange()): File {
        checkOpen()
        return selectLibraryForNextStart(File(parent.canonicalFile, "SLmusic-offline"), request)
    }
    @Synchronized fun useDefaultDirectoryForNextStart(request: Long = reserveLocationChange()): File {
        checkOpen()
        return selectLibraryForNextStart(File(dataDir, "offline"), request)
    }
    private fun selectLibraryForNextStart(selected: File, request: Long): File {
        if (!isCurrentLocationChange(request)) return nextDirectory
        Files.createDirectories(selected.toPath())
        if (selected.canonicalFile != directory.canonicalFile) DirectoryLock.acquire(selected).use { }
        if (!isCurrentLocationChange(request)) return nextDirectory
        write(File(dataDir, "offline-location.json"), JSONObject().put("version", 1)
            .put("directory", selected.canonicalPath).toString().toByteArray(Charsets.UTF_8))
        nextDirectory = selected.canonicalFile
        return nextDirectory
    }

    private fun checkOpen() = check(!closed) { "오프라인 저장소가 닫혔습니다." }
    @Synchronized override fun close() {
        if (closed) return
        synchronized(leases) {
            check(readers.isEmpty() && pins.isEmpty() && transfers.isEmpty()) { "읽거나 저장 중인 오프라인 파일이 남아 있습니다." }
            closed = true
        }
        locks.asReversed().forEach { it.close() }
    }

    companion object {
        fun open(
            dataDir: File,
            read: (File) -> String = { it.readText(Charsets.UTF_8) },
            write: (File, ByteArray) -> Unit = { file, bytes -> atomicWrite(file, bytes) },
            quarantine: (File, File) -> Unit = { a, b -> Files.move(a.toPath(), b.toPath()); Unit },
            usableSpace: (File) -> Long = { it.usableSpace },
        ): DesktopOfflineStorage {
            Files.createDirectories(dataDir.toPath())
            val locks = mutableListOf<DirectoryLock>()
            try {
                locks += DirectoryLock.acquire(dataDir, ".offline-location.lock")
                val text = validatedJson(File(dataDir, "offline-location.json"), "{}", read, quarantine) {
                    val json = JSONObject(it)
                    if (json.length() > 0 && (json.getInt("version") != 1 || json.getString("directory").isBlank()))
                        throw JSONException("Invalid offline location")
                }
                val directory = JSONObject(text).optString("directory").takeIf { it.isNotBlank() }
                    ?.let(::File) ?: File(dataDir, "offline")
                if (!directory.isAbsolute) throw IOException("저장 위치는 절대 경로여야 합니다.")
                Files.createDirectories(directory.toPath())
                locks += DirectoryLock.acquire(directory)
                return DesktopOfflineStorage(directory.canonicalFile, dataDir, locks, read, write, quarantine, usableSpace)
            } catch (e: Exception) {
                locks.asReversed().forEach { runCatching { it.close() } }
                throw e
            }
        }
    }
}

private fun validatedJson(file: File, missing: String, read: (File) -> String,
    quarantine: (File, File) -> Unit, validate: (String) -> Unit): String {
    if (Files.notExists(file.toPath())) return missing
    val text = read(file) // I/O failures must never be mistaken for missing/corrupt JSON.
    try { validate(text) } catch (_: JSONException) {
        quarantine(file, File(file.parentFile, "${file.name}.broken-${System.currentTimeMillis()}-${System.nanoTime()}"))
        return missing
    }
    return text
}

private class DirectoryLock private constructor(private val channel: FileChannel, private val lock: FileLock) : AutoCloseable {
    override fun close() { try { lock.release() } finally { channel.close() } }
    companion object {
        fun acquire(directory: File, name: String = ".offline.lock"): DirectoryLock {
            val channel = FileChannel.open(File(directory.canonicalFile, name).toPath(), CREATE, WRITE)
            try {
                val lock = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
                return DirectoryLock(channel, lock ?: throw IOException("다른 SLmusic이 오프라인 저장소를 사용 중입니다."))
            } catch (e: Exception) { channel.close(); throw e }
        }
    }
}
