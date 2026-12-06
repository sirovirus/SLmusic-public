package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.domain.player.EqPreset
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopEqStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    // EQ 저장은 비밀번호와 무관하다. Windows DPAPI/네이티브 VLC를 호출하지 않는다.
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }
    private fun open(dir: File) = DesktopStore(dir, cipher)

    @Test fun missingSettingsDefaultToOriginalSoundAndFlatCustom() {
        val settings = open(temporary.newFolder()).equalizer()
        assertEquals(EqPreset.OFF, settings.preset)
        assertEquals(List(10) { 0f }, settings.customGains)
    }

    @Test fun everyPresetAndCustomGainsSurviveRestartIncludingOff() {
        val dir = temporary.newFolder()
        val gains = listOf(-12f, 12f, .5f, -1.5f, 3f, 4f, -5f, 6f, 7f, -8f)
        val store = open(dir)
        for (preset in EqPreset.entries) {
            val settings = DesktopEqSettings(preset, gains)
            store.saveEqualizer(settings)
            assertEquals(settings, store.equalizer())
            assertEquals(settings, open(dir).equalizer())
        }
        val json = JSONObject(File(dir, "equalizer.json").readText())
        assertEquals(EqPreset.CUSTOM.id, json.getString("preset"))
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test fun brokenJsonAndInvalidRowsAreQuarantinedWithNoPartialSettings() {
        val valid = JSONObject().put("preset", "bass").put("customGains", JSONArray(List(10) { 1f }))
        val broken = listOf(
            "{broken json",
            JSONObject(valid.toString()).put("preset", "unknown").toString(),
            JSONObject(valid.toString()).put("customGains", JSONArray(List(9) { 1f })).toString(),
            JSONObject(valid.toString()).put("customGains", JSONArray(List(10) { 13f })).toString(),
            JSONObject(valid.toString()).put("customGains", JSONArray(List(10) { -13f })).toString(),
            JSONObject(valid.toString()).put("customGains", JSONArray(List(10) { "NaN" })).toString(),
            JSONObject(valid.toString()).put("customGains", JSONArray(List(10) { "Infinity" })).toString(),
            JSONObject(valid.toString()).put("customGains", JSONArray(List(10) { 1e100 })).toString(),
            JSONObject().put("preset", "custom").toString()
        )
        for (contents in broken) {
            val dir = temporary.newFolder()
            val file = File(dir, "equalizer.json").apply { writeText(contents) }
            val restored = open(dir)
            assertEquals(contents, DesktopEqSettings(), restored.equalizer())
            assertFalse(file.exists())
            assertEquals(1, dir.listFiles()!!.count { it.name.startsWith("equalizer.json.broken-") })
            val repaired = DesktopEqSettings(EqPreset.CUSTOM, List(10) { -2f })
            restored.saveEqualizer(repaired)
            assertEquals(repaired, open(dir).equalizer())
        }
    }

    @Test fun writeFailureDoesNotChangeInMemorySelection() {
        val dir = temporary.newFolder()
        val store = open(dir)
        File(dir, "equalizer.json").mkdir()
        assertThrows(java.io.IOException::class.java) { store.saveEqualizer(DesktopEqSettings(EqPreset.BASS)) }
        assertEquals(DesktopEqSettings(), store.equalizer())
    }
}
