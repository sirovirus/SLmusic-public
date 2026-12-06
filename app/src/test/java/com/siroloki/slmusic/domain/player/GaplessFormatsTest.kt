package com.siroloki.slmusic.domain.player

import androidx.media3.common.*
import androidx.media3.extractor.*
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.metadata.id3.CommentFrame
import org.junit.Assert.*
import org.junit.Test

// FFmpeg-generated one-second sine fixtures; tests exercise the installed Media3 extractors.
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class GaplessFormatsTest {
    private fun extract(name: String, extractor: Extractor): Format {
        val data = javaClass.getResourceAsStream("/gapless/$name")!!.use { it.readBytes() }
        var format: Format? = null
        val dummy = DummyTrackOutput()
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput by dummy {
                override fun format(value: Format) { format = value }
            }
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        })
        var offset = 0
        fun input() = DefaultExtractorInput(DataReader { target, start, length ->
            val n = minOf(length, data.size - offset)
            if (n <= 0) -1 else { data.copyInto(target, start, offset, offset + n); offset += n; n }
        }, offset.toLong(), data.size.toLong())
        var source = input(); val seek = PositionHolder()
        try {
            repeat(2000) {
                when (extractor.read(source, seek)) {
                    Extractor.RESULT_END_OF_INPUT -> return format ?: error("Missing audio format")
                    Extractor.RESULT_SEEK -> { offset = seek.position.toInt(); source = input() }
                }
            }
            error("Extractor did not reach EOF")
        } finally { extractor.release() }
    }
    @Test fun mp3LameXingEncoderDelayAndPaddingReachAudioFormat() {
        val format = extract("tone.mp3", Mp3Extractor())
        assertEquals(MimeTypes.AUDIO_MPEG, format.sampleMimeType)
        assertTrue("MP3 delay", format.encoderDelay > 0); assertTrue("MP3 padding", format.encoderPadding > 0)
    }
    @Test fun aacMp4EditListEncoderDelayReachesAudioFormat() {
        val format = extract("tone.m4a", Mp4Extractor())
        assertEquals(MimeTypes.AUDIO_AAC, format.sampleMimeType); assertTrue("AAC delay", format.encoderDelay > 0)
    }
    @Test fun flacStreamInfoPreservesSampleRateWithoutLossyPadding() {
        val format = extract("tone.flac", FlacExtractor())
        assertEquals(MimeTypes.AUDIO_FLAC, format.sampleMimeType); assertEquals(44100, format.sampleRate)
        assertEquals(0, format.encoderDelay); assertEquals(0, format.encoderPadding)
    }
    @Test fun itunesGaplessCommentIsRecognizedForMp3AndAac() {
        val holder = GaplessInfoHolder()
        assertTrue(holder.setFromMetadata(Metadata(CommentFrame("eng", "iTunSMPB", " 00000000 00000840 000001F4 0000000000000000"))))
        assertEquals(2112, holder.encoderDelay); assertEquals(500, holder.encoderPadding)
    }
}
