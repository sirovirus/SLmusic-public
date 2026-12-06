package com.siroloki.slmusic.domain.player

import com.siroloki.slmusic.BuildConfig
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class CoverArtClientTest {
    private val releases = """{"releases":[{"id":"12345678-1234-1234-1234-123456789012","score":100,"title":"Album","artist-credit":[{"artist":{"name":"Artist"}}]}]}"""
    @Test fun sendsDescriptiveUserAgentAndUsesArchiveFrontEndpoint() = runBlocking {
        MockWebServer().use { mb -> MockWebServer().use { caa ->
            mb.enqueue(MockResponse().setBody(releases)); caa.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(1, 2))))
            val client = CoverArtClient(musicBrainz = mb.url("/"), archive = caa.url("/"))
            assertArrayEquals(byteArrayOf(1, 2), client.fetch("Artist", "Album"))
            val request = mb.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("SLmusic/${BuildConfig.VERSION_NAME} (https://github.com/sirovirus)", request.getHeader("User-Agent"))
            assertTrue(request.path!!.startsWith("/ws/2/release?"))
            assertEquals("/release/12345678-1234-1234-1234-123456789012/front-500", caa.takeRequest().path)
        } }
    }
    @Test fun emptyMetadataNeverQueriesNetwork() = runBlocking {
        MockWebServer().use { mb ->
            assertNull(CoverArtClient(musicBrainz = mb.url("/")).fetch("", "Album")); assertEquals(0, mb.requestCount)
        }
    }
    @Test fun lowConfidenceReleaseIsNotUsed() = runBlocking {
        MockWebServer().use { mb -> MockWebServer().use { caa ->
            mb.enqueue(MockResponse().setBody(releases.replace("100", "70")))
            assertNull(CoverArtClient(musicBrainz = mb.url("/"), archive = caa.url("/")).fetch("Artist", "Album"))
            assertEquals(0, caa.requestCount)
        } }
    }
    @Test fun consecutiveMusicBrainzRequestsRespectOneSecondLimit() = runBlocking {
        MockWebServer().use { mb ->
            repeat(2) { mb.enqueue(MockResponse().setBody("{\"releases\":[]}")) }
            val client = CoverArtClient(musicBrainz = mb.url("/"))
            client.fetch("Artist", "Album"); val start = System.nanoTime(); client.fetch("Artist", "Album")
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 1000)
        }
    }
    @Test fun throttledResponseIsTransientAndRetryAfterIsHonored() = runBlocking {
        MockWebServer().use { mb ->
            mb.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "2"))
            mb.enqueue(MockResponse().setBody("{\"releases\":[]}"))
            val client = CoverArtClient(musicBrainz = mb.url("/"))
            try { client.fetch("Artist", "Album"); fail() } catch (_: IOException) {}
            val start = System.nanoTime(); client.fetch("Artist", "Album")
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 1850)
        }
    }
}
