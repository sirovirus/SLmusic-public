package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.data.text.TextDecoding
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/** Reads metadata only. Media bodies and unrelated artwork are skipped by source offsets. */
object LyricsExtractor {
    private const val MAX_PAYLOAD = 2 * 1024 * 1024
    private const val MAX_READ = 8 * 1024 * 1024

    fun extract(source: RangeSource): List<LyricLine> = try {
        val reader = Reader(source)
        val signature = reader.read(0, minOf(12L, source.length).toInt())
        when {
            signature.starts("ID3") -> id3(reader, signature)
            signature.starts("fLaC") -> flac(reader)
            signature.starts("OggS") -> ogg(reader)
            signature.size >= 8 && signature.text(4, 4) in setOf("ftyp", "moov", "free", "wide") -> mp4(reader, 0, source.length, 0)
            else -> emptyList()
        }
    } catch (_: IOException) { emptyList() }
      catch (_: IllegalArgumentException) { emptyList() }

    private class Reader(val source: RangeSource) {
        var budget = MAX_READ
        var operations = 0
        fun read(offset: Long, size: Int): ByteArray {
            if (size < 0 || size > budget || offset < 0 || offset > source.length || size.toLong() > source.length - offset || ++operations > 2048) throw IOException("Metadata bounds exceeded")
            budget -= size
            return source.open(offset).use { it.exact(size) }
        }
    }

    private fun id3(reader: Reader, header: ByteArray, originalClock: (() -> MpegHeader?)? = null): List<LyricLine> {
        if (header.size < 10) return emptyList()
        val version = header[3].u()
        if (version !in 2..4) return emptyList()
        val size = header.sync(6)
        if (size < 0 || size > reader.source.length - 10) return emptyList()
        val flags = header[5].u()
        val audioStart = 10 + size + if (version == 4 && flags and 0x10 != 0) 10 else 0
        val clock by lazy { if (originalClock != null) originalClock() else mpegClock(reader, audioStart) }
        // v2.3 unsynchronization applies before frame parsing, including frame headers.
        if (version < 4 && flags and 0x80 != 0) {
            if (size > MAX_PAYLOAD) return emptyList()
            val body = deunsync(reader.read(10, size.toInt()))
            val data = header.copyOf(10).also { it[5] = (flags and 0x7f).toByte() } + body
            val source = object : RangeSource {
                override val length = body.size.toLong() + 10
                override fun open(offset: Long): InputStream = java.io.ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
            }
            val h = header.copyOf(10)
            val n = body.size
            for (i in 0..3) h[6 + i] = ((n shr (21 - i * 7)) and 127).toByte()
            return id3(Reader(source), h) { clock }
        }
        if (version == 2 && flags and 0x40 != 0) return emptyList()
        val end = 10 + size
        var position = 10L
        if (version >= 3 && flags and 0x40 != 0) {
            val ext = reader.read(position, 4)
            val n = if (version == 4) ext.sync(0) else ext.be(0)
            val skip = if (version == 4) n else n + 4
            if (skip < 4 || skip > end - position) return emptyList()
            position += skip
        }
        val frameHeaderSize = if (version == 2) 6 else 10
        var plain = emptyList<LyricLine>()
        while (end - position >= frameHeaderSize) {
            val frame = reader.read(position, frameHeaderSize)
            val name = frame.text(0, if (version == 2) 3 else 4)
            if (frame[0] == 0.toByte()) break
            if (!name.all { it in 'A'..'Z' || it in '0'..'9' }) break
            val n = if (version == 2) frame.be(3, 3) else if (version == 4) frame.sync(4) else frame.be(4)
            if (n <= 0 || n > end - position - frameHeaderSize) break
            position += frameHeaderSize
            val format = if (version == 2) 0 else frame[9].u()
            val unsupported = if (version == 3) format and 0xc0 != 0 else format and 0x0c != 0
            if (name in setOf("USLT", "SYLT", "ULT", "SLT") && n <= MAX_PAYLOAD && !unsupported) {
                var bytes = reader.read(position, n.toInt())
                if (version == 4 && (format and 2 != 0 || flags and 0x80 != 0)) bytes = deunsync(bytes)
                var prefix = if ((version == 3 && format and 0x20 != 0) || (version == 4 && format and 0x40 != 0)) 1 else 0
                if (version == 4 && format and 1 != 0) prefix += 4
                if (prefix <= bytes.size) {
                    bytes = bytes.copyOfRange(prefix, bytes.size)
                    val synchronized = name == "SYLT" || name == "SLT"
                    val frameClock = if (synchronized && bytes.size >= 6 && bytes[4] == 1.toByte()) clock else null
                    val lines = lyricFrame(bytes, synchronized, frameClock)
                    if (lines.any { it.timeMs >= 0 }) return lines
                    if (plain.isEmpty()) plain = lines
                }
            }
            position += n
        }
        return plain
    }

