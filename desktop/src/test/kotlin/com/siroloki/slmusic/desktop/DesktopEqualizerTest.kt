package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.domain.player.EqPreset
import com.siroloki.slmusic.domain.player.EqProfile
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class DesktopEqualizerTest {
    private val vlcHz = listOf(60f, 170f, 310f, 600f, 1000f, 3000f, 6000f, 12000f, 14000f, 16000f)

    @Test fun everyPresetMapsAndroidCurveToVlcBandCenters() {
        for (preset in EqPreset.entries.filter { it != EqPreset.OFF }) {
            val profile = EqProfile(preset)
            val values = vlcEqValues(profile)!!
            assertEquals(vlcHz.size, values.gains.size)
            vlcHz.forEachIndexed { index, hz ->
                assertEquals("${preset.id} at $hz Hz", profile.gainAt(hz), values.gains[index], .00001f)
            }
        }
    }

    @Test fun customCurveInterpolatesInsteadOfCopyingBandIndices() {
        val profile = EqProfile(EqPreset.CUSTOM, listOf(-12f, 12f, -6f, 2f, 4f, -3f, 7f, 9f, -2f, 5f))
        val values = vlcEqValues(profile)!!
        vlcHz.forEachIndexed { index, hz -> assertEquals(profile.gainAt(hz), values.gains[index], .00001f) }
        assertNotEquals(profile.gains[1], values.gains[1])
    }

    @Test fun offDetachesEqualizerEvenWithStoredNonZeroGains() {
        assertNull(vlcEqValues(EqProfile(EqPreset.OFF, List(10) { 12f })))
    }

    @Test fun noLimiterPreampKeepsAtLeastTwoDbHeadroomForPresetsAndCustomExtremes() {
        val random = Random(20261116)
        val profiles = EqPreset.entries.filter { it != EqPreset.OFF }.map { EqProfile(it) } +
            listOf(-12f, 0f, 12f).map { db -> EqProfile(EqPreset.CUSTOM, List(10) { db }) } +
            List(200) { EqProfile(EqPreset.CUSTOM, List(10) { random.nextInt(-120, 121) / 10f }) }
        for (profile in profiles) {
            val values = vlcEqValues(profile)!!
            val maxBoost = maxOf(0f, values.gains.max())
            assertTrue("$profile", maxBoost + values.preampDb <= -2f + .00001f)
            assertTrue(values.preampDb <= profile.preGainDb)
            assertTrue(values.preampDb <= profile.netInputDb)
            assertTrue(values.preampDb.isFinite() && values.preampDb in -20f..20f)
        }
    }

    @Test fun presetSelectionKeepsCustomCurveForLaterAndOnlyUsesItForCustom() {
        val custom = List(10) { it - 5f }
        val settings = DesktopEqSettings(EqPreset.BASS, custom)
        assertEquals(EqPreset.BASS.gains, settings.profile.gains)
        assertEquals(custom, settings.copy(preset = EqPreset.CUSTOM).profile.gains)
        assertFalse(settings.copy(preset = EqPreset.OFF).profile.enabled)
    }
}
