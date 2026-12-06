package com.siroloki.slmusic.desktop

/** 휠·드래그·키보드로 읽는 동안 현재 줄 강조는 유지하고 자동 스크롤만 잠시 멈춘다. */
class LyricsFollowState(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var touchedAt: Long? = null
    fun userInteraction() { touchedAt = now() }
    fun reset() { touchedAt = null }
    fun canFollow(focused: Boolean, adjusting: Boolean): Boolean =
        !focused && !adjusting && touchedAt?.let { now() - it >= 3_000 } != false
}
