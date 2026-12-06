package com.siroloki.slmusic.data.source

import com.siroloki.slmusic.data.zip.ZipBoundedInputStream
import com.siroloki.slmusic.data.zip.ZipEntryInfo
import com.siroloki.slmusic.data.zip.ZipStreamCache
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32

class ZipStreamResource(
    private val source: RangeSource,
    private val entry: ZipEntryInfo,
    private val cache: ZipStreamCache
) : RangeSource {
    override val length: Long get() = entry.uncompressedSize

    // 2026-11-03: speculation must warm compressed bytes without starting the full-entry inflate worker.
    internal fun compressedPrefix(blockBytes: Int): RangeSource {
        val start = entry.dataOffset
        val count = minOf(entry.compressedSize, blockBytes - start % blockBytes)
        return object : RangeSource {
            override val length = count
            override fun open(offset: Long): InputStream {
                require(offset in 0..count)
                return ZipBoundedInputStream(source.open(start + offset), count - offset)
            }
        }
    }

    override fun open(offset: Long): InputStream {
        if (entry.isDirectory) throw IOException("Cannot stream a ZIP directory")
        if (offset < 0 || offset > length) throw IOException("ZIP stream offset is outside entry")
        if (offset == length && entry.compressionMethod == 0) return ByteArrayInputStream(ByteArray(0))
        return when (entry.compressionMethod) {
            0 -> {
                val input = ZipBoundedInputStream(source.open(entry.dataOffset + offset), length - offset)
                if (offset == 0L) CheckedStoredStream(input, entry.crc32) else input
            }
            8 -> cache.open(source, entry, offset)
            else -> throw IOException("Unsupported ZIP compression method")
        }
    }

    private class CheckedStoredStream(private val input: InputStream, private val expectedCrc: Long) : InputStream() {
        private val crc = CRC32()
        override fun read(): Int {
            val value = input.read()
            if (value >= 0) crc.update(value) else verify()
            return value
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val count = input.read(bytes, offset, length)
            if (count > 0) crc.update(bytes, offset, count) else if (count < 0) verify()
            return count
        }
        private fun verify() { if (crc.value != expectedCrc) throw IOException("Stored ZIP entry CRC verification failed") }
        override fun close() = input.close()
    }
}
