package com.siroloki.slmusic.domain.player

import com.siroloki.slmusic.data.model.AudioTrack

class PlaybackQueueManager {
    enum class Repeat { OFF, ALL, ONE }
    private val items = mutableListOf<AudioTrack>()
    private val visited = mutableSetOf<String>()
    private val history = mutableListOf<String>()
    var index = -1; private set
    private var planned: Int? = null
    var repeat = Repeat.OFF
        set(value) { field = value; planned = null }
    var shuffle = false
        set(value) { field = value; planned = null; visited.clear(); current?.let { visited += it.key } }
    val tracks: List<AudioTrack> get() = items.toList()
    val current: AudioTrack? get() = items.getOrNull(index)
    fun replace(tracks: List<AudioTrack>, start: Int = 0) {
        items.clear(); items.addAll(tracks); history.clear(); visited.clear(); planned = null
        index = if (items.isEmpty()) -1 else start.coerceIn(items.indices)
        current?.let { visited += it.key }
    }
    fun select(position: Int): AudioTrack? {
        if (position !in items.indices) return null
        planned = null; current?.let { history += it.key }
        index = position; current?.let { visited += it.key }; return current
    }
    fun next(automatic: Boolean = false): AudioTrack? {
        if (items.isEmpty()) return null
        if (automatic && repeat == Repeat.ONE) return current
        val next = peekNextIndex(automatic)
        if (next != null && shuffle && items.none { it.key !in visited }) {
            visited.clear(); current?.let { visited += it.key }
        }
        return next?.let { select(it) }
    }
    // 2026-11-02: reserve shuffle choice so preloaded audio and the displayed queue agree.
    fun peekNextIndex(automatic: Boolean = true): Int? {
        if (items.isEmpty()) return null
        if (automatic && repeat == Repeat.ONE) return index
        planned?.let { return it }
        val next = if (shuffle) {
            var candidates = items.indices.filter { items[it].key !in visited }
            if (candidates.isEmpty() && repeat == Repeat.ALL) {
                candidates = items.indices.filter { it != index }.ifEmpty { listOf(index) }
            }
            candidates.randomOrNull()
        } else (index + 1).takeIf { it < items.size } ?: if (repeat == Repeat.ALL) 0 else null
        planned = next
        return next
    }
    fun previous(): AudioTrack? {
        planned = null
        while (history.isNotEmpty()) {
            val previous = history.removeAt(history.lastIndex)
            val pos = items.indexOfFirst { it.key == previous }
            if (pos >= 0) { index = pos; return current }
        }
        index = (index - 1).coerceAtLeast(if (items.isEmpty()) -1 else 0); return current
    }
    fun remove(position: Int) {
        if (position !in items.indices) return
        planned = null
        val removed = items.removeAt(position)
        visited -= removed.key; history.removeAll { it == removed.key }
        if (position < index) index--
        index = if (items.isEmpty()) -1 else index.coerceIn(items.indices)
    }
    fun move(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices) return
        planned = null
        val currentKey = current?.key
        items.add(to, items.removeAt(from)); index = items.indexOfFirst { it.key == currentKey }
    }
}
