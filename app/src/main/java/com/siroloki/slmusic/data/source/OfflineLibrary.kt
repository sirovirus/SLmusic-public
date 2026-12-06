package com.siroloki.slmusic.data.source

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.prefs.TrackJson
import com.siroloki.slmusic.data.prefs.atomicText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest

data class DownloadEntry(val track: AudioTrack, val status: String = "대기", val bytes: Long = 0,
    val total: Long = -1, val error: String = "", val folder: Boolean = false)

// 2026-11-02: only a fully copied, length-checked file is eligible for offline playback.
class OfflineLibrary(
    val directory: File,
    // Desktop supplies its atomic writer and a strictly validated registry snapshot.
    // Android keeps the original read/write implementation through these defaults.
    private val writeRegistry: (File, String) -> Unit = ::atomicText,
    private val readRegistry: (File) -> String = { it.readText() },
    private val commitFile: (File, File) -> Unit = { from, to -> check(from.renameTo(to)) { "다운로드 저장 실패" } },
) {
    private val registry = File(directory, "downloads.json")
    private val mutable = MutableStateFlow<List<DownloadEntry>>(emptyList())
    val entries = mutable.asStateFlow()
    init {
        directory.mkdirs()
        mutable.value = runCatching {
            val a = JSONArray(readRegistry(registry))
            (0 until a.length()).map { i -> a.getJSONObject(i).let { o ->
                val t = TrackJson.decode(o.getJSONObject("track"))
                val status = o.getString("status")
                DownloadEntry(t, if (status in setOf("대기", "다운로드 중", "폴더 탐색 중")) "중단" else status,
                    o.optLong("bytes"), o.optLong("total", -1), o.optString("error"), o.optBoolean("folder"))
            } }
        }.getOrDefault(emptyList())
    }
    private fun id(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .joinToString("") { "%02x".format(it) }
    fun file(track: AudioTrack) = File(directory, id(track.key) + "." + track.title.substringAfterLast('.', "audio").filter { it.isLetterOrDigit() }.take(8))
    private fun part(track: AudioTrack) = File(directory, id(track.key) + ".part")
    @Synchronized fun local(track: AudioTrack): File? = mutable.value.firstOrNull { it.track.key == track.key && it.status == "완료" }
        ?.let { file(it.track).takeIf { f -> f.isFile && f.length() == it.bytes } }
    fun usedBytes() = directory.listFiles().orEmpty().filter { it.isFile && it != registry && !it.name.endsWith(".tmp") }.sumOf { it.length() }
    @Synchronized fun update(entry: DownloadEntry, persist: Boolean = true) {
        val values = mutable.value.toMutableList(); val i = values.indexOfFirst { it.track.key == entry.track.key }
        if (i < 0) values += entry else values[i] = entry
        if (persist) save(values)
        mutable.value = values
    }
    private fun save(values: List<DownloadEntry>) = writeRegistry(registry, JSONArray(values.map {
        JSONObject().put("track", TrackJson.encode(it.track)).put("status", it.status).put("bytes", it.bytes)
            .put("total", it.total).put("error", it.error).put("folder", it.folder)
    }).toString())
    @Synchronized fun delete(track: AudioTrack) {
        check(!file(track).exists() || file(track).delete()) { "저장 파일 삭제 실패" }
        check(!part(track).exists() || part(track).delete()) { "임시 파일 삭제 실패" }
        val values = mutable.value.filterNot { it.track.key == track.key }; save(values); mutable.value = values
    }
    fun download(track: AudioTrack, source: RangeSource, cancelled: () -> Boolean, stream: (java.io.InputStream?) -> Unit = {}) {
        var bytes = 0L
        var total = -1L
        try {
            if (cancelled()) throw InterruptedIOException("취소")
            total = source.length
            require(total != 0L) { "빈 오디오 파일" }
            update(DownloadEntry(track, "다운로드 중", total = total))
            source.open().use { input ->
                stream(input)
                part(track).outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024); var last = 0L
                    while (true) {
                        if (cancelled()) throw InterruptedIOException("취소")
                        val count = input.read(buffer); if (count < 0) break
                        output.write(buffer, 0, count); bytes += count
                        if (bytes - last >= 256 * 1024) { last = bytes; update(DownloadEntry(track, "다운로드 중", bytes, total), false) }
                    }
                    output.fd.sync()
                }
            }
            if (cancelled()) throw InterruptedIOException("취소")
            check(bytes > 0 && (total < 0 || bytes == total)) { "파일 길이 불일치: $bytes / $total" }
            synchronized(this) {
                if (cancelled()) throw InterruptedIOException("취소")
                commitFile(part(track), file(track))
                update(DownloadEntry(track, "완료", bytes, bytes))
            }
        } catch (e: Exception) {
            part(track).delete()
            update(DownloadEntry(track, if (cancelled()) "취소" else "실패", 0, total,
                if (cancelled()) "" else com.siroloki.slmusic.data.log.AppLog.redact(e.message ?: "다운로드 실패")))
        } finally { stream(null) }
    }
}
