package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class WebDavClientHelperTest {
    private val server = ServerEntity(id = 7, name = "NAS", type = ServerType.WEBDAV, host = "nas.example", port = 5006)

    @Test fun standardHttpsDefaultAndDuplicateSlashes() {
        assertEquals("https://nas.example/dav/", WebDavClientHelper.directoryUrl(server.copy(port = 0), server.host, "//dav//").toString())
        assertEquals("https://nas.example/dav/", WebDavClientHelper.directoryUrl(server.copy(port = 443), server.host, "/dav").toString())
        assertEquals(listOf("dav", "한글 [앨범]", "a b.mp3"), WebDavClientHelper.url(server, server.host, "//dav//한글 [앨범]/a b.mp3").pathSegments)
        assertEquals("/dav/%ED%95%9C%EA%B8%80%20%5B%EC%95%A8%EB%B2%94%5D/a%20b.mp3", WebDavClientHelper.url(server, server.host, "//dav//한글 [앨범]/a b.mp3").encodedPath)
    }

    @Test fun alistListingAllowsUpperLowerDefaultAndMissingNamespace() {
        for ((prefix, namespace) in listOf("D:" to "xmlns:D=\"DAV:\"", "d:" to "xmlns:d=\"DAV:\"", "" to "xmlns=\"DAV:\"", "" to "")) {
            val xml = """<${prefix}multistatus $namespace><${prefix}response><${prefix}href>/dav/album/</${prefix}href><${prefix}propstat><${prefix}prop><${prefix}resourcetype><${prefix}collection/></${prefix}resourcetype></${prefix}prop><${prefix}status>HTTP/1.1 200 OK</${prefix}status></${prefix}propstat></${prefix}response></${prefix}multistatus>"""
            val items = WebDavClientHelper.parseListing(xml.byteInputStream(), "https://nas.example/dav/".toHttpUrl())
            assertEquals(1, items.size)
            assertTrue(items.single().isDirectory)
        }
    }

    @Test fun alistAbsoluteRelativeEncodedHrefsAndFailedProperties() {
        val base = "https://nas.example/dav/".toHttpUrl()
        val xml = """<multistatus xmlns="DAV:">
          <response><href>/dav/</href><propstat><prop><resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat></response>
          <response><href>https://nas.example/dav/%ED%95%9C%EA%B8%80%20%5B1%5D.mp3</href><propstat><prop><getcontentlength>17</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat></response>
          <response><href>album/</href><propstat><prop><resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat><propstat><prop><getcontentlength/></prop><status>HTTP/1.1 404 Not Found</status></propstat></response>
          <response><href>/dav/a%2Bb%2520.mp3</href><propstat><prop/><status>HTTP/1.1 200 OK</status></propstat></response>
          <response><href>/dav/forbidden.mp3</href><propstat><prop/><status>HTTP/1.1 403 Forbidden</status></propstat></response>
        </multistatus>"""
        val items = WebDavClientHelper.parseListing(xml.byteInputStream(), base)
        assertEquals(listOf("album", "a+b%20.mp3", "한글 [1].mp3"), items.map { it.name })
        assertTrue(items.first().isDirectory)
        assertEquals(17L, items.last().size)
    }

    @Test fun resolverSeeksSendOneGetAtEachRequestedOffsetOnLoopback() {
        checkSeekRequests(true)
        checkSeekRequests(false)
    }

    private fun checkSeekRequests(supportsHead: Boolean) {
        java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val received = executor.submit<List<String>> {
                    val ranges = mutableListOf<String>()
                    repeat(if (supportsHead) 4 else 5) {
                        listener.accept().use { socket ->
                            socket.soTimeout = 3000
                            val reader = socket.getInputStream().bufferedReader()
                            val method = reader.readLine().substringBefore(' ')
                            var range = ""
                            while (true) {
                                val line = reader.readLine() ?: error("missing headers")
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
                            }
                            if (method == "HEAD") {
                                ranges += "HEAD"
                                socket.getOutputStream().write((if (supportsHead)
                                    "HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n"
                                    else "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                                return@use
                            }
                            assertEquals("GET", method)
                            ranges += range
                            val offset = range.removePrefix("bytes=").substringBefore('-').toInt()
                            val out = socket.getOutputStream()
                            out.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $offset-99/100\r\nContent-Length: ${100 - offset}\r\nConnection: close\r\n\r\n").toByteArray())
                            out.write(ByteArray(100 - offset) { (it + offset).toByte() }); out.flush()
                        }
                    }
                    ranges
                }
                val http = okhttp3.OkHttpClient()
                fun request() = okhttp3.Request.Builder().url("http://127.0.0.1:${listener.localPort}/song.flac")
                val source = com.siroloki.slmusic.data.source.RemoteRangeSource(
                    lengthProbe = { WebDavClientHelper.httpLength(http, request()) }
                ) { offset ->
                    WebDavClientHelper.openHttpStream(http, okhttp3.Request.Builder().url("http://127.0.0.1:${listener.localPort}/song.flac"), offset)
                }
                assertEquals(100L, source.length)
                for (offset in listOf(20L, 60L, 10L)) source.open(offset).use { assertEquals((100 - offset).toInt(), it.readBytes().size) }
                val expected = listOf("HEAD") + (if (supportsHead) emptyList() else listOf("bytes=0-1048575")) + listOf("bytes=20-1048575", "bytes=60-1048575", "bytes=10-1048575")
                assertEquals(expected, received.get(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally { executor.shutdownNow() }
        }
    }

    @Test fun melonFolderAndExactKoreanNamesRoundTripThroughRelativeAndAbsoluteHrefs() {
        val folder = FtpListingTest.FOLDER
        val base = WebDavClientHelper.directoryUrl(server, server.host, folder)
        assertTrue(base.encodedPath.endsWith("/"))
        val names = FtpListingTest.NAMES + "004 한글 + %20 #?.FLAC"
        val xml = "<d:multistatus xmlns:d=\"DAV:\">" + names.mapIndexed { index, name ->
            val url = WebDavClientHelper.url(server, server.host, "$folder/$name")
            val href = if (index % 2 == 0) url.encodedPath.substringAfterLast('/') else url.encodedPath
            "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:getcontentlength>1234</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        }.joinToString("") + "</d:multistatus>"
        val items = WebDavClientHelper.parseListing(xml.byteInputStream(), base)
        assertEquals(names, items.map { it.name })
        items.forEach { item ->
            assertTrue(item.isAudio)
            assertEquals("$folder/${item.name}", item.path)
            assertEquals(folder.trimStart('/').split('/') + item.name, WebDavClientHelper.url(server, server.host, item.path).pathSegments)
        }
    }

    @Test fun unicodePercentAndPlusRemainLiteralPathCharacters() {
        val url = WebDavClientHelper.url(server, server.host, "/음악/a+b%20 #?.flac")
        assertEquals("https://nas.example:5006/%EC%9D%8C%EC%95%85/a+b%2520%20%23%3F.flac", url.toString())
    }

    @Test fun listingDecodesHrefOnceAndDropsSelfOutsideChildrenAndFailedProperties() {
        val xml = """<d:multistatus xmlns:d="DAV:">
          <d:response><d:href>/music/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
          <d:response><d:href>/music/%ED%95%9C%EA%B8%80%2B%2520.flac</d:href><d:propstat><d:prop><d:getcontentlength>42</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
          <d:response><d:href>/music/album/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
          <d:response><d:href>https://evil.example/music/leak.mp3</d:href></d:response>
          <d:response><d:href>/elsewhere/song.mp3</d:href></d:response>
          <d:response><d:href>/music/missing.mp3</d:href><d:propstat><d:prop/><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>
        </d:multistatus>"""
        val files = WebDavClientHelper.parseListing(xml.byteInputStream(), "https://nas.example:5006/music/".toHttpUrl())
        assertEquals(listOf("album", "한글+%20.flac"), files.map { it.name })
        assertTrue(files.first().isDirectory)
        assertEquals("/music/한글+%20.flac", files.last().path)
        assertEquals(42L, files.last().size)
        assertTrue(files.last().isAudio)
    }

    @Test fun xmlExternalEntitiesAndOversizedXmlAreRejected() {
        val base = "https://nas.example:5006/".toHttpUrl()
        assertThrows(IOException::class.java) { WebDavClientHelper.parseListing("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><multistatus xmlns='DAV:'>&e;</multistatus>".byteInputStream(), base) }
        assertThrows(IOException::class.java) { WebDavClientHelper.parseListing(ByteArray(4 * 1024 * 1024 + 1) { 32 }.inputStream(), base) }
    }

    @Test fun rangeRejectsIgnoredSeekMismatchedOffsetAndUnknownLength() {
        assertEquals(100L, WebDavClientHelper.validateRange(206, "bytes 20-99/100", 80, 20))
        assertEquals(100L, WebDavClientHelper.validateRange(200, null, 100, 0))
        assertThrows(IOException::class.java) { WebDavClientHelper.validateRange(200, null, 100, 20) }
        assertThrows(IOException::class.java) { WebDavClientHelper.validateRange(206, "bytes 0-99/100", 100, 20) }
        assertThrows(IOException::class.java) { WebDavClientHelper.validateRange(206, "bytes 20-99/*", 80, 20) }
        assertThrows(IOException::class.java) { WebDavClientHelper.validateRange(206, "bytes 20-99/100", 79, 20) }
        assertThrows(IOException::class.java) { WebDavClientHelper.validateRange(302, null, 0, 0) }
    }

    @Test fun lanFailureBackoffRetainsHostNamesAndSidecarsDoNotReorder() {
        val s = server.copy(id = 99, internalHost = "lan.example")
        val order = mutableListOf<Pair<String, Int>>()
        var now = 1000L
        fun run(sidecar: Boolean = false) = TlsHostFallback.tryHosts(s, "WebDAV", !sidecar, { now }) { host, timeout ->
            order += host to timeout
            if (host == "lan.example") throw IOException("down")
            host
        }
        assertEquals("nas.example", run(true))
        order.clear()
        run()
        assertEquals(listOf("lan.example" to 2000, "nas.example" to 15000), order)
        order.clear()
        run()
        assertEquals(listOf("nas.example" to 15000), order)
        now += 121000
        order.clear()
        run()
        assertEquals("lan.example", order.first().first)
    }
}
