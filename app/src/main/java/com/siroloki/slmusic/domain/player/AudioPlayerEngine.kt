package com.siroloki.slmusic.domain.player

interface AudioPlayerEngine : AutoCloseable {
    val time: Long
    val duration: Long
    val playing: Boolean
    fun load(url: String, position: Long = 0)
    fun play()
    fun pause()
    fun seek(position: Long)
    fun volume(value: Int)
    fun metadata(key: Int): String? = null
    fun audioInfo(): String = ""
}
