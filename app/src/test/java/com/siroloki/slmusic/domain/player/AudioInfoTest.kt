package com.siroloki.slmusic.domain.player

import org.junit.Assert.*
import org.junit.Test

class AudioInfoTest {
    @Test fun unknownAndSubKilobitBitratesNeverDisplayZeroKbps() {
        for (bitrate in listOf(-1, 0, 999)) {
            val info = formatAudioInfo("flac", 44100, 2, bitrate)
            assertTrue(info.startsWith("FLAC · "))
            assertFalse(info.contains("kbps"))
        }
    }
    @Test fun knownBitrateRemainsVisible() {
        assertTrue(formatAudioInfo("mp3", 48000, 2, 320000).endsWith("320 kbps"))
        assertTrue(formatAudioInfo("dsd", 2822400, 2, 0).contains("MHz"))
    }
}
