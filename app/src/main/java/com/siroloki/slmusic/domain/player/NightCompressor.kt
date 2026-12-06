package com.siroloki.slmusic.domain.player

import kotlin.math.*

// 2026-11-02: linked-channel peak compression keeps stereo balance on Equalizer-only devices.
class NightCompressor {
    private var envelope = 0.0
    fun reset() { envelope = 0.0 }
    fun gain(peak: Float, sampleRate: Int): Float {
        val coefficient = exp(-1.0 / (sampleRate * if (peak > envelope) .005 else .160))
        envelope = coefficient * envelope + (1 - coefficient) * peak
        // 2026-11-02: mild compression + makeup avoids the former muffled, very quiet night output.
        val threshold = 10.0.pow(-20.0 / 20)
        val gain = 10.0.pow(4.0 / 20) * if (envelope <= threshold) 1.0 else (threshold / envelope).pow(.5)
        return minOf(gain.toFloat(), if (peak > 0f) .89125f / peak else Float.MAX_VALUE)
    }
}
