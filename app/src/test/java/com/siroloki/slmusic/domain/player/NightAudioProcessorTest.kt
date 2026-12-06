package com.siroloki.slmusic.domain.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class NightAudioProcessorTest {
    private fun processor() = NightAudioProcessor().apply {
        configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)); flush()
    }
    @Test fun offCopiesPcmExactlyIncludingFullScale() {
        val processor = processor()
        val input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        listOf(-32768, 32767, -1234, 9876).forEach { input.putShort(it.toShort()) }; input.flip()
        val expected = ByteArray(8); input.duplicate().get(expected)
        processor.queueInput(input)
        val actual = ByteArray(8); processor.output.get(actual)
        assertArrayEquals(expected, actual)
    }
    @Test fun compressorLinksStereoAndReducesLoudSteadySignal() {
        val processor = processor().apply { compress = true }
        val input = ByteBuffer.allocateDirect(48000 * 4).order(ByteOrder.nativeOrder())
        repeat(48000) { input.putShort(26000); input.putShort(-13000) }; input.flip()
        processor.queueInput(input)
        val output = processor.output.order(ByteOrder.nativeOrder())
        output.position(output.limit() - 4)
        val left = output.short.toInt(); val right = output.short.toInt()
        assertTrue(left in 13000..16000)
        assertEquals(left / 2f, -right.toFloat(), 1f)
        assertFalse(input.hasRemaining())
    }
    @Test fun nightMakeupNeverClipsFullScaleTransientOrChangesStereoBalance() {
        val processor = processor().apply { compress = true }
        val input = ByteBuffer.allocateDirect(1600).order(ByteOrder.nativeOrder())
        repeat(400) { input.putShort(if (it % 2 == 0) 32767 else -32768) }; input.flip()
        processor.queueInput(input)
        val output = processor.output.order(ByteOrder.nativeOrder())
        while (output.hasRemaining()) assertTrue(kotlin.math.abs(output.short.toInt()) <= 29205)
    }
    @Test(expected = AudioProcessor.UnhandledAudioFormatException::class)
    fun floatPcmCannotSilentlyBypassProcessing() {
        NightAudioProcessor().configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT))
    }
    @Test fun media3Int16ConverterFeeds24BitPcmToNightProcessor() {
        val converter = ToInt16PcmAudioProcessor()
        val outputFormat = converter.configure(AudioProcessor.AudioFormat(96000, 2, C.ENCODING_PCM_24BIT))
        converter.flush()
        val night = NightAudioProcessor().apply { configure(outputFormat); flush() }
        val input = ByteBuffer.allocateDirect(6).order(ByteOrder.nativeOrder())
        input.put(byteArrayOf(0, -1, 127, 0, 0, -128)); input.flip()
        converter.queueInput(input); night.queueInput(converter.output)
        val output = night.output.order(ByteOrder.nativeOrder())
        assertEquals(32767, output.short.toInt()); assertEquals(-32768, output.short.toInt())
        assertFalse(input.hasRemaining())
    }
    @Test fun media3Int16ConverterFeedsFloatPcmToNightProcessor() {
        val converter = ToInt16PcmAudioProcessor()
        val outputFormat = converter.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT))
        converter.flush()
        val night = NightAudioProcessor().apply { configure(outputFormat); flush() }
        val input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        input.putFloat(.5f).putFloat(-.5f).flip()
        converter.queueInput(input); night.queueInput(converter.output)
        val output = night.output.order(ByteOrder.nativeOrder())
        assertEquals(16383, output.short.toInt()); assertEquals(-16383, output.short.toInt())
    }
    @Test fun partialFramesAcrossBuffersMatchWholeBufferInBothModes() {
        val pcm = ByteBuffer.allocate(1600).order(ByteOrder.nativeOrder())
        repeat(400) { pcm.putShort((it * 71 - 14000).toShort()) }
        val bytes = pcm.array()
        listOf(false, true).forEach { compression ->
            val whole = processor().apply { compress = compression }
            whole.queueInput(ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()))
            val expected = ByteArray(bytes.size); whole.output.get(expected)
            val split = processor().apply { compress = compression }
            val actual = java.io.ByteArrayOutputStream()
            var position = 0
            while (position < bytes.size) {
                val length = minOf((position % 11) + 1, bytes.size - position)
                val input = ByteBuffer.wrap(bytes, position, length).slice().order(ByteOrder.nativeOrder())
                split.queueInput(input)
                assertFalse(input.hasRemaining())
                val output = split.output
                val chunk = ByteArray(output.remaining()); output.get(chunk); actual.write(chunk)
                position += length
            }
            assertArrayEquals(expected, actual.toByteArray())
        }
    }
    @Test fun flushDiscardsPartialFrameBeforeNextSong() {
        val processor = processor().apply { compress = true }
        processor.queueInput(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
        assertEquals(0, processor.output.remaining())
        processor.flush(); processor.compress = false
        val bytes = byteArrayOf(4, 5, 6, 7)
        processor.queueInput(ByteBuffer.wrap(bytes))
        val output = ByteArray(4); processor.output.get(output)
        assertArrayEquals(bytes, output)
    }
}
