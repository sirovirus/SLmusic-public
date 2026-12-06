package com.siroloki.slmusic.data.zip

import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.data.log.AppLog
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32

class ZipArchiveParser(private val source: RangeSource) {
    fun entries(): List<ZipEntryInfo> {
        val size = source.length
        if (size < 22) throw IOException("ZIP end record is missing")
        val tailOffset = maxOf(0L, size - 65557)
        val tail = readRange(tailOffset, (size - tailOffset).toInt())
        val end = (tail.size - 22 downTo 0).firstOrNull {
            u32(tail, it) == 0x06054b50L && it + 22 + u16(tail, it + 20) == tail.size
        } ?: throw IOException("ZIP end record is missing or truncated")
        if (u16(tail, end + 4) != 0 || u16(tail, end + 6) != 0) throw IOException("Split ZIP archives are unsupported")
        var count = u16(tail, end + 10).toLong()
        var directorySize = u32(tail, end + 12)
        var directoryOffset = u32(tail, end + 16)
        var directoryEnd = tailOffset + end
        if (count == 65535L || directorySize == 0xffffffffL || directoryOffset == 0xffffffffL) {
            val locatorOffset = directoryEnd - 20
            val locator = readRange(locatorOffset, 20)
            if (u32(locator, 0) != 0x07064b50L || u32(locator, 4) != 0L || u32(locator, 16) != 1L) throw IOException("Invalid ZIP64 locator")
            val zip64Offset = u64(locator, 8)
            val zip64 = readRange(zip64Offset, 56)
            if (u32(zip64, 0) != 0x06064b50L || u64(zip64, 4) < 44L || u32(zip64, 16) != 0L || u32(zip64, 20) != 0L) throw IOException("Invalid ZIP64 end record")
            if (zip64Offset > locatorOffset - 56L || u64(zip64, 4) > locatorOffset - zip64Offset - 12L) throw IOException("Truncated ZIP64 end record")
            if (u64(zip64, 24) != u64(zip64, 32)) throw IOException("Split ZIP64 archives are unsupported")
            count = u64(zip64, 32)
            directorySize = u64(zip64, 40)
            directoryOffset = u64(zip64, 48)
            directoryEnd = zip64Offset
        } else if (u16(tail, end + 8).toLong() != count) throw IOException("Split ZIP archives are unsupported")
        if (count > 100000 || directorySize > 64L * 1024 * 1024 || directoryOffset > directoryEnd || directorySize > directoryEnd - directoryOffset) throw IOException("ZIP directory exceeds safe limits")
        val result = ArrayList<ZipEntryInfo>(count.toInt())
        ZipBoundedInputStream(source.open(directoryOffset), directorySize).use { directory ->
            repeat(count.toInt()) {
                val header = directory.readExactly(46)
                if (u32(header, 0) != 0x02014b50L) throw IOException("Invalid ZIP directory header")
                val flags = u16(header, 8)
                val method = u16(header, 10)
                if (flags and 0x2041 != 0) throw IOException("Encrypted ZIP entries are unsupported")
                if (method != 0 && method != 8) throw IOException("Unsupported ZIP compression method: $method")
                val nameBytes = directory.readExactly(u16(header, 28))
                val extra = directory.readExactly(u16(header, 30))
                directory.readExactly(u16(header, 32))
                var compressed = u32(header, 20)
                var uncompressed = u32(header, 24)
                var localOffset = u32(header, 42)
                var disk = u16(header, 34).toLong()
                val zip64 = extraField(extra, 1)
                var cursor = 0
                fun next64(): Long {
                    val bytes = zip64 ?: throw IOException("ZIP64 entry metadata is missing")
                    if (cursor + 8 > bytes.size) throw IOException("Truncated ZIP64 entry metadata")
                    return u64(bytes, cursor).also { cursor += 8 }
                }
                if (uncompressed == 0xffffffffL) uncompressed = next64()
                if (compressed == 0xffffffffL) compressed = next64()
                if (localOffset == 0xffffffffL) localOffset = next64()
                if (disk == 65535L) {
                    val bytes = zip64 ?: throw IOException("ZIP64 disk metadata is missing")
                    if (cursor + 4 > bytes.size) throw IOException("Truncated ZIP64 disk metadata")
                    disk = u32(bytes, cursor)
                }
                if (disk != 0L || localOffset > directoryOffset - 30L || compressed > directoryOffset - localOffset - 30L) throw IOException("ZIP entry lies outside archive data")
                if (method == 0 && compressed != uncompressed) throw IOException("Stored ZIP entry sizes differ")
                val crc = u32(header, 16)
                // 2026-11-01: isolate malformed names without inventing an ambiguous replacement path.
                val name = try { decodeName(nameBytes, flags, extra) } catch (e: InvalidNameException) {
                    AppLog.w("ZIP", "잘못된 UTF-8 파일명 항목 제외", e)
                    return@repeat
                }
                if ('\u0000' in name) throw IOException("ZIP filename contains a null character")
                val offset = localOffset
                val packedSize = compressed
                result += ZipEntryInfo(name, uncompressed, compressed, method, crc, offset, flags) {
                    val local = readRange(offset, 30)
                    // 2026-11-01: central sizes delimit data; descriptor/options/EFS differences do not affect inflation.
                    if (u32(local, 0) != 0x04034b50L || u16(local, 8) != method || u16(local, 6) and 0x2041 != 0) throw IOException("ZIP local header disagrees with directory")
                    val localNameLength = u16(local, 26)
                    val localExtraLength = u16(local, 28)
                    val headerSize = 30L + localNameLength + localExtraLength
                    if (headerSize > directoryOffset - offset) throw IOException("Truncated ZIP local header")
                    val dataOffset = offset + headerSize
                    if (dataOffset > directoryOffset || packedSize > directoryOffset - dataOffset) throw IOException("ZIP entry data is truncated")
                    val localName = readRange(offset + 30L, localNameLength)
                    if (!localName.contentEquals(nameBytes)) throw IOException("ZIP local filename disagrees with directory")
                    dataOffset
                }
            }
        }
        return result
    }

