package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.FolderFavorite
import com.siroloki.slmusic.data.prefs.PlaybackSnapshot
import com.siroloki.slmusic.domain.player.EqPreset
import com.siroloki.slmusic.domain.player.PlaybackQueueManager.Repeat
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopPlaybackStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }
    private fun open(dir: File) = DesktopStore(dir, cipher)
    private fun track(i: Int) = AudioTrack("1|$i", 1, "/앨범.zip!/곡$i.mp3", "곡$i.mp3", "가수", 90_000)

    @Test fun settingsAndQueueRoundTripWithoutChangingExistingUserFiles() {
        val dir = temp.newFolder()
        val store = open(dir)
        val id = store.saveServer(ServerForm.local(0, temp.newFolder()), "")
        store.addFavorite(FolderFavorite(serverId = id, path = "/북마크", name = "보존"))
        store.saveEqualizer(DesktopEqSettings(EqPreset.VOCAL))
        val existing = listOf("servers.json", "favorites.json", "credentials.json", "equalizer.json")
            .associateWith { File(dir, it).readBytes() }
        assertEquals(DesktopPlaybackSettings(), store.playbackSettings())
        assertNull(store.playbackSnapshot())
        for (repeat in Repeat.entries) for (shuffle in listOf(false, true)) for (volume in listOf(0, 31, 80, 100)) {
            val settings = DesktopPlaybackSettings(shuffle, repeat, volume)
            store.savePlaybackSettings(settings)
            assertEquals(settings, open(dir).playbackSettings())
        }
        val snapshot = PlaybackSnapshot((0..2).map(::track), 1, 43_210)
        store.savePlaybackSnapshot(snapshot, 3)
        assertEquals(snapshot, open(dir).playbackSnapshot())
        assertFalse(open(dir).playbackSnapshot()!!.playing)
        existing.forEach { (name, bytes) -> assertArrayEquals(name, bytes, File(dir, name).readBytes()) }
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun staleGenerationCannotOverwriteLatestSnapshotAndBoundsNormalize() {
        val dir = temp.newFolder(); val store = open(dir)
        store.savePlaybackSnapshot(PlaybackSnapshot(listOf(track(0)), 99, Long.MAX_VALUE), 9)
        store.savePlaybackSnapshot(PlaybackSnapshot(emptyList(), -1, 0), 8)
        assertEquals(PlaybackSnapshot(listOf(track(0)), 0, 90_000), open(dir).playbackSnapshot())
        store.savePlaybackSnapshot(PlaybackSnapshot(listOf(track(0)), -3, -500), 10)
        assertEquals(0L, open(dir).playbackSnapshot()!!.positionMs)
        store.savePlaybackSnapshot(PlaybackSnapshot(emptyList(), 8, 500), 11)
        assertEquals(PlaybackSnapshot(emptyList(), -1, 0), open(dir).playbackSnapshot())
    }

    @Test fun brokenSettingsAndSnapshotAreQuarantinedWithoutPartialLoad() {
        val settings = """{"shuffle":true,"repeat":"ALL","volume":40}"""
        for (contents in listOf("{bad", JSONObject(settings).put("repeat", "unknown").toString(),
            JSONObject(settings).put("volume", -1).toString(), JSONObject(settings).put("volume", 101).toString())) {
            val dir = temp.newFolder(); File(dir, "playback-settings.json").writeText(contents)
            assertEquals(DesktopPlaybackSettings(), open(dir).playbackSettings())
            assertEquals(1, dir.listFiles()!!.count { it.name.startsWith("playback-settings.json.broken-") })
        }
        for (contents in listOf("{bad", """{"version":2,"tracks":[],"index":-1,"position":0}""",
            """{"version":1,"tracks":[{"key":"partial"}],"index":0,"position":0}""")) {
            val dir = temp.newFolder(); File(dir, "playback-queue.json").writeText(contents)
            assertNull(open(dir).playbackSnapshot())
            assertEquals(1, dir.listFiles()!!.count { it.name.startsWith("playback-queue.json.broken-") })
            assertFalse(File(dir, "playback-queue.json").exists())
        }
    }

    @Test fun failedWritesDoNotAdvanceRevisionOrInMemoryPreferences() {
        val dir = temp.newFolder(); val store = open(dir)
        File(dir, "playback-settings.json").mkdir()
        assertThrows(java.io.IOException::class.java) { store.savePlaybackSettings(DesktopPlaybackSettings(true, Repeat.ONE, 0)) }
        assertEquals(DesktopPlaybackSettings(), store.playbackSettings())
        File(dir, "playback-settings.json").delete()
        val queueFile = File(dir, "playback-queue.json").apply { mkdir() }
        val snapshot = PlaybackSnapshot(listOf(track(0)), 0, 600)
        assertThrows(java.io.IOException::class.java) { store.savePlaybackSnapshot(snapshot, 10) }
        queueFile.delete()
        store.savePlaybackSnapshot(snapshot, 9)
        assertEquals(snapshot, open(dir).playbackSnapshot())
    }

    @Test fun quarantineFailureIsAReadFailureAndLeavesOriginalBytesUntouched() {
        val dir = temp.newFolder()
        val file = File(dir, "playback-queue.json").apply { writeText("{broken queue") }
        val original = file.readBytes()
        val store = DesktopStore(dir, cipher) { _, _ -> throw java.io.IOException("모의 격리 실패") }
        assertThrows(java.io.IOException::class.java) { store.playbackSnapshot() }
        assertArrayEquals(original, file.readBytes())
        assertTrue(dir.listFiles()!!.none { it.name.startsWith("playback-queue.json.broken-") })
    }
}
