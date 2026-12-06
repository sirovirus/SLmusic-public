package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 2026-11-01: the playback GET/HEAD path (alist WebDAV FLAC) uses the listing client, auth and encoding. */
class WebDavPlaybackTest {
    private val password = UUID.randomUUID().toString()
    private val account = ServerEntity(id = 7, name = "alist", type = ServerType.WEBDAV, host = "localhost", port = 443, username = UUID.randomUUID().toString())
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(2, TimeUnit.SECONDS).build()
    private val basic get() = Credentials.basic(account.username, password, Charsets.UTF_8)
    private val audio = ByteArray(200) { it.toByte() }

    private fun playbackUrl(server: MockWebServer, path: String): HttpUrl =
        WebDavClientHelper.url(account.copy(port = server.port), "localhost", path).newBuilder().scheme("http").build()

    private fun request(url: HttpUrl) = WebDavClientHelper.request(account, password, url)

    private fun partial(from: Int) = MockResponse().setResponseCode(206)
        .setHeader("Content-Range", "bytes $from-${audio.size - 1}/${audio.size}")
        .setBody(Buffer().write(audio, from, audio.size - from))

    @Test fun playbackGetSendsBasicAuthAndTheSameEncodedPathAsTheListingHref() {
        MockWebServer().use { server ->
            val href = "/dav/%EB%A9%9C%EB%A1%A0%20%5BTOP%20100%5D/01%20%ED%95%9C%EA%B8%80%20%5B%EA%B3%A1%5D.flac"
            server.enqueue(MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:"><D:response><D:href>$href</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>200</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""))
            server.enqueue(partial(0))
            val folder = WebDavClientHelper.directoryUrl(account.copy(port = server.port), "localhost", "/dav/멜론 [TOP 100]").newBuilder().scheme("http").build()
            val item = WebDavClientHelper.listHttpFiles(http, request(folder).method("PROPFIND", null).header("Depth", "1").build()).single()
            assertEquals("/dav/멜론 [TOP 100]/01 한글 [곡].flac", item.path)
            WebDavClientHelper.openHttpStream(http, request(playbackUrl(server, item.path)), 0).use { stream ->
                assertEquals(200L, stream.totalLength)
                assertArrayEquals(audio, stream.openStream(0).readBytes())
            }
            server.takeRequest(2, TimeUnit.SECONDS)
            val get = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET", get.method)
            assertEquals(href, get.path)
            assertEquals("bytes=0-1048575", get.getHeader("Range"))
            assertTrue(get.getHeader("Authorization") == basic)
        }
    }

    @Test fun alistCrossHostRedirectIsFollowedWithoutCredentials() {
        MockWebServer().use { alist -> MockWebServer().use { storage ->
            storage.start()
            // alist answers HEAD itself but sends GET to the storage's direct link (other host/port).
            val direct = storage.url("/download/01.flac?sign=${UUID.randomUUID()}")
            alist.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", audio.size))
            alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", direct))
            storage.enqueue(partial(0))
            val target = playbackUrl(alist, "/dav/01.flac")
            assertEquals(200L, WebDavClientHelper.httpLength(http, request(target)))
            WebDavClientHelper.openHttpStream(http, request(target), 0).use { assertArrayEquals(audio, it.openStream(0).readBytes()) }
            assertTrue(alist.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization") == basic)
            assertTrue(alist.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization") == basic)
            val redirected = storage.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("GET", redirected.method)
            assertEquals(direct.encodedPath + "?" + direct.encodedQuery, redirected.path)
            assertNull(redirected.getHeader("Authorization"))
            assertEquals("bytes=0-1048575", redirected.getHeader("Range"))
        } }
    }

    @Test fun crossHostChallengeNeverReceivesCredentials() {
        MockWebServer().use { alist -> MockWebServer().use { storage ->
            storage.start()
            alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", storage.url("/x.flac")))
            storage.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Basic realm=\"other\""))
            val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.openHttpStream(http, request(playbackUrl(alist, "/dav/x.flac")), 0) }
            assertEquals(401, error.code)
            assertEquals(1, storage.requestCount)
            assertNull(storage.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        } }
    }

    @Test fun sameHostSignedRedirectKeepsCredentials() {
        MockWebServer().use { alist ->
            alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/d/01.flac?sign=abc"))
            alist.enqueue(partial(0))
            WebDavClientHelper.openHttpStream(http, request(playbackUrl(alist, "/dav/01.flac")), 0).close()
            alist.takeRequest(2, TimeUnit.SECONDS)
            val redirected = alist.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/d/01.flac?sign=abc", redirected.path)
            assertTrue(redirected.getHeader("Authorization") == basic)
        }
    }

    @Test fun seekThroughRedirectRequestsTheOffsetAndValidates206() {
        MockWebServer().use { alist -> MockWebServer().use { storage ->
            storage.start()
            repeat(2) { alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", storage.url("/f.flac"))) }
            storage.enqueue(partial(0))
            storage.enqueue(partial(120))
            WebDavClientHelper.openHttpStream(http, request(playbackUrl(alist, "/dav/f.flac")), 0).use { stream ->
                assertArrayEquals(audio.copyOfRange(120, audio.size), stream.openStream(120).readBytes())
            }
            storage.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("bytes=120-1048575", storage.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Range"))
        } }
    }

    @Test fun headRejectedBySignedLinkFallsBackToRangeGet() {
        MockWebServer().use { alist -> MockWebServer().use { storage ->
            storage.start()
            // Presigned object-store links are often valid for GET only and answer HEAD with 403.
            alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", storage.url("/f.flac")))
            storage.enqueue(MockResponse().setResponseCode(403))
            alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", storage.url("/f.flac")))
            storage.enqueue(partial(0))
            assertEquals(200L, WebDavClientHelper.httpLength(http, request(playbackUrl(alist, "/dav/f.flac"))))
        } }
    }

    @Test fun headWithoutRedirectStillReportsAuthAndPathErrors() {
        for (code in listOf(401, 404)) MockWebServer().use { alist ->
            alist.enqueue(MockResponse().setResponseCode(code))
            val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.httpLength(http, request(playbackUrl(alist, "/dav/f.flac"))) }
            assertEquals(code, error.code)
            assertEquals(1, alist.requestCount)
        }
    }

    @Test fun failureDiagnosticHasClassStatusAndFinalHostButNoSecrets() {
        MockWebServer().use { alist -> MockWebServer().use { storage ->
            storage.start()
            val sign = UUID.randomUUID().toString()
            alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", storage.url("/f.flac?sign=$sign").newBuilder().host("127.0.0.1").build()))
            storage.enqueue(MockResponse().setResponseCode(403))
            val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.openHttpStream(http, request(playbackUrl(alist, "/dav/f.flac")), 0) }
            val line = WebDavTransport.diagnostic(error)
            assertTrue(line, line.contains("예외=WebDavHttpException"))
            assertTrue(line, line.contains("HTTP=403"))
            assertTrue(line, line.contains("최종 호스트=127.0.0.1"))
            for (secret in listOf(sign, password, account.username, basic)) assertFalse(line.contains(secret))
        } }
        val down = MockWebServer().apply { start() }
        val url = down.url("/f.flac").newBuilder().host("127.0.0.1").build()
        down.shutdown()
        val error = assertThrows(IOException::class.java) { WebDavClientHelper.openHttpStream(http, request(url), 0) }
        val line = WebDavTransport.diagnostic(error)
        assertTrue(line, line.contains("WebDavConnectionException ← ConnectException"))
        assertTrue(line, line.contains("HTTP=없음"))
        assertTrue(line, line.contains("최종 호스트=127.0.0.1"))
    }

    @Test fun rangeMismatchKeepsStatusAndHost() {
        MockWebServer().use { alist ->
            alist.enqueue(MockResponse().setResponseCode(200).setBody("whole file"))
            val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.openHttpStream(http, request(playbackUrl(alist, "/dav/f.flac")), 5) }
            assertEquals(200, error.code)
            assertTrue(WebDavTransport.diagnostic(error).contains("최종 호스트=localhost"))
        }
    }

    @Test fun propfindStillRejectsCrossHostRedirect() {
        MockWebServer().use { alist -> MockWebServer().use { other ->
            other.start()
            alist.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/dav/")))
            assertThrows(IOException::class.java) {
                WebDavClientHelper.listHttpFiles(http, request(playbackUrl(alist, "/dav/")).method("PROPFIND", null).build())
            }
            assertEquals(0, other.requestCount)
        } }
    }
}
