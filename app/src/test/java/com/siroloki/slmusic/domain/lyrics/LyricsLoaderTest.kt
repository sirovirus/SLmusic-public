package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import org.junit.Assert.*
import org.junit.Test

class LyricsLoaderTest {
    @Test fun inaccessibleSidecarStillLoadsEmbeddedLyrics() {
        val embedded = listOf(LyricLine(1000, "태그 가사"))
        assertEquals(embedded, LyricsLoader.load({ throw IllegalArgumentException("Not a document URI") }, { embedded }))
    }
    @Test fun emptySidecarFallsBackAndValidLrcTakesPrecedence() {
        val tag = listOf(LyricLine(-1, "tag"))
        assertEquals(tag, LyricsLoader.load({ emptyList() }, { tag }))
        val lrc = listOf(LyricLine(2000, "lrc"))
        assertEquals(lrc, LyricsLoader.load({ lrc }, { error("Tag must not be read") }))
    }
}
