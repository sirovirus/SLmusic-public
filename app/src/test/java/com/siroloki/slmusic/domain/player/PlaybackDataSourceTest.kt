package com.siroloki.slmusic.domain.player

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import com.siroloki.slmusic.data.network.LocalStreamServer
import com.siroloki.slmusic.data.network.FtpClientHelper
import com.siroloki.slmusic.data.network.FtpListingTest
import com.siroloki.slmusic.data.network.WebDavClientHelper
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.data.source.RemoteRangeSource
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.PlaybackException
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlaybackDataSourceTest {
    private fun read(url: String, offset: Long = 0): ByteArray {
        val source = DefaultDataSource.Factory(RuntimeEnvironment.getApplication()).createDataSource()
        try {
            source.open(DataSpec.Builder().setUri(url).setPosition(offset).build())
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (true) {
                val n = source.read(buffer, 0, buffer.size)
                if (n < 0) return output.toByteArray()
                output.write(buffer, 0, n)
            }
        } finally { source.close() }
    }

    @Test fun ftpKoreanSpacesParenthesesUriToDataSourceOpenAndSeek() {
        val audio = ByteArray(1234) { it.toByte() }
        for (offset in listOf(0L, 137L)) FtpListingTest.Fixture(connections = 2, audio = audio).use { fixture ->
            val path = "${FtpListingTest.FOLDER}/${FtpListingTest.NAMES.first()}"
            val remote = RemoteRangeSource { start -> FtpClientHelper.openFileStream(fixture.server(), "fixture", path, start) }
            LocalStreamServer { id, actual ->
                assertEquals(fixture.server().id, id)
                assertEquals(path, actual)
                remote
            }.use { proxy ->
                assertArrayEquals(audio.copyOfRange(offset.toInt(), audio.size), read(proxy.url(fixture.server().id, path), offset))
            }
            fixture.task.get(6, TimeUnit.SECONDS)
            assertTrue(fixture.commands.contains("RETR $path"))
            if (offset > 0) assertTrue(fixture.commands.contains("REST $offset"))
        }
    }

    @Test fun runtimeCheckFailureActuallySwitchesEngineOnceAndPreservesUriPositionAndPause() {
        for (paused in listOf(false, true)) {
            var creations = 0
            var loadedUrl: String? = null
            var loadedPosition = -1L
            var wasPaused = false
            val events = mutableListOf<Int>()
            val engine = ExoAudioPlayerEngine(RuntimeEnvironment.getApplication(), { _, _ -> },
                fallbackEngine = { _, _, _ ->
                    creations++
                    object : AudioPlayerEngine {
                        override val time = 321L
                        override val duration = 1000L
                        override val playing = false
                        override fun load(url: String, position: Long) { loadedUrl = url; loadedPosition = position }
                        override fun pause() { wasPaused = true }
                        override fun play() {}
                        override fun seek(position: Long) {}
                        override fun volume(value: Int) {}
                        override fun close() {}
                    }
                }) { events += it }
            try {
                // An empty playlist also dispatches messages on the real Exo playback thread.
                val player = ReflectionHelpers.getField<ExoPlayer>(engine, "player")
                val uri = "http://127.0.0.1:1/stream?path=001+RESCENE+%28%EB%A6%AC%EC%84%BC%EB%8A%90%29.flac"
                ReflectionHelpers.setField(engine, "url", uri)
                player.seekTo(1234L)
                player.playWhenReady = !paused
                player.createMessage { _, _ -> throw IllegalArgumentException("fixture runtime check") }.send()
                repeat(100) {
                    shadowOf(Looper.getMainLooper()).idle()
                    if (creations == 0) Thread.sleep(10)
                }
                assertEquals(PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK, player.playerError!!.errorCode)
                assertEquals(1, creations)
                assertEquals(uri, loadedUrl)
                assertEquals(1234L, loadedPosition)
                assertEquals(paused, wasPaused)
                assertFalse(events.contains(org.videolan.libvlc.MediaPlayer.Event.EncounteredError))
                player.createMessage { _, _ -> throw IllegalArgumentException("second fixture failure") }.send()
                Thread.sleep(50); shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, creations)
            } finally { engine.close() }
        }
    }

    @Test fun httpFailureKeepsNetworkErrorWithoutSwitchingDecoder() {
        MockWebServer().use { server ->
            // Media3 retries loading before surfacing its final source error.
            repeat(4) { server.enqueue(MockResponse().setResponseCode(404)) }
            var errors = 0
            val engine = ExoAudioPlayerEngine(RuntimeEnvironment.getApplication(), { _, _ -> },
                fallbackEngine = { _, _, _ -> error("HTTP failure must not switch decoders") }) {
                if (it == org.videolan.libvlc.MediaPlayer.Event.EncounteredError) errors++
            }
            try {
                engine.load(server.url("/missing.flac").toString())
                repeat(100) {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                    if (errors == 0) Thread.sleep(20)
                }
                assertEquals(1, errors)
            } finally { engine.close() }
        }
    }

    @Test fun webDavKoreanSpacesParenthesesUriToDataSourceOpenAndSeek() {
        val path = "/dav/음악 (앨범)/001 RESCENE (리센느) - LOVE ATTACK.flac"
        val audio = javaClass.getResourceAsStream("/gapless/tone.flac")!!.readBytes()
        for (offset in listOf(0L, 137L)) MockWebServer().use { dav ->
            dav.enqueue(MockResponse().setHeader("Content-Length", audio.size))
            dav.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes $offset-${audio.lastIndex}/${audio.size}")
                .setBody(Buffer().write(audio, offset.toInt(), audio.size - offset.toInt())))
            val account = ServerEntity(id = 7, name = "fixture", type = ServerType.WEBDAV, host = "http://localhost", port = dav.port)
            val url = WebDavClientHelper.url(account, account.host, path)
            val http = OkHttpClient()
            fun request() = WebDavClientHelper.request(account, "fixture", url)
            val remote = RemoteRangeSource({ WebDavClientHelper.httpLength(http, request()) }) { start ->
                WebDavClientHelper.openHttpStream(http, request(), start)
            }
            LocalStreamServer { id, actual ->
                assertEquals(7L, id); assertEquals(path, actual); remote
            }.use { proxy ->
                assertArrayEquals(audio.copyOfRange(offset.toInt(), audio.size), read(proxy.url(7, path), offset))
            }
            val head = dav.takeRequest(2, TimeUnit.SECONDS)!!
            val get = dav.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("HEAD", head.method); assertEquals("GET", get.method)
            assertEquals(path, get.requestUrl!!.encodedPath.let { java.net.URLDecoder.decode(it, "UTF-8") })
            assertEquals("bytes=$offset-${WebDavClientHelper.rangeEnd(offset)}", get.getHeader("Range"))
        }
    }

    @Test fun offlineFileUriWithKoreanSpacesAndParenthesesOpensWithoutNetwork() {
        val file = java.io.File(RuntimeEnvironment.getApplication().filesDir, "오프라인 곡 (한글).flac")
        val audio = javaClass.getResourceAsStream("/gapless/tone.flac")!!.readBytes()
        try {
            file.writeBytes(audio)
            assertArrayEquals(audio, read(file.toURI().toString()))
            assertArrayEquals(audio.copyOfRange(137, audio.size), read(file.toURI().toString(), 137))
        } finally { file.delete() }
    }

    @Test fun productionPlayerOpensGeneratedUri() {
        val path = "/음악 (앨범)/001 RESCENE (리센느) - LOVE ATTACK.flac"
        val bytes = javaClass.getResourceAsStream("/gapless/tone.flac")!!.readBytes()
        val opened = CountDownLatch(1)
        LocalStreamServer { _, actual ->
            assertEquals(path, actual)
            object : RangeSource {
                override val length = bytes.size.toLong()
                override fun open(offset: Long) = bytes.inputStream().apply { skip(offset); opened.countDown() }
            }
        }.use { proxy ->
            val engine = ExoAudioPlayerEngine(RuntimeEnvironment.getApplication(), { _, _ -> }) {}
            try {
                engine.loadTrack(proxy.url(7, path), 0, "7|$path")
                repeat(100) {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                    if (engine.playing) return
                    Thread.sleep(20)
                }
                org.robolectric.shadows.ShadowLog.getLogsForTag("ExoPlayerImplInternal").forEach { it.throwable?.printStackTrace() }
                fail("Player never started; source opened=${opened.count == 0L}")
            } finally { engine.close() }
        }
    }

    @Test fun generatedUriReachesMedia3DataSourceOpen() {
        val path = "/음악 (앨범)/001 RESCENE (리센느) - LOVE ATTACK.flac"
        val bytes = javaClass.getResourceAsStream("/gapless/tone.flac")!!.readBytes()
        var openedPath: String? = null
        LocalStreamServer { _, actual ->
            openedPath = actual
            object : RangeSource {
                override val length = bytes.size.toLong()
                override fun open(offset: Long) = bytes.inputStream().apply { skip(offset) }
            }
        }.use { proxy ->
            val uri = Uri.parse(proxy.url(7, path))
            assertEquals(path, uri.getQueryParameter("path"))
            val source = DefaultHttpDataSource.Factory().createDataSource()
            try {
                assertEquals(bytes.size.toLong(), source.open(DataSpec.Builder().setUri(uri).build()))
                val buffer = ByteArray(bytes.size)
                var count = 0
                while (count < buffer.size) {
                    val read = source.read(buffer, count, buffer.size - count)
                    assertTrue(read > 0)
                    count += read
                }
                assertArrayEquals(bytes, buffer)
                assertEquals(path, openedPath)
            } finally { source.close() }
        }
    }
}
