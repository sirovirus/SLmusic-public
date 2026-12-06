package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.math.BigDecimal
import kotlin.math.abs

class BugsLyricsClient(
    client: OkHttpClient = LyricsHttp.client(),
    private val searchBaseUrl: HttpUrl = "https://m.bugs.co.kr/".toHttpUrl(),
    private val lyricsBaseUrl: HttpUrl = "https://music.bugs.co.kr/".toHttpUrl()
) : LyricsSource {
    override val label = "벅스"
    private val http = LyricsHttp(client)
    override suspend fun fetch(query: LyricsQuery): List<LyricLine> {
        if (query.title.isBlank()) return emptyList()
        var plain = emptyList<LyricLine>()
        try {
            val url = searchBaseUrl.newBuilder().addPathSegments("api/getSearchList")
                .addQueryParameter("type", "track").addQueryParameter("query", "${query.artist} ${query.title}".trim())
                .addQueryParameter("page", "1").addQueryParameter("size", "5").build()
            val json = http.text(Request.Builder().url(url).build()) ?: return emptyList()
            val candidates = JSONObject(json).optJSONArray("list") ?: return emptyList()
            for (i in 0 until minOf(candidates.length(), 5)) {
                currentCoroutineContext().ensureActive()
                val track = candidates.optJSONObject(i) ?: continue
                val id = track.optString("track_id")
                if (!id.matches(Regex("[0-9]{1,20}"))) continue
                val artists = track.optJSONArray("artists") ?: continue
                if ((0 until artists.length()).none { index ->
                    LyricsText.matches(query, track.optString("track_title"), artists.optJSONObject(index)?.optString("artist_nm").orEmpty())
                }) continue
                val seconds = duration(track.optString("len"))
                if (query.durationMs > 0 && seconds != null && abs(seconds * 1000 - query.durationMs) > maxOf(15_000.0, query.durationMs * .05)) continue
                val result = try {
                    val lyricsUrl = lyricsBaseUrl.newBuilder().addPathSegments("player/lyrics/T").addPathSegment(id).build()
                    val body = http.text(Request.Builder().url(lyricsUrl).build()) ?: continue
                    parse(JSONObject(body).optString("lyrics", ""))
                } catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
                if (result.any { it.timeMs >= 0 && it.text.isNotBlank() }) return result
                if (plain.isEmpty() && result.any { it.text.isNotBlank() }) plain = result
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        return plain
    }
    private fun duration(text: String): Double? {
        val parts = text.split(':')
        val value = if (parts.size == 2) {
            val minutes = parts[0].toDoubleOrNull() ?: return null
            val seconds = parts[1].toDoubleOrNull() ?: return null
            if (seconds !in 0.0..<60.0) return null
            minutes * 60 + seconds
        } else text.toDoubleOrNull()
        return value?.takeIf { it.isFinite() && it > 0 }
    }
    private fun parse(text: String): List<LyricLine> {
        val decoded = LyricsText.lines(text)
        val timed = decoded.lineSequence().mapNotNull { row ->
            if (!row.contains('|')) return@mapNotNull null
            val seconds = row.substringBefore('|').trim().toBigDecimalOrNull() ?: return@mapNotNull null
            val millis = seconds.multiply(BigDecimal(1000))
            if (millis < BigDecimal.ZERO || millis > BigDecimal.valueOf(Long.MAX_VALUE)) return@mapNotNull null
            LyricLine(millis.toLong(), row.substringAfter('|').trim())
        }.take(20_000).sortedBy { it.timeMs }.toList()
        return if (timed.any { it.text.isNotBlank() }) timed else LrcParser.parse(decoded.lineSequence().filterNot { it.contains('|') }.joinToString("\n"))
    }
}
