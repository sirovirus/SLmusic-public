package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.siroloki.slmusic.data.log.AppLog
import java.nio.file.Files

class FtpListingTest {
    companion object {
        const val FOLDER = "/music/[멜론] 2026.09 월간 TOP 100 FLAC"
        val NAMES = listOf("001 RESCENE (리센느) - LOVE ATTACK.flac", "002 아이오아이 (I.O.I) - 갑자기.flac", "003 한글 + 100%.FLAC")
    }

    // 2026-11-01: loopback fixture models DSM's LIST glob expansion without contacting a NAS.
    internal class Fixture(val mlsd: Boolean = false, val rejectMlsd: Boolean = false, val rejectCwd: Boolean = false,
                          val utf8: Boolean = true, val advertiseUtf8: Boolean = utf8,
                          val malformed: Boolean = false, val empty: Boolean = false, val dos: Boolean = false,
                          val rejectList: Boolean = false, val extras: Boolean = false,
                          val bindHost: String = "127.0.0.1", port: Int = 0, connections: Int = 1,
                          val audio: ByteArray = ByteArray(1234) { 42 }) : AutoCloseable {
        val listener = ServerSocket(port, 1, InetAddress.getByName(bindHost))
        val commands = CopyOnWriteArrayList<String>()
        val executor = Executors.newSingleThreadExecutor()
        val task = executor.submit {
            repeat(connections) {
            listener.accept().use { socket ->
                socket.soTimeout = 5000
                val charset = if (utf8) Charsets.UTF_8 else com.siroloki.slmusic.data.text.TextDecoding.koreanCharset
                val reader = socket.getInputStream().bufferedReader(charset)
                val writer = socket.getOutputStream().bufferedWriter(charset)
                fun reply(value: String) { writer.write("$value\r\n"); writer.flush() }
                var passive: ServerSocket? = null
                var cwd = "/"
                var restart = 0
                try {
                    reply("220 Synology fixture")
                    while (true) {
                        val command = reader.readLine() ?: break
                        commands += command
                        when (command.substringBefore(' ')) {
                            "USER" -> reply("331 Password required")
                            "PASS" -> reply("230 Logged in")
                            "FEAT" -> reply("211-Features\r\n${if (advertiseUtf8) " UTF8\r\n" else ""}${if (mlsd) " MLST type*;size*;modify*;\r\n" else ""}211 End")
                            "OPTS" -> reply(if (utf8) "200 UTF8 enabled" else "500 UTF8 unavailable")
                            "TYPE" -> reply("200 OK")
                            "REST" -> { restart = command.substringAfter(' ').toInt(); reply("350 Restart accepted") }
                            "SYST" -> reply(if (dos) "215 Windows_NT" else "215 UNIX Type: L8")
                            "PWD" -> reply("257 \"$cwd\" is current directory")
                            "CWD" -> { val target = command.substringAfter(' '); cwd = if (target.startsWith('/')) target else cwd.trimEnd('/') + "/" + target; reply(if (rejectCwd) "550 No such directory" else "250 Directory changed") }
                            "EPSV" -> { passive?.close(); passive = ServerSocket(0, 1, InetAddress.getByName(bindHost)); reply("229 Entering Extended Passive Mode (|||${passive.localPort}|)") }
                            "MLSD", "LIST" -> {
                                val data = passive!!.accept()
                                if (command.startsWith("MLSD") && rejectMlsd) { data.close(); reply("500 MLSD unsupported"); continue }
                                if (rejectList) { data.close(); reply("425 Cannot open data connection"); continue }
                                reply("150 Opening data connection")
                                val names = if (empty || command == "LIST $FOLDER") emptyList() else if (cwd == FOLDER) NAMES + if (extras) listOf(".", "..", "cover.jpg", "lyrics.lrc") else emptyList() else emptyList()
                                data.use { peer -> peer.getOutputStream().bufferedWriter(charset).use { out ->
                                    if (malformed) out.write("unparseable listing entry\r\n")
                                    names.forEach { name -> out.write(when {
                                        command == "MLSD" -> "type=file;size=1234;modify=20260930120000; $name\r\n"
                                        dos -> "09-30-26  12:00PM                 1234 $name\r\n"
                                        else -> "-rw-r--r--    1 owner    users        1234 Sep 30 12:00 $name\r\n"
                                    }) }
                                } }
                                reply("226 Transfer complete")
                            }
                            "RETR" -> {
                                reply("150 Opening file")
                                passive!!.accept().use { it.getOutputStream().write(audio, restart, audio.size - restart) }
                                reply("226 Transfer complete")
                            }
                            "QUIT" -> { reply("221 Bye"); break }
                            else -> reply("500 Unsupported")
                        }
                    }
                } finally { passive?.close() }
            }
            }
        }
        fun server() = ServerEntity(id = listener.localPort.toLong(), name = "fixture", type = ServerType.FTP, host = bindHost, port = listener.localPort)
        override fun close() { listener.close(); executor.shutdownNow(); executor.awaitTermination(6, TimeUnit.SECONDS) }
    }

