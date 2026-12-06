package com.siroloki.slmusic.data.zip

import com.siroloki.slmusic.data.source.RangeSource
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.concurrent.thread

class ZipStreamCache(private val directory: File, private val maxBytes: Long = 100L * 1024 * 1024) : Closeable {
    private class Key(val source: RangeSource, val offset: Long) {
        override fun equals(other: Any?) = other is Key && source === other.source && offset == other.offset
        override fun hashCode() = 31 * System.identityHashCode(source) + offset.hashCode()
    }
    private class State(val key: Key, val entry: ZipEntryInfo, val file: File,
                        val lease: RandomAccessFile, val leaseLock: FileLock) {
        var available = 0L
        var readers = 0
        var working = true
        var failure: IOException? = null
        var touched = 0L
        var input: InputStream? = null
        var worker: Thread? = null
    }
    private val monitor = Object()
    private val states = LinkedHashMap<Key, State>()
    private var reserved = 0L
    private var clock = 0L
    private var closed = false

    init {
        require(maxBytes > 0) { "ZIP cache limit must be positive" }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create ZIP cache directory")
        synchronized(FILE_MONITOR) {
            directory.listFiles { file -> file.name.startsWith("slmusic-zip-") && file.name.endsWith(".tmp") }?.forEach { file ->
                if (file.canonicalPath in ACTIVE_FILES) return@forEach
                try {
                    val leaseFile = File(file.path + ".lock")
                    RandomAccessFile(leaseFile, "rw").use { handle ->
                        handle.channel.tryLock()?.use { file.delete(); leaseFile.delete() }
                    }
                } catch (_: OverlappingFileLockException) { } catch (_: IOException) { }
            }
        }
    }

    internal fun open(source: RangeSource, entry: ZipEntryInfo, offset: Long): InputStream {
        synchronized(monitor) { if (closed) throw IOException("ZIP cache is closed") }
        // A large DSD track must remain playable without exceeding the disk budget; distant seeks re-inflate its prefix.
        if (entry.uncompressedSize > maxBytes) return openUncachedZipEntry(source, entry, offset)
        val cached = synchronized(monitor) {
            if (closed) throw IOException("ZIP cache is closed")
            val key = Key(source, entry.localHeaderOffset)
            var state = states[key]
            if (state == null) {
                while (entry.uncompressedSize > maxBytes - reserved) {
                    val candidate = states.values.filter { !it.working && it.readers == 0 }.minByOrNull { it.touched }
                        // 2026-11-01: overlapping VLC ranges must not make the next track unplayable.
                        ?: return@synchronized null
                    remove(candidate)
                }
                state = createState(key, entry)
                states[key] = state
                reserved += entry.uncompressedSize
                val created = state
                state.worker = thread(name = "SLmusic-ZIP", isDaemon = true) { inflate(created) }
            }
            state.failure?.let { throw IOException("ZIP decompression failed", it) }
            state.readers++
            state.touched = ++clock
            try { CacheInputStream(state, offset) } catch (e: IOException) { release(state); throw e }
        }
        return cached ?: openUncachedZipEntry(source, entry, offset)
    }

    private fun createState(key: Key, entry: ZipEntryInfo): State = synchronized(FILE_MONITOR) {
        val file = File.createTempFile("slmusic-zip-", ".tmp", directory)
        var lease: RandomAccessFile? = null
        try {
            lease = RandomAccessFile(File(file.path + ".lock"), "rw")
            State(key, entry, file, lease, lease.channel.lock()).also { ACTIVE_FILES.add(file.canonicalPath) }
        } catch (e: Exception) { lease?.close(); file.delete(); File(file.path + ".lock").delete(); throw e }
    }

