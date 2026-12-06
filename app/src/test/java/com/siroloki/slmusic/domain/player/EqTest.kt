package com.siroloki.slmusic.domain.player

import com.siroloki.slmusic.data.prefs.EqPreferences
import com.siroloki.slmusic.data.prefs.EqStore
import org.junit.Assert.*
import org.junit.Test

class EqTest {
    private class Disk : EqStore {
        val values = mutableMapOf<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }
    @Test fun presetsHaveStableIdsAndSevenOneTouchChoices() {
        assertEquals(listOf("vocal", "bass", "clear", "night", "earphones", "speaker", "off"), EqPreset.oneTouch.map { it.id })
        assertEquals(8, EqPreset.entries.map { it.id }.toSet().size)
        EqPreset.entries.forEach { assertEquals(10, it.gains.size); assertTrue(it.gains.all { g -> g.isFinite() && g in -12f..12f }) }
    }
    // 2026-11-16: 보컬 — 전체 EQ는 탁함(250~400Hz) 컷·존재감(2.5kHz) 소폭, 8kHz 이상 0(치찰음 방지).
    // 목소리 강조의 핵심은 VocalFocusProcessor(가운데 그대로/좌우 -4dB)이며 이 둘을 합쳐 체감되게 한다.
    @Test fun vocalCutsMudKeepsSibilanceFlatAndRelaysOnCenterFocus() {
        val profile = EqProfile(EqPreset.VOCAL)
        listOf(250f, 400f).forEach { assertTrue(profile.gainAt(it) in -2f..-1f) }
        assertTrue(profile.gainAt(2500f) >= 2f)
        listOf(8000f, 12000f, 16000f).forEach { assertEquals(0f, profile.gainAt(it), .001f) }
        assertTrue(-VocalFocus.SIDE_DB >= 4.0)
        // 음량: 리미터 앞 평균 에너지가 원음 이상(F4 포커스는 소리를 올리지 않아 별도 보정 없음)
        assertTrue(profile.energyDb + profile.compensatedInputDb >= 0f)
    }

