package com.siroloki.slmusic.domain.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 2026-11-16 '보컬 강조' 전용 사이드 컷(사용자: 보컬로 많이 들음 → 더 신경 써 달라).
 * 가운데(M=(L+R)/2, 대개 보컬)는 그대로 두고, 좌우 차이(S=(L-R)/2, 대개 반주)만 1.2kHz 중심 넓은 대역을 낮춘다.
 * 소리를 올리는 곳이 없어 포화 여유·DP 보정이 필요 없다(F4안, 시덱 검증 지적 2·3 해소). 스테레오 16bit만 처리하고
 * 그 밖은 그대로 통과. 포맷 판정·계수는 Media3 규칙대로 flush 때(새 inputAudioFormat 적용 뒤) 정한다(지적 1).
 * 켜고 끌 때 30ms 동안 섞어 딸깍 소리를 막는다.
 * 근거·측정: 내부 시뮬레이션 (시뮬레이션 G4: 1~4kHz 보컬 대 반주 +1.35dB, 음량 +0.3dB, sim_vocal_g.out).
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class VocalFocusProcessor : BaseAudioProcessor() {
    @Volatile var enabled = false
    private var stereo = false
    private val side = Biquad()
    private var mix = 0.0          // 0 = 원음, 1 = 보컬 포커스
    private var mixStep = 0.0
    private var partial = ByteBuffer.allocate(0)

    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (input.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(input)
        return input  // 실제 판정은 onFlush(): flush 전까지 Media3 는 이전 포맷으로 queueInput 한다.
    }

    override fun queueInput(input: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val frameBytes = channels * 2
        if (partial.capacity() != frameBytes) partial = ByteBuffer.allocate(frameBytes).order(java.nio.ByteOrder.nativeOrder())
        val output = replaceOutputBuffer((partial.position() + input.remaining()) / frameBytes * frameBytes)
        val target = if (enabled && stereo) 1.0 else 0.0
        // 완전히 꺼져 있고 프레임이 온전하면 그대로 복사(원음 비트 단위 유지).
        if (target == 0.0 && mix == 0.0 && partial.position() == 0 && input.remaining() % frameBytes == 0) {
            output.put(input); output.flip(); return
        }
        while (input.hasRemaining()) {
            val count = minOf(input.remaining(), partial.remaining())
            repeat(count) { partial.put(input.get()) }
            if (partial.hasRemaining()) continue
            partial.flip()
            if (!stereo) { output.put(partial); partial.clear(); continue }
            val l = partial.short.toDouble(); val r = partial.short.toDouble()
            partial.clear()
            if (mix == 0.0 && target > 0.0) side.reset()  // 켤 때 이전 상태 없이 시작
            val m = (l + r) / 2; val s = side.process((l - r) / 2)
            mix = if (mix < target) minOf(target, mix + mixStep) else maxOf(target, mix - mixStep)
            if (mix == 0.0) { output.putShort(l.toInt().toShort()); output.putShort(r.toInt().toShort()); continue }  // 꺼짐 = 원음 그대로
            // 부드러운 눌림은 처리된 소리(wet)에만 걸고 원음과 섞는다 → 꺼짐·페이드가 매끄럽고 원음은 바뀌지 않는다.
            val wetL = soft(m + s); val wetR = soft(m - s)
            output.putShort(clamp(l + (wetL - l) * mix)); output.putShort(clamp(r + (wetR - r) * mix))
        }
        output.flip()
    }

    override fun onFlush() {
        val format = inputAudioFormat
        stereo = format.channelCount == 2 && format.sampleRate > 0 && VocalFocus.FREQ_HZ < .4 * format.sampleRate
        if (stereo) side.peaking(format.sampleRate, VocalFocus.FREQ_HZ, VocalFocus.Q, VocalFocus.SIDE_DB) else side.reset()
        mixStep = if (format.sampleRate > 0) 1.0 / (format.sampleRate * .03) else 1.0
        partial = ByteBuffer.allocate(0)
        mix = if (enabled && stereo) 1.0 else 0.0
    }
    override fun onQueueEndOfStream() { partial.clear() }
    override fun onReset() { stereo = false; side.reset(); partial = ByteBuffer.allocate(0); mix = 0.0 }

    /**
     * 좌우 컷의 위상 변화로 피크가 조금 오를 수 있다(시뮬레이션: 음악형 신호 32000→약 32180, 백색 잡음 최대 +15%).
     * 만점 근처(30000 초과)만 부드럽게 눌러 int16 경계에서 딱 잘리는 일(깨짐)을 막는다. 그 아래는 그대로.
     */
    private fun soft(v: Double): Double {
        val a = kotlin.math.abs(v)
        return if (a <= SOFT_KNEE) v else kotlin.math.sign(v) *
            (SOFT_KNEE + (32767 - SOFT_KNEE) * kotlin.math.tanh((a - SOFT_KNEE) / (32767 - SOFT_KNEE)))
    }
    private fun clamp(v: Double): Short = v.roundToInt().coerceIn(-32768, 32767).toShort()

    private companion object { const val SOFT_KNEE = 30000.0 }

    /** RBJ Audio EQ Cookbook 피킹 필터(Direct Form II transposed, double). */
    internal class Biquad {
        private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0; private var a1 = 0.0; private var a2 = 0.0
        private var z1 = 0.0; private var z2 = 0.0
        fun peaking(sampleRate: Int, hz: Double, q: Double, db: Double) {
            val a = 10.0.pow(db / 40); val w = 2 * PI * hz / sampleRate; val alpha = sin(w) / (2 * q)
            val a0 = 1 + alpha / a
            b0 = (1 + alpha * a) / a0; b1 = -2 * cos(w) / a0; b2 = (1 - alpha * a) / a0
            a1 = -2 * cos(w) / a0; a2 = (1 - alpha / a) / a0
            reset()
        }
        fun reset() { z1 = 0.0; z2 = 0.0 }
        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y
            return y
        }
    }
}

/** 보컬 포커스 설정값. 2026-11-16 G4(사용자 '차이를 모르겠다' 뒤 강화): 가운데 그대로, 좌우 1.2kHz 넓게(Q0.4) -9dB. 소리를 올리지 않음. */
object VocalFocus {
    const val FREQ_HZ = 1200.0
    const val Q = .4
    const val SIDE_DB = -9.0
}