    private fun lyricFrame(bytes: ByteArray, synchronized: Boolean, frameClock: MpegHeader? = null): List<LyricLine> {
        val minimum = if (synchronized) 6 else 4
        if (bytes.size < minimum) return emptyList()
        val encoding = bytes[0].u()
        if (encoding !in 0..3) return emptyList()
        if (synchronized && (bytes[4].u() !in 1..2 || (bytes[4].u() == 1 && frameClock == null))) return emptyList()
        val descriptionStart = minimum
        val start = terminatedEnd(bytes, descriptionStart, encoding) ?: return emptyList()
        val descriptorLittleEndian = encoding == 1 && bytes.size >= descriptionStart + 2 && bytes[descriptionStart] == 0xff.toByte() && bytes[descriptionStart + 1] == 0xfe.toByte()
        if (!synchronized) return LrcParser.parse(decode(bytes.copyOfRange(start, bytes.size), encoding, descriptorLittleEndian))
        val result = mutableListOf<LyricLine>()
        var position = start
        var littleEndian = descriptorLittleEndian
        while (position < bytes.size) {
            val next = terminatedEnd(bytes, position, encoding) ?: break
            if (bytes.size - next < 4) break
            val terminatorSize = if (encoding in 1..2) 2 else 1
            if (encoding == 1 && next - terminatorSize - position >= 2) {
                if (bytes[position] == 0xff.toByte() && bytes[position + 1] == 0xfe.toByte()) littleEndian = true
                else if (bytes[position] == 0xfe.toByte() && bytes[position + 1] == 0xff.toByte()) littleEndian = false
            }
            val text = decode(bytes.copyOfRange(position, next - terminatorSize), encoding, littleEndian)
            val timestamp = bytes.be(next)
            val timeMs = if (bytes[4].u() == 1) timestamp * frameClock!!.samplesPerFrame * 1000 / frameClock.sampleRate else timestamp
            result += LyricLine(timeMs, text.trim())
            position = next + 4
        }
        return result.sortedBy { it.timeMs }
    }

    private data class MpegHeader(val version: Int, val layer: Int, val sampleRate: Int, val samplesPerFrame: Int, val frameSize: Int)

    private fun mpegClock(reader: Reader, start: Long): MpegHeader? {
        val remaining = reader.source.length - start
        if (remaining < 8) return null
        val bytes = reader.read(start, minOf(remaining, 65536L).toInt())
        // A second header at the calculated frame boundary rejects sync-like bytes in junk.
        for (position in 0..bytes.size - 4) {
            val first = mpegHeader(bytes, position) ?: continue
            val second = mpegHeader(bytes, position + first.frameSize) ?: continue
            if (first.version == second.version && first.layer == second.layer && first.sampleRate == second.sampleRate) return first
        }
        return null
    }

