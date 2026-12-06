package com.siroloki.slmusic.domain.player

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class EqLoudnessTest {
    @Test fun everyPresetRestoresReferenceEnergyAndRoutesMakeupBeforeLinkedLimiter() {
        EqPreset.oneTouch.filter { it != EqPreset.OFF }.forEach { preset ->
            val p = EqProfile(preset)
            // Equal-energy logarithmic bands approximate a pink-noise reference, not a listening test.
            val referenceDb = 10 * log10(p.gains.map { 10.0.pow((it + p.compensatedInputDb) / 10.0) }.average())
            assertTrue("$preset reference=$referenceDb dB", referenceDb in -1.5..2.0)
            assertTrue("$preset did not restore headroom loss", p.makeupGainDb >= 3f)
            // 2026-11-16: 리미터 '앞' 평균 에너지가 원음 이상(작아지지 않게 하는 설계 기준). 리미터 감쇄·실제 체감 음량 보장은 아님.
            assertTrue("$preset quieter than original before limiter", referenceDb >= 0.0)
            val config = dynamicsConfig(p)
            for (channel in 0..1) {
                assertEquals(p.compensatedInputDb, config.getInputGainByChannelIndex(channel), .001f)
                val limiter = config.getLimiterByChannelIndex(channel)
                assertTrue(limiter.isEnabled)
                assertEquals(0f, limiter.postGain, 0f)
                // 2026-11-16: 클리핑 방지 벽돌 리미터 유지(부드러운 리미터는 피크가 0dBFS를 넘었다)
                assertEquals(-1f, limiter.threshold, 0f)
                assertTrue(limiter.ratio >= 100f)
                assertTrue(limiter.attackTime <= .5f)
                assertEquals(0, limiter.linkGroup)
                val eq = config.getPreEqByChannelIndex(channel)
                p.gains.forEachIndexed { i, gain -> assertEquals(gain, eq.getBand(i).gain, .001f) }
                assertEquals(p.night, config.getMbcByChannelIndex(channel).isEnabled)
            }
            println("EQ test11 $preset referenceDb=$referenceDb pre=${p.preGainDb} makeup=${p.makeupGainDb} net=${p.compensatedInputDb}")
        }
    }
    @Test fun advancedExtremesStayFiniteAndOffHasNoMakeup() {
        for (level in listOf(-12f, 0f, 12f)) {
            val p = EqProfile(EqPreset.CUSTOM, List(10) { level })
            assertEquals(0f, level + p.compensatedInputDb, .001f)
            assertTrue(p.makeupGainDb.isFinite())
        }
        assertEquals(0f, EqProfile(EqPreset.OFF).makeupGainDb, 0f)
    }
}
