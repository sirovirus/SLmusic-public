package com.siroloki.slmusic.domain.player

import com.siroloki.slmusic.data.prefs.atomicText
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class ArtworkRepository(private val directory: File, private val now: () -> Long = System::currentTimeMillis) {
    private val mutex = Mutex()
    private fun file(key: String) = File(directory, MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .joinToString("") { "%02x".format(it) } + ".json")
    private fun cached(key: String): Pair<Boolean, ByteArray?> {
        return runCatching {
            val o = JSONObject(file(key).readText()); val expires = o.getLong("expires")
            if (expires <= now()) false to null else true to o.optString("data").takeIf { it.isNotEmpty() }
                ?.let { java.util.Base64.getDecoder().decode(it) }
        }.getOrDefault(false to null)
    }
    private fun save(key: String, data: ByteArray?) {
        atomicText(file(key), JSONObject().put("expires", now() + if (data == null) 86400000L else 30L * 86400000)
            .put("data", data?.let { java.util.Base64.getEncoder().encodeToString(it) }.orEmpty()).toString())
    }
    // 2026-11-02: a cached online hit/miss must never hide newly available higher-priority art.
    suspend fun load(key: String, albumKey: String, embedded: ByteArray?, folder: suspend () -> ByteArray?,
        online: suspend () -> ByteArray?): ByteArray? = mutex.withLock {
        if (embedded != null) { save("embedded:$key", embedded); return@withLock embedded }
        cached("embedded:$key").second?.let { return@withLock it }
        val local = cached("folder:$key").let { (hit, value) -> if (hit) value else {
            try { folder().also { save("folder:$key", it) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        } }
        if (local != null) return@withLock local
        val remote = cached("online:$albumKey")
        if (remote.first) remote.second else online().also { save("online:$albumKey", it) }
    }
}
