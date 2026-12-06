package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine

object LyricsSynchronizer {
    /** Input is ordered by time, as returned by LrcParser or LyricsExtractor. */
    // 2026-11-02: use the same offset for highlighting and seeks, preserving raw timestamps.
    fun indexAt(lines: List<LyricLine>, timeMs: Long, offsetMs: Long = 0): Int {
        if (lines.isEmpty() || lines[0].timeMs < 0) return -1
        var low = 0
        var high = lines.size
        while (low < high) {
            val mid = low + (high - low) / 2
            if (add(lines[mid].timeMs, offsetMs) <= timeMs) low = mid + 1 else high = mid
        }
        return low - 1
    }
    fun seekTime(line: LyricLine, offsetMs: Long): Long? =
        if (line.timeMs < 0) null else add(line.timeMs, offsetMs).coerceAtLeast(0)

    fun offsetToNow(line: LyricLine, playbackMs: Long): Long? =
        if (line.timeMs < 0) null else playbackMs.coerceAtLeast(0) - line.timeMs

    fun add(time: Long, offset: Long): Long = when {
        offset > 0 && time > Long.MAX_VALUE - offset -> Long.MAX_VALUE
        offset < 0 && time < Long.MIN_VALUE - offset -> Long.MIN_VALUE
        else -> time + offset
    }
}
