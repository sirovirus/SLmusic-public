package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.data.text.TextDecoding
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import org.junit.Assert.*
import org.junit.Test

class LyricsCoreTest {
    @Test fun lrcTimestampExpansionHasABoundedNumberOfRows() {
        val lines = LrcParser.parse("[00:01]".repeat(20001) + "bounded lyrics")
        assertEquals(20000, lines.size)
        assertTrue(lines.all { it.text == "bounded lyrics" })
    }
    @Test fun lrcFractionsMultipleTimestampsOffsetsAndSorting() {
        assertEquals(listOf(LyricLine(750, "first"), LyricLine(1050, "same"), LyricLine(1203, "last"), LyricLine(2050, "same")),
            LrcParser.parse("[ar:artist]\n[00:02.3]last\n[00:01.10][00:02.10]same\n[00:00.8]first\n[offset:+50]".replace("02.3", "01.253")))
    }
    @Test fun lrcIgnoresMalformedTimesAndClampsNegativeResult() {
        assertEquals(listOf(LyricLine(0, "start")), LrcParser.parse("[00:60]bad\n[99999999999999999999999:01]overflow\n[00:00.01]start\n[offset:+20]"))
    }
    @Test fun plainLyricsHaveNoInventedTiming() {
        assertEquals(listOf(LyricLine(-1, "첫 줄"), LyricLine(-1, "둘째 줄")), LrcParser.parse("첫 줄\n\n둘째 줄"))
    }
    @Test fun synchronizerUsesLastEqualTimestampAndBeforeStartIsMinusOne() {
        val lines = listOf(LyricLine(100, "a"), LyricLine(200, "b"), LyricLine(200, "c"))
        assertEquals(-1, LyricsSynchronizer.indexAt(lines, 99))
        assertEquals(0, LyricsSynchronizer.indexAt(lines, 100))
        assertEquals(0, LyricsSynchronizer.indexAt(lines, 199))
        assertEquals(2, LyricsSynchronizer.indexAt(lines, 200))
        assertEquals(2, LyricsSynchronizer.indexAt(lines, Long.MAX_VALUE))
        assertEquals(-1, LyricsSynchronizer.indexAt(emptyList(), 1))
        assertEquals(-1, LyricsSynchronizer.indexAt(listOf(LyricLine(-1, "plain")), 0))
    }
    @Test fun decodesKoreanUtf8BomUtf16PatternsAndCp949() {
        val text = "[00:01]한글 가사\n[00:02]두 번째"
        listOf("UTF-8", "UTF-16", "UTF-16LE", "UTF-16BE", "MS949").forEach {
            assertEquals(it, text, TextDecoding.decode(text.toByteArray(Charset.forName(it))))
        }
        assertEquals(text, TextDecoding.decode(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + text.toByteArray()))
    }
    @Test fun extractsUsltWithKoreanLegacyEncoding() {
        val payload = byteArrayOf(0) + "kor".toByteArray() + byteArrayOf(0) + "첫 줄\n둘째 줄".toByteArray(Charset.forName("MS949"))
        assertEquals(listOf(LyricLine(-1, "첫 줄"), LyricLine(-1, "둘째 줄")), LyricsExtractor.extract(source(id3(frame("USLT", payload)))))
    }
    @Test fun synchronizedFrameHasPriorityOverUnsynchronizedLyrics() {
        val plain = frame("USLT", byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(0) + "plain".toByteArray())
        val sync = frame("SYLT", byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(2, 1, 0) + "hello".toByteArray() + byteArrayOf(0) + be(500) + "world".toByteArray() + byteArrayOf(0) + be(1000))
        assertEquals(listOf(LyricLine(500, "hello"), LyricLine(1000, "world")), LyricsExtractor.extract(source(id3(plain + sync))))
    }
    @Test fun extractsUtf16UsltDescriptionWithAlignedTerminator() {
        val payload = byteArrayOf(1) + "kor".toByteArray() + "설명".toByteArray(Charsets.UTF_16) + byteArrayOf(0, 0) + "노래".toByteArray(Charsets.UTF_16)
        assertEquals(listOf(LyricLine(-1, "노래")), LyricsExtractor.extract(source(id3(frame("USLT", payload)))))
    }
    @Test fun readsFlacVorbisLyricsComments() {
        val comments = comments("LYRICS=[00:01.25]노래")
        val flac = "fLaC".toByteArray() + byteArrayOf(0x84.toByte(), 0, (comments.size shr 8).toByte(), comments.size.toByte()) + comments
        assertEquals(listOf(LyricLine(1250, "노래")), LyricsExtractor.extract(source(flac)))
    }
    @Test fun readsOggVorbisPacketAcrossPages() {
        val packet = byteArrayOf(3) + "vorbis".toByteArray() + comments("LYRICS=[00:01]" + "가".repeat(110)) + byteArrayOf(1)
        assertTrue(packet.size > 255)
        val ogg = page(packet.copyOfRange(0, 255), byteArrayOf(255.toByte())) + page(packet.copyOfRange(255, packet.size), byteArrayOf((packet.size - 255).toByte()), 1)
        assertEquals(listOf(LyricLine(1000, "가".repeat(110))), LyricsExtractor.extract(source(ogg)))
    }
    @Test fun readsMp4LyricsAndSkipsLargeMediaUsingRanges() {
        val moov = atom("moov", atom("udta", atom("meta", be(0) + atom("ilst", atom("©lyr", atom("data", be(1) + be(0) + "[00:03]가사".toByteArray()))))))
        val prefix = atom("ftyp", "M4A ".toByteArray()) + be(100_000_000) + "mdat".toByteArray()
        var bytesRead = 0
        val remote = object : RangeSource {
            override val length = prefix.size.toLong() - 8 + 100_000_000 + moov.size
            override fun open(offset: Long): java.io.InputStream {
                val data = when {
                    offset < prefix.size -> prefix.copyOfRange(offset.toInt(), prefix.size)
                    offset >= length - moov.size -> moov.copyOfRange((offset - (length - moov.size)).toInt(), moov.size)
                    else -> error("Attempted media read at $offset")
                }
                return object : ByteArrayInputStream(data) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytesRead += it }
                }
            }
        }
        assertEquals(listOf(LyricLine(3000, "가사")), LyricsExtractor.extract(remote))
        assertTrue(bytesRead < 1000)
    }
    @Test fun plainLyricsPreserveBracketedSectionLabels() {
        assertEquals(listOf(LyricLine(-1, "[Chorus]"), LyricLine(-1, "노래")), LrcParser.parse("[Chorus]\n노래"))
    }
    @Test fun utf16SyltCarriesByteOrderFromFirstLyricToFollowingLyrics() {
        val first = "첫째".toByteArray(Charsets.UTF_16LE)
        val second = "둘째".toByteArray(Charsets.UTF_16LE)
        val payload = byteArrayOf(1) + "kor".toByteArray() + byteArrayOf(2, 1, 0, 0) + byteArrayOf(0xff.toByte(), 0xfe.toByte()) + first + byteArrayOf(0, 0) + be(500) + second + byteArrayOf(0, 0) + be(1000)
        assertEquals(listOf(LyricLine(500, "첫째"), LyricLine(1000, "둘째")), LyricsExtractor.extract(source(id3(frame("SYLT", payload)))))
    }
    @Test fun malformedOrHugeTagsDoNotAllocateOrReadAudio() {
        assertTrue(LyricsExtractor.extract(source("ID3".toByteArray() + byteArrayOf(4, 0, 0, 127, 127, 127, 127))).isEmpty())
        assertTrue(LyricsExtractor.extract(source(atom("ftyp", byteArrayOf()) + be(4) + "moov".toByteArray())).isEmpty())
    }

    @Test fun syltMpegFrameTimestampsUseConfirmedVersionLayerAndSampleRate() {
        // header bytes, actual encoded frame size, expected time of MPEG frame 100.
        val cases = listOf(
            intArrayOf(0xff, 0xff, 0x90, 312, 870),
            intArrayOf(0xff, 0xfd, 0x94, 480, 2400),
            intArrayOf(0xff, 0xfb, 0x90, 417, 2612),
            intArrayOf(0xff, 0xfb, 0x98, 576, 3600),
            intArrayOf(0xff, 0xf7, 0x98, 432, 2400),
            intArrayOf(0xff, 0xf5, 0x94, 480, 4800),
            intArrayOf(0xff, 0xf3, 0x90, 261, 2612),
            intArrayOf(0xff, 0xe7, 0x98, 864, 4800),
            intArrayOf(0xff, 0xe5, 0x94, 960, 9600),
            intArrayOf(0xff, 0xe3, 0x98, 720, 7200)
        )
        val lyrics = id3(frame("SYLT", byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(1, 1, 0) + "frame".toByteArray() + byteArrayOf(0) + be(100)))
        cases.forEach { case ->
            val audio = ByteArray(case[3] * 2)
            val header = byteArrayOf(case[0].toByte(), case[1].toByte(), case[2].toByte(), 0)
            header.copyInto(audio)
            header.copyInto(audio, case[3])
            assertEquals(case.toList().toString(), listOf(LyricLine(case[4].toLong(), "frame")), LyricsExtractor.extract(source(lyrics + audio)))
        }
    }

    @Test fun syltMpegFrameTimestampsNeedConfirmedAudioHeaderAndFallBackToUslt() {
        val plain = frame("USLT", byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(0) + "fallback".toByteArray())
        val sync = frame("SYLT", byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(1, 1, 0) + "frame".toByteArray() + byteArrayOf(0) + be(100))
        val tag = id3(plain + sync)
        val isolatedHeader = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x90.toByte(), 0) + ByteArray(1000)
        val unsupported = byteArrayOf(0xff.toByte(), 0xeb.toByte(), 0x90.toByte(), 0) + ByteArray(1000)
        listOf(byteArrayOf(), isolatedHeader, unsupported, ByteArray(65536) + isolatedHeader).forEach { audio ->
            assertEquals(listOf(LyricLine(-1, "fallback")), LyricsExtractor.extract(source(tag + audio)))
        }
        assertTrue(LyricsExtractor.extract(source(id3(sync) + isolatedHeader)).isEmpty())
    }

    private fun source(bytes: ByteArray) = object : RangeSource {
        override val length = bytes.size.toLong()
        override fun open(offset: Long) = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }
    private fun be(n: Int) = ByteBuffer.allocate(4).putInt(n).array()
    private fun le(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun frame(name: String, bytes: ByteArray) = name.toByteArray() + be(bytes.size) + byteArrayOf(0, 0) + bytes
    private fun id3(bytes: ByteArray): ByteArray {
        val size = bytes.size
        return "ID3".toByteArray() + byteArrayOf(3, 0, 0, (size shr 21).toByte(), ((size shr 14) and 127).toByte(), ((size shr 7) and 127).toByte(), (size and 127).toByte()) + bytes
    }
    private fun comments(text: String): ByteArray { val bytes = text.toByteArray(); return le(0) + le(1) + le(bytes.size) + bytes }
    private fun atom(type: String, bytes: ByteArray) = be(bytes.size + 8) + type.toByteArray(Charsets.ISO_8859_1) + bytes
    private fun page(packet: ByteArray, laces: ByteArray, flags: Int = 0) = "OggS".toByteArray() + byteArrayOf(0, flags.toByte()) + ByteArray(20) + byteArrayOf(laces.size.toByte()) + laces + packet
}
