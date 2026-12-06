package com.siroloki.slmusic.domain.player

import com.siroloki.slmusic.data.model.AudioTrack
import org.junit.Assert.*
import org.junit.Test

class PlaybackQueueManagerTest {
    private fun tracks() = (0..2).map { AudioTrack("$it", 0, "/$it.mp3", "$it") }
    @Test fun stopsAtEndAndRepeatOneKeepsCurrent() {
        val q = PlaybackQueueManager()
        q.replace(tracks(), 2)
        assertNull(q.next(automatic = true))
        q.repeat = PlaybackQueueManager.Repeat.ONE
        assertEquals("2", q.next(automatic = true)?.key)
        q.repeat = PlaybackQueueManager.Repeat.ALL
        assertEquals("0", q.next(automatic = true)?.key)
    }
    @Test fun shuffleVisitsEachTrackBeforeRepeating() {
        val q = PlaybackQueueManager()
        q.replace(tracks(), 0); q.shuffle = true
        val visited = mutableSetOf(q.current!!.key)
        repeat(2) { visited += q.next(automatic = true)!!.key }
        assertEquals(setOf("0", "1", "2"), visited)
        assertNull(q.next(automatic = true))
    }
    @Test fun removeCurrentSelectsFollowingAndPreviousUsesHistory() {
        val q = PlaybackQueueManager(); q.replace(tracks(), 0)
        q.next(); q.remove(1)
        assertEquals("2", q.current?.key)
        assertEquals("0", q.previous()?.key)
        q.remove(0); q.remove(0)
        assertNull(q.current)
    }
}