    // 2026-11-16: 프리셋 차이가 귀에 들릴 만큼(대역 간 최대-최소 5dB 이상)
    @Test fun presetsAreAudiblyDifferentFromOriginal() {
        EqPreset.oneTouch.filter { it != EqPreset.OFF }.forEach { p ->
            // 보컬은 가운데/좌우 차이(포커스)를 더해 판단
            val focus = if (p == EqPreset.VOCAL) (-VocalFocus.SIDE_DB).toFloat() else 0f
            assertTrue("${p.id} range", p.gains.max() - p.gains.min() + focus >= 5f)
        }
    }
    @Test fun everyBoostHasHeadroomIncludingAdvancedMaximum() {
        (EqPreset.entries.map { EqProfile(it) } + EqProfile(EqPreset.CUSTOM, List(10) { 12f })).forEach { p ->
            if (p.enabled) assertTrue(p.gains.maxOrNull()!! + p.preGainDb <= -2f)
        }
        assertFalse(EqProfile(EqPreset.OFF).enabled)
        assertEquals(0f, EqProfile(EqPreset.OFF).preGainDb)
    }
    @Test fun bassTrebleNightAndDeviceProfilesDiffer() {
        assertTrue(EqPreset.BASS.gains[0] >= 5)
        assertTrue(EqPreset.CLEAR.gains[8] >= 4)
        val night = EqProfile(EqPreset.NIGHT)
        assertTrue(night.night && night.gains[0] > 0 && night.gains[8] > 0)
        assertNotEquals(EqPreset.EARPHONES.gains, EqPreset.SPEAKER.gains)
    }
    @Test fun deviceBandInterpolationUsesLogFrequencyAndClampsEdges() {
        val p = EqProfile(EqPreset.VOCAL)
        assertEquals(p.gains[0], p.gainAt(20f))
        assertEquals(p.gains.last(), p.gainAt(24000f))
        // 로그 주파수 중간(60·120Hz 기하평균)은 두 밴드 값의 평균
        assertEquals((p.gains[0] + p.gains[1]) / 2, p.gainAt(kotlin.math.sqrt(60f * 120f)), .001f)
    }
    @Test fun newInstallAndUnknownPresetRestoreOff() {
        val disk = Disk()
        assertEquals(EqPreset.OFF, EqPreferences(disk).restore("a").preset)
        disk.values["global"] = "obsolete:100"
        assertEquals(EqPreset.OFF, EqPreferences(disk).restore(null).preset)
    }
    @Test fun selectedPresetSurvivesNewPreferencesInstance() {
        val disk = Disk()
        EqPreferences(disk).select(EqProfile(EqPreset.VOCAL), "one")
        assertEquals(EqPreset.VOCAL, EqPreferences(disk).restore("two").preset)
        assertFalse(EqPreferences(disk).rememberTracks)
        assertFalse(disk.values.keys.any { it.startsWith("track:") })
    }
    @Test fun eachTrackRestoresItsLastPresetAfterRestart() {
        val disk = Disk()
        val first = EqPreferences(disk).apply { rememberTracks = true }
        first.select(EqProfile(EqPreset.VOCAL), "server1:노래.flac")
        first.select(EqProfile(EqPreset.BASS), "server2:노래.flac")
        val restarted = EqPreferences(disk)
        assertTrue(restarted.rememberTracks)
        assertEquals(EqPreset.VOCAL, restarted.restore("server1:노래.flac").preset)
        assertEquals(EqPreset.BASS, restarted.restore("server2:노래.flac").preset)
        assertEquals(EqPreset.BASS, restarted.restore("new").preset)
    }
    @Test fun restoringOverrideDoesNotChangeGlobalDefault() {
        val disk = Disk(); val prefs = EqPreferences(disk).apply { rememberTracks = true }
        prefs.select(EqProfile(EqPreset.VOCAL), "a"); prefs.select(EqProfile(EqPreset.BASS), "b")
        assertEquals(EqPreset.VOCAL, prefs.restore("a").preset)
        assertEquals(EqPreset.BASS, prefs.restore("new").preset)
        prefs.rememberTracks = false
        assertEquals(EqPreset.BASS, prefs.restore("a").preset)
        prefs.select(EqProfile(EqPreset.CLEAR), "a")
        prefs.rememberTracks = true
        assertEquals(EqPreset.VOCAL, prefs.restore("a").preset)
    }
    @Test fun offIsAlsoRememberedPerSong() {
        val prefs = EqPreferences(Disk()).apply { rememberTracks = true }
        prefs.select(EqProfile(EqPreset.OFF), "a"); prefs.select(EqProfile(EqPreset.VOCAL), "b")
        assertEquals(EqPreset.OFF, prefs.restore("a").preset)
    }
    @Test fun visitingNewTrackDoesNotCreateOverrideOrChangeGlobal() {
        val disk = Disk(); val prefs = EqPreferences(disk).apply { rememberTracks = true }
        prefs.select(EqProfile(EqPreset.VOCAL), "a")
        val keys = disk.values.keys.toSet()
        assertEquals(EqPreset.VOCAL, prefs.restore("b").preset)
        assertEquals(keys, disk.values.keys)
        prefs.select(EqProfile(EqPreset.BASS), "a")
        assertEquals(EqPreset.BASS, prefs.restore("b").preset)
        assertEquals(EqPreset.BASS, prefs.restore("new").preset)
    }
    @Test fun enablingMemoryRestoresExistingTrackInsteadOfOverwritingIt() {
        val prefs = EqPreferences(Disk()).apply { rememberTracks = true }
        prefs.select(EqProfile(EqPreset.VOCAL), "a")
        prefs.rememberTracks = false
        prefs.select(EqProfile(EqPreset.BASS), "a")
        prefs.rememberTracks = true
        assertEquals(EqPreset.VOCAL, prefs.restore("a").preset)
    }
    @Test fun emptyTrackKeyDoesNotCreateOverride() {
        val disk = Disk(); val prefs = EqPreferences(disk).apply { rememberTracks = true }
        prefs.select(EqProfile(EqPreset.NIGHT), "")
        assertFalse(disk.values.keys.any { it.startsWith("track:") })
        assertEquals(EqPreset.NIGHT, prefs.restore(null).preset)
    }
    @Test fun customBandValuesSurviveRestartAndTrackSwitch() {
        val disk = Disk(); val prefs = EqPreferences(disk).apply { rememberTracks = true }
        val custom = EqProfile(EqPreset.CUSTOM, List(10) { it - 5f })
        prefs.select(custom, "a"); prefs.select(EqProfile(EqPreset.VOCAL), "b")
        assertEquals(custom, EqPreferences(disk).restore("a"))
    }
    @Test fun corruptCustomDataIsSafeAndFinite() {
        val disk = Disk(); val prefs = EqPreferences(disk)
        listOf("custom:NaN", "custom:1,2", "custom:" + List(10) { "Infinity" }.joinToString(",")).forEach {
            disk.values["global"] = it; assertEquals(EqPreset.OFF, prefs.restore(null).preset)
        }
        disk.values["global"] = "custom:" + List(10) { "99" }.joinToString(",")
        assertEquals(List(10) { 12f }, prefs.restore(null).gains)
    }
    @Test(expected = IllegalArgumentException::class) fun invalidCustomProfileRejected() { EqProfile(EqPreset.CUSTOM, List(10) { Float.NaN }) }
    @Test fun compressorPreservesQuietFramesAndReducesLoudPassages() {
        val compressor = NightCompressor()
        repeat(48000) { assertEquals(1.58489f, compressor.gain(.001f, 48000), .001f) }
        var loudGain = 1f
        repeat(48000) { loudGain = compressor.gain(.8f, 48000) }
        assertTrue(loudGain in .5f.. .65f)
        assertTrue(.8f * loudGain < .8f)
        compressor.reset()
        assertEquals(1.58489f, compressor.gain(.001f, 48000), .001f)
    }
}
