package com.siroloki.slmusic.domain.player

import com.siroloki.slmusic.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class CoverArtClient(private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build(),
    private val musicBrainz: HttpUrl = "https://musicbrainz.org/".toHttpUrl(),
    private val archive: HttpUrl = "https://coverartarchive.org/".toHttpUrl(),
    private val now: () -> Long = System::currentTimeMillis) {
    private val mutex = Mutex()
    private var nextRequest = 0L
    suspend fun fetch(artist: String, album: String): ByteArray? {
        if (artist.isBlank() || album.isBlank()) return null
        fun escaped(s: String) = s.replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim()
        val url = musicBrainz.newBuilder().addPathSegments("ws/2/release")
            .addQueryParameter("query", "release:\"${escaped(album)}\" AND artist:\"${escaped(artist)}\"")
            .addQueryParameter("fmt", "json").addQueryParameter("limit", "5").build()
        val releases = JSONObject(request(url)?.toString(Charsets.UTF_8) ?: return null).getJSONArray("releases")
        for (i in 0 until releases.length()) {
            val release = releases.getJSONObject(i)
            if (release.optInt("score") < 95 || !release.optString("title").equals(album, true)) continue
            val credits = release.optJSONArray("artist-credit") ?: continue
            if ((0 until credits.length()).none { credits.getJSONObject(it).optJSONObject("artist")?.optString("name").equals(artist, true) }) continue
            val id = release.getString("id"); if (!id.matches(Regex("[a-fA-F0-9-]{36}"))) continue
            request(archive.newBuilder().addPathSegments("release/$id/front-500").build())?.let { return it }
        }
        return null
    }
    private suspend fun request(url: HttpUrl): ByteArray? = mutex.withLock {
        delay((nextRequest - now()).coerceAtLeast(0)); currentCoroutineContext().ensureActive()
        val call = client.newCall(Request.Builder().url(url)
            .header("User-Agent", "SLmusic/${BuildConfig.VERSION_NAME} (https://github.com/sirovirus)").build())
        try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val bytes = response.use {
                                if (it.code == 404) null else {
                                    if (it.code == 429 || it.code == 503) {
                                        val retry = it.header("Retry-After")
                                        val wait = retry?.toLongOrNull()?.coerceAtLeast(1)?.coerceAtMost(86400)?.times(1000)
                                            ?: runCatching { java.time.ZonedDateTime.parse(retry, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now() }.getOrDefault(60000L)
                                        nextRequest = maxOf(nextRequest, now() + wait.coerceAtLeast(1000))
                                    }
                                    if (!it.isSuccessful) throw IOException("표지 조회 HTTP ${it.code}")
                                    it.body?.source()?.let { source ->
                                        if (source.request(8 * 1024 * 1024L + 1)) throw IOException("표지 크기 초과")
                                        source.readByteArray()
                                    }
                                }
                            }
                            if (continuation.isActive) continuation.resume(bytes)
                        } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
                    }
                })
            }
        } finally { nextRequest = maxOf(nextRequest, now() + 1100) }
    }
}
