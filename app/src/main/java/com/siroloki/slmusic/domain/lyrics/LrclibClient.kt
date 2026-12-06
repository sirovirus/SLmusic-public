package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.BuildConfig
import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LrclibClient(
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build(),
    private val baseUrl: HttpUrl = "https://lrclib.net/".toHttpUrl(),
    private val now: () -> Long = System::currentTimeMillis
) : LyricsSource {
    override val label = "LRCLIB"
    private val mutex = Mutex()
    private var nextRequestAt = 0L
    private var retryAfter = 0L
    private data class Record(val artist: String, val title: String, val album: String, val duration: Double, val lines: List<LyricLine>)

    override suspend fun fetch(query: LyricsQuery): List<LyricLine> {
        if (query.title.isBlank()) return emptyList()
        return mutex.withLock {
            if (now() < retryAfter) return@withLock emptyList()
            val exact = runCatchingRequest {
                request("api/get", query, true)?.let { record(JSONObject(it)) }
                    ?.takeIf { LyricsText.matches(query, it.title, it.artist) }?.lines.orEmpty()
            }
            if (exact.any { it.timeMs >= 0 && it.text.isNotBlank() } || now() < retryAfter) return@withLock exact
            val searched = runCatchingRequest {
                val json = request("api/search", query, false) ?: return@runCatchingRequest emptyList()
                val array = JSONArray(json)
                val records = (0 until array.length()).map { record(array.getJSONObject(it)) }
                    .filter { it.lines.isNotEmpty() && LyricsText.matches(query, it.title, it.artist) }
                val duration = query.durationMs / 1000.0
                records.sortedWith(compareBy<Record>(
                    { if (it.lines.any { line -> line.timeMs >= 0 && line.text.isNotBlank() }) 0 else 1 },
                    { if (duration > 0 && abs(it.duration - duration) <= 3) 0 else 1 },
                    { if (it.title.equals(query.title, true) && (query.artist.isEmpty() || it.artist.equals(query.artist, true))) 0 else 1 },
                    { if (query.album.isNotBlank() && it.album.equals(query.album, true)) 0 else 1 },
                    { if (duration > 0) abs(it.duration - duration) else 0.0 }
                )).firstOrNull()?.lines.orEmpty().ifEmpty { exact }
            }
            searched.ifEmpty { exact }
        }
    }
    private suspend fun runCatchingRequest(block: suspend () -> List<LyricLine>): List<LyricLine> = try { block() }
        catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }

    private fun record(json: JSONObject): Record {
        fun text(key: String) = if (json.isNull(key)) "" else json.optString(key, "")
        val synced = LrcParser.parse(text("syncedLyrics")).takeIf { it.firstOrNull()?.timeMs?.let { time -> time >= 0 } == true }
        return Record(text("artistName"), text("trackName"), text("albumName"), json.optDouble("duration", -1.0),
            synced ?: LrcParser.parse(text("plainLyrics")))
    }
    private suspend fun request(endpoint: String, query: LyricsQuery, exact: Boolean): String? {
        delay((nextRequestAt - now()).coerceAtLeast(0))
        currentCoroutineContext().ensureActive()
        if (now() < retryAfter) return null
        val url = baseUrl.newBuilder().addPathSegments(endpoint)
            .addQueryParameter("artist_name", query.artist).addQueryParameter("track_name", query.title)
        if (exact) {
            url.addQueryParameter("album_name", query.album)
            if (query.durationMs in 1000..3_600_000) url.addQueryParameter("duration", (query.durationMs / 1000.0).toString())
        }
        val call = client.newCall(Request.Builder().url(url.build())
            .header("User-Agent", "SLmusic/${BuildConfig.VERSION_NAME} (Android)").build())
        try {
            return suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val text = response.use {
                                if (it.code == 429 || it.code == 503) {
                                    val seconds = it.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 86400) ?: 60L
                                    retryAfter = now() + seconds * 1000
                                }
                                if (!it.isSuccessful || it.body?.contentType()?.subtype?.contains("json") != true) null else it.body?.source()?.let { source ->
                                    if (source.request(2 * 1024 * 1024L + 1)) throw IOException("Lyrics response too large")
                                    source.readUtf8()
                                }
                            }
                            if (continuation.isActive) continuation.resume(text)
                        } catch (e: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                        }
                    }
                })
            }
        } finally { nextRequestAt = now() + 250 }
    }
}
