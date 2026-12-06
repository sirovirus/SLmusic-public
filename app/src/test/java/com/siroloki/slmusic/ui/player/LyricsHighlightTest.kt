package com.siroloki.slmusic.ui.player

import android.graphics.Color
import android.widget.FrameLayout
import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.domain.lyrics.LyricsSynchronizer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class LyricsHighlightTest {
    @Test fun firstBoundaryHighlightsRowAndRequestsScrollAgainOnTrackChange() {
        val lines = listOf(LyricLine(1250, "first"), LyricLine(4500, "second"))
        val adapter = LyricsAdapter({ _, _ -> }, { _, _ -> })
        adapter.submit(lines, 0, "song-a")
        assertFalse(adapter.highlight(LyricsSynchronizer.indexAt(lines, 1249)))
        assertTrue(adapter.highlight(LyricsSynchronizer.indexAt(lines, 1250)))
        val parent = FrameLayout(RuntimeEnvironment.getApplication())
        val holder = adapter.onCreateViewHolder(parent, 0)
        parent.addView(holder.text)
        adapter.onBindViewHolder(holder, 0)
        assertEquals(Color.WHITE, holder.text.currentTextColor)
        assertFalse(adapter.highlight(LyricsSynchronizer.indexAt(lines, 3300)))
        assertTrue(adapter.highlight(LyricsSynchronizer.indexAt(lines, 4500)))
        adapter.submit(lines, 0, "song-b")
        assertTrue("new song must request scrolling even with identical lyrics", adapter.highlight(1))
        assertTrue(adapter.highlight(LyricsSynchronizer.indexAt(lines, 1500)))
    }
    @Test fun plainRowsNeverHighlightOrSeek() {
        var seeks = 0
        val lines = listOf(LyricLine(-1, "plain"))
        val adapter = LyricsAdapter({ _, _ -> seeks++ }, { _, _ -> seeks++ })
        adapter.submit(lines, 0, "song")
        assertFalse(adapter.highlight(LyricsSynchronizer.indexAt(lines, 33000)))
        val parent = FrameLayout(RuntimeEnvironment.getApplication())
        val holder = adapter.onCreateViewHolder(parent, 0)
        parent.addView(holder.text)
        adapter.onBindViewHolder(holder, 0)
        holder.text.performClick()
        assertFalse(holder.text.performLongClick())
        assertEquals(0, seeks)
    }
}