    private fun mpegHeader(bytes: ByteArray, position: Int): MpegHeader? {
        if (position < 0 || position > bytes.size - 4 || bytes[position].u() != 255 || bytes[position + 1].u() and 0xe0 != 0xe0) return null
        val version = (bytes[position + 1].u() shr 3) and 3
        val layerBits = (bytes[position + 1].u() shr 1) and 3
        val bitrateIndex = bytes[position + 2].u() shr 4
        val frequencyIndex = (bytes[position + 2].u() shr 2) and 3
        if (version == 1 || layerBits == 0 || bitrateIndex !in 1..14 || frequencyIndex == 3 || bytes[position + 3].u() and 3 == 2) return null
        val layer = 4 - layerBits
        val divisor = if (version == 3) 1 else if (version == 2) 2 else 4
        val sampleRate = intArrayOf(44100, 48000, 32000)[frequencyIndex] / divisor
        val bitrateTable = when {
            version == 3 && layer == 1 -> intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448)
            version == 3 && layer == 2 -> intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
            version == 3 -> intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
            layer == 1 -> intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256)
            else -> intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        }
        val bitrate = bitrateTable[bitrateIndex] * 1000
        val padding = (bytes[position + 2].u() shr 1) and 1
        val samples = if (layer == 1) 384 else if (layer == 3 && version != 3) 576 else 1152
        val frameSize = if (layer == 1) (12 * bitrate / sampleRate + padding) * 4
            else (if (samples == 576) 72 else 144) * bitrate / sampleRate + padding
        return MpegHeader(version, layer, sampleRate, samples, frameSize)
    }

    private fun terminatedEnd(bytes: ByteArray, start: Int, encoding: Int): Int? {
        val width = if (encoding in 1..2) 2 else 1
        var index = start
        while (index <= bytes.size - width) {
            if (bytes[index] == 0.toByte() && (width == 1 || bytes[index + 1] == 0.toByte())) return index + width
            index += width
        }
        return null
    }

    private fun decode(bytes: ByteArray, encoding: Int, littleEndian: Boolean = false): String = when (encoding) {
        1 -> if (bytes.size >= 2 && ((bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()) || (bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()))) TextDecoding.decode(bytes)
            else String(bytes, if (littleEndian) Charsets.UTF_16LE else Charsets.UTF_16BE).trimEnd('\u0000')
        2 -> String(bytes, Charsets.UTF_16BE).trimEnd('\u0000')
        else -> TextDecoding.decode(bytes)
    }

    private fun flac(reader: Reader): List<LyricLine> {
        var position = 4L
        repeat(512) {
            if (reader.source.length - position < 4) return emptyList()
            val header = reader.read(position, 4)
            val n = header.be(1, 3)
            position += 4
            if (n > reader.source.length - position) return emptyList()
            if (header[0].u() and 127 == 4 && n <= MAX_PAYLOAD) {
                val lines = comments(reader.read(position, n.toInt()))
                if (lines.isNotEmpty()) return lines
            }
            if (header[0].u() and 128 != 0) return emptyList()
            position += n
        }
        return emptyList()
    }

    private fun comments(bytes: ByteArray): List<LyricLine> {
        var position = 0
        fun number(): Int {
            if (position > bytes.size - 4) throw IOException("Truncated comment")
            val value = bytes.le(position)
            position += 4
            if (value > bytes.size || value < 0) throw IOException("Oversize comment")
            return value.toInt()
        }
        val vendorSize = number()
        if (vendorSize > bytes.size - position) return emptyList()
        position += vendorSize
        val count = number()
        var plain = emptyList<LyricLine>()
        repeat(count) {
            val n = number()
            if (n > bytes.size - position) return emptyList()
            val comment = bytes.copyOfRange(position, position + n)
            position += n
            val split = comment.indexOf('='.code.toByte())
            if (split > 0 && comment.text(0, split).uppercase(Locale.ROOT) in setOf("LYRICS", "UNSYNCEDLYRICS", "UNSYNCED LYRICS", "SYNCEDLYRICS")) {
                val lines = LrcParser.parse(TextDecoding.decode(comment.copyOfRange(split + 1, comment.size)))
                if (lines.any { it.timeMs >= 0 }) return lines
                if (plain.isEmpty()) plain = lines
            }
        }
        return plain
    }

    private fun ogg(reader: Reader): List<LyricLine> = reader.source.open().use { stream ->
        var consumed = 0
        fun read(n: Int): ByteArray {
            if (n > MAX_READ - consumed) throw IOException("Ogg metadata limit")
            consumed += n
            return stream.exact(n)
        }
        var packet = ByteArrayOutputStream()
        var serial: String? = null
        repeat(128) {
            val header = read(27)
            if (!header.starts("OggS") || header[4] != 0.toByte()) return emptyList()
            val pageSerial = header.text(14, 4)
            val laces = read(header[26].u())
            val body = read(laces.sumOf { it.u() })
            if (serial == null) serial = pageSerial
            if (serial == pageSerial) {
                var position = 0
                if (header[5].u() and 1 == 0 && packet.size() > 0) packet = ByteArrayOutputStream()
                for (lace in laces) {
                    val n = lace.u()
                    if (packet.size() > MAX_PAYLOAD - n) return emptyList()
                    packet.write(body, position, n)
                    position += n
                    if (n < 255) {
                        val bytes = packet.toByteArray()
                        if (bytes.size >= 7 && bytes[0] == 3.toByte() && bytes.text(1, 6) == "vorbis") return comments(bytes.copyOfRange(7, bytes.size))
                        if (bytes.starts("OpusTags")) return comments(bytes.copyOfRange(8, bytes.size))
                        if (!(bytes.size >= 7 && bytes[0] == 1.toByte() && bytes.text(1, 6) == "vorbis") && !bytes.starts("OpusHead")) return emptyList()
                        packet = ByteArrayOutputStream()
                    }
                }
            }
        }
        emptyList()
    }

    private fun mp4(reader: Reader, start: Long, end: Long, depth: Int, inLyrics: Boolean = false): List<LyricLine> {
        if (depth > 10) return emptyList()
        var position = start
        while (end - position >= 8) {
            val header = reader.read(position, 8)
            var n = header.be(0)
            val type = header.text(4, 4)
            var headerSize = 8
            if (n == 1L) {
                if (end - position < 16) return emptyList()
                val large = reader.read(position + 8, 8)
                if (large[0].u() > 127) return emptyList()
                n = (large.be(0) shl 32) or large.be(4)
                headerSize = 16
            } else if (n == 0L) n = end - position
            if (n < headerSize || n > end - position) return emptyList()
            val payload = position + headerSize
            val payloadSize = n - headerSize
            val lines = when {
                type == "data" && inLyrics && payloadSize in 8..(MAX_PAYLOAD + 8).toLong() -> {
                    val bytes = reader.read(payload, payloadSize.toInt())
                    val format = bytes.be(0).toInt() and 0xffffff
                    LrcParser.parse(if (format == 2) String(bytes, 8, bytes.size - 8, Charsets.UTF_16BE) else TextDecoding.decode(bytes.copyOfRange(8, bytes.size)))
                }
                type in setOf("moov", "udta", "ilst", "©lyr") -> mp4(reader, payload, position + n, depth + 1, inLyrics || type == "©lyr")
                type == "meta" && payloadSize >= 4 -> mp4(reader, payload + 4, position + n, depth + 1, inLyrics)
                else -> emptyList()
            }
            if (lines.isNotEmpty()) return lines
            position += n
        }
        return emptyList()
    }

    private fun InputStream.exact(n: Int): ByteArray {
        val bytes = ByteArray(n)
        var position = 0
        while (position < n) {
            val count = read(bytes, position, n - position)
            if (count < 0) throw IOException("Truncated metadata")
            if (count == 0) {
                val single = read()
                if (single < 0) throw IOException("Truncated metadata")
                bytes[position++] = single.toByte()
            } else position += count
        }
        return bytes
    }
    private fun deunsync(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size)
        var index = 0
        while (index < bytes.size) {
            val value = bytes[index++].u()
            out.write(value)
            if (value == 255 && index < bytes.size && bytes[index] == 0.toByte()) index++
        }
        return out.toByteArray()
    }
    private fun Byte.u() = toInt() and 255
    private fun ByteArray.starts(text: String) = size >= text.length && text(0, text.length) == text
    private fun ByteArray.text(start: Int, length: Int) = String(this, start, length, Charsets.ISO_8859_1)
    private fun ByteArray.be(start: Int, size: Int = 4): Long {
        var result = 0L
        for (index in start until start + size) result = (result shl 8) or this[index].u().toLong()
        return result
    }
    private fun ByteArray.le(start: Int): Long {
        var result = 0L
        for (index in 3 downTo 0) result = (result shl 8) or this[start + index].u().toLong()
        return result
    }
    private fun ByteArray.sync(start: Int): Long {
        var result = 0L
        for (index in start until start + 4) {
            if (this[index].u() > 127) return -1
            result = (result shl 7) or this[index].u().toLong()
        }
        return result
    }
}
