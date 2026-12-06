package com.siroloki.slmusic.data.source

import android.content.Context
import com.siroloki.slmusic.SLMusicApplication
import com.siroloki.slmusic.data.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.ByteArrayInputStream
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException
import okhttp3.mockwebserver.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SourceCacheIntegrationTest {
    private class Dav(val fileName: String = "track.flac", var bytes: ByteArray = ByteArray(128) { 1 }) : AutoCloseable {
        val web = MockWebServer(); val listings = AtomicInteger(); val gets = AtomicInteger()
        val firstBlockGets = AtomicInteger(); val sentBytes = AtomicLong()
        var revision = 1; var failReads = false; var publishRevision = true; var failListings = false
        val server get() = ServerEntity(id = 903, name = "fixture", type = ServerType.WEBDAV,
            host = "http://localhost", port = web.port, rootPath = "/dav", createdAt = 0)
        init {
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PROPFIND" -> { listings.incrementAndGet(); if (failListings) MockResponse().setResponseCode(503) else MockResponse().setResponseCode(207).setBody("""
                        <d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/$fileName</d:href>
                        <d:propstat><d:prop><d:getcontentlength>${bytes.size}</d:getcontentlength>
                        ${if (publishRevision) "<d:getlastmodified>Mon, 02 Nov 2026 01:00:0$revision GMT</d:getlastmodified>" else ""}</d:prop>
                        <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>
                    """.trimIndent()) }
                    "HEAD" -> MockResponse().setHeader("Content-Length", bytes.size)
                    "GET" -> {
                        gets.incrementAndGet()
                        if (failReads) MockResponse().setResponseCode(401) else {
                            val offset = request.getHeader("Range")!!.substringAfter("bytes=").substringBefore('-').toInt()
                            val end = minOf(bytes.lastIndex, request.getHeader("Range")!!.substringAfter('-').toInt())
                            if (offset == 0) firstBlockGets.incrementAndGet()
                            sentBytes.addAndGet((end - offset + 1).toLong())
                            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $offset-$end/${bytes.size}")
                                .setBody(okio.Buffer().write(bytes.copyOfRange(offset, end + 1)))
                        }
                    }
                    else -> MockResponse().setResponseCode(400)
                }
            }
            web.start()
        }
        override fun close() = web.close()
    }
    @Test fun unversionedAndFailedListingZipsReuseInflationWithinABoundedWindow() {
        val context: Context = RuntimeEnvironment.getApplication()
        val audio = ByteArray(128) { it.toByte() }
        val zip = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("song.flac")); it.write(audio); it.closeEntry()
        } }.toByteArray()
        for (listingFailure in listOf(false, true)) Dav("archive.zip", zip).use { dav ->
            dav.publishRevision = false; dav.failListings = listingFailure
            val clock = AtomicLong()
            MediaSourceResolver(context, nanoTime = clock::get) { "" }.use { resolver ->
                val path = "/dav/archive.zip!/song.flac"
                assertArrayEquals(audio, resolver.source(dav.server, path).open().use { it.readBytes() })
                val reads = dav.gets.get()
                repeat(4) { assertArrayEquals(audio, resolver.source(dav.server, path).open().use { it.readBytes() }) }
                assertEquals("unknown ZIP revision rebuilt its inflated entry on each range", reads, dav.gets.get())
                assertEquals("failed/absent metadata was queried on every range", 1, dav.listings.get())
                clock.addAndGet(TimeUnit.SECONDS.toNanos(31))
                assertArrayEquals(audio, resolver.source(dav.server, path).open().use { it.readBytes() })
                assertEquals(2, dav.listings.get())
                assertTrue("unversioned archive was retained forever", dav.gets.get() > reads)
            }
        }
    }
    @Test fun compressedZipReadAheadIsBoundedAndPlaybackReusesItsRemotePrefix() {
        val context: Context = RuntimeEnvironment.getApplication()
        val audio = ByteArray(3 * 1024 * 1024).also { java.util.Random(7).nextBytes(it) }
        val zip = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("song.flac")); it.write(audio); it.closeEntry()
        } }.toByteArray()
        Dav("archive.zip", zip).use { dav ->
            val offline = OfflineLibrary(File(context.filesDir, "zip-prefix-offline"))
            MediaSourceResolver(context, offline) { "" }.use { resolver ->
                val ahead = resolver.readAheadSource(dav.server, "/dav/archive.zip!/song.flac")
                val prefix = ahead.open().use { it.readBytes() }
                assertTrue("read-ahead inflated an entire ZIP track", prefix.size in 1..1024 * 1024)
                val offset = 30 + "song.flac".toByteArray().size
                assertArrayEquals(zip.copyOfRange(offset, offset + prefix.size), prefix)
                assertEquals(1, dav.firstBlockGets.get())
                assertTrue("read-ahead downloaded the whole ZIP", dav.sentBytes.get() < zip.size)
                assertTrue("read-ahead started a ZIP inflate worker", File(context.cacheDir, "zip_cache")
                    .listFiles().orEmpty().none { it.name.startsWith("slmusic-zip-") && it.name.endsWith(".tmp") })
                assertTrue(offline.entries.value.isEmpty())
                val playing = resolver.source(dav.server, "/dav/archive.zip!/song.flac")
                assertArrayEquals(audio.copyOfRange(0, 128), playing.open().use { it.readNBytes(128) })
                assertEquals("playback fetched the compressed prefix again", 1, dav.firstBlockGets.get())
                val track = AudioTrack("903|/dav/archive.zip!/song.flac", 903, "/dav/archive.zip!/song.flac", "song.flac")
                offline.download(track, resolver.source(dav.server, track.path), { false })
                assertArrayEquals(audio, offline.local(track)!!.readBytes())
                assertEquals("ZIP download fetched the prefetched block again", 1, dav.firstBlockGets.get())
            }
        }
    }
    @Test fun revisionsExpireAndProtocolErrorsRevalidateBeforeReusingBytes() {
        val context: Context = RuntimeEnvironment.getApplication(); val clock = AtomicLong()
        Dav().use { dav ->
            MediaSourceResolver(context, nanoTime = clock::get) { "" }.use { resolver ->
                val source = resolver.source(dav.server, "/dav/track.flac")
                repeat(4) {
                    assertEquals(128L, source.length)
                    assertEquals(1, source.open().use { it.read() })
                }
                assertEquals(1, dav.listings.get()); assertEquals(1, dav.gets.get())
                clock.addAndGet(TimeUnit.SECONDS.toNanos(31)); dav.revision = 2; dav.bytes = ByteArray(128) { 2 }
                assertEquals(2, source.open().use { it.read() })
                assertEquals(2, dav.listings.get()); assertEquals(2, dav.gets.get())
                val changedAccount = resolver.source(dav.server.copy(username = "other-fixture-account"), "/dav/track.flac")
                assertEquals(2, changedAccount.open().use { it.read() })
                assertEquals(3, dav.listings.get()); assertEquals(3, dav.gets.get())
                val failing = resolver.source(dav.server.copy(username = "failed-fixture-account"), "/dav/track.flac")
                dav.failReads = true
                try { failing.open().use { it.read() }; fail("failed protocol request was accepted") } catch (_: IOException) {}
                assertEquals(4, dav.listings.get())
                dav.failReads = false; dav.revision = 3; dav.bytes = ByteArray(128) { 3 }
                assertEquals(3, failing.open().use { it.read() })
                assertEquals("protocol failure did not expire the revision immediately", 5, dav.listings.get())
            }
        }
    }
    @Test fun zipRangesShareTheSameShortLivedRevisionAsTheirArchive() {
        val context: Context = RuntimeEnvironment.getApplication(); val audio = ByteArray(128) { it.toByte() }
        val clock = AtomicLong()
        val zip = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("song.flac")); it.write(audio); it.closeEntry()
        } }.toByteArray()
        Dav("archive.zip", zip).use { dav ->
            MediaSourceResolver(context, nanoTime = clock::get) { "" }.use { resolver ->
                repeat(4) {
                    assertEquals(1, resolver.list(dav.server, "/dav/archive.zip!/").size)
                    val source = resolver.source(dav.server, "/dav/archive.zip!/song.flac")
                    assertEquals(128L, source.length)
                    assertArrayEquals(audio, source.open().use { it.readBytes() })
                }
                assertEquals("ZIP range requests relisted the parent", 1, dav.listings.get())
                assertEquals(1, dav.gets.get())
                val changedAudio = ByteArray(128) { 77 }
                dav.bytes = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use {
                    it.putNextEntry(ZipEntry("song.flac")); it.write(changedAudio); it.closeEntry()
                } }.toByteArray()
                dav.revision = 2; clock.addAndGet(TimeUnit.SECONDS.toNanos(31))
                assertArrayEquals("ZIP revision reused an old inflated entry", changedAudio,
                    resolver.source(dav.server, "/dav/archive.zip!/song.flac").open().use { it.readBytes() })
                assertEquals(2, dav.listings.get()); assertEquals(2, dav.gets.get())
            }
        }
    }
    @Test @Config(application = SLMusicApplication::class)
    fun applicationLazyOfflineInjectionPrecedesRemoteMetadata() {
        val app = RuntimeEnvironment.getApplication() as SLMusicApplication
        val track = AudioTrack("904|/archive.zip!/song.flac", 904, "/archive.zip!/song.flac", "song.flac")
        app.offline.download(track, object : RangeSource {
            override val length = 3L
            override fun open(offset: Long) = ByteArrayInputStream(byteArrayOf(4, 5, 6))
        }, { false })
        val server = ServerEntity(id = 904, name = "offline", type = ServerType.WEBDAV, host = "must-not-connect.invalid", port = 443)
        assertEquals(3L, app.sources.source(server, track.path).length)
        assertArrayEquals(byteArrayOf(4, 5, 6), app.sources.source(server, track.path).open().use { it.readBytes() })
        app.sources.close()
    }
    @Test fun nextTrackBytesGoThroughResolverAndAreReusedByPlaybackAndOfflineSaving() {
        val context: Context = RuntimeEnvironment.getApplication()
        val offline = OfflineLibrary(File(context.filesDir, "offline-wire-test"))
        val data = ByteArray(128) { it.toByte() }
        val gets = AtomicInteger(); val listings = AtomicInteger(); val requested = CountDownLatch(1)
        MockWebServer().use { web ->
            web.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PROPFIND" -> { listings.incrementAndGet(); MockResponse().setResponseCode(207).setBody("""
                        <d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/track.flac</d:href>
                        <d:propstat><d:prop><d:getcontentlength>128</d:getcontentlength>
                        <d:getlastmodified>Mon, 02 Nov 2026 01:00:00 GMT</d:getlastmodified></d:prop>
                        <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>
                    """.trimIndent()) }
                    "HEAD" -> MockResponse().setHeader("Content-Length", 128)
                    "GET" -> {
                        assertEquals("bytes=0-1048575", request.getHeader("Range"))
                        gets.incrementAndGet(); requested.countDown()
                        MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-127/128")
                            .setBody(okio.Buffer().write(data))
                    }
                    else -> MockResponse().setResponseCode(400)
                }
            }
            web.start()
            val server = ServerEntity(id = 902, name = "fixture", type = ServerType.WEBDAV,
                host = "http://localhost", port = web.port, rootPath = "/dav")
            val track = AudioTrack("902|/dav/track.flac", 902, "/dav/track.flac", "track.flac")
            MediaSourceResolver(context, offline) { "" }.use { resolver ->
                resolver.newReadAhead().use { reader ->
                    reader.current("playing"); reader.select(track.key) { resolver.source(server, track.path) }
                    assertTrue(requested.await(5, TimeUnit.SECONDS))
                    assertArrayEquals(data.copyOfRange(17, 128), resolver.source(server, track.path).open(17).use { it.readBytes() })
                    assertEquals("player requested the prefix twice", 1, gets.get())
                    repeat(3) {
                        val source = resolver.source(server, track.path)
                        assertEquals(128L, source.length)
                        assertArrayEquals(data, source.open().use { it.readBytes() })
                    }
                    assertNull(offline.local(track)); assertTrue(offline.entries.value.isEmpty())
                    offline.download(track, resolver.source(server, track.path), { false })
                    assertArrayEquals(data, offline.local(track)!!.readBytes())
                    assertEquals("permanent download fetched the prefix twice", 1, gets.get())
                    assertEquals("every range request listed the whole parent folder", 1, listings.get())
                    assertArrayEquals(data, resolver.source(server.copy(host = "unreachable.invalid"), track.path).open().use { it.readBytes() })
                }
            }
            assertArrayEquals(data, offline.local(track)!!.readBytes())
        }
    }
    @Test fun completedOfflineWinsBeforeUnreachableRemoteEvenForVirtualPath() {
        val context: Context = RuntimeEnvironment.getApplication()
        val root = File(context.cacheDir, "offline-priority-test").apply { mkdirs() }
        val offline = OfflineLibrary(root)
        val track = AudioTrack("901|/archive.zip!/song.flac", 901, "/archive.zip!/song.flac", "song.flac")
        val bytes = byteArrayOf(11, 22, 33)
        offline.download(track, object : RangeSource {
            override val length = 3L
            override fun open(offset: Long) = ByteArrayInputStream(bytes)
        }, { false })
        val server = ServerEntity(id = 901, name = "offline", type = ServerType.WEBDAV,
            host = "must-not-connect.invalid", port = 443, username = "changed-account")
        MediaSourceResolver(context, offline).use { resolver ->
            assertArrayEquals(bytes, resolver.source(server, track.path).open().use { it.readBytes() })
        }
        assertArrayEquals(bytes, offline.local(track)!!.readBytes())
    }
}
