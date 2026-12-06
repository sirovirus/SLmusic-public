package com.siroloki.slmusic.data.model

/** A negative time marks an unsynchronized lyric, which must not be used for seeking. */
data class LyricLine(val timeMs: Long, val text: String)
