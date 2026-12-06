package com.siroloki.slmusic.domain.player

import java.util.Locale

// 2026-11-01: zero/unknown bitrate is absent metadata, never a measured 0 kbps.
internal fun formatAudioInfo(codec: String, rate: Int, channels: Int, bitrate: Int): String =
    buildList {
        add(codec.trim().uppercase(Locale.ROOT))
        add(if (rate >= 1_000_000) "%.2f MHz".format(rate / 1_000_000.0) else "%.1f kHz".format(rate / 1000.0))
        add("$channels ch")
        if (bitrate >= 1000) add("${bitrate / 1000} kbps")
    }.joinToString(" · ")
