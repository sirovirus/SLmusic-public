package com.siroloki.slmusic.data.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 2026-11-02: w1 returns 500 for open-ended/full-file GET, but serves bounded partial GETs. */
class BoundedWebDavPlaybackTest {
    private val http = OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build()
    private val audio = ByteArray(2 * 1024 * 1024 + 17) { (it % 251).toByte() }

    private fun fixture(server: MockWebServer) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") return MockResponse().setHeader("Content-Length", audio.size)
                val range = Regex("bytes=(\\d+)-(\\d+)").matchEntire(request.getHeader("Range").orEmpty())
                    ?: return MockResponse().setResponseCode(500).setBody("Internal Server Error")
                val start = range.groupValues[1].toInt()
                val end = minOf(range.groupValues[2].toLong(), audio.lastIndex.toLong()).toInt()
                return MockResponse().setResponseCode(206).setHeader("Content-Type", "audio/x-flac")
                    .setHeader("Content-Range", "bytes $start-$end/${audio.size}")
                    .setBody(Buffer().write(audio, start, end - start + 1))
            }
        }
    }

    @Test fun w1BoundedRangesProduceTheCompleteTrackAcrossChunkBoundaries() {
        MockWebServer().use { server ->
            fixture(server)
            fun base() = Request.Builder().url(server.url("/dav/한글 [곡].flac"))
            assertEquals(audio.size.toLong(), WebDavClientHelper.httpLength(http, base()))
            WebDavClientHelper.openHttpStream(http, base(), 0).use { resource ->
                assertEquals(audio.size.toLong(), resource.totalLength)
                assertArrayEquals(audio, resource.openStream(0).readBytes())
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun seekStartsAtTheRequestedOffsetAndContinuesToTheTail() {
        MockWebServer().use { server ->
            fixture(server)
            WebDavClientHelper.openHttpStream(http, Request.Builder().url(server.url("/f.flac")), 120).use {
                assertArrayEquals(audio.copyOfRange(120, audio.size), it.openStream(120).readBytes())
            }
            val first = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertTrue(first.getHeader("Range").orEmpty().startsWith("bytes=120-"))
            assertFalse(first.getHeader("Range").orEmpty().endsWith("-"))
        }
    }

    @Test fun laterChunkFailureKeepsHttpStatusAndHost() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/8").setBody("fLaC"))
            repeat(7) { server.enqueue(MockResponse().setResponseCode(500)) }
            WebDavClientHelper.openHttpStream(http, Request.Builder().url(server.url("/f.flac")), 0).use {
                val error = assertThrows(IOException::class.java) { it.openStream(0).readBytes() }
                assertTrue(WebDavTransport.diagnostic(error).contains("HTTP=500"))
                assertTrue(WebDavTransport.diagnostic(error).contains("최종 호스트=localhost"))
            }
        }
    }

    @Test fun serverErrorShrinksRangesButAuthErrorsAreNotRetried() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4").setBody("fLaC"))
            WebDavClientHelper.openHttpStream(http, Request.Builder().url(server.url("/f.flac")), 0).use {
                assertEquals("fLaC", it.openStream(0).bufferedReader().readText())
            }
            assertEquals("bytes=0-1048575", server.takeRequest()!!.getHeader("Range"))
            assertEquals("bytes=0-262143", server.takeRequest()!!.getHeader("Range"))
            assertEquals("bytes=0-65535", server.takeRequest()!!.getHeader("Range"))
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            assertThrows(WebDavHttpException::class.java) {
                WebDavClientHelper.openHttpStream(http, Request.Builder().url(server.url("/f.flac")), 0)
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun transientFailureAtTheSmallestRangeRecoversWithoutLosingBytes() {
        MockWebServer().use { server ->
            repeat(4) { server.enqueue(MockResponse().setResponseCode(500)) }
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4").setBody("fLaC"))
            WebDavClientHelper.openHttpStream(http, Request.Builder().url(server.url("/f.flac")), 0).use {
                assertEquals("fLaC", it.openStream(0).bufferedReader().readText())
            }
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun everySliceReentersTheDavOriginAndStripsAuthAtTheForeignRedirect() {
        MockWebServer().use { dav -> MockWebServer().use { storage ->
            repeat(2) { dav.enqueue(MockResponse().setResponseCode(302).setHeader("Location", storage.url("/f?sign=test-sign"))) }
            storage.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/8").setBody("fLaC"))
            storage.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 4-7/8").setBody("tail"))
            val request = Request.Builder().url(dav.url("/dav/f.flac")).header("Authorization", "Basic fixture")
            WebDavClientHelper.openHttpStream(http, request, 0).use {
                assertEquals("fLaCtail", it.openStream(0).bufferedReader().readText())
            }
            repeat(2) {
                assertTrue(dav.takeRequest()!!.getHeader("Authorization") == "Basic fixture")
                assertNull(storage.takeRequest()!!.getHeader("Authorization"))
            }
        } }
    }

    @Test fun truncatedChunkFailsInsteadOfSilentlyConcatenatingTheNextRange() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-7/8")
                .setBody("fLaC").setHeader("Content-Length", 8).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
            WebDavClientHelper.openHttpStream(http, Request.Builder().url(server.url("/f.flac")), 0).use {
                val error = assertThrows(IOException::class.java) { it.openStream(0).readBytes() }
                assertTrue(WebDavTransport.diagnostic(error).contains("HTTP=206"))
                assertEquals(1, server.requestCount)
            }
        }
    }
}
