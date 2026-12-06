package com.siroloki.slmusic.data.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StreamRequestHandlerTest {
    private data class Response(val headers: String, val body: String, val remoteError: String? = null)
    private fun request(range: String? = null, path: String = "movie.mp4", method: String = "GET", length: Long = 10, token: String = "fixture-token", failOpen: Boolean = false): Response {
        var opened = false
        var closed = false
        var remoteError: String? = null
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val job = executor.submit {
                runBlocking {
                    StreamRequestHandler("fixture-token", onRemoteError = { id, decodedPath, error ->
                        assertEquals(7L, id)
                        assertEquals(path, decodedPath)
                        remoteError = error.message
                    }) { id, decodedPath ->
                        opened = true
                        if (failOpen) throw java.io.IOException("fixture failure")
                        assertEquals(7L, id)
                        assertEquals(path, decodedPath)
                        object : HttpStreamResource {
                            override val totalLength = length
                            override fun openStream(offset: Long) = ByteArrayInputStream("0123456789".toByteArray()).apply { skip(offset) }
                            override fun close() { closed = true }
                        }
                    }.handle(server.accept())
                }
            }
            try {
                Socket("127.0.0.1", server.localPort).use { socket ->
                    socket.soTimeout = 5000
                    val encoded = java.net.URLEncoder.encode(path, "UTF-8").replace("+", "%20")
                    socket.getOutputStream().write(("$method /stream?serverId=7&path=$encoded&token=$token HTTP/1.1\r\n" +
                        (range?.let { "Range: $it\r\n" } ?: "") + "\r\n").toByteArray())
                    val response = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
                    job.get(5, TimeUnit.SECONDS)
                    if (opened && !failOpen) assertTrue("Remote resource leaked", closed)
                    if (token != "fixture-token") assertFalse("Unauthorized request opened a remote file", opened)
                    val parts = response.split("\r\n\r\n", limit = 2)
                    return Response(parts[0], parts.getOrElse(1) { "" }, remoteError)
                }
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test fun requiresCapabilityBeforeOpeningRemoteFile() {
        for (token in listOf("", "wrong")) assertTrue(request(token = token).headers.startsWith("HTTP/1.1 403"))
    }
    @Test fun remoteFailureHasAnHttpStatus() { assertTrue(request(failOpen = true).headers.startsWith("HTTP/1.1 502")) }
    @Test fun remoteFailureDiagnosticsReachThePlayer() {
        assertEquals("fixture failure", request(failOpen = true).remoteError)
        assertNull(request(token = "wrong").remoteError)
    }
    @Test fun truncatedRemoteBodyKeepsTheOriginalReadDiagnostic() {
        val response = request(length = 15)
        assertTrue(response.headers.startsWith("HTTP/1.1 200"))
        assertEquals("Remote file truncated", response.remoteError)
    }
    @Test fun hugeSuffixDoesNotOverflow() { assertEquals("0123456789", request("bytes=-999999999999999999999").body) }
    @Test fun unsupportedMethod() { assertTrue(request(method = "POST").headers.startsWith("HTTP/1.1 405")) }
    @Test fun wholeFile() {
        val r = request()
        assertTrue(r.headers.startsWith("HTTP/1.1 200"))
        assertEquals("0123456789", r.body)
    }
    @Test fun boundedRangeStopsAtEnd() {
        val r = request("bytes=2-4")
        assertTrue(r.headers.contains("Content-Range: bytes 2-4/10"))
        assertTrue(r.headers.contains("Content-Length: 3"))
        assertEquals("234", r.body)
    }
    @Test fun suffixRangeReturnsTail() {
        val r = request("bytes=-3")
        assertTrue(r.headers.contains("Content-Range: bytes 7-9/10"))
        assertEquals("789", r.body)
    }
    @Test fun openRange() { assertEquals("789", request("bytes=7-").body) }
    @Test fun clampsEnd() { assertEquals("89", request("bytes=8-999").body) }
    @Test fun unsatisfiableRange() {
        for (range in listOf("bytes=10-", "bytes=5-2", "bytes=-0", "bytes=999999999999999999999-")) {
            val r = request(range)
            assertTrue("$range: ${r.headers}", r.headers.startsWith("HTTP/1.1 416"))
            assertTrue(r.headers.contains("Content-Range: bytes */10"))
            assertEquals("", r.body)
        }
    }
    @Test fun unsupportedRangesFallBackToWholeResponse() {
        for (range in listOf("items=0-1", "bytes=0-1,4-5", "bytes=nonsense")) {
            val r = request(range)
            assertTrue(r.headers.startsWith("HTTP/1.1 200"))
            assertEquals("0123456789", r.body)
        }
    }
    @Test fun headHasNoBody() {
        val r = request("bytes=2-4", method = "HEAD")
        assertTrue(r.headers.startsWith("HTTP/1.1 200"))
        assertTrue(r.headers.contains("Content-Length: 10"))
        assertEquals("", r.body)
    }
    @Test fun specialPathsDecodeExactlyOnce() {
        for (path in listOf("/한글/a+b.mp4", "/100%25.mp4", "/literal%2F.mp4", "/hash#mark?.mp4")) request(path = path)
    }
    @Test fun unknownLengthIgnoresRange() {
        val r = request("bytes=2-4", length = -1)
        assertTrue(r.headers.startsWith("HTTP/1.1 200"))
        assertFalse(r.headers.contains("Content-Range:"))
        assertEquals("0123456789", r.body)
    }
    @Test fun emptyFileIsLengthZero() {
        val r = request(length = 0)
        assertTrue(r.headers.contains("Content-Length: 0"))
        assertEquals("", r.body)
    }
}
