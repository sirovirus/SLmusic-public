package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.data.source.RangeSource
import com.siroloki.slmusic.data.text.TextDecoding
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.*
import java.io.InputStream
import java.io.FilterInputStream

object LyricsLoader {
    private const val MAX_BYTES = 2 * 1024 * 1024

    // 2026-11-01: track cancellation interrupts blocking work and closes active network reads.
    suspend fun loadForTrack(sidecar: () -> RangeSource?, embedded: () -> RangeSource,
                             onSidecarError: (Exception) -> Unit = {}, onSource: (String) -> Unit = {}): List<LyricLine> = coroutineScope {
        val monitor = Any()
        val trackJob = coroutineContext.job
        val streams = mutableSetOf<InputStream>()
        var closed = false
        fun checkOpen() {
            trackJob.ensureActive()
            synchronized(monitor) { if (closed) throw CancellationException("Track changed") }
        }
        fun closeInputs() {
            val active = synchronized(monitor) { closed = true; streams.toList().also { streams.clear() } }
            active.forEach { runCatching { it.close() } }
        }
        fun tracked(source: RangeSource) = object : RangeSource {
            override val length get() = source.length
            override fun open(offset: Long): InputStream {
                checkOpen()
                val input = source.open(offset)
                synchronized(monitor) {
                    if (closed) { input.close(); throw CancellationException("Track changed") }
                    streams += input
                }
                return object : FilterInputStream(input) {
                    override fun close() { synchronized(monitor) { streams -= input }; super.close() }
                }
            }
        }
        val cleanup = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { closeInputs() }
        }
        try {
            runInterruptible(Dispatchers.IO) {
                load({ checkOpen(); sidecar()?.let { readSidecar(tracked(it)) }?.also { if (it.isNotEmpty()) onSource("LRC 파일") } },
                    { checkOpen(); LyricsExtractor.extract(tracked(embedded())).also { if (it.isNotEmpty()) onSource("파일 내장") } },
                    { checkOpen(); onSidecarError(it) })
            }
        } finally { cleanup.cancel(); closeInputs() }
    }
    fun load(sidecar: () -> List<LyricLine>?, embedded: () -> List<LyricLine>, onSidecarError: (Exception) -> Unit = {}): List<LyricLine> {
        // 2026-11-01: an unavailable sibling must never suppress usable embedded metadata.
        val lrc = try { sidecar() } catch (e: CancellationException) { throw e } catch (e: Exception) { onSidecarError(e); null }
        return lrc?.takeIf { it.isNotEmpty() } ?: embedded()
    }
    /** Keep local text as fallback, but do not let USLT block synchronized online lyrics. */
    suspend fun preferTimed(local: LyricsResult, forceOnline: Boolean = false,
                            online: suspend () -> LyricsResult): LyricsResult {
        if (local.timed && !forceOnline) return local
        val remote = online()
        return if (remote.timed || local.lines.isEmpty()) remote else local
    }
    fun readSidecar(source: RangeSource): List<LyricLine> {
        if (source.length !in 1..MAX_BYTES.toLong()) return emptyList()
        val bytes = source.open().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() > MAX_BYTES - n) throw IOException("LRC 크기 제한 초과")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        return LrcParser.parse(TextDecoding.decode(bytes))
    }
}
