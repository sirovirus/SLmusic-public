package com.siroloki.slmusic.data.source

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BoundedCacheTest {
    @Test fun archiveCountEvictsTheLeastRecentlyUsedMetadata() {
        val cache = BoundedCache<String, Any>(2)
        val a = cache.getOrPut("a") { Any() }
        val b = cache.getOrPut("b") { Any() }
        assertSame(a, cache.getOrPut("a") { fail("cached"); Any() })
        cache.getOrPut("c") { Any() }
        assertNotSame(b, cache.getOrPut("b") { Any() })
        cache.clear()
        assertNotSame(a, cache.getOrPut("a") { Any() })
    }
    @Test fun weightLimitAndOversizedArchiveDoNotGrowRetainedMetadata() {
        val cache = BoundedCache<String, String>(10, 6) { it.length.toLong() }
        var loads = 0
        cache.getOrPut("a") { loads++; "aaaa" }
        cache.getOrPut("b") { "bbbb" }
        cache.getOrPut("a") { loads++; "aaaa" }
        repeat(2) { cache.getOrPut("huge") { loads++; "1234567" } }
        cache.getOrPut("a") { fail("oversized entry evicted useful metadata"); "" }
        assertEquals(4, loads)
    }
    @Test fun concurrentArchiveRequestsParseOnce() {
        val cache = BoundedCache<String, Any>(8)
        val loads = AtomicInteger()
        val executor = Executors.newFixedThreadPool(4)
        try {
            val results = (1..8).map { executor.submit<Any> { cache.getOrPut("zip") { loads.incrementAndGet(); Any() } } }
            val first = results.first().get(3, TimeUnit.SECONDS)
            results.forEach { assertSame(first, it.get(3, TimeUnit.SECONDS)) }
            assertEquals(1, loads.get())
        } finally { executor.shutdownNow() }
    }
}
