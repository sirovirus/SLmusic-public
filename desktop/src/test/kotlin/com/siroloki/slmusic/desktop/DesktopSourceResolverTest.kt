// 2026-11-15: 데스크톱 로컬 파일과 ZIP 음원 해석을 검증한다.
package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class DesktopSourceResolverTest {
    @get:Rule val temporary = TemporaryFolder()
    private val local = ServerEntity(id = 1, name = "내 PC", type = ServerType.LOCAL, host = "", port = 0)
    private val audio = ByteArray(80_000) { (it * 31).toByte() }
    private val lyric = "[00:01.00]노래 가사".toByteArray()

    private fun resolver() = DesktopSourceResolver(temporary.newFolder("cache"), { "" })

    @Test fun localListingUsesRootAndRecognizesAudio() {
        val folder = temporary.newFolder("음악")
        val song = File(folder, "곡.MP3").apply { writeBytes(audio) }
        File(folder, "다른 곡.FLAC").writeBytes(byteArrayOf(1))
        File(folder, "설명.txt").writeText("설명")
        File(folder, "묶음.zip").writeBytes(byteArrayOf())
        File(folder, "앨범").mkdir()
        resolver().use { resolver ->
            val items = resolver.list(local.copy(rootPath = folder.absolutePath), "").associateBy { it.name }
            assertEquals(5, items.size)
            assertTrue(items.getValue("앨범").isDirectory)
            assertTrue(items.getValue("곡.MP3").isAudio)
            assertTrue(items.getValue("다른 곡.FLAC").isAudio)
            assertFalse(items.getValue("설명.txt").isAudio)
            assertTrue(items.getValue("묶음.zip").isZip)
            assertEquals(song.absolutePath, items.getValue("곡.MP3").path)
            assertEquals(song.length(), items.getValue("곡.MP3").size)
            assertEquals(song.lastModified(), items.getValue("곡.MP3").modified)
            assertTrue(resolver.list(local, File(folder, "없음").path).isEmpty())
        }
    }

    @Test fun localSourceSupportsLengthIndependentStreamsAndOffsets() {
        val song = temporary.newFile("곡.mp3").apply { writeBytes(audio) }
        resolver().use { resolver ->
            val source = resolver.source(local, song.absolutePath)
            assertEquals(audio.size.toLong(), source.length)
            source.open().use { assertArrayEquals(audio, it.readBytes()) }
            source.open(123).use { first ->
                source.open(4321).use { second ->
                    assertArrayEquals(audio.copyOfRange(4321, audio.size), second.readBytes())
                }
                assertArrayEquals(audio.copyOfRange(123, audio.size), first.readBytes())
            }
            source.open(source.length).use { assertEquals(-1, it.read()) }
            assertThrows(IllegalArgumentException::class.java) { source.open(-1) }
            assertThrows(IllegalArgumentException::class.java) { source.open(source.length + 1) }
            assertThrows(FileNotFoundException::class.java) { resolver.source(local, song.parent) }
            assertThrows(FileNotFoundException::class.java) { resolver.source(local, song.path + ".missing") }
        }
    }

    @Test fun storedZipSupportsVirtualFoldersBytesOffsetsAndSidecars() = checkZip(ZipEntry.STORED)
    @Test fun deflatedZipSupportsVirtualFoldersBytesOffsetsAndSidecars() = checkZip(ZipEntry.DEFLATED)

    private fun checkZip(method: Int) {
        val zip = temporary.newFile("음악.zip")
        writeZip(zip, method, linkedMapOf(
            "앨범/" to byteArrayOf(),
            "앨범/곡.MP3" to audio,
            "앨범/곡.lrc" to lyric,
            "앨범/하위/다른.flac" to byteArrayOf(1, 2, 3),
            "루트.mp3" to audio,
            "루트.lrc" to lyric,
            "설명.txt" to byteArrayOf(4)
        ))
        resolver().use { resolver ->
            val root = zip.absolutePath + "!/"
            val items = resolver.list(local, root)
            assertEquals(listOf("앨범", "루트.lrc", "루트.mp3", "설명.txt"), items.map { it.name })
            assertTrue(items.first().isDirectory)
            assertEquals(root + "앨범/", items.first().path)
            assertFalse(items.last().isAudio)
            val children = resolver.list(local, root + "앨범")
            assertEquals(listOf("하위", "곡.lrc", "곡.MP3"), children.map { it.name })
            assertEquals(children, resolver.list(local, root + "앨범/"))
            assertTrue(children.last().isAudio)
            assertEquals(audio.size.toLong(), children.last().size)
            assertEquals("다른.flac", resolver.list(local, root + "앨범/하위/").single().name)
            for (path in listOf(root + "루트.mp3", root + "앨범/곡.MP3")) {
                val source = resolver.source(local, path)
                assertEquals(audio.size.toLong(), source.length)
                source.open().use { assertArrayEquals(audio, it.readBytes()) }
                for (offset in listOf(123L, 60_000L, 0L, source.length)) {
                    source.open(offset).use { assertArrayEquals(audio.copyOfRange(offset.toInt(), audio.size), it.readBytes()) }
                }
                val sidecar = resolver.sidecar(local, path)
                assertNotNull(sidecar)
                sidecar!!.open().use { assertArrayEquals(lyric, it.readBytes()) }
            }
            assertThrows(IllegalArgumentException::class.java) { resolver.source(local, root + "앨범/") }
            assertThrows(FileNotFoundException::class.java) { resolver.source(local, root + "앨범/하위/") }
            assertNull(resolver.sidecar(local, root + "앨범/하위/다른.flac"))
            assertThrows(FileNotFoundException::class.java) { resolver.source(local, root + "없음.mp3") }
        }
    }

    @Test fun localZipRevisionRefreshesListingAndInflatedBytes() {
        val zip = temporary.newFile("판본.zip")
        writeZip(zip, ZipEntry.DEFLATED, mapOf("곡.mp3" to audio))
        resolver().use { resolver ->
            val root = zip.absolutePath + "!/"
            resolver.source(local, root + "곡.mp3").open().use { assertArrayEquals(audio, it.readBytes()) }
            val oldTime = zip.lastModified()
            val replacement = "새 판본".toByteArray()
            writeZip(zip, ZipEntry.DEFLATED, mapOf("곡.mp3" to replacement, "새곡.mp3" to replacement))
            assertTrue(zip.setLastModified(oldTime + 5000))
            assertEquals(listOf("곡.mp3", "새곡.mp3"), resolver.list(local, root).map { it.name })
            resolver.source(local, root + "곡.mp3").open().use { assertArrayEquals(replacement, it.readBytes()) }
        }
    }

    @Test fun localSidecarUsesSiblingStemAndReturnsNullWhenMissing() {
        val folder = temporary.newFolder("가사")
        val song = File(folder, "곡.live.MP3").apply { writeBytes(audio) }
        File(folder, "곡.live.lrc").writeBytes(lyric)
        val extensionless = File(folder, "곡").apply { writeBytes(audio) }
        File(folder, "곡.lrc").writeBytes(lyric)
        resolver().use { resolver ->
            for (path in listOf(song.path, extensionless.path)) {
                val sidecar = resolver.sidecar(local, path)
                assertNotNull(sidecar)
                sidecar!!.open().use { assertArrayEquals(lyric, it.readBytes()) }
            }
            assertNull(resolver.sidecar(local, File(folder, "없음.mp3").path))
        }
    }

    @Test fun artworkSkipsBrokenJpgAndReturnsPngBytes() {
        val folder = temporary.newFolder("표지")
        val png = png()
        File(folder, "FoLdEr.JpG").writeText("깨진 이미지")
        val cover = File(folder, "CoVeR.JpG").apply { writeBytes(png) }
        resolver().use { resolver ->
            assertArrayEquals(png, resolver.folderArtwork(local, File(folder, "곡.mp3").path))
            cover.writeBytes(byteArrayOf(1, 2, 3))
            assertNull(resolver.folderArtwork(local, File(folder, "곡.mp3").path))
        }
    }

    @Test fun zipArtworkPreservesRootAndSubfolderVirtualPaths() {
        val zip = temporary.newFile("표지.zip")
        val png = png()
        writeZip(zip, ZipEntry.DEFLATED, mapOf(
            "folder.jpg" to byteArrayOf(1, 2),
            "cover.jpg" to png,
            "앨범/Folder.JPG" to png
        ))
        resolver().use { resolver ->
            assertArrayEquals(png, resolver.folderArtwork(local, zip.path + "!/곡.mp3"))
            assertArrayEquals(png, resolver.folderArtwork(local, zip.path + "!/앨범/곡.mp3"))
        }
    }

    private fun png(): ByteArray = ByteArrayOutputStream().use { output ->
        assertTrue(ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", output))
        output.toByteArray()
    }

    private fun writeZip(file: File, method: Int, entries: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { output ->
            for ((name, data) in entries) {
                val entry = ZipEntry(name).apply {
                    this.method = method
                    if (method == ZipEntry.STORED) {
                        size = data.size.toLong()
                        compressedSize = size
                        crc = CRC32().apply { update(data) }.value
                    }
                }
                output.putNextEntry(entry)
                output.write(data)
                output.closeEntry()
            }
        }
    }
}
