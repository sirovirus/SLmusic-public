package com.siroloki.slmusic.data.model

import java.io.Serializable

data class MediaItem(val name: String, val path: String, val isDirectory: Boolean, val size: Long = 0, val isAudio: Boolean = false, val modified: Long = 0) : Serializable {
    val isZip get() = !isDirectory && extension(name) == "zip"
    val isLyric get() = !isDirectory && extension(name) == "lrc"
    companion object {
        val AUDIO_EXTENSIONS = setOf("mp3", "aac", "m4a", "flac", "alac", "wav", "wave", "ogg", "oga", "opus", "ape", "wma", "dsf", "dff", "aif", "aiff", "wv", "mpc", "amr", "m4b")
        fun extension(name: String) = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        fun isAudioFile(name: String) = extension(name) in AUDIO_EXTENSIONS
    }
}
