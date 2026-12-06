package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine

// 2026-11-02: each provider is independently timed and can fail without blocking fallback.
fun interface LyricsSource {
    val label: String get() = "온라인"
    suspend fun fetch(query: LyricsQuery): List<LyricLine>
}

data class LyricsResult(val lines: List<LyricLine> = emptyList(), val source: String = "") {
    val timed: Boolean get() = lines.any { it.timeMs >= 0 && it.text.isNotBlank() }
}

fun lyricsStatusText(loading: Boolean, result: LyricsResult, hasTrack: Boolean = true,
                     playbackMs: Long? = null, offsetMs: Long = 0): String {
    val source = result.source.ifBlank { "이전 저장(출처 미상)" }
    if (!hasTrack) return "음악을 선택해 주세요"
    if (loading) return if (result.lines.isNotEmpty() && !result.timed)
        "시간 정보 없는 가사 · 싱크 가사 찾는 중… · 출처: $source" else "가사 찾는 중…"
    if (result.lines.isEmpty()) return "가사 못 찾음 · 다시 찾기 또는 수동 검색"
    if (!result.timed) return "시간 정보 없는 가사 · 출처: $source"
    val first = LyricsSynchronizer.seekTime(result.lines.first(), offsetMs)
    val waiting = if (playbackMs != null && first != null && playbackMs < first) {
        " · 첫 가사 대기 · ${first / 60_000}:${(first / 1000 % 60).toString().padStart(2, '0')}"
    } else ""
    return "가사 가져옴 · 출처: $source$waiting"
}
