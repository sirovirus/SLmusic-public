package com.siroloki.slmusic.ui.browser

import com.siroloki.slmusic.data.model.MediaItem
import org.junit.Assert.*
import org.junit.Test

class BrowserNavigationTest {
    @Test fun zipAndSafNavigationUseVisitedPathsInsteadOfGuessingParents() {
        val root = "content://provider/tree/primary%3AMusic"
        val nav = BrowserNavigation(root, "음악")
        nav.enter("content://provider/tree/primary%3AMusic/document/primary%3AMusic%2Fa.zip!/", "a.zip")
        nav.enter(nav.path + "앨범/", "앨범")
        assertEquals(listOf("음악", "a.zip", "앨범"), nav.crumbs.map { it.second })
        assertTrue(nav.back())
        assertTrue(nav.path.endsWith("a.zip!/"))
        nav.go(0)
        assertEquals(root, nav.path)
        assertFalse(nav.back())
    }

    @Test fun sortingKeepsFoldersFirstAndPairsLyricsIgnoringCase() {
        val items = listOf(MediaItem("song.FLAC", "/song.FLAC", false, 100, true), MediaItem("Song.LRC", "/Song.LRC", false), MediaItem("앨범", "/앨범", true))
        val sorted = BrowserNavigation.sorted(items, BrowserNavigation.Sort.SIZE)
        assertTrue(sorted.first().isDirectory)
        assertEquals(setOf("song"), BrowserNavigation.lyricStems(items))
        assertEquals(listOf("/song.FLAC"), BrowserNavigation.audio(items).map { it.path })
    }
}
