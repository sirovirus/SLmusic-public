package com.siroloki.slmusic.data.source

import com.siroloki.slmusic.data.model.MediaItem

object ArtworkFiles {
    fun parent(path: String): String = if ("!/" in path && '/' !in path.substringAfter("!/")) path.substringBefore("!/") + "!/"
        else path.substringBeforeLast('/', path.substringBeforeLast('\\', ""))
    fun candidates(items: List<MediaItem>): List<MediaItem> = listOf("folder.jpg", "cover.jpg").mapNotNull { name ->
        items.firstOrNull { !it.isDirectory && it.name.equals(name, true) }
    }
}
