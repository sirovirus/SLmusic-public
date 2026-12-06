package com.siroloki.slmusic.data.source

import com.siroloki.slmusic.data.network.HttpStreamResource
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream

class RemoteRangeSourceTest {
    @Test fun repeatedSeeksOnlyConnectAtTheRequestedOffsetAndCloseTheirResources() {
        val offsets = mutableListOf<Long>()
        var closed = 0
        val source = RemoteRangeSource { start ->
            offsets += start
            object : HttpStreamResource {
                override val totalLength = 100L
                override fun openStream(offset: Long): InputStream {
                    assertEquals(start, offset)
                    return ByteArray(100 - offset.toInt()) { offset.toByte() }.inputStream()
                }
                override fun close() { closed++ }
            }
        }
        assertEquals(100L, source.length)
        repeat(3) { assertEquals(100L, source.length) }
        for (offset in listOf(40L, 80L, 5L)) source.open(offset).use { assertEquals(offset.toInt(), it.read()) }
        assertEquals(listOf(0L, 40L, 80L, 5L), offsets)
        assertEquals(4, closed)
    }

    @Test fun openingBeforeLengthAvoidsAnExtraProbeAndFailuresCloseTheConnection() {
        var connects = 0
        var closes = 0
        var size = 100L
        val source = RemoteRangeSource {
            connects++
            object : HttpStreamResource {
                override val totalLength = size
                override fun openStream(offset: Long) = byteArrayOf(42).inputStream()
                override fun close() { closes++ }
            }
        }
        source.open(20).use { assertEquals(42, it.read()) }
        assertEquals(100L, source.length)
        assertEquals(1, connects)
        size = 99
        assertThrows(IOException::class.java) { source.open(30) }
        assertEquals(2, closes)
        assertEquals(99L, source.length)
        source.open(30).use { assertEquals(42, it.read()) }
        assertEquals(4, closes)
    }

    // 2026-11-01: HEAD gave the size; a chunked 200 GET (unknown length) must still play.
    @Test fun unknownLengthDataReplyUsesTheProbedSize() {
        val source = RemoteRangeSource({ 3L }) {
            object : HttpStreamResource {
                override val totalLength = -1L
                override fun openStream(offset: Long): InputStream = byteArrayOf(1, 2, 3).inputStream()
                override fun close() {}
            }
        }
        assertEquals(3L, source.length)
        source.open(0).use { assertArrayEquals(byteArrayOf(1, 2, 3), it.readBytes()) }
        assertThrows(IOException::class.java) { RemoteRangeSource { object : HttpStreamResource {
            override val totalLength = -1L
            override fun openStream(offset: Long): InputStream = ByteArray(0).inputStream()
            override fun close() {}
        } }.length }
    }
}
