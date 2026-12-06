package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.*

class OnlineLyricsRepository(
    private val storage: LyricsStorage,
    private val sources: List<LyricsSource>,
    private val sourceTimeoutMs: Long = 17_000
) {
    suspend fun load(query: LyricsQuery, enabled: Boolean): List<LyricLine> {
        return loadResult(query, enabled).lines
    }
    suspend fun loadResult(query: LyricsQuery, enabled: Boolean, force: Boolean = false): LyricsResult {
        val cached = if (force) null else storage.read(query)
        if (cached != null && (!enabled || !cached.refreshRequired)) return LyricsResult(cached.lines, cached.source)
        if (!enabled) return LyricsResult()
        var plain = LyricsResult(cached?.lines.orEmpty(), cached?.source.orEmpty())
        for (source in sources) {
          for (variant in query.variants()) {
            currentCoroutineContext().ensureActive()
            val lines = try { withTimeoutOrNull(sourceTimeoutMs) { source.fetch(variant) } ?: emptyList() }
                catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            currentCoroutineContext().ensureActive()
            // 2026-11-02: keep the earliest plain result while looking for timed lyrics.
            if (lines.any { it.timeMs >= 0 && it.text.isNotBlank() }) {
                storage.write(query, lines, source.label)
                return LyricsResult(lines, source.label)
            }
            if (plain.lines.isEmpty() && lines.any { it.text.isNotBlank() }) plain = LyricsResult(lines, source.label)
          }
        }
        currentCoroutineContext().ensureActive()
        storage.write(query, plain.lines, plain.source)
        return plain
    }
}
