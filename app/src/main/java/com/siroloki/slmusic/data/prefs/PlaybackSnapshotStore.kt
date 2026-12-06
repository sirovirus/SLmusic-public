package com.siroloki.slmusic.data.prefs

import com.siroloki.slmusic.data.model.AudioTrack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

// 2026-11-02: queue, selection and position must survive as one atomic generation.
data class PlaybackSnapshot(val tracks: List<AudioTrack>, val index: Int, val positionMs: Long) {
    val current get() = tracks.getOrNull(index)
    val playing get() = false
    fun normalized(): PlaybackSnapshot = if (tracks.isEmpty()) copy(index = -1, positionMs = 0)
        else copy(index = index.coerceIn(tracks.indices), positionMs = positionMs.coerceAtLeast(0).let {
            tracks[index.coerceIn(tracks.indices)].durationMs.takeIf { d -> d > 0 }?.let { d -> it.coerceAtMost(d) } ?: it
        })
}

object TrackJson {
    fun encode(t: AudioTrack) = JSONObject().put("key", t.key).put("server", t.serverId).put("path", t.path)
        .put("title", t.title).put("artist", t.artist).put("duration", t.durationMs)
    fun decode(o: JSONObject) = AudioTrack(o.getString("key"), o.getLong("server"), o.getString("path"),
        o.getString("title"), o.optString("artist"), o.optLong("duration"))
}

fun atomicText(file: File, text: String) {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile, file.name + ".tmp")
    FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
    check(temp.renameTo(file)) { "저장 파일 교체 실패" }
}

class PlaybackSnapshotStore(private val file: File) {
    private var revision = -1L
    @Synchronized fun save(value: PlaybackSnapshot, sequence: Long) {
        if (sequence < revision) return
        val s = value.normalized()
        atomicText(file, JSONObject().put("version", 1).put("tracks", JSONArray(s.tracks.map(TrackJson::encode)))
            .put("index", s.index).put("position", s.positionMs).toString())
        revision = sequence
    }
    @Synchronized fun read(): PlaybackSnapshot? = runCatching {
        val o = JSONObject(file.readText()); require(o.getInt("version") == 1)
        val a = o.getJSONArray("tracks")
        PlaybackSnapshot((0 until a.length()).map { TrackJson.decode(a.getJSONObject(it)) },
            o.getInt("index"), o.getLong("position")).normalized()
    }.getOrNull()
}