    @Test fun literalKoreanBracketFolderUsesCwdAndBareList() {
        Fixture().use { fixture ->
            val items = FtpClientHelper.listFiles(fixture.server(), "fixture", FOLDER)
            assertEquals(NAMES, items.map { it.name })
            assertTrue(items.all { it.isAudio && it.path == "$FOLDER/${it.name}" && it.size == 1234L })
            assertTrue(fixture.commands.contains("CWD $FOLDER"))
            assertTrue(fixture.commands.contains("LIST"))
            assertFalse(fixture.commands.any { it.startsWith("LIST ") })
            assertTrue(fixture.commands.contains("OPTS UTF8 ON"))
            fixture.task.get(6, TimeUnit.SECONDS)
        }
    }

    @Test fun machineListingAndUnsupportedMachineFallbackPreserveNames() {
        for (reject in listOf(false, true)) Fixture(mlsd = true, rejectMlsd = reject).use { fixture ->
            assertEquals(NAMES, FtpClientHelper.listFiles(fixture.server(), "fixture", FOLDER).map { it.name })
            assertTrue(fixture.commands.contains("MLSD"))
            assertEquals(reject, fixture.commands.contains("LIST"))
            fixture.task.get(6, TimeUnit.SECONDS)
        }
    }

    @Test fun cwdFailureIsAnErrorInsteadOfAnEmptyFolder() {
        Fixture(rejectCwd = true).use { fixture ->
            assertThrows(java.io.IOException::class.java) { FtpClientHelper.listFiles(fixture.server(), "fixture", FOLDER) }
            assertFalse(fixture.commands.any { it.startsWith("LIST") || it.startsWith("MLSD") })
        }
    }

    @Test fun literalMetadataListingAllowsStreamingExactNames() {
        for (name in NAMES.take(2)) Fixture().use { fixture ->
            val path = "$FOLDER/$name"
            FtpClientHelper.openFileStream(fixture.server(), "fixture", path).use { resource ->
                assertEquals(1234L, resource.totalLength)
                assertArrayEquals(ByteArray(1234) { 42 }, resource.openStream(0).readBytes())
            }
            assertFalse(fixture.commands.any { it.startsWith("SIZE ") })
            assertTrue(fixture.commands.contains("RETR $path"))
            assertFalse(fixture.commands.any { it.startsWith("LIST ") })
            assertTrue(fixture.commands.contains("LIST"))
            fixture.task.get(6, TimeUnit.SECONDS)
        }
    }

    @Test fun autoHandlesLegacyKoreanAndUnadvertisedUtf8() {
        for (utf8 in listOf(false, true)) Fixture(utf8 = utf8, advertiseUtf8 = false).use { fixture ->
            assertEquals(NAMES, FtpClientHelper.listFiles(fixture.server(), "fixture", FOLDER).map { it.name })
            fixture.task.get(6, TimeUnit.SECONDS)
        }
    }

