package com.siroloki.slmusic.data.source

import java.io.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 2026-11-03: one temporary byte store shared by playback and explicit downloads. */
class SharedRangeCache(private val directory: File, val blockBytes: Int = 1024 * 1024,
                       private val maxBytes: Long = 32L * 1024 * 1024,
                       private val maxEntries: Int = 64) : AutoCloseable {
    data class Stamp(val length: Long, val revision: String)
    private data class Validation(val reported: Stamp, val actual: Stamp, val source: RangeSource)
    class Cancellation(private val closeAsync: (() -> Unit) -> Unit = { it() }) {
        @Volatile var cancelled = false; private set
        private val stream = AtomicReference<InputStream?>()
        fun check() { if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException("미리 읽기 취소") }
        fun attach(input: InputStream) { stream.set(input); if (cancelled) { input.close(); check() } }
        fun detach(input: InputStream) { stream.compareAndSet(input, null) }
        fun cancel() { cancelled = true; stream.getAndSet(null)?.let { input -> closeAsync { runCatching { input.close() } } } }
    }
    private val lock = java.lang.Object()
    private val files = LinkedHashMap<String, File>(32, .75f, true)
    private data class Fill(val task: FutureTask<File>, val cancellation: Cancellation?)
    private val pending = ConcurrentHashMap<String, Fill>()
    private val slots = Semaphore(2)
    private val foreground = AtomicInteger()
    private val background = ThreadLocal<Cancellation?>()
    private val salt = UUID.randomUUID().toString()
    private var reserved = 0L
    private var reservedEntries = 0
    @Volatile private var closed = false
    @Volatile private var usable = directory.isDirectory || directory.mkdirs()
    private class StorageFailure(cause: IOException) : IOException(cause)
    private class SpeculationSkipped : InterruptedIOException("수정 시각 없는 원격 소스는 선행 캐시하지 않습니다.")
    private fun <T> disk(action: () -> T): T = try { action() } catch (e: IOException) { throw StorageFailure(e) }
    init {
        require(blockBytes > 0 && maxBytes >= 2L * blockBytes && maxEntries >= 2)
        // Only this cache's disposable files: permanent OfflineLibrary lives in filesDir/offline.
        directory.listFiles().orEmpty().filter { it.name.endsWith(".block") || it.name.endsWith(".part") }
            .forEach { if (!it.delete() && it.exists()) usable = false }
    }
    fun identity(vararg fields: Any?): String = digest(salt + fields.joinToString("") { "${it.toString().length}:$it" })
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
    fun source(identity: String, stamp: () -> Stamp?, factory: () -> RangeSource): RangeSource =
        source(identity, stamp, {}, factory)
    fun source(identity: String, stamp: () -> Stamp?, invalidate: () -> Unit,
               factory: () -> RangeSource): RangeSource = object : RangeSource {
        private val advertised = ThreadLocal<Stamp?>()
        private val direct by lazy(factory)
        @Volatile private var validated: Validation? = null
        private fun failed(error: IOException): IOException {
            // 2026-11-03: protocol failures expire directory metadata; user cancellation does not.
            if (error is SpeculationSkipped) return error
            if (background.get()?.cancelled == true || Thread.currentThread().isInterrupted) {
                return InterruptedIOException("미리 읽기 취소").also { it.initCause(error) }
            }
            validated = null; invalidate()
            return error
        }
        private fun metadata(): Stamp? {
            val reported = stamp()?.takeIf { it.length >= 0 && it.revision.isNotEmpty() } ?: return null
            validated?.takeIf { it.reported == reported }?.let { return it.actual }
            // Directory metadata identifies a revision; protocol HEAD/SMB/FTP length remains authoritative.
            val raw = factory()
            val size = raw.length
            if (size < 0) return null
            return Stamp(size, reported.revision).also { validated = Validation(reported, it, raw) }
        }
        override val length: Long get() = try { checkedLength() } catch (e: IOException) { throw failed(e) }
        private fun checkedLength(): Long {
            advertised.remove()
            val version = metadata(); advertised.set(version)
            if (version != null) return version.length
            if (background.get() != null) throw SpeculationSkipped()
            return direct.length
        }
        override fun open(offset: Long): InputStream = try { checkedOpen(offset) } catch (e: IOException) { throw failed(e) }
        private fun checkedOpen(offset: Long): InputStream {
            check(!closed)
            val token = background.get()
            token?.check()
            val version = metadata()
            val promised = advertised.get(); advertised.remove()
            if (version == null) {
                if (token != null) throw SpeculationSkipped()
                if (promised != null && direct.length != promised.length) throw IOException("원격 파일 크기가 변경되었습니다.")
                return direct.open(offset)
            }
            if (promised != null && version != promised) throw IOException("원격 파일 정보가 변경되었습니다. 다시 열어 주세요.")
            require(offset in 0..version.length)
            return object : InputStream() {
                private var position = offset
                private var ended = false
                private var upstream: InputStream? = null
                private var upstreamPosition = -1L
                private fun remote(at: Long): InputStream {
                    if (upstream != null && upstreamPosition == at) return upstream!!
                    if (upstream != null) {
                        upstream?.close(); upstream = null
                        if (metadata() != version) throw IOException("다시 여는 동안 원격 파일이 변경되었습니다.")
                    }
                    if (validated?.actual != version) throw IOException("원격 파일 정보가 변경되었습니다.")
                    val raw = validated?.takeIf { it.actual == version }?.source ?: factory()
                    if (raw.length != version.length) throw IOException("원격 파일 크기가 변경되었습니다.")
                    upstreamPosition = at
                    return object : FilterInputStream(raw.open(at)) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int =
                            super.read(b, off, len).also { if (it > 0) upstreamPosition += it }
                    }.also { upstream = it }
                }
                override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255 }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    require(off >= 0 && len >= 0 && off <= b.size - len)
                    check(!ended)
                    if (len == 0) return 0
                    token?.check()
                    if (position == version.length) return -1
                    if (token == null) foreground.incrementAndGet()
                    try {
                        while (true) {
                            token?.check()
                            if (!usable) {
                                if (token != null) throw IOException("임시 저장소 없이 선행 읽기하지 않습니다.")
                                val n = remote(position).read(b, off, minOf(len.toLong(), version.length - position).toInt())
                                if (n < 0) throw EOFException("원격 파일이 짧게 끝났습니다.")
                                position += n; return n
                            }
                            if (token != null && foreground.get() > 0) { Thread.sleep(5); continue }
                            val index = position / blockBytes
                            val key = digest("$identity|${version.length}|${version.revision.length}:${version.revision}|$index")
                            val count = try { synchronized(lock) {
                                files[key]?.takeIf { it.isFile }?.let { file ->
                                    if (file.length() != minOf(blockBytes.toLong(), version.length - index * blockBytes)) {
                                        files.remove(key)
                                        if (!file.delete() && file.exists()) usable = false
                                        return@let null
                                    }
                                    disk { RandomAccessFile(file, "r").use { input ->
                                        input.seek(position % blockBytes)
                                        input.read(b, off, minOf(len.toLong(), file.length() - position % blockBytes).toInt())
                                    } }
                                }
                            } } catch (_: StorageFailure) { usable = false; continue }
                            if (count != null && count > 0) { position += count; return count }
                            try { fetch(key, index * blockBytes, minOf(blockBytes.toLong(), version.length - index * blockBytes), ::remote, token) }
                            catch (e: StorageFailure) { usable = false; if (token != null) throw e }
                        }
                    } catch (e: IOException) { throw failed(e) }
                    finally { if (token == null) foreground.decrementAndGet() }
                }
                override fun close() { ended = true; upstream?.close(); upstream = null }
            }
        }
    }
    private fun fetch(key: String, offset: Long, size: Long, remote: (Long) -> InputStream, token: Cancellation?) {
        val task = FutureTask<File> {
            slots.acquire()
            var held = false
            val part = File(directory, "$key-${UUID.randomUUID()}.part")
            try {
                token?.check(); check(!closed)
                synchronized(lock) {
                    files[key]?.takeIf { it.isFile }?.let { return@FutureTask it }
                    while (files.values.sumOf { it.length() } + reserved + size > maxBytes || files.size + reservedEntries >= maxEntries) {
                        if (files.isEmpty()) { token?.check(); lock.wait(10); continue }
                        val old = files.entries.iterator().next()
                        if (!old.value.delete() && old.value.exists()) throw StorageFailure(IOException("임시 캐시 정리 실패"))
                        files.remove(old.key)
                    }
                    reserved += size; reservedEntries++; held = true
                }
                remote(offset).let { input ->
                    token?.attach(input)
                    try {
                        val output = disk { part.outputStream() }
                        try {
                            val buffer = ByteArray(minOf(blockBytes, 65536)); var remaining = size
                            while (remaining > 0) {
                                token?.check()
                                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                if (n < 0) throw EOFException("원격 캐시 구간이 짧게 끝났습니다.")
                                if (n == 0) continue
                                disk { output.write(buffer, 0, n) }; remaining -= n
                            }
                        } finally { disk { output.close() } }
                    } finally { token?.detach(input) }
                }
                synchronized(lock) {
                    token?.check(); check(!closed)
                    val file = File(directory, "$key.block")
                    if (!part.renameTo(file)) throw StorageFailure(IOException("임시 캐시 저장 실패"))
                    reserved -= size; reservedEntries--; held = false
                    files[key] = file
                    file
                }
            } finally {
                part.delete()
                synchronized(lock) { if (held) { reserved -= size; reservedEntries-- }; lock.notifyAll() }
                slots.release()
            }
        }
        val fill = Fill(task, token)
        val existing = pending.putIfAbsent(key, fill)
        if (existing == null) {
            try { task.run(); task.get() }
            catch (e: ExecutionException) { throw (e.cause as? IOException ?: IOException("임시 캐시 읽기 실패", e.cause)) }
            finally { pending.remove(key, fill) }
        } else {
            try {
                while (true) {
                    if (token == null && existing.cancellation?.cancelled == true) { pending.remove(key, existing); return }
                    try { existing.task.get(50, TimeUnit.MILLISECONDS); break } catch (_: TimeoutException) { token?.check() }
                }
            }
            catch (e: ExecutionException) {
                // A cancelled speculative owner must not cancel a foreground reader of the same block.
                if (token == null && existing.cancellation?.cancelled == true) { pending.remove(key, existing); return }
                throw (e.cause as? IOException ?: IOException("임시 캐시 읽기 실패", e.cause))
            }
        }
    }
    fun prefetch(source: RangeSource, limit: Long = blockBytes.toLong(), cancel: Cancellation = Cancellation()) {
        prefetch({ source }, limit, cancel)
    }
    fun prefetch(source: () -> RangeSource, limit: Long = blockBytes.toLong(), cancel: Cancellation = Cancellation()) {
        require(limit >= 0)
        if (!usable) throw IOException("임시 저장소 없이 선행 읽기하지 않습니다.")
        background.set(cancel)
        // 2026-11-03: ZIP indexing during source resolution needs the same priority and cancellation token.
        try { cancel.check(); val resolved = source(); cancel.check(); val size = resolved.length; resolved.open().use { input ->
            val buffer = ByteArray(minOf(blockBytes, 65536)); var remaining = minOf(limit, size)
            while (remaining > 0) { cancel.check(); val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt()); if (n < 0) break; remaining -= n }
        } } finally { background.remove() }
    }
    fun bytesOnDisk(): Long = synchronized(lock) { directory.listFiles().orEmpty().sumOf { it.length() } }
    override fun close() { closed = true; synchronized(lock) { files.values.forEach { it.delete() }; files.clear(); lock.notifyAll() } }
}