    private fun inflate(state: State) {
        val inflater = Inflater(true)
        try {
            val input = ZipBoundedInputStream(state.key.source.open(state.entry.dataOffset), state.entry.compressedSize)
            synchronized(monitor) {
                if (closed) { input.close(); throw IOException("ZIP cache is closed") }
                state.input = input
            }
            InflaterInputStream(input, inflater, 32768).use { decompressed ->
                RandomAccessFile(state.file, "rw").use { file ->
                    val crc = CRC32()
                    val bytes = ByteArray(32768)
                    var written = 0L
                    while (true) {
                        val count = decompressed.read(bytes)
                        if (count < 0) break
                        if (count == 0) continue
                        if (count.toLong() > state.entry.uncompressedSize - written) throw IOException("ZIP entry exceeds declared size")
                        file.write(bytes, 0, count)
                        crc.update(bytes, 0, count)
                        written += count
                        synchronized(monitor) {
                            if (closed) throw IOException("ZIP cache is closed")
                            state.available = written
                            monitor.notifyAll()
                        }
                    }
                    if (!inflater.finished() || inflater.bytesRead != state.entry.compressedSize || written != state.entry.uncompressedSize || crc.value != state.entry.crc32) throw IOException("ZIP entry size or CRC verification failed")
                }
            }
        } catch (e: Exception) {
            synchronized(monitor) { state.failure = if (e is IOException) e else IOException("ZIP decompression failed", e) }
        } finally {
            inflater.end()
            synchronized(monitor) {
                state.input = null
                state.working = false
                state.touched = ++clock
                if ((state.failure != null || closed) && state.readers == 0) remove(state)
                monitor.notifyAll()
            }
        }
    }

    private fun remove(state: State) {
        if (states.remove(state.key) != null) {
            reserved -= state.entry.uncompressedSize
            synchronized(FILE_MONITOR) {
                ACTIVE_FILES.remove(state.file.canonicalPath)
                try { state.leaseLock.release() } catch (_: IOException) { }
                try { state.lease.close() } catch (_: IOException) { }
                state.file.delete()
                File(state.file.path + ".lock").delete()
            }
        }
    }

    private fun release(state: State) {
        state.readers--
        state.touched = ++clock
        if ((closed || state.failure != null) && !state.working && state.readers == 0) remove(state)
        monitor.notifyAll()
    }

    private inner class CacheInputStream(private val state: State, private var position: Long) : InputStream() {
        private val file = RandomAccessFile(state.file, "r")
        private var streamClosed = false
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
            synchronized(monitor) {
                if (length == 0) return 0
                while (true) {
                    if (streamClosed) throw IOException("ZIP stream is closed")
                    if (closed) throw IOException("ZIP cache is closed")
                    state.failure?.let { throw IOException("ZIP decompression failed", it) }
                    if (position < state.available) {
                        val amount = minOf(length.toLong(), state.available - position).toInt()
                        file.seek(position)
                        file.readFully(bytes, offset, amount)
                        position += amount
                        return amount
                    }
                    if (!state.working) return -1
                    try { monitor.wait() } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Interrupted waiting for ZIP data").also { it.initCause(e) }
                    }
                }
            }
        }
        override fun skip(amount: Long): Long = synchronized(monitor) {
            if (streamClosed) throw IOException("ZIP stream is closed")
            val skipped = minOf(maxOf(0, amount), state.entry.uncompressedSize - position)
            position += skipped
            skipped
        }
        override fun available(): Int = synchronized(monitor) {
            minOf(Int.MAX_VALUE.toLong(), maxOf(0, state.available - position)).toInt()
        }
        override fun close() = synchronized(monitor) {
            if (!streamClosed) {
                streamClosed = true
                try { file.close() } finally { release(state) }
            }
        }
    }

    override fun close() {
        val inputs: List<InputStream>
        synchronized(monitor) {
            if (closed) return
            closed = true
            inputs = states.values.mapNotNull { it.input }
            states.values.toList().forEach { state ->
                state.failure = IOException("ZIP cache is closed")
                state.worker?.interrupt()
                if (!state.working && state.readers == 0) remove(state)
            }
            monitor.notifyAll()
        }
        inputs.forEach { try { it.close() } catch (_: IOException) { } }
    }

    private companion object {
        val FILE_MONITOR = Any()
        val ACTIVE_FILES = HashSet<String>()
    }
}
