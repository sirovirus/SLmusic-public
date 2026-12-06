package com.siroloki.slmusic.domain.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class NightAudioProcessor : BaseAudioProcessor() {
    @Volatile var compress = false
    private val compressor = NightCompressor()
    private var partial = ByteBuffer.allocate(0)
    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (input.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(input)
        return input
    }
    override fun queueInput(input: ByteBuffer) {
        val frameBytes = inputAudioFormat.channelCount * 2
        if (partial.capacity() != frameBytes) partial = ByteBuffer.allocate(frameBytes).order(java.nio.ByteOrder.nativeOrder())
        val output = replaceOutputBuffer((partial.position() + input.remaining()) / frameBytes * frameBytes)
        val compression = compress
        if (!compression) compressor.reset()
        if (!compression && partial.position() == 0 && input.remaining() % frameBytes == 0) output.put(input)
        else while (input.hasRemaining()) {
            val count = minOf(input.remaining(), partial.remaining())
            repeat(count) { partial.put(input.get()) }
            if (!partial.hasRemaining()) {
                partial.flip()
                var peak = 0f
                repeat(inputAudioFormat.channelCount) { peak = maxOf(peak, abs(partial.short.toInt()) / 32768f) }
                val gain = if (compression) compressor.gain(peak, inputAudioFormat.sampleRate) else 1f
                partial.rewind()
                repeat(inputAudioFormat.channelCount) { output.putShort((partial.short * gain).toInt().coerceIn(-32768, 32767).toShort()) }
                partial.clear()
            }
        }
        output.flip()
    }
    override fun onFlush() { compressor.reset(); partial.clear() }
    // An incomplete final PCM frame is invalid; never combine it with a subsequent song.
    override fun onQueueEndOfStream() { partial.clear() }
}