/** One speculative worker; a promoted next track may finish its block before the new next is fetched. */
class NextReadAhead(private val cache: SharedRangeCache) : AutoCloseable {
    private data class Task(val key: String, val source: () -> RangeSource,
                            val cancellation: SharedRangeCache.Cancellation)
    private val monitor = java.lang.Object()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "next-read-ahead").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val closer = Executors.newSingleThreadExecutor { r -> Thread(r, "read-ahead-close").apply { isDaemon = true } }
    private var desired: Task? = null
    private var running: Task? = null
    private var selected: String? = null
    private var current: String? = null
    private var stopped = false
    init { worker.execute { try {
        while (true) {
            val task = synchronized(monitor) {
                while (desired == null && !stopped) monitor.wait()
                if (stopped) return@execute
                desired!!.also { desired = null; running = it }
            }
            try { cache.prefetch(task.source, cancel = task.cancellation) }
            catch (_: Exception) { /* Speculation never fails current playback. */ }
            finally { synchronized(monitor) { if (running === task) running = null } }
        }
    } catch (_: InterruptedException) { Thread.currentThread().interrupt() } } }
    fun current(key: String?) = synchronized(monitor) {
        current = key
        if (running?.key != key) running?.cancellation?.cancel()
    }
    fun select(key: String?, source: () -> RangeSource = { error("No next source") }) = synchronized(monitor) {
        if (stopped || selected == key) return@synchronized
        selected = key
        desired?.cancellation?.cancel()
        if (running?.key != current && running?.key != key) running?.cancellation?.cancel()
        desired = key?.let { Task(it, source, SharedRangeCache.Cancellation { close -> closer.execute(close) }) }
        monitor.notifyAll()
    }
    fun cancel() = synchronized(monitor) { selected = null; desired = null; running?.cancellation?.cancel() }
    override fun close() {
        synchronized(monitor) { stopped = true; cancel(); monitor.notifyAll() }
        worker.shutdownNow(); closer.shutdown()
    }
}
