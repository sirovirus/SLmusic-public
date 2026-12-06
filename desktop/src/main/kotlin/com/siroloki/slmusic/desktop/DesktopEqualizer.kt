package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.domain.player.EqPreset
import com.siroloki.slmusic.domain.player.EqProfile

/** CUSTOM은 Android와 같은 주파수 축을 저장한다. 다른 프리셋을 골라도 직접 조절 값은 보존한다. */
data class DesktopEqSettings(
    val preset: EqPreset = EqPreset.OFF,
    val customGains: List<Float> = EqPreset.CUSTOM.gains,
) {
    init {
        require(customGains.size == EqPreset.frequencies.size && customGains.all { it.isFinite() && it in -12f..12f })
    }
    val profile get() = EqProfile(preset, if (preset == EqPreset.CUSTOM) customGains else preset.gains)
}

data class VlcEqValues(val gains: List<Float>, val preampDb: Float)

/** VLC 3.x/libvlc의 기본 10밴드. Android와 중심 주파수가 달라 인덱스를 복사하면 안 된다. */
private val vlcEqFrequencies = listOf(60f, 170f, 310f, 600f, 1000f, 3000f, 6000f, 12000f, 14000f, 16000f)

/** 네이티브 VLC 없이 시험할 수 있는 값 변환. null은 평탄한 EQ가 아니라 필터 해제(원음)다. */
fun vlcEqValues(profile: EqProfile): VlcEqValues? {
    if (!profile.enabled) return null
    // Android의 netInputDb는 뒤에 리미터가 있다는 전제로 makeup을 포함한다.
    // VLC에는 리미터가 없으므로 min(preGainDb, netInputDb)만 사용하고 makeup을 복원하지 않는다.
    // preGainDb = -max(0, Android gains) - 2dB이고 gainAt은 그 사이 보간이므로
    // max(0, VLC gains) + preamp <= -2dB <= 0dB. EQ 밴드 중첩/실제 파형의 무왜곡까지 보장하는 식은 아니다.
    return VlcEqValues(vlcEqFrequencies.map(profile::gainAt), minOf(profile.preGainDb, profile.netInputDb))
}
