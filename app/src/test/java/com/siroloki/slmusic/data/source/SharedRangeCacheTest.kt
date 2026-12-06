package com.siroloki.slmusic.data.source

import com.siroloki.slmusic.data.model.AudioTrack
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class SharedRangeCacheTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun slowArchiveCreationDoesNotBlockACachedCurrentArchive() {
        val cache = BoundedCache<String, String>(4)
        cache.getOrPut("current") { "playing" }
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val next = workers.submit<String> { cache.getOrPut("next") {
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); "next"
            } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val current = workers.submit<String> { cache.getOrPut("current") { error("already cached") } }
            assertEquals("playing", current.get(500, TimeUnit.MILLISECONDS))
            assertFalse(next.isDone)
            release.countDown(); assertEquals("next", next.get(2, TimeUnit.SECONDS))
        } finally { release.countDown(); workers.shutdownNow() }
    }
    @Test fun cancelledSpeculativeArchiveOwnerDoesNotFailItsForegroundWaiter() {
        val bytes = SharedRangeCache(temp.newFolder(), 64, 256)
        val archives = BoundedCache<String, String>(4)
        val entered = CountDownLatch(1); val released = CountDownLatch(1); val opens = AtomicInteger()
        val index = bytes.source("index", { SharedRangeCache.Stamp(64, "one") }) {
            object : RangeSource {
                override val length = 64L
                override fun open(offset: Long): InputStream {
                    if (opens.incrementAndGet() > 1) return ByteArrayInputStream(ByteArray(64) { 65 })
                    return object : InputStream() {
                        override fun read(): Int = error("bulk expected")
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            entered.countDown(); check(released.await(5, TimeUnit.SECONDS)); return -1
                        }
                        override fun close() { released.countDown() }
                    }
                }
            }
        }
        val parse = { index.open().use { assertEquals(65, it.read()) }; "complete" }
        val foregroundThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val foreground = Executors.newSingleThreadExecutor()
        try { NextReadAhead(bytes).use { reader ->
            reader.current("playing"); reader.select("speculative") { archives.getOrPut("zip", parse); index }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val result = foreground.submit<String> {
                foregroundThread.set(Thread.currentThread()); archives.getOrPut("zip", parse)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (foregroundThread.get()?.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals(Thread.State.WAITING, foregroundThread.get()?.state)
            reader.current("manual-track-in-same-zip")
            assertEquals("complete", result.get(2, TimeUnit.SECONDS))
            assertEquals(2, opens.get())
            assertEquals("complete", archives.getOrPut("zip") { error("successful retry was not cached") })
        } } finally { released.countDown(); foreground.shutdownNow() }
    }
    @Test fun replacingNextTrackAlsoCancelsRemoteReadsDuringItsSourceCreation() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 256)
        val entered = CountDownLatch(1); val released = CountDownLatch(1)
        val closed = CountDownLatch(1); val replacementRead = CountDownLatch(1)
        val archive = cache.source("archive-index", { SharedRangeCache.Stamp(64, "one") }) {
            object : RangeSource {
                override val length = 64L
                override fun open(offset: Long) = object : InputStream() {
                    override fun read(): Int = error("bulk expected")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        entered.countDown(); check(released.await(5, TimeUnit.SECONDS))
                        throw InterruptedIOException("closed speculative index")
                    }
                    override fun close() { closed.countDown(); released.countDown() }
                }
            }
        }
        val replacement = cache.source("replacement", { SharedRangeCache.Stamp(64, "one") }) {
            object : RangeSource {
                override val length = 64L
                override fun open(offset: Long): InputStream {
                    replacementRead.countDown(); return ByteArrayInputStream(ByteArray(64))
                }
            }
        }
        NextReadAhead(cache).use { reader ->
            reader.current("playing")
            reader.select("old") {
                archive.open().use { it.read() } // ZIP indexing happens while resolving the source.
                archive
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            reader.select("new") { replacement }
            assertTrue("source creation was outside the cancellation context", closed.await(1, TimeUnit.SECONDS))
            assertTrue("cancelled index blocked the new selection", replacementRead.await(2, TimeUnit.SECONDS))
        }
    }
    @Test fun archiveCreationIsSingleFlightAndClearCannotRepublishAnOldCreation() {
        val cache = BoundedCache<String, Any>(4)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(4); val attempts = AtomicInteger()
        val old = Any(); val fresh = Any()
        try {
            val first = workers.submit<Any> { cache.getOrPut("old") {
                attempts.incrementAndGet(); entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); old
            } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            cache.clear()
            assertSame(fresh, cache.getOrPut("old") { fresh })
            release.countDown(); assertSame(old, first.get(2, TimeUnit.SECONDS))
            assertSame(fresh, cache.getOrPut("old") { error("clear republished old creation") })
            val start = CountDownLatch(1); val creators = AtomicInteger()
            val jobs = (1..4).map { workers.submit<Any> {
                start.await(); cache.getOrPut("shared") { creators.incrementAndGet(); Any() }
            } }
            start.countDown(); val value = jobs.first().get(2, TimeUnit.SECONDS)
            jobs.forEach { assertSame(value, it.get(2, TimeUnit.SECONDS)) }
            assertEquals(1, creators.get()); assertEquals(1, attempts.get())
        } finally { release.countDown(); workers.shutdownNow() }
    }
    private class Remote(var data: ByteArray = ByteArray(192) { it.toByte() }, var revision: String = "v1") {
        val bytes = AtomicInteger(); val opens = AtomicInteger(); val largest = AtomicInteger()
        fun factory() = object : RangeSource {
            override val length get() = data.size.toLong()
            override fun open(offset: Long): InputStream {
                opens.incrementAndGet()
                return object : ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        largest.accumulateAndGet(len, ::maxOf)
                        return super.read(b, off, len).also { if (it > 0) bytes.addAndGet(it) }
                    }
                }
            }
        }
        fun cached(cache: SharedRangeCache, identity: String = "server/track") =
            cache.source(identity, { SharedRangeCache.Stamp(data.size.toLong(), revision) }, ::factory)
    }
    @Test fun prefetchedBytesAreReusedByPlaybackAndPermanentDownload() {
        val remote = Remote(); val cache = SharedRangeCache(temp.newFolder(), 64, 256)
        cache.prefetch(remote.cached(cache), 64)
        assertEquals(64, remote.bytes.get())
        assertArrayEquals(remote.data.copyOfRange(9, 25), remote.cached(cache).open(9).use { it.readNBytes(16) })
        assertEquals("playback reread the prefetched block", 64, remote.bytes.get())
        val track = AudioTrack("1|/track.flac", 1, "/track.flac", "track.flac")
        val library = OfflineLibrary(temp.newFolder())
        assertNull(library.local(track)); assertTrue(library.entries.value.isEmpty())
        library.download(track, remote.cached(cache), { false })
        assertArrayEquals(remote.data, library.local(track)!!.readBytes())
        assertEquals("download fetched prefetched bytes again", remote.data.size, remote.bytes.get())
        cache.close()
        assertArrayEquals(remote.data, library.local(track)!!.readBytes())
    }
    @Test fun sameLengthReplacementAndServerIdentityNeverReuseOldBytes() {
        val remote = Remote(); val cache = SharedRangeCache(temp.newFolder(), 64, 256)
        cache.prefetch(remote.cached(cache), 64)
        remote.data = ByteArray(192) { 77 }; remote.revision = "v2"
        assertEquals(77, remote.cached(cache).open().use { it.read() })
        assertEquals(128, remote.bytes.get())
        assertEquals(77, remote.cached(cache, "changed-account-or-server").open().use { it.read() })
        assertEquals(192, remote.bytes.get())
    }
    @Test fun diskAndNetworkBufferHaveHardBounds() {
        val remote = Remote(ByteArray(1024)); val cache = SharedRangeCache(temp.newFolder(), 64, 128)
        remote.cached(cache).open().use { assertEquals(1024, it.readBytes().size) }
        assertTrue(cache.bytesOnDisk() <= 128)
        assertTrue(remote.largest.get() <= 64)
    }
    @Test fun consecutiveMissesKeepTheSameRemoteInput() {
        val remote = Remote(ByteArray(1024)); val cache = SharedRangeCache(temp.newFolder(), 64, 128)
        remote.cached(cache).open().use { assertEquals(1024, it.readBytes().size) }
        assertEquals("one new protocol connection per block", 1, remote.opens.get())
    }
    @Test fun simultaneousReadersDownloadTheSameBlockOnce() {
        val remote = Remote(); val cache = SharedRangeCache(temp.newFolder(), 64, 256)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..4).map { workers.submit<ByteArray> { remote.cached(cache).open().use { it.readNBytes(32) } } }
            jobs.forEach { assertArrayEquals(remote.data.copyOfRange(0, 32), it.get(3, TimeUnit.SECONDS)) }
            assertEquals(64, remote.bytes.get())
        } finally { workers.shutdownNow() }
    }
    @Test fun cancellingAReadClosesTheRemoteAndNeverCommitsAPartialBlock() {
        val entered = CountDownLatch(1); val released = CountDownLatch(1)
        val cache = SharedRangeCache(temp.newFolder(), 64, 128)
        val token = SharedRangeCache.Cancellation()
        val source = cache.source("cancel", { SharedRangeCache.Stamp(64, "one") }) {
            object : RangeSource {
                override val length = 64L
                override fun open(offset: Long) = object : InputStream() {
                    override fun read(): Int = error("bulk expected")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        entered.countDown(); assertTrue(released.await(2, TimeUnit.SECONDS)); throw InterruptedIOException("closed")
                    }
                    override fun close() { released.countDown() }
                }
            }
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val job = worker.submit { try { cache.prefetch(source, cancel = token); fail("cancel ignored") } catch (_: java.io.IOException) {} }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); token.cancel(); job.get(2, TimeUnit.SECONDS)
            assertEquals(0L, cache.bytesOnDisk())
        } finally { released.countDown(); worker.shutdownNow() }
    }
    @Test fun sourcesWithoutARevisionAreNeverSpeculativelyDownloaded() {
        val remote = Remote(); val cache = SharedRangeCache(temp.newFolder(), 64, 128)
        val source = cache.source("unknown", { null }, remote::factory)
        try { cache.prefetch(source); fail("unvalidated prefetch") } catch (_: IOException) {}
        assertEquals(0, remote.opens.get()); assertEquals(0L, cache.bytesOnDisk())
        assertArrayEquals(remote.data, source.open().use { it.readBytes() })
    }
    @Test fun nextReplacementClosesTheOldReadAndDoesNotDownloadTheSameSelectionTwice() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 256)
        val entered = CountDownLatch(1); val closed = CountDownLatch(1); val finished = CountDownLatch(1)
        val old = cache.source("old", { SharedRangeCache.Stamp(64, "v1") }) {
            object : RangeSource {
                override val length = 64L
                override fun open(offset: Long) = object : InputStream() {
                    override fun read(): Int = error("bulk expected")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        entered.countDown(); closed.await(3, TimeUnit.SECONDS); throw InterruptedIOException("closed")
                    }
                    override fun close() { closed.countDown() }
                }
            }
        }
        val next = Remote(ByteArray(64))
        NextReadAhead(cache).use { reader ->
            reader.current("playing"); reader.select("old") { old }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            reader.select("next") { next.cached(cache).also { finished.countDown() } }
            assertTrue(closed.await(2, TimeUnit.SECONDS)); assertTrue(finished.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (next.bytes.get() != 64 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(64, next.bytes.get())
            reader.select("next") { error("duplicate prefetch") }
            assertArrayEquals(next.data, next.cached(cache).open().use { it.readBytes() })
            assertEquals(64, next.bytes.get())
            reader.cancel()
        }
    }
    @Test fun cancelledSpeculationDoesNotFailTheForegroundReaderWaitingForItsBlock() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 128)
        val entered = CountDownLatch(1); val released = CountDownLatch(1)
        val opens = AtomicInteger()
        fun source() = cache.source("same", { SharedRangeCache.Stamp(64, "v1") }) {
            object : RangeSource {
                override val length = 64L
                override fun open(offset: Long): InputStream = if (opens.incrementAndGet() > 1) ByteArrayInputStream(ByteArray(64) { 42 })
                else object : InputStream() {
                    override fun read() = error("bulk expected")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        entered.countDown(); released.await(3, TimeUnit.SECONDS); throw IOException("socket closed")
                    }
                    override fun close() { released.countDown() }
                }
            }
        }
        val workers = Executors.newFixedThreadPool(2); val cancel = SharedRangeCache.Cancellation()
        try {
            val speculative = workers.submit { try { cache.prefetch(source(), cancel = cancel) } catch (_: IOException) {} }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val read = workers.submit<ByteArray> { source().open().use { it.readBytes() } }
            Thread.sleep(100); cancel.cancel()
            assertArrayEquals(ByteArray(64) { 42 }, read.get(3, TimeUnit.SECONDS))
            speculative.get(3, TimeUnit.SECONDS)
            assertEquals(2, opens.get())
        } finally { released.countDown(); workers.shutdownNow() }
    }
    @Test fun foregroundReadDefersANewSpeculativeTransfer() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 256)
        val entered = CountDownLatch(1); val released = CountDownLatch(1)
        val foreground = cache.source("current", { SharedRangeCache.Stamp(64, "v1") }) {
            object : RangeSource {
                override val length = 64L
                override fun open(offset: Long) = object : ByteArrayInputStream(ByteArray(64)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        entered.countDown(); assertTrue(released.await(3, TimeUnit.SECONDS)); return super.read(b, off, len)
                    }
                }
            }
        }
        val next = Remote(ByteArray(64)); val workers = Executors.newFixedThreadPool(2)
        try {
            val playing = workers.submit { foreground.open().use { it.readBytes() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val preload = workers.submit { cache.prefetch(next.cached(cache)) }
            Thread.sleep(100); assertEquals(0, next.opens.get())
            released.countDown(); playing.get(3, TimeUnit.SECONDS); preload.get(3, TimeUnit.SECONDS)
            assertEquals(64, next.bytes.get())
        } finally { released.countDown(); workers.shutdownNow() }
    }
    @Test fun unavailableTemporaryDiskDoesNotBreakPlayback() {
        val folder = temp.newFolder(); val cache = SharedRangeCache(folder, 64, 128)
        assertTrue(folder.delete()); folder.writeText("cache is unavailable")
        val remote = Remote(ByteArray(128) { 9 })
        assertArrayEquals(remote.data, remote.cached(cache).open().use { it.readBytes() })
    }
    @Test fun manyTinyFilesAreBoundedByEntryCountToo() {
        val folder = temp.newFolder(); val cache = SharedRangeCache(folder, 64, 128, 2)
        val remote = Remote(byteArrayOf(7))
        (1..3).forEach { cache.prefetch(remote.cached(cache, "file$it"), 1) }
        assertTrue(folder.listFiles()!!.size <= 2)
        assertEquals(7, remote.cached(cache, "file1").open().use { it.read() })
        assertEquals("oldest tiny entry was not evicted", 4, remote.bytes.get())
    }
    @Test fun unversionedSourcesKeepTheExistingProbeAndOpenContext() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 128)
        val source = cache.source("no revision", { null }) {
            object : RangeSource {
                private var probed = false
                override val length: Long get() { probed = true; return 3 }
                override fun open(offset: Long): InputStream {
                    check(probed) { "GET without size needs the previous HEAD result" }
                    return ByteArrayInputStream(byteArrayOf(4, 5, 6))
                }
            }
        }
        assertEquals(3, source.length)
        assertArrayEquals(byteArrayOf(4, 5, 6), source.open().use { it.readBytes() })
        assertEquals(0L, cache.bytesOnDisk())
    }
    @Test fun incompleteDirectorySizeDoesNotOverrideTheProtocolLength() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 128)
        val remote = Remote(ByteArray(128) { 3 })
        val source = cache.source("directory length", { SharedRangeCache.Stamp(0, "modified-one") }, remote::factory)
        assertEquals(128, source.length)
        assertArrayEquals(remote.data, source.open().use { it.readBytes() })
    }
    @Test fun unrelatedReadersStillHaveAtMostTwoNetworkCopyBuffers() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 256)
        val active = AtomicInteger(); val maximum = AtomicInteger()
        val twoStarted = CountDownLatch(2); val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..4).map { identity -> workers.submit<ByteArray> {
                val source = cache.source("reader$identity", { SharedRangeCache.Stamp(64, "v1") }) {
                    object : RangeSource {
                        override val length = 64L
                        override fun open(offset: Long) = object : ByteArrayInputStream(ByteArray(64) { 8 }) {
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                val count = active.incrementAndGet(); maximum.accumulateAndGet(count, ::maxOf); twoStarted.countDown()
                                try { assertTrue(release.await(5, TimeUnit.SECONDS)); return super.read(b, off, len) }
                                finally { active.decrementAndGet() }
                            }
                        }
                    }
                }
                source.open().use { it.readBytes() }
            } }
            assertTrue(twoStarted.await(5, TimeUnit.SECONDS)); assertEquals(2, active.get())
            release.countDown()
            jobs.forEach { assertArrayEquals(ByteArray(64) { 8 }, it.get(5, TimeUnit.SECONDS)) }
            assertTrue(maximum.get() <= 2); assertTrue(cache.bytesOnDisk() <= 256)
        } finally { release.countDown(); workers.shutdownNow() }
    }
    @Test fun changedRemoteCannotPolluteAnOldRevisionWhenReopeningAfterACacheHit() {
        val cache = SharedRangeCache(temp.newFolder(), 64, 256); val remote = Remote()
        remote.cached(cache).open(64).use { assertEquals(64, it.readNBytes(64).size) }
        remote.cached(cache).open().use { input ->
            assertEquals(64, input.readNBytes(64).size)
            assertEquals(64, input.readNBytes(64).size)
            remote.data = ByteArray(192) { 99 }; remote.revision = "new-file"
            try { input.read(); fail("new revision was stored under the old key") } catch (_: IOException) {}
        }
    }
}
