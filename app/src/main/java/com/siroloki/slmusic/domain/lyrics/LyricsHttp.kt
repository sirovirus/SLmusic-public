package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.BuildConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// 2026-11-02: bound untrusted responses and close the socket when the track changes.
internal class LyricsHttp(private val client: OkHttpClient) {
    suspend fun text(request: Request): String? = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request.newBuilder()
            .header("User-Agent", "SLmusic/${BuildConfig.VERSION_NAME} (Android)").build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val text = response.use {
                        if (!it.isSuccessful) null else it.body?.let { body ->
                            val source = body.source()
                            if (source.request(2 * 1024 * 1024L + 1)) throw IOException("Lyrics response too large")
                            source.readString(body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
                        }
                    }
                    if (continuation.isActive) continuation.resume(text)
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }
        })
    }
    companion object {
        fun client(): OkHttpClient = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
    }
}