    private fun readRange(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset > source.length || length.toLong() > source.length - offset) throw IOException("ZIP range is outside archive")
        return source.open(offset).use { it.readExactly(length) }
    }

    private fun decodeName(bytes: ByteArray, flags: Int, extra: ByteArray): String {
        val unicode = extraField(extra, 0x7075)
        if (unicode != null && unicode.size >= 5 && unicode[0] == 1.toByte() && u32(unicode, 1) == CRC32().also { it.update(bytes) }.value) {
            return decodeUtf8(unicode.copyOfRange(5, unicode.size))
        }
        if (flags and 0x800 != 0) return decodeUtf8(bytes)
        return try { decodeUtf8(bytes) } catch (_: IOException) { String(bytes, charset("MS949")) }
    }

    private class InvalidNameException(cause: Exception) : IOException("Invalid UTF-8 ZIP filename", cause)

    private fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) { throw InvalidNameException(e) }

    private fun extraField(bytes: ByteArray, id: Int): ByteArray? {
        var cursor = 0
        while (cursor < bytes.size) {
            if (cursor + 4 > bytes.size) throw IOException("Truncated ZIP extra field")
            val fieldId = u16(bytes, cursor)
            val length = u16(bytes, cursor + 2)
            cursor += 4
            if (length > bytes.size - cursor) throw IOException("Truncated ZIP extra field")
            if (fieldId == id) return bytes.copyOfRange(cursor, cursor + length)
            cursor += length
        }
        return null
    }
}

internal fun u16(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
internal fun u32(bytes: ByteArray, at: Int): Long = u16(bytes, at).toLong() or (u16(bytes, at + 2).toLong() shl 16)
internal fun u64(bytes: ByteArray, at: Int): Long {
    val high = u32(bytes, at + 4)
    if (high and 0x80000000L != 0L) throw IOException("ZIP64 value exceeds supported size")
    return u32(bytes, at) or (high shl 32)
}
internal fun InputStream.readExactly(length: Int): ByteArray {
    val result = ByteArray(length)
    var read = 0
    while (read < length) {
        val amount = read(result, read, length - read)
        if (amount < 0) throw EOFException("Truncated ZIP data")
        if (amount == 0) {
            val single = read()
            if (single < 0) throw EOFException("Truncated ZIP data")
            result[read++] = single.toByte()
        } else read += amount
    }
    return result
}
internal class ZipBoundedInputStream(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining == 0L) return -1
        val value = input.read()
        if (value < 0) throw EOFException("Truncated ZIP entry")
        remaining--
        return value
    }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (remaining == 0L) return -1
        val amount = input.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
        if (amount < 0) throw EOFException("Truncated ZIP entry")
        remaining -= amount
        return amount
    }
    override fun close() = input.close()
}
