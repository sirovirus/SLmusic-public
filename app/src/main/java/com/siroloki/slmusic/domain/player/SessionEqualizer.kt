package com.siroloki.slmusic.domain.player

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import androidx.annotation.RequiresApi
import com.siroloki.slmusic.data.log.AppLog
import kotlin.math.sqrt

/** onStatus(상태, 기본 Equalizer 경로 밤 압축 필요, 보컬 포커스 켜기). 2026-11-16: 보컬 포커스는 EQ 효과가 실제로 붙었을 때만. */
class SessionEqualizer(private val onStatus: (String, Boolean, Boolean) -> Unit) : AutoCloseable {
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var session = 0
    private var effect: AudioEffect? = null
    private var makeup: AudioEffect? = null
    private var profile = EqProfile(EqPreset.OFF)
    fun attach(id: Int, force: Boolean = false) {
        if (!force && id == session && effect != null) return
        release(); session = id
        apply(profile)
    }
    fun apply(value: EqProfile) {
        profile = value
        release()
        if (!value.enabled) { onStatus("원음(끔)", false, false); return }
        if (session <= 0) { onStatus("오디오 준비 중", false, false); return }
        if (Build.VERSION.SDK_INT >= 28) {
            val dp = runCatching { dynamics(session, value) }.getOrNull()
            if (dp != null) { effect = dp; watchControl(dp); onStatus("EQ 적용 중 · 음량 보정", false, value.preset == EqPreset.VOCAL); return }
        }
        var enhancer: LoudnessEnhancer? = null
        var makeupUnavailable = false
        val eq = runCatching {
            Equalizer(0, session).also { candidate ->
                try {
                    check(candidate.hasControl())
                    check(candidate.numberOfBands > 0)
                    val range = candidate.bandLevelRange
                    for (band in 0 until candidate.numberOfBands) {
                        // 2026-11-02: keep EQ headroom, then restore loudness with the platform compressor.
                        val db = value.gainAt(candidate.getCenterFreq(band.toShort()) / 1000f) + value.preGainDb
                        candidate.setBandLevel(band.toShort(), (db * 100).toInt().coerceIn(range[0].toInt(), range[1].toInt()).toShort())
                    }
                    try {
                        enhancer = LoudnessEnhancer(session)
                        enhancer!!.also {
                            check(it.hasControl())
                            it.setTargetGain((value.makeupGainDb.coerceAtLeast(0f) * 100).toInt())
                            check(it.setEnabled(true) == AudioEffect.SUCCESS)
                        }
                    } catch (e: Exception) { makeupUnavailable = true; throw e }
                    check(candidate.setEnabled(true) == AudioEffect.SUCCESS)
                } catch (e: Exception) { candidate.release(); enhancer?.release(); enhancer = null; throw e }
            }
        }.getOrNull()
        effect = eq
        makeup = enhancer
        if (eq != null) { watchControl(eq); enhancer?.let(::watchControl) }
        // 2026-11-02: never silently reintroduce the reported volume drop when makeup is unavailable.
        val status = when {
            makeupUnavailable -> "음량 보정 미지원 · 원음 재생"
            eq == null -> "이 기기는 EQ를 지원하지 않습니다"
            else -> "EQ 적용 중 · 기본 음량 보정"
        }
        onStatus(status, eq != null && value.night, eq != null && value.preset == EqPreset.VOCAL)
        if (eq == null) AppLog.w("EQ", "세션 오디오 효과를 사용할 수 없습니다")
    }
    private fun watchControl(value: AudioEffect) {
        value.setControlStatusListener { _, control ->
            handler.post {
                if (effect === value || makeup === value) {
                    if (control) apply(profile) else { release(); onStatus("다른 앱이 EQ를 사용 중입니다", false, false) }
                }
            }
        }
    }
    @RequiresApi(28)
    private fun dynamics(id: Int, value: EqProfile): DynamicsProcessing {
        return DynamicsProcessing(0, id, dynamicsConfig(value)).also { candidate ->
            try { check(candidate.hasControl()); check(candidate.setEnabled(true) == AudioEffect.SUCCESS) }
            catch (e: Exception) { candidate.release(); throw e }
        }
    }
    private fun release() {
        listOfNotNull(effect, makeup).forEach { runCatching { it.setControlStatusListener(null); it.release() } }
        effect = null; makeup = null
    }
    override fun close() { release(); session = 0 }
}

@RequiresApi(28)
internal fun dynamicsConfig(value: EqProfile): DynamicsProcessing.Config {
        val eq = DynamicsProcessing.Eq(true, true, 10)
        EqPreset.frequencies.forEachIndexed { i, hz ->
            val cutoff = if (i == 9) 20000f else sqrt(hz * EqPreset.frequencies[i + 1])
            eq.setBand(i, DynamicsProcessing.EqBand(true, cutoff, value.gains[i]))
        }
        val mbc = DynamicsProcessing.Mbc(true, value.night, 1).apply {
            setBand(0, DynamicsProcessing.MbcBand(value.night, 20000f, 5f, 160f, 2f, -20f, 6f, -90f, 1f, 0f, 4f))
        }
        return DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            2, true, 10, true, 1, false, 0, true)
            .setInputGainAllChannelsTo(value.compensatedInputDb).setPreEqAllChannelsTo(eq).setMbcAllChannelsTo(mbc)
            // 2026-11-16: 부드러운 리미터(-1.5dB·20:1·1.5ms)는 시뮬레이션에서 순간 피크가 0dBFS를 넘어(최대 +7dBFS) 되돌렸다(시덱 검증).
            // EQ 체감은 프리셋 폭을 키워 얻고, 안전 리미터(-1dB·1000:1·0.1ms/80ms)는 그대로 둔다(모양 유지 93~97%, 피크 -1dBFS).
            .setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, .1f, 80f, 1000f, -1f, 0f)).build()
}
