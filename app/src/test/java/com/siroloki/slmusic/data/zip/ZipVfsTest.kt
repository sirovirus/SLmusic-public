package com.siroloki.slmusic.data.zip

import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.data.source.ZipStreamResource
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipVfsTest {
    @Test fun gigabyteArchiveListingOnlyReadsTailAndCentralDirectory() {
        val name = "큰앨범/음악.dsf".toByteArray()
        val total = 1_200_000_000L
        val centralSize = 46 + name.size
        val centralOffset = total - centralSize - 22
        val packed = centralOffset - 30 - name.size
        val directory = ByteArrayOutputStream().apply {
            le(0x02014b50, 4); le(20, 2); le(20, 2); le(0x800, 2); le(0, 2); le(0, 4); le(0, 4)
            le(packed, 4); le(packed, 4); le(name.size.toLong(), 2); le(0, 2); le(0, 2); le(0, 2); le(0, 2); le(0, 4); le(0, 4); write(name)
            le(0x06054b50, 4); le(0, 2); le(0, 2); le(1, 2); le(1, 2); le(centralSize.toLong(), 4); le(centralOffset, 4); le(0, 2)
        }.toByteArray()
        val tail = ByteArray(65557 - directory.size) + directory
        var transferred = 0L
        val source = object : RangeSource {
            override val length = total
            override fun open(offset: Long): InputStream {
                require(offset >= total - tail.size) { "Listing attempted to download audio payload" }
                return object : ByteArrayInputStream(tail, (offset - (total - tail.size)).toInt(), (total - offset).toInt()) {
                    override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it > 0) transferred += it }
                }
            }
        }
        val started = System.nanoTime()
        val entry = ZipArchiveParser(source).entries().single()
        val elapsed = (System.nanoTime() - started) / 1_000_000
        assertEquals("큰앨범/음악.dsf", entry.name)
        assertTrue("Read $transferred bytes", transferred < 70_000)
        assertTrue("In-memory range fixture took ${elapsed}ms", elapsed < 500)
        println("1.2GB ZIP range fixture: ${elapsed}ms, $transferred bytes; NAS latency not measured")
    }
    @get:Rule val temporary = TemporaryFolder()

    @Test fun busyCacheFallsBackWithoutEvictingAnActiveReader() {
        val folder = temporary.newFolder()
        ZipStreamCache(folder, 100).use { cache ->
            val first = BytesSource(archive("first.mp3", ByteArray(100) { 7 }))
            val secondPayload = ByteArray(100) { 9 }
            val second = BytesSource(archive("second.mp3", secondPayload))
            ZipStreamResource(first, ZipArchiveParser(first).entries().single(), cache).open().use { held ->
                assertEquals(7, held.read())
                val next = ZipStreamResource(second, ZipArchiveParser(second).entries().single(), cache)
                assertArrayEquals(secondPayload.copyOfRange(25, 100), next.open(25).use { it.readBytes() })
                assertEquals(99, held.readBytes().size)
                assertTrue(folder.listFiles()!!.sumOf { it.length() } <= 100)
            }
        }
    }

    @Test fun busyWorkerWithoutReadersDoesNotBlockTheNextTrack() {
        val first = BytesSource(archive("first.mp3", ByteArray(100) { 7 }))
        val entry = ZipArchiveParser(first).entries().single()
        val opened = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val slow = object : RangeSource {
            override val length = first.length
            override fun open(offset: Long): InputStream {
                opened.countDown()
                if (!proceed.await(3, TimeUnit.SECONDS)) throw IOException("fixture timeout")
                return first.open(offset)
            }
        }
        ZipStreamCache(temporary.newFolder(), 100).use { cache ->
            try {
                cache.open(slow, entry, 0).close()
                assertTrue(opened.await(3, TimeUnit.SECONDS))
                val next = BytesSource(archive("next.mp3", ByteArray(100) { 9 }))
                assertArrayEquals(ByteArray(100) { 9 }, cache.open(next, ZipArchiveParser(next).entries().single(), 0).use { it.readBytes() })
            } finally { proceed.countDown() }
        }
    }

    @Test fun harmlessLocalFlagDifferencesStillPlayButEncryptionIsRejected() {
        for (difference in listOf(2, 4, 8, 0x800)) {
            val bytes = archive("song.mp3", byteArrayOf(42))
            bytes[6] = (u16(bytes, 6) xor difference).toByte()
            bytes[7] = ((0x808 xor difference) ushr 8).toByte()
            val source = BytesSource(bytes)
            val entry = ZipArchiveParser(source).entries().single()
            ZipStreamCache(temporary.newFolder()).use { cache ->
                assertArrayEquals(byteArrayOf(42), ZipStreamResource(source, entry, cache).open().use { it.readBytes() })
            }
        }
        for (difference in listOf(1, 0x40, 0x2000)) {
            val bytes = archive("song.mp3", byteArrayOf(42))
            val flags = u16(bytes, 6) or difference
            bytes[6] = flags.toByte(); bytes[7] = (flags ushr 8).toByte()
            val entry = ZipArchiveParser(BytesSource(bytes)).entries().single()
            assertThrows(IOException::class.java) { entry.dataOffset }
        }
    }

    @Test fun invalidUtf8NameDoesNotHideTheOtherTracks() {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for (name in listOf("bad.txt", "song.mp3")) {
                zip.putNextEntry(ZipEntry(name)); zip.write(42); zip.closeEntry()
            }
        }
        val bytes = output.toByteArray()
        for (index in 0..bytes.size - 7) {
            if (bytes.copyOfRange(index, index + 7).contentEquals("bad.txt".toByteArray())) bytes[index] = 0xff.toByte()
        }
        assertEquals(listOf("song.mp3"), ZipArchiveParser(BytesSource(bytes)).entries().map { it.name })
    }

    private class BytesSource(val bytes: ByteArray) : RangeSource {
        override val length = bytes.size.toLong()
        val opens = mutableListOf<Long>()
        override fun open(offset: Long): InputStream {
            synchronized(opens) { opens.add(offset) }
            return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
        }
    }

    private fun archive(name: String, payload: ByteArray, stored: Boolean = false,
                        charset: Charset = Charsets.UTF_8): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes, charset).use { zip ->
            val entry = ZipEntry(name)
            if (stored) {
                entry.method = ZipEntry.STORED
                entry.size = payload.size.toLong()
                entry.compressedSize = payload.size.toLong()
                entry.crc = CRC32().also { it.update(payload) }.value
            }
            zip.putNextEntry(entry)
            zip.write(payload)
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    @Test fun storedEntryUsesDirectRangesAndStopsAtEntryBoundary() {
        val source = BytesSource(archive("music/song.mp3", "0123456789".toByteArray(), true))
        val entry = ZipArchiveParser(source).entries().single()
        assertEquals("music/song.mp3", entry.name)
        assertEquals(10L, entry.uncompressedSize)
        val resource = ZipStreamResource(source, entry, ZipStreamCache(temporary.newFolder()))
        assertArrayEquals("456789".toByteArray(), resource.open(4).use { it.readBytes() })
        assertTrue(source.opens.contains(entry.dataOffset + 4))
        assertEquals(-1, resource.open(10).use { it.read() })
    }

    @Test fun deflatedEntrySupportsForwardAndBackwardSeeks() {
        val payload = ByteArray(240000) { ((it * 31 + it / 13) % 251).toByte() }
        val source = BytesSource(archive("song.flac", payload))
        val resource = ZipStreamResource(source, ZipArchiveParser(source).entries().single(), ZipStreamCache(temporary.newFolder()))
        assertArrayEquals(payload.copyOfRange(190000, payload.size), resource.open(190000).use { it.readBytes() })
        assertArrayEquals(payload.copyOfRange(123, payload.size), resource.open(123).use { it.readBytes() })
        assertArrayEquals(payload, resource.open().use { it.readBytes() })
    }

    @Test fun decodesUtf8AndCp949KoreanNames() {
        for (charset in listOf(Charsets.UTF_8, Charset.forName("MS949"))) {
            val source = BytesSource(archive("한글 폴더/노래.mp3", byteArrayOf(1), charset = charset))
            assertEquals("한글 폴더/노래.mp3", ZipArchiveParser(source).entries().single().name)
        }
    }

    @Test fun rejectsTruncatedDirectory() {
        val bytes = archive("song.mp3", "test".toByteArray())
        assertThrows(IOException::class.java) { ZipArchiveParser(BytesSource(bytes.copyOf(bytes.size - 5))).entries() }
    }

    @Test fun rejectsCorruptDeflatedDataAndWakesReaders() {
        val bytes = archive("song.mp3", ByteArray(40000) { (it % 127).toByte() })
        val valid = BytesSource(bytes)
        val entry = ZipArchiveParser(valid).entries().single()
        bytes[entry.dataOffset.toInt()] = (bytes[entry.dataOffset.toInt()].toInt() xor 0xFF).toByte()
        val source = BytesSource(bytes)
        val resource = ZipStreamResource(source, entry, ZipStreamCache(temporary.newFolder()))
        val executor = Executors.newFixedThreadPool(2)
        try {
            val readers = listOf(0L, 39000L).map { offset -> executor.submit<Boolean> {
                try { resource.open(offset).use { it.readBytes() }; false } catch (_: IOException) { true }
            } }
            readers.forEach { assertTrue(it.get(5, TimeUnit.SECONDS)) }
        } finally { executor.shutdownNow() }
    }

    @Test fun simultaneousReadersShareOneDecompression() {
        val payload = ByteArray(100000) { (it % 239).toByte() }
        val source = BytesSource(archive("song.mp3", payload))
        val entry = ZipArchiveParser(source).entries().single()
        val cache = ZipStreamCache(temporary.newFolder())
        val executor = Executors.newFixedThreadPool(2)
        try {
            val reads = listOf(0L, 50000L).map { offset -> executor.submit<ByteArray> {
                ZipStreamResource(source, entry, cache).open(offset).use { it.readBytes() }
            } }
            assertArrayEquals(payload, reads[0].get(5, TimeUnit.SECONDS))
            assertArrayEquals(payload.copyOfRange(50000, payload.size), reads[1].get(5, TimeUnit.SECONDS))
            assertEquals(1, source.opens.count { it == entry.dataOffset })
        } finally { executor.shutdownNow() }
    }

    @Test fun cacheEnforcesLimitByEvictingInactiveEntries() {
        val folder = temporary.newFolder()
        val cache = ZipStreamCache(folder, 150)
        for (index in 0..2) {
            val payload = ByteArray(100) { (index + it).toByte() }
            val source = BytesSource(archive("song$index.mp3", payload))
            val resource = ZipStreamResource(source, ZipArchiveParser(source).entries().single(), cache)
            assertArrayEquals(payload, resource.open().use { it.readBytes() })
        }
        assertTrue(folder.listFiles()!!.sumOf { it.length() } <= 150)
    }

    @Test fun oversizedEntrySeeksWithoutAllocatingDiskCache() {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        val source = BytesSource(archive("song.dsf", payload))
        val entry = ZipArchiveParser(source).entries().single()
        val folder = temporary.newFolder()
        val resource = ZipStreamResource(source, entry, ZipStreamCache(folder, 100))
        assertArrayEquals(payload.copyOfRange(800, 1000), resource.open(800).use { it.readBytes() })
        assertArrayEquals(payload.copyOfRange(12, 1000), resource.open(12).use { it.readBytes() })
        assertArrayEquals(payload, resource.open().use { it.readBytes() })
        assertEquals(0L, folder.listFiles()!!.sumOf { it.length() })
    }

    @Test fun rejectsEncryptedArchiveEntry() {
        val bytes = archive("song.mp3", "test".toByteArray(), true)
        val central = bytes.indices.first { i -> i + 3 < bytes.size && bytes[i] == 0x50.toByte() && bytes[i+1] == 0x4b.toByte() && bytes[i+2] == 1.toByte() && bytes[i+3] == 2.toByte() }
        bytes[central + 8] = (bytes[central + 8].toInt() or 1).toByte()
        assertThrows(IOException::class.java) { ZipArchiveParser(BytesSource(bytes)).entries() }
    }

    @Test fun invalidOffsetsFailWithoutOpeningSource() {
        val source = BytesSource(archive("song.mp3", "test".toByteArray(), true))
        val resource = ZipStreamResource(source, ZipArchiveParser(source).entries().single(), ZipStreamCache(temporary.newFolder()))
        assertThrows(IOException::class.java) { resource.open(-1) }
        assertThrows(IOException::class.java) { resource.open(5) }
    }

    @Test fun exposesInitialBytesWhileForwardSeekWaitsForInflation() {
        val payload = ByteArray(180000).also { java.util.Random(17).nextBytes(it) }
        val bytes = archive("song.flac", payload)
        val dataOffset = ZipArchiveParser(BytesSource(bytes)).entries().single().dataOffset
        val blocked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val source = gatedSource(bytes, dataOffset, blocked, resume)
        val cache = ZipStreamCache(temporary.newFolder())
        val entry = ZipArchiveParser(source).entries().single()
        val resource = ZipStreamResource(source, entry, cache)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<ByteArray> { resource.open().use { it.readNBytes(1024) } }
            val forward = executor.submit<ByteArray> { resource.open(150000).use { it.readBytes() } }
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            assertArrayEquals(payload.copyOfRange(0, 1024), first.get(5, TimeUnit.SECONDS))
            assertFalse(forward.isDone)
            resume.countDown()
            assertArrayEquals(payload.copyOfRange(150000, payload.size), forward.get(5, TimeUnit.SECONDS))
        } finally { resume.countDown(); cache.close(); executor.shutdownNow() }
    }

    @Test fun closingCacheWakesWaitingSeekAndRemovesItsTemporaryFile() {
        val payload = ByteArray(180000).also { java.util.Random(18).nextBytes(it) }
        val bytes = archive("song.flac", payload)
        val offset = ZipArchiveParser(BytesSource(bytes)).entries().single().dataOffset
        val blocked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val source = gatedSource(bytes, offset, blocked, resume)
        val folder = temporary.newFolder()
        val cache = ZipStreamCache(folder)
        val resource = ZipStreamResource(source, ZipArchiveParser(source).entries().single(), cache)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val reader = executor.submit<Boolean> {
                try { resource.open(150000).use { it.readBytes() }; false } catch (_: IOException) { true }
            }
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            cache.close()
            assertTrue(reader.get(5, TimeUnit.SECONDS))
        } finally { resume.countDown(); cache.close(); executor.shutdownNow() }
    }

    private fun gatedSource(bytes: ByteArray, dataOffset: Long, blocked: CountDownLatch,
                            resume: CountDownLatch): RangeSource = object : RangeSource {
        override val length = bytes.size.toLong()
        override fun open(offset: Long): InputStream {
            val raw = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
            if (offset != dataOffset) return raw
            return object : InputStream() {
                var read = 0
                val closed = AtomicBoolean()
                override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) == -1) -1 else it[0].toInt() and 255 }
                override fun read(buffer: ByteArray, start: Int, count: Int): Int {
                    if (read >= 32768) {
                        blocked.countDown()
                        try {
                            if (!resume.await(5, TimeUnit.SECONDS)) throw IOException("Test source timed out")
                        } catch (e: InterruptedException) { throw IOException("Test source interrupted", e) }
                    }
                    if (closed.get()) throw IOException("Test source closed")
                    val got = raw.read(buffer, start, if (read < 32768) minOf(count, 32768 - read) else count)
                    if (got > 0) read += got
                    return got
                }
                override fun close() { closed.set(true); resume.countDown(); raw.close() }
            }
        }
    }

    @Test fun storedFullReadChecksCrc() {
        val bytes = archive("song.mp3", "correct payload".toByteArray(), true)
        val entry = ZipArchiveParser(BytesSource(bytes)).entries().single()
        bytes[entry.dataOffset.toInt()] = 0
        val source = BytesSource(bytes)
        val resource = ZipStreamResource(source, entry, ZipStreamCache(temporary.newFolder()))
        assertThrows(IOException::class.java) { resource.open().use { it.readBytes() } }
    }

    @Test fun readsZip64DirectoryAndEntryMetadata() {
        val payload = "ZIP64 data".toByteArray()
        val normal = archive("zip64-song.mp3", payload, true)
        val centralOffset = normal.indices.first { i -> i + 3 < normal.size && normal[i] == 0x50.toByte() && normal[i+1] == 0x4b.toByte() && normal[i+2] == 1.toByte() && normal[i+3] == 2.toByte() }
        val central = normal.copyOfRange(centralOffset, normal.size - 22)
        val extra = ByteArrayOutputStream().apply { le(1, 2); le(24, 2); le(10, 8); le(10, 8); le(0, 8) }.toByteArray()
        for (at in listOf(20, 24, 42)) repeat(4) { central[at + it] = 0xff.toByte() }
        central[30] = 28
        central[31] = 0
        val directorySize = central.size + extra.size
        val zip64Offset = centralOffset + directorySize
        val bytes = ByteArrayOutputStream().apply {
            write(normal, 0, centralOffset); write(central); write(extra)
            le(0x06064b50, 4); le(44, 8); le(45, 2); le(45, 2); le(0, 4); le(0, 4)
            le(1, 8); le(1, 8); le(directorySize.toLong(), 8); le(centralOffset.toLong(), 8)
            le(0x07064b50, 4); le(0, 4); le(zip64Offset.toLong(), 8); le(1, 4)
            le(0x06054b50, 4); le(0, 2); le(0, 2); le(65535, 2); le(65535, 2)
            le(0xffffffffL, 4); le(0xffffffffL, 4); le(0, 2)
        }.toByteArray()
        val source = BytesSource(bytes)
        val entry = ZipArchiveParser(source).entries().single()
        assertEquals("zip64-song.mp3", entry.name)
        assertEquals(10L, entry.uncompressedSize)
        assertArrayEquals(payload, ZipStreamResource(source, entry, ZipStreamCache(temporary.newFolder())).open().use { it.readBytes() })
    }

    private fun ByteArrayOutputStream.le(value: Long, width: Int) {
        repeat(width) { write((value ushr (8 * it)).toInt() and 255) }
    }

    @Test fun startupRemovesOrphansButPreservesAnotherCacheActiveFile() {
        val folder = temporary.newFolder()
        val orphan = java.io.File(folder, "slmusic-zip-orphan.tmp").apply { writeText("stale") }
        val unrelated = java.io.File(folder, "unrelated.txt").apply { writeText("keep") }
        val firstCache = ZipStreamCache(folder)
        assertFalse(orphan.exists())
        val source = BytesSource(archive("song.mp3", ByteArray(500) { (it % 251).toByte() }))
        val entry = ZipArchiveParser(source).entries().single()
        val stream = ZipStreamResource(source, entry, firstCache).open()
        try {
            assertEquals(0, stream.read())
            ZipStreamCache(folder).use {
                assertTrue(unrelated.exists())
                assertEquals(499, stream.readBytes().size)
            }
        } finally { stream.close(); firstCache.close() }
    }
}
