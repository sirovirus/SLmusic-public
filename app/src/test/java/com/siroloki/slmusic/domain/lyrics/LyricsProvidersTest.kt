package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class LyricsProvidersTest {
    private val query = LyricsQuery("아이유", "좋은 날 & <노래>", "Real", 233_000)
    private val timed = listOf(LyricLine(16063, "첫 & 줄"), LyricLine(23447, "다음 줄"))
    private fun json(s: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(s)
    private fun track(id: String = "123", title: String = query.title, artist: String = "아이유(IU)", length: String = "03:53") = JSONObject()
        .put("track_id", id).put("track_title", title).put("artists", JSONArray().put(JSONObject().put("artist_nm", artist))).put("len", length)
    private fun search(vararg rows: JSONObject) = JSONObject().put("list", JSONArray(rows.toList())).toString()
    private fun bugs(server: MockWebServer) = BugsLyricsClient(searchBaseUrl = server.url("/"), lyricsBaseUrl = server.url("/"))
    private fun xml(s: String) = MockResponse().setHeader("Content-Type", "application/soap+xml; charset=utf-8").setBody(s)
    private fun row(lyric: String = "[00:16.063]첫 &amp;amp; 줄&lt;br&gt;[00:23.447]다음 줄", title: String = "좋은 날 &amp; &lt;노래&gt;", artist: String = "아이유", prefix: String = "a:") =
        "<${prefix}ST_GET_RESEMBLELYRIC2_RETURN><${prefix}strTitle>$title</${prefix}strTitle><${prefix}strArtistName>$artist</${prefix}strArtistName><${prefix}strLyric>$lyric</${prefix}strLyric></${prefix}ST_GET_RESEMBLELYRIC2_RETURN>"
    private fun envelope(rows: String) = "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:a=\"ALSongWebServer\"><s:Body><a:GetResembleLyric2Response><a:GetResembleLyric2Result>$rows</a:GetResembleLyric2Result></a:GetResembleLyric2Response></s:Body></s:Envelope>"

    @Test fun bugsEncodesQueryMatchesAliasAndConvertsFractionalSeconds() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json(search(track())))
            server.enqueue(json(JSONObject().put("lyrics", "16.0637687|첫 &amp; 줄＃23.4473855|다음 줄").toString()))
            assertEquals(timed, bugs(server).fetch(query))
            val req = server.takeRequest()
            assertEquals("/api/getSearchList", req.requestUrl!!.encodedPath)
            assertEquals("아이유 좋은 날 & <노래>", req.requestUrl!!.queryParameter("query"))
            assertEquals("track", req.requestUrl!!.queryParameter("type"))
            assertEquals("/player/lyrics/T/123", server.takeRequest().requestUrl!!.encodedPath)
        }
    }
    @Test fun bugsRejectsWrongArtistTitleDurationAndUnsafeId() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json(search(track(artist = "다른 가수"), track(title = "다른 노래"), track(length = "04:53"), track(id = "../bad"))))
            assertTrue(bugs(server).fetch(query).isEmpty()); assertEquals(1, server.requestCount)
        }
    }
    @Test fun bugsEmptyCandidateAdvancesToNextAndSyncedBeatsPlain() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json(search(track("1"), track("2"), track("3"))))
            server.enqueue(json("{\"lyrics\":\"\"}"))
            server.enqueue(json("{\"lyrics\":\"일반 가사＃두 번째 줄\"}"))
            server.enqueue(json("{\"lyrics\":\"16.063|첫 &amp; 줄＃23.447|다음 줄\"}"))
            assertEquals(timed, bugs(server).fetch(query)); assertEquals(4, server.requestCount)
        }
    }
    @Test fun bugsPlainIsReturnedAndInvalidTimesAreDiscarded() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json(search(track())))
            server.enqueue(json("{\"lyrics\":\"첫 줄<br>다음 줄\"}"))
            assertEquals(listOf(LyricLine(-1, "첫 줄"), LyricLine(-1, "다음 줄")), bugs(server).fetch(query))
            server.enqueue(json(search(track())))
            server.enqueue(json("{\"lyrics\":\"NaN|bad＃Infinity|bad＃-1|bad＃1.25|정상\"}"))
            assertEquals(listOf(LyricLine(1250, "정상")), bugs(server).fetch(query))
        }
    }
    @Test fun bugsMalformedHttpFailureAndOversizeFailSafely() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(json("not json")); assertTrue(bugs(server).fetch(query).isEmpty())
            server.enqueue(MockResponse().setResponseCode(503)); assertTrue(bugs(server).fetch(query).isEmpty())
            server.enqueue(json("x".repeat(2 * 1024 * 1024 + 1))); assertTrue(bugs(server).fetch(query).isEmpty())
        }
    }
    @Test fun alsongPostsEscapedMetadataAndParsesNamespacedSoapWithoutContactFields() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(xml(envelope(row())))
            assertEquals(timed, AlsongLyricsClient(endpoint = server.url("/service1.asmx")).fetch(query))
            val req = server.takeRequest(); assertEquals("POST", req.method)
            assertEquals("ALSongWebServer/GetResembleLyric2", req.getHeader("SOAPAction"))
            val body = req.body.readUtf8()
            assertTrue(body.contains("좋은 날 &amp; &lt;노래&gt;")); assertTrue(body.contains("<n:nCurPage>0</n:nCurPage>"))
            assertTrue(body.contains("<n:encData>")); assertFalse(body.contains("strChecksum"))
        }
    }
    @Test fun alsongRejectsWrongCandidatesAndPrefersSyncedOverPlain() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(xml(envelope(row(artist = "다른 가수") + row(lyric = "일반 가사") + row())))
            assertEquals(timed, AlsongLyricsClient(endpoint = server.url("/")).fetch(query))
            server.enqueue(xml(envelope(row(artist = "다른 가수"))))
            assertTrue(AlsongLyricsClient(endpoint = server.url("/")).fetch(query).isEmpty())
        }
    }
    @Test fun alsongCdataBreakVariantsAndPlainFallback() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(xml(envelope(row(lyric = "<![CDATA[첫 줄<br/>다음 줄]]>"))))
            assertEquals(listOf(LyricLine(-1, "첫 줄"), LyricLine(-1, "다음 줄")), AlsongLyricsClient(endpoint = server.url("/")).fetch(query))
            server.enqueue(xml(envelope(row(lyric = "[00:01]첫 줄&lt;br /&gt;[00:02]둘"))))
            assertEquals(listOf(LyricLine(1000, "첫 줄"), LyricLine(2000, "둘")), AlsongLyricsClient(endpoint = server.url("/")).fetch(query))
        }
    }
    @Test fun alsongMalformedFaultEmptyAndDoctypeNeverProduceLyrics() = runBlocking {
        MockWebServer().use { server ->
            val client = AlsongLyricsClient(endpoint = server.url("/"))
            for (body in listOf("broken", envelope(""), envelope("<s:Fault><s:Reason>blocked</s:Reason></s:Fault>"),
                "<!DOCTYPE x [<!ENTITY exploit SYSTEM 'file:///nonexistent'>]>" + envelope(row(lyric = "&exploit;")))) {
                server.enqueue(xml(body)); assertTrue(client.fetch(query).isEmpty())
            }
        }
    }
    @Test fun alsongOversizeAndHttpErrorReturnEmpty() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(xml("x".repeat(2 * 1024 * 1024 + 1)))
            assertTrue(AlsongLyricsClient(endpoint = server.url("/")).fetch(query).isEmpty())
            server.enqueue(MockResponse().setResponseCode(500))
            assertTrue(AlsongLyricsClient(endpoint = server.url("/")).fetch(query).isEmpty())
        }
    }
    @Test fun providerCancellationInterruptsHttpBodyAndNetworkTimeoutReturnsEmpty() = runBlocking {
        MockWebServer().use { server ->
            // MockWebServer 4.12 throttles POST input via peek too; dispatch only after reading the request.
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    xml(envelope(row())).throttleBody(1, 1, TimeUnit.SECONDS)
            }
            val bodyStarted = CompletableDeferred<Unit>()
            val socketClosed = CompletableDeferred<Unit>()
            val http = OkHttpClient.Builder().eventListener(object : okhttp3.EventListener() {
                override fun responseBodyStart(call: okhttp3.Call) { bodyStarted.complete(Unit) }
                override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) { socketClosed.complete(Unit) }
            }).build()
            val client = AlsongLyricsClient(client = http, endpoint = server.url("/"))
            val job = launch(Dispatchers.IO) { client.fetch(query) }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            withTimeout(2000) { bodyStarted.await(); job.cancelAndJoin(); socketClosed.await() }
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val client = BugsLyricsClient(client = OkHttpClient.Builder().callTimeout(100, TimeUnit.MILLISECONDS).build(), searchBaseUrl = server.url("/"))
            assertTrue(withTimeout(2000) { client.fetch(query) }.isEmpty())
        }
    }
}
