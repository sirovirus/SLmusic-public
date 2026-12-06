package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.source.RemoteRangeSource
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Explicit opt-in only. Set SLMUSIC_WEBDAV_LIVE=1, SLMUSIC_WEBDAV_HOST, SLMUSIC_WEBDAV_AUTH_FILE (a file
 * containing "user:password") and SLMUSIC_WEBDAV_EVIDENCE (a work folder holding selected-path.txt).
 * Credentials never enter assertion output.
 */
class WebDavLivePlaybackTest {
    @Test(timeout = 300_000) fun realWebDavPlaybackPrefixAndTailUseTheProductionTransport() {
        assumeTrue(System.getenv("SLMUSIC_WEBDAV_LIVE") == "1")
        val host = requireNotNull(System.getenv("SLMUSIC_WEBDAV_HOST"))
        val work = File(requireNotNull(System.getenv("SLMUSIC_WEBDAV_EVIDENCE")))
        com.siroloki.slmusic.data.log.AppLog.init(File(work, "live-log"))
        val auth = File(requireNotNull(System.getenv("SLMUSIC_WEBDAV_AUTH_FILE"))).readText().trim().split(':', limit = 2)
        val server = ServerEntity(id = 8, name = "live", type = ServerType.WEBDAV, host = host, port = 443, username = auth[0])
        val path = File(work, "selected-path.txt").readText()
        try {
            val source = RemoteRangeSource({ WebDavClientHelper.fileLength(server, auth[1], path) }) { offset ->
                WebDavClientHelper.openFileStream(server, auth[1], path, offset)
            }
            val size = source.length
            val prefixSize = minOf(size, 2 * 1024 * 1024L + 128 * 1024)
            var count = 0L
            source.open(0).use { input -> File(work, "live-prefix.flac").outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (count < prefixSize) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), prefixSize - count).toInt())
                    if (n < 0) break
                    output.write(buffer, 0, n); count += n
                    if (count % (256 * 1024) == 0L) println("webdav bytes=$count")
                }
            } }
            assertEquals("prefix length", prefixSize, count)
            val magic = File(work, "live-prefix.flac").inputStream().use { it.readNBytes(4) }
            assertTrue("FLAC signature", magic.contentEquals("fLaC".toByteArray()))
            val tailOffset = maxOf(0L, size - 65536)
            val tail = source.open(tailOffset).use { it.readBytes() }
            assertEquals("tail length", size - tailOffset, tail.size.toLong())
            File(work, "live-result.txt").writeText("PASS total=$size prefix=$count tail=${tail.size} host=$host\n")
        } catch (e: Exception) {
            val diagnostic = WebDavTransport.diagnostic(e)
            File(work, "live-result.txt").writeText("FAIL $diagnostic\n")
            fail(diagnostic)
        }
    }
}
