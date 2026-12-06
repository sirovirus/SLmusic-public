package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.source.RangeSource
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LyricsCancellationTest {
    @Test fun cancellingTrackClosesItsBlockedLyricsStreamAndDoesNotStartEmbeddedFallback() = runBlocking {
        val reading = CountDownLatch(1)
        val released = CountDownLatch(1)
        val closed = AtomicBoolean()
        val fallback = AtomicBoolean()
        val source = object : RangeSource {
            override val length = 10L
            override fun open(offset: Long) = object : InputStream() {
                override fun read(): Int {
                    reading.countDown()
                    try { released.await() } catch (_: InterruptedException) { throw InterruptedIOException("cancelled") }
                    return -1
                }
                override fun close() { closed.set(true); released.countDown() }
            }
        }
        val parent = launch(Dispatchers.Default) {
            launch { LyricsLoader.loadForTrack({ source }, { fallback.set(true); source }) }
        }
        try {
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            withTimeout(3000) { parent.cancelAndJoin() }
            assertTrue(closed.get())
            assertFalse(fallback.get())
        } finally { released.countDown(); parent.cancelAndJoin() }
    }
    @Test fun completedLyricsCloseResourcesAndReturnTheirResult() = runBlocking {
        var closed = false
        val bytes = "[00:01.00]line".toByteArray()
        val source = object : RangeSource {
            override val length = bytes.size.toLong()
            override fun open(offset: Long) = object : java.io.ByteArrayInputStream(bytes) {
                override fun close() { closed = true; super.close() }
            }
        }
        val result = LyricsLoader.loadForTrack({ source }, { error("unexpected fallback") })
        assertEquals("line", result.single().text)
        assertTrue(closed)
    }
}
