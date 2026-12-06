package com.siroloki.slmusic.domain.player

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.log10
import kotlin.math.pow

// 2026-11-02: stable IDs survive UI reordering; gains are dB, never device band indices.
// 2026-11-16: 사용자 "프리셋 차이를 잘 모르겠다" → 클로·덱스 독립 조사 후 클로 안 채택(시클 비교 시뮬레이션:
// 보통 곡에서 음량 저하 없이 효과 폭 약 2배). 근거: Harman 저음 선반, 보컬 존재감 2.5~4k·탁함 250~400 컷,
// ISO 226 등청감(작은 음량 저음·고음 보강), 폰 스피커 150Hz 이하 컷.
enum class EqPreset(val id: String, val label: String, val gains: List<Float>) {
    // 2026-11-16 보컬: 전체 EQ는 부드럽게(8kHz 이상 0 = 치찰음·피로 방지), 존재감 2.5~4kHz +4dB, 목소리 분리는 VocalFocusProcessor(가운데 그대로/좌우 1.2kHz -9dB)가 맡는다.
    VOCAL("vocal", "보컬 강조", listOf(-2f, -1f, -1f, -2f, 0f, 2f, 4f, 3.5f, 0f, 0f)),
    BASS("bass", "저음 강화", listOf(7f, 6f, 3f, 0f, -1f, -1f, 0f, 0f, 1f, 1f)),
    CLEAR("clear", "고음 선명", listOf(-2f, -1f, -1f, -1f, 0f, 1f, 3f, 5f, 6f, 4f)),
    NIGHT("night", "밤에 작게", listOf(6f, 5f, 2f, 1f, 0f, 0f, 0f, 1f, 3f, 3f)),
    EARPHONES("earphones", "이어폰용", listOf(4f, 3f, 0f, -1f, 0f, 0f, 1f, 0f, 2f, 1f)),
    SPEAKER("speaker", "스피커용", listOf(-6f, -4f, 0f, 2f, 2f, 2f, 3f, 2f, 1f, 0f)),
    OFF("off", "원음(끔)", List(10) { 0f }),
    CUSTOM("custom", "직접 조절", List(10) { 0f });

    companion object {
        val frequencies = listOf(60f, 120f, 250f, 400f, 800f, 1500f, 2500f, 4000f, 8000f, 16000f)
        val oneTouch get() = entries.filter { it != CUSTOM }
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: OFF
    }
}

data class EqProfile(val preset: EqPreset, val gains: List<Float> = preset.gains) {
    init { require(gains.size == EqPreset.frequencies.size && gains.all { it.isFinite() && it in -12f..12f }) }
    val enabled get() = preset != EqPreset.OFF
    val night get() = preset == EqPreset.NIGHT
    val preGainDb get() = if (enabled) -max(0f, gains.maxOrNull() ?: 0f) - 2f else 0f
    /** 10밴드 평균 에너지 이득(dB). 핑크 노이즈 기준 근사. */
    val energyDb get() = (10 * log10(gains.map { 10.0.pow(it / 10.0) }.average())).toFloat()
    /**
     * 리미터 앞 순 입력 이득(dB). 2026-11-16: 프리셋은 평균 에너지 증가의 80%(최대 3dB까지)만 줄이고 +0.5dB 여유를 둬
     * 'EQ 켜면 작아짐'을 막는다(저음 강화는 저역 에너지가 커서 -1dB 더, 밤에 작게는 뒤의 압축기(MBC)로 줄어드는 만큼 +0.5dB).
     * 직접 조절은 예전처럼 에너지 중립. 리미터 앞 기준이며, 아주 크게 마스터링된 곡의 리미터 감쇄까지 보장하지는 않는다.
     */
    val netInputDb get() = when {
        !enabled -> 0f
        preset == EqPreset.CUSTOM -> -energyDb
        else -> -(.8f * energyDb.coerceIn(0f, 3f)) + .5f + when (preset) { EqPreset.BASS -> -1f; EqPreset.NIGHT -> .5f; else -> 0f }
    }
    // 2026-11-02: restore the old blanket attenuation BEFORE the limiter, with per-preset balance.
    // 2026-11-16: 여유(preGain)는 그대로 두고, 복원량을 netInputDb 기준으로 계산한다.
    val makeupGainDb get() = if (!enabled) 0f else -preGainDb + netInputDb
    val compensatedInputDb get() = preGainDb + makeupGainDb
    fun gainAt(hz: Float): Float {
        val f = EqPreset.frequencies
        if (hz <= f.first()) return gains.first()
        if (hz >= f.last()) return gains.last()
        val hi = f.indexOfFirst { it >= hz }
        val t = ln(hz / f[hi - 1]) / ln(f[hi] / f[hi - 1])
        return gains[hi - 1] + (gains[hi] - gains[hi - 1]) * t
    }
}
