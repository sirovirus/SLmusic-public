package com.siroloki.slmusic.domain.player

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackRetryTest {
    @Test fun pauseOrStopCancelsAnAlreadyScheduledRetry() = runBlocking {
        val retry = PlaybackRetry(this)
        var called = false
        retry.schedule(60_000) { called = true }
        retry.cancel()
        yield()
        assertFalse(called)
    }
    @Test fun aNewTrackDiscardsTheOldTrackRetry() = runBlocking {
        val retry = PlaybackRetry(this)
        val loaded = mutableListOf<String>()
        retry.schedule(60_000) { loaded += "old track at old position" }
        retry.schedule(0) { loaded += "new track" }
        yield()
        assertEquals(listOf("new track"), loaded)
    }
}
