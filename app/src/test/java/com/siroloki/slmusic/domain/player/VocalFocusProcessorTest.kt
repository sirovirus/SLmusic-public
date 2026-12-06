package com.siroloki.slmusic.domain.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 2026-11-16 보컬 포커스 F4(가운데 그대로, 좌우 1.5kHz -4dB).
 * 꺼짐=비트 단위 원음, 가운데 불변, 좌우만 감소, 근만점 비포화, 분할 입력·포맷 재설정·페이드 중 전환(시덱 검증 지적 반영).
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class VocalFocusProcessorTest {
    private fun processor(channels: Int = 2, rate: Int = 48000) = VocalFocusProcessor().apply {
        configure(AudioProcessor.AudioFormat(rate, channels, C.ENCODING_PCM_16BIT)); flush()
    }
    private fun frames(n: Int, left: (Int) -> Double, right: (Int) -> Double): ByteBuffer {
        val b = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
        repeat(n) { i -> b.putShort(left(i).toInt().toShort()); b.putShort(right(i).toInt().toShort()) }
        b.flip(); return b
    }
    private fun tone(n: Int, hz: Double, amp: Double, sideOnly: Boolean, rate: Int = 48000) =
        frames(n, { amp * sin(2 * PI * hz * it / rate) }, { (if (sideOnly) -1 else 1) * amp * sin(2 * PI * hz * it / rate) })
    private fun bytes(b: ByteBuffer) = ByteArray(b.remaining()).also { b.duplicate().get(it) }
    private fun run(p: VocalFocusProcessor, input: ByteBuffer): ShortArray {
        p.queueInput(input); val out = p.output.order(ByteOrder.nativeOrder()).asShortBuffer()
        return ShortArray(out.remaining()).also { out.get(it) }
    }
    /** 뒤쪽 절반(필터·페이드 안정 뒤) 왼쪽 채널 RMS(dB). */
    private fun tailDb(s: ShortArray): Double {
        val left = s.filterIndexed { i, _ -> i % 2 == 0 }.let { it.subList(it.size / 2, it.size) }
        return 20 * log10(sqrt(left.sumOf { it.toDouble() * it } / left.size))
    }

    @Test fun offIsBitExactPassthrough() {
        val p = processor()
        val input = tone(4800, 1000.0, 30000.0, false)
        val expected = bytes(input)
        p.queueInput(input); val out = p.output
        assertArrayEquals(expected, ByteArray(out.remaining()).also { out.get(it) })
    }

    @Test fun centerIsUntouchedAndSidesAreCutAtVocalBand() {
        val hz = VocalFocus.FREQ_HZ
        val ref = tailDb(run(processor(), tone(48000, hz, 8000.0, false)))
        val center = tailDb(run(processor().apply { enabled = true }, tone(48000, hz, 8000.0, false)))
        val side = tailDb(run(processor().apply { enabled = true }, tone(48000, hz, 8000.0, true)))
        assertEquals(0.0, center - ref, .05)
        assertEquals(VocalFocus.SIDE_DB, side - ref, .3)
    }

    @Test fun farFromVocalBandSidesAreNearlyUnchanged() {
        val ref = tailDb(run(processor(), tone(48000, 40.0, 8000.0, true)))
        val low = tailDb(run(processor().apply { enabled = true }, tone(48000, 40.0, 8000.0, true)))
        assertEquals(0.0, low - ref, .5)
    }

    // 시덱 지적 2: 가운데 근만점 구형파(750Hz ±32700)도 잘리지 않는다. 가운데는 올리지 않으므로
    // 30000 이하 표본은 그대로, 그 위는 부드럽게만 눌린다(같은 부호, 30000~32767 사이).
    @Test fun nearFullScaleCenterSquareWaveIsNotClipped() {
        val square = { i: Int -> 32700.0 * sign(sin(2 * PI * 750 * i / 48000 + .1)) }
        val out = run(processor().apply { enabled = true }, frames(48000, square, square))
        assertTrue(out.none { it == Short.MAX_VALUE || it == Short.MIN_VALUE })
        assertTrue(out.all { abs(it.toInt()) in 30000..32766 })
        val quiet = { i: Int -> 29000.0 * sign(sin(2 * PI * 750 * i / 48000 + .1)) }
        val input = frames(4800, quiet, quiet); val expected = bytes(input)
        val p = processor().apply { enabled = true }
        p.queueInput(input); val o = p.output
        assertArrayEquals(expected, ByteArray(o.remaining()).also { o.get(it) })
    }

    // 좌우가 전혀 다른 만점 백색 잡음(최악 조건)도 int16 경계에서 딱 잘리지 않아야 한다(부드러운 눌림).
    // 백색 잡음은 좌우 컷(G4 -9dB)의 위상 변화로 피크가 최대 약 31% 오른다(시뮬레이션) — 음악형(핑크) 신호는 오히려 내려간다.
    @Test fun fullScaleWidebandStereoIsSoftLimitedNotHardClipped() {
        val rnd = Random(7)
        val l = DoubleArray(48000) { 32000 * (rnd.nextDouble() * 2 - 1) }
        val r = DoubleArray(48000) { 32000 * (rnd.nextDouble() * 2 - 1) }
        val out = run(processor().apply { enabled = true }, frames(48000, { l[it] }, { r[it] }))
        assertTrue(out.none { it == Short.MAX_VALUE || it == Short.MIN_VALUE })
        // 80% 크기에서는 부드러운 눌림 포함 피크 상승이 35% 안
        val l2 = DoubleArray(48000) { 26000 * (rnd.nextDouble() * 2 - 1) }
        val r2 = DoubleArray(48000) { 26000 * (rnd.nextDouble() * 2 - 1) }
        val out2 = run(processor().apply { enabled = true }, frames(48000, { l2[it] }, { r2[it] }))
        assertTrue(out2.maxOf { abs(it.toInt()) } <= maxOf(l2.maxOf { abs(it) }, r2.maxOf { abs(it) }) * 1.35)
    }

    // 프레임이 쪼개져 들어와도(3바이트씩) 한 번에 넣은 것과 같아야 한다.
    @Test fun splitInputMatchesWholeInput() {
        val whole = run(processor().apply { enabled = true }, tone(4801, 1500.0, 9000.0, true))
        val src = bytes(tone(4801, 1500.0, 9000.0, true))
        val p = processor().apply { enabled = true }
        val got = mutableListOf<Short>()
        src.toList().chunked(3).forEach { chunk ->
            val b = ByteBuffer.allocateDirect(chunk.size).order(ByteOrder.nativeOrder()); chunk.forEach { b.put(it) }; b.flip()
            run(p, b).forEach { got += it }
        }
        assertArrayEquals(whole, got.toShortArray())
    }

    // 시덱 지적 1: configure 뒤 flush 전에는 이전(스테레오) 포맷으로 처리하고, flush 뒤에야 모노 통과로 바뀐다.
    @Test fun formatChangeTakesEffectOnlyAfterFlush() {
        val p = processor().apply { enabled = true }
        p.configure(AudioProcessor.AudioFormat(48000, 1, C.ENCODING_PCM_16BIT))
        val beforeFlush = run(p, tone(4800, 1500.0, 9000.0, true))
        assertEquals(9600, beforeFlush.size)  // 아직 스테레오 프레임 단위
        p.flush()
        val mono = ByteBuffer.allocateDirect(200).order(ByteOrder.nativeOrder()); repeat(100) { mono.putShort((it * 300).toShort()) }; mono.flip()
        val expected = bytes(mono)
        p.queueInput(mono); val out = p.output
        assertArrayEquals(expected, ByteArray(out.remaining()).also { out.get(it) })
        p.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)); p.flush()
        val side = tailDb(run(p, tone(48000, VocalFocus.FREQ_HZ, 8000.0, true)))
        val ref = tailDb(run(processor(), tone(48000, VocalFocus.FREQ_HZ, 8000.0, true)))
        assertEquals(VocalFocus.SIDE_DB, side - ref, .3)
    }

    // 켬→페이드 도중 끔→페이드가 끝나면 다시 비트 단위 원음.
    @Test fun toggleDuringFadeEndsBitExact() {
        val p = processor()
        p.enabled = true
        run(p, tone(480, 1500.0, 9000.0, true))   // 10ms: 페이드 중
        p.enabled = false
        run(p, tone(4800, 1500.0, 9000.0, true))  // 100ms: 페이드 아웃 완료
        val input = tone(4800, 1500.0, 9000.0, true)
        val expected = bytes(input)
        p.queueInput(input); val out = p.output
        assertArrayEquals(expected, ByteArray(out.remaining()).also { out.get(it) })
    }

    // 시덱 재검증 지적: 꺼짐이면 큰 표본(32700)도 나눠 넣든, 켰다 끈 뒤든 원음 그대로여야 한다.
    @Test fun offKeepsLoudSamplesEvenWhenSplitOrAfterFade() {
        val loud = frames(4, { 32700.0 }, { 32700.0 }); val expected = bytes(loud)
        val p = processor()
        val got = mutableListOf<Short>()
        expected.toList().chunked(3).forEach { c ->
            val b = ByteBuffer.allocateDirect(c.size).order(ByteOrder.nativeOrder()); c.forEach { b.put(it) }; b.flip()
            run(p, b).forEach { got += it }
        }
        assertTrue(got.all { it == 32700.toShort() })
        val q = processor().apply { enabled = true }
        q.enabled = false
        val tail = run(q, frames(4800, { 32700.0 }, { 32700.0 }))
        assertTrue(tail.takeLast(200).all { it == 32700.toShort() })
    }

    @Test fun monoPassesThroughUnchanged() {
        val p = processor(channels = 1).apply { enabled = true }
        val b = ByteBuffer.allocateDirect(200).order(ByteOrder.nativeOrder()); repeat(100) { b.putShort((it * 300).toShort()) }; b.flip()
        val expected = bytes(b)
        p.queueInput(b); val out = p.output
        assertArrayEquals(expected, ByteArray(out.remaining()).also { out.get(it) })
    }
}
