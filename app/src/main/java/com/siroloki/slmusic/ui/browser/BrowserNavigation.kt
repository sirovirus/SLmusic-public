package com.siroloki.slmusic.ui.browser

import com.siroloki.slmusic.data.model.MediaItem
import java.util.Locale

class BrowserNavigation(root: String, title: String) {
    enum class Sort { NAME, DATE, SIZE }
    private val trail = mutableListOf(root to title)
    val path get() = trail.last().first
    val crumbs get() = trail.toList()
    fun enter(path: String, title: String) { trail += path to title }
    fun go(index: Int) { require(index in trail.indices); while (trail.lastIndex > index) trail.removeAt(trail.lastIndex) }
    fun back(): Boolean = if (trail.size > 1) { go(trail.lastIndex - 1); true } else false
    companion object {
        fun sorted(items: List<MediaItem>, sort: Sort): List<MediaItem> = items.sortedWith(compareBy<MediaItem> { !it.isDirectory }.then(
            when (sort) {
                Sort.NAME -> compareBy { it.name.lowercase(Locale.ROOT) }
                Sort.DATE -> compareByDescending { it.modified }
                Sort.SIZE -> compareByDescending { it.size }
            }))
        fun audio(items: List<MediaItem>) = items.filter { it.isAudio && !it.isDirectory }
        fun lyricStems(items: List<MediaItem>) = items.filter { it.isLyric }.map { it.name.substringBeforeLast('.').lowercase(Locale.ROOT) }.toSet()
    }
}
