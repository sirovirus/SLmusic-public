package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.network.LocalStreamServer
import com.siroloki.slmusic.data.prefs.PlaybackSnapshot
import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.domain.lyrics.lyricsTestTemporaryFolder
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

class OfflinePlaybackTest {
    @get:Rule val temp = lyricsTestTemporaryFolder()
    private val audio = ByteArray(180_000) { (it * 11).toByte() }
    private fun <T> ui(action: suspend () -> T): T = runBlocking { withTimeout(10_000) { withContext(Dispatchers.Swing) { action() } } }
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }
    private fun source() = object : RangeSource {
        override val length = audio.size.toLong()
        override fun open(offset: Long) = audio.inputStream().apply { skip(offset) }
    }
    @Test fun restoreRetainsOfflineTrackAndPositionEvenWhenNasServerNoLongerExists() {
        val dir = temp.newFolder()
        val track = AudioTrack("73|/music.mp3", 73, "/music.mp3", "music.mp3", durationMs = 60_000)
        val store = DesktopStore(dir, cipher)
        store.savePlaybackSnapshot(PlaybackSnapshot(listOf(track), 0, 12_345), 1)
        DesktopOfflineStorage.open(dir).use { storage ->
            storage.download(track, source(), { false }, {})
            DesktopSourceResolver(temp.newFolder(), { error("No credentials required") }, offline = storage).use { resolver ->
                var state = MusicPlayer.State()
                lateinit var player: MusicPlayer
                ui {
                    player = MusicPlayer(null, resolver, { assertTrue(javax.swing.SwingUtilities.isEventDispatchThread()); state = it }, { _, _, _ -> fail() }, store, dir)
                    player.restore()!!.join()
                    assertEquals(track, state.track); assertEquals(12_345L, state.time)
                    assertFalse(state.playing); assertFalse(state.loading)
                    player.close()
                    player.awaitClosed()
                }
                resolver.playbackSource(track, null).open().use { assertArrayEquals(audio, it.readBytes()) }
            }
        }
    }
    @Test fun closingWaitsForCancelledFileWorkWithoutPublishingLateRestore() {
        val dir = temp.newFolder()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        DesktopSourceResolver(temp.newFolder(), { error("no NAS") }).use { resolver ->
            lateinit var player: MusicPlayer
            val states = AtomicInteger()
            ui {
                player = MusicPlayer(null, resolver, { states.incrementAndGet() }, { _, _, _ -> fail() }, dataDir = dir,
                    readSnapshot = {
                        withContext(NonCancellable) { entered.complete(Unit); release.await() }
                        File(dir, "late-file").writeText("finished")
                        null
                    })
                player.restore()
            }
            runBlocking { withTimeout(5000) { entered.await() } }
            ui { player.close() }
            val closedStateCount = states.get()
            runBlocking {
                val closing = async { player.awaitClosed() }
                delay(50)
                assertFalse(closing.isCompleted)
                release.complete(Unit)
                withTimeout(5000) { closing.await() }
            }
            assertEquals(closedStateCount, states.get())
            assertEquals("finished", File(dir, "late-file").readText())
            assertTrue(dir.deleteRecursively())
            assertFalse(dir.exists())
        }
    }
    @Test fun invalidatedSessionRejectsOpenAndDataArrivingAfterTrackChanged() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val closed = AtomicInteger()
        val blocking = object : RangeSource {
            override val length = 3L
            override fun open(offset: Long) = object : InputStream() {
                override fun read(): Int = error("bulk")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); b[off] = 1; return 1
                }
                override fun close() { closed.incrementAndGet() }
            }
        }
        val session = PlaybackStreamSession(1, "generation1", blocking)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val read = pool.submit<Boolean> {
                session.open().use { assertThrows(InterruptedIOException::class.java) { it.read(ByteArray(3)) }; true }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            session.invalidate(); release.countDown()
            assertTrue(read.get(5, TimeUnit.SECONDS))
            assertEquals(1, closed.get())
            assertThrows(InterruptedIOException::class.java) { session.open() }
            assertThrows(InterruptedIOException::class.java) { session.length }
        } finally { release.countDown(); pool.shutdownNow() }
    }
    @Test fun proxyGenerationUrlsCannotResolveNewTrackWithOldUrl() {
        val active = AtomicReference(PlaybackStreamSession(1, "one", source()))
        LocalStreamServer { id, token -> active.get().takeIf { it.serverId == id && it.token == token } ?: error("stale generation") }.use { proxy ->
            val old = proxy.url(1, "one")
            URL(old).openStream().use { assertArrayEquals(audio, it.readBytes()) }
            active.get().invalidate()
            active.set(PlaybackStreamSession(1, "two", source()))
            val connection = URL(old).openConnection() as HttpURLConnection
            try { assertTrue(connection.responseCode >= 400) } finally { connection.disconnect() }
            URL(proxy.url(1, "two")).openStream().use { assertArrayEquals(audio, it.readBytes()) }
        }
    }
    @Test fun playbackAndPermanentDownloadReuseSameRemoteBytesAndCacheDeletionKeepsLibrary() {
        MockWebServer().use { http ->
            val gets = AtomicInteger()
            http.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PROPFIND" -> MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:"><D:response><D:href>/song.mp3</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>${audio.size}</D:getcontentlength><D:getlastmodified>Mon, 16 Nov 2026 01:00:00 GMT</D:getlastmodified></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>""")
                    "HEAD" -> MockResponse().setHeader("Content-Length", audio.size)
                    "GET" -> {
                        gets.incrementAndGet()
                        val start = request.getHeader("Range")!!.substringAfter('=').substringBefore('-').toInt()
                        MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-${audio.size - 1}/${audio.size}")
                            .setBody(Buffer().write(audio, start, audio.size - start))
                    }
                    else -> MockResponse().setResponseCode(405)
                }
            }
            http.start()
            val server = ServerEntity(id = 3, name = "mock", type = ServerType.WEBDAV, host = "http://${http.hostName}", port = http.port)
            val track = AudioTrack("3|/song.mp3", 3, "/song.mp3", "song.mp3")
            val cache = temp.newFolder()
            DesktopOfflineStorage.open(temp.newFolder()).use { storage ->
                DesktopSourceResolver(cache, { "" }, offline = storage).use { resolver ->
                    val stream = resolver.source(server, track.path)
                    assertEquals(audio.size.toLong(), stream.length)
                    stream.open().use { assertArrayEquals(audio, it.readBytes()) }
                    val before = gets.get()
                    assertTrue(before > 0)
                    storage.download(track, resolver.downloadSource(server, track.path), { false }, {})
                    assertEquals("완료", storage.entries.value.single().status)
                    assertEquals("permanent download fetched the same range again", before, gets.get())
                }
                assertTrue(cache.deleteRecursively())
                // A fresh resolver with no NAS/password and an empty temporary cache still plays the permanent file.
                DesktopSourceResolver(temp.newFolder(), { error("credentials requested") }, offline = storage).use { resolver ->
                    resolver.playbackSource(track, null).open().use { assertArrayEquals(audio, it.readBytes()) }
                }
                storage.delete(track)
                assertEquals(0L, storage.usedBytes())
            }
        }
    }
}
