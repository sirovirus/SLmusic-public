package com.siroloki.slmusic.data.zip

import com.siroloki.slmusic.data.source.RangeSource
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

internal fun openUncachedZipEntry(source: RangeSource, entry: ZipEntryInfo, offset: Long): InputStream {
    val input = CheckedInflaterStream(ZipBoundedInputStream(source.open(entry.dataOffset), entry.compressedSize), entry)
    try {
        val buffer = ByteArray(32768)
        var remaining = offset
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IOException("ZIP entry ended before requested offset")
            remaining -= count
        }
        return input
    } catch (e: Exception) { input.close(); throw e }
}

private class CheckedInflaterStream(raw: InputStream, private val entry: ZipEntryInfo) : InputStream() {
    private val inflater = Inflater(true)
    private val input = InflaterInputStream(raw, inflater, 32768)
    private val crc = CRC32()
    private var written = 0L
    private var closed = false
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
    }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IOException("ZIP stream is closed")
        val count = input.read(bytes, offset, length)
        if (count > 0) {
            if (count.toLong() > entry.uncompressedSize - written) throw IOException("ZIP entry exceeds declared size")
            crc.update(bytes, offset, count)
            written += count
        } else if (count < 0) {
            if (!inflater.finished() || inflater.bytesRead != entry.compressedSize || written != entry.uncompressedSize || crc.value != entry.crc32) throw IOException("ZIP entry size or CRC verification failed")
        }
        return count
    }
    override fun close() {
        if (!closed) {
            closed = true
            try { input.close() } finally { inflater.end() }
        }
    }
}
