package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import java.io.*
import java.security.MessageDigest

/** App files (rather than Android's disposable cache) preserve lyrics and offsets offline. */
class LyricsStorage private constructor(private val directory: File, private val now: () -> Long,
                                        private val fileAccess: FileAccess?) {
    constructor(directory: File, now: () -> Long = System::currentTimeMillis) : this(directory, now, null)
    constructor(directory: File, fileAccess: FileAccess, now: () -> Long = System::currentTimeMillis) :
        this(directory, now, fileAccess)
    /** 플랫폼별 파일 보호만 주입한다. Android의 기본 저장·조회 동작은 그대로 유지한다. */
    interface FileAccess {
        fun beforeRead(file: File)
        /** 검사부터 스트림을 닫을 때까지 플랫폼 잠금을 유지할 수 있다. */
        fun <T> read(file: File, action: () -> T): T {
            beforeRead(file)
            return action()
        }
        fun write(file: File, bytes: ByteArray)
    }
    data class Cached(val lines: List<LyricLine>, val source: String = "", val refreshRequired: Boolean = false)
    private fun file(kind: String, key: String) = File(directory, "$kind-${digest(key)}")
    private fun digest(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    fun queryKey(query: LyricsQuery) = listOf(query.artist, query.title, query.album, query.durationMs.toString()).joinToString("") { "${it.length}:$it" }

    @Synchronized fun read(query: LyricsQuery): Cached? = runCatching {
        val file = file("lyrics", queryKey(query))
        readFile(file) {
            if (file.length() !in 1..MAX_BYTES.toLong()) return@readFile null
            DataInputStream(file.inputStream().buffered()).use { input ->
                val version = input.readInt()
                if (version !in 1..3) return@readFile null
                val expires = input.readLong()
                val source = if (version >= 2) input.readUTF() else ""
                val count = input.readInt()
                if (count !in 0..20_000) return@readFile null
                // 2026-11-02: the old matcher could cache a false miss for decorated filenames.
                if (version == 1 && count == 0) return@readFile null
                val expired = expires != Long.MAX_VALUE && now() >= expires
                if (count == 0 && expired) return@readFile null
                val lines = List(count) {
                    val time = input.readLong()
                    val length = input.readInt()
                    require(length in 0..MAX_BYTES && length <= input.available())
                    val bytes = ByteArray(length).also { input.readFully(it) }
                    LyricLine(time, bytes.toString(Charsets.UTF_8))
                }
                Cached(lines, source, (version < 3 || expired) && !LyricsResult(lines).timed)
            }
        }
    }.getOrNull()

    @Synchronized fun write(query: LyricsQuery, lines: List<LyricLine>, source: String = "") {
        runCatching {
            if (lines.size > 20_000) return
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { output ->
                output.writeInt(3)
                output.writeLong(if (!LyricsResult(lines).timed) now() + MISSING_TTL_MS else Long.MAX_VALUE)
                output.writeUTF(source.take(100))
                output.writeInt(lines.size)
                lines.forEach {
                    val text = it.text.toByteArray(Charsets.UTF_8)
                    // Expanded multi-timestamp LRC rows can greatly exceed the HTTP body size.
                    if (text.size > MAX_BYTES - 12 || bytes.size() > MAX_BYTES - 12 - text.size) return
                    output.writeLong(it.timeMs); output.writeInt(text.size); output.write(text)
                }
            }
            if (bytes.size() <= MAX_BYTES) atomicWrite(file("lyrics", queryKey(query)), bytes.toByteArray())
        }
    }
    @Synchronized fun offset(songKey: String, strict: Boolean = false): Long {
        val result = runCatching {
            val file = file("offset", songKey)
            readFile(file) {
                if (strict && !file.exists()) 0L else DataInputStream(file.inputStream()).use { it.readLong() }
            }
        }
        // Android는 기존과 같이 실패 시 0. Windows는 실패를 구분해 조절을 막고 원본을 보존한다.
        return if (strict) result.getOrThrow() else result.getOrDefault(0L)
    }

    @Synchronized fun setOffset(songKey: String, offsetMs: Long): Boolean = runCatching {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.writeLong(offsetMs) }
        atomicWrite(file("offset", songKey), bytes.toByteArray())
    }.isSuccess

    private fun <T> readFile(file: File, action: () -> T): T =
        if (fileAccess != null) fileAccess.read(file, action) else action()

    private fun atomicWrite(destination: File, bytes: ByteArray) {
        fileAccess?.let { it.write(destination, bytes); return }
        check(directory.isDirectory || directory.mkdirs())
        val pending = File(directory, destination.name + ".pending")
        try {
            FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
            check(pending.renameTo(destination))
        } finally { pending.delete() }
    }
    companion object {
        const val MISSING_TTL_MS = 15 * 60 * 1000L
        private const val MAX_BYTES = 4 * 1024 * 1024
    }
}