    @Test fun malformedListingDoesNotMasqueradeAsEmptyAndGenuineEmptyStaysEmpty() {
        Fixture(malformed = true, empty = true).use { fixture ->
            assertThrows(java.io.IOException::class.java) { FtpClientHelper.listFiles(fixture.server(), "fixture", FOLDER) }
        }
        Fixture(empty = true).use { fixture -> assertTrue(FtpClientHelper.listFiles(fixture.server(), "fixture", FOLDER).isEmpty()) }
    }

    @Test fun systStillSelectsDosParserForNonUnixServers() {
        Fixture(dos = true).use { fixture ->
            assertEquals(NAMES, FtpClientHelper.listFiles(fixture.server(), "fixture", FOLDER).map { it.name })
            assertTrue(fixture.commands.contains("SYST"))
        }
    }

    @Test fun metadataFailsInsideHostSelectionWhenPassiveDataIsUnavailable() {
        Fixture(rejectList = true).use { fixture ->
            val error = assertThrows(java.io.IOException::class.java) {
                FtpClientHelper.openFileStream(fixture.server(), "fixture", "$FOLDER/${NAMES.first()}")
            }
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("425"))
            assertFalse(fixture.commands.any { it.startsWith("RETR ") })
        }
    }

    @Test fun connectionLogIncludesCommandsCodesCountsAndFilterReasonsWithoutPassword() {
        val directory = Files.createTempDirectory("slmusic-listing-").toFile()
        try {
            AppLog.init(directory)
            Fixture(extras = true).use { fixture ->
                assertEquals(5, FtpClientHelper.listFiles(fixture.server(), "fixture-private-pass", FOLDER).size)
                fixture.task.get(6, TimeUnit.SECONDS)
            }
            val log = AppLog.readAll()
            listOf("CWD $FOLDER", "명령 > LIST", "코드=226", "원본=7 유효=5 제외=2", "항목=5", "사유=현재/상위 폴더", "미지원 확장자=jpg", "LRC (가사 허용)", "음원 허용 확장자=flac", NAMES[0], NAMES[1]).forEach {
                assertTrue("Missing $it in $log", log.contains(it))
            }
            assertFalse(log.contains("fixture-private-pass"))
            assertFalse(log.contains("명령 > PASS"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun relativeRootsKeepLoginDirectorySemanticsAcrossMetadataCwd() {
        Fixture().use { fixture ->
            val relative = FOLDER.removePrefix("/")
            val items = FtpClientHelper.listFiles(fixture.server(), "fixture", relative)
            assertEquals(NAMES, items.map { it.name })
            assertEquals("$relative/${NAMES.first()}", items.first().path)
        }
        Fixture().use { fixture ->
            FtpClientHelper.openFileStream(fixture.server(), "fixture", "${FOLDER.removePrefix("/")}/${NAMES.first()}").use {
                assertEquals(1234, it.openStream(0).readBytes().size)
            }
            assertTrue(fixture.commands.contains("RETR $FOLDER/${NAMES.first()}"))
            assertTrue(fixture.commands.contains("PWD"))
        }
    }

    @Test fun passiveDataFailureOnInternalHostFallsBackToExternalHost() {
        Fixture().use { external ->
            Fixture(rejectList = true, bindHost = "127.0.0.2", port = external.listener.localPort).use { internal ->
                val server = external.server().copy(internalHost = internal.bindHost)
                FtpClientHelper.openFileStream(server, "fixture", "$FOLDER/${NAMES.first()}").use {
                    assertEquals(1234, it.openStream(0).readBytes().size)
                }
                assertTrue(internal.commands.contains("LIST"))
                assertFalse(internal.commands.any { it.startsWith("RETR ") })
                assertTrue(external.commands.contains("RETR $FOLDER/${NAMES.first()}"))
                internal.task.get(6, TimeUnit.SECONDS); external.task.get(6, TimeUnit.SECONDS)
            }
        }
    }
}
