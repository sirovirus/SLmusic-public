package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine

object LrcParser {
    private const val MAX_LINES = 20_000
    private val timestamp = Regex("\\[(\\d+):([0-5]\\d)(?:[.:](\\d{1,3}))?]")
    private val offset = Regex("\\[offset:([+-]?\\d+)]", RegexOption.IGNORE_CASE)
    private val metadata = Regex("^\\[[A-Za-z]+:.*]$")
    private val malformedTime = Regex("^\\[\\d+:")

    fun parse(text: String): List<LyricLine> {
        val correction = offset.findAll(text).lastOrNull()?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val timed = mutableListOf<LyricLine>()
        val plain = mutableListOf<LyricLine>()
        text.removePrefix("\uFEFF").lineSequence().forEach { raw ->
            val line = raw.trim()
            var end = 0
            val times = mutableListOf<Long>()
            for (match in timestamp.findAll(line)) {
                if (match.range.first != end) break
                val minutes = match.groupValues[1].toLongOrNull()
                if (minutes != null && minutes <= (Long.MAX_VALUE - 60_000) / 60_000) {
                    val fraction = match.groupValues[3].padEnd(3, '0').toLong()
                    val base = minutes * 60_000 + match.groupValues[2].toLong() * 1000 + fraction
                    // LRC format offset advances lyrics when positive; user delay is separate.
                    val corrected = when {
                        correction >= 0 -> (base - correction).coerceAtLeast(0)
                        base > Long.MAX_VALUE + correction -> Long.MAX_VALUE
                        else -> base - correction
                    }
                    if (timed.size + times.size < MAX_LINES) times += corrected
                }
                end = match.range.last + 1
            }
            // 2026-11-01: share one body across timestamps and bound expanded rows to avoid OOM.
            if (end > 0) {
                val body = line.substring(end).trim()
                times.forEach { timed += LyricLine(it, body) }
            } else if (plain.size < MAX_LINES && line.isNotEmpty() && !malformedTime.containsMatchIn(line) && !metadata.matches(line)) plain += LyricLine(-1, line)
        }
        return if (timed.isNotEmpty()) timed.sortedBy { it.timeMs } else plain
    }
}
