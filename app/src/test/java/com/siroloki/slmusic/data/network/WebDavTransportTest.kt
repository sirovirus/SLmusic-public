package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

class WebDavTransportTest {
    private val account = ServerEntity(name = "fixture", type = ServerType.WEBDAV, host = "localhost", port = 443, username = UUID.randomUUID().toString())
    // No real credentials or fixed passwords in fixtures, request recordings, or assertion output.
    private val password = UUID.randomUUID().toString()
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(2, TimeUnit.SECONDS).build()
    private val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""

    private fun request(url: HttpUrl): Request = WebDavClientHelper.request(account, password, url)
        .header("Depth", "1").method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()

    private fun listing(href: String = "song%20%5B1%5D.mp3") = """<D:multistatus xmlns:D="DAV:">
        <D:response><D:href>$href</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>42</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""

    private fun success(xml: String = listing()) = MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml; charset=utf-8").setBody(xml)

    @Test fun preemptiveBasicAndStandardPropfindParseAlist207() {
        MockWebServer().use { server ->
            server.enqueue(success())
            val items = WebDavClientHelper.listHttpFiles(http, request(server.url("/dav/")))
            assertEquals("/dav/song [1].mp3", items.single().path)
            assertEquals(42L, items.single().size)
            val received = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PROPFIND", received.method)
            assertEquals("1", received.getHeader("Depth"))
            assertTrue(received.getHeader("Content-Type")!!.contains("application/xml"))
            assertEquals(body, received.body.readUtf8())
            assertTrue(received.getHeader("Authorization") == Credentials.basic(account.username, password, Charsets.UTF_8))
        }
    }

    @Test fun koreanSpacesAndBracketsAreEncodedOnTheWire() {
        MockWebServer().use { server ->
            server.enqueue(success())
            val target = WebDavClientHelper.directoryUrl(account.copy(port = server.port), "localhost", "//dav//한글 [앨범]")
                .newBuilder().scheme("http").build()
            WebDavClientHelper.listHttpFiles(http, request(target))
            assertEquals("/dav/%ED%95%9C%EA%B8%80%20%5B%EC%95%A8%EB%B2%94%5D/", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
        }
    }

    @Test fun standardTlsAndHttp2PreservePropfindAndBasic() {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        for (protocols in listOf(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1), listOf(Protocol.HTTP_1_1))) MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.protocols = protocols
            server.enqueue(success())
            val tlsHttp = http.newBuilder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).protocols(protocols).build()
            WebDavTransport.execute(tlsHttp, request(server.url("/dav/"))).use { response ->
                assertEquals(207, response.code)
                assertEquals(protocols.first(), response.protocol)
            }
            val received = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("PROPFIND", received.method)
            assertEquals("1", received.getHeader("Depth"))
            assertTrue(received.getHeader("Authorization") == Credentials.basic(account.username, password, Charsets.UTF_8))
            tlsHttp.connectionPool.evictAll()
        }
    }

    @Test fun basic401StopsWithoutRetryLoopAnd403And404HaveActionableKoreanErrors() {
        for ((code, message, hint) in listOf(Triple(401, "Unauthorized", "아이디/비밀번호 오류"), Triple(403, "Forbidden", "WebDAV 읽기 권한"), Triple(404, "Not Found", "URL·경로 오류"))) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setStatus("HTTP/1.1 $code $message").setHeader("WWW-Authenticate", "Basic realm=\"alist\""))
                val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.listHttpFiles(http, request(server.url("/dav/"))) }
                assertTrue(error.message!!.contains("HTTP $code $message"))
                assertTrue(error.message!!.contains(hint))
                assertFalse(error.message!!.contains(password))
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun slashRedirectsPreserveCredentialsDepthMethodAndXmlBody() {
        for (code in listOf(301, 302, 303, 307, 308)) MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", "/dav/"))
            server.enqueue(success())
            val items = WebDavClientHelper.listHttpFiles(http, request(server.url("/dav")))
            assertEquals("/dav/song [1].mp3", items.single().path)
            val first = server.takeRequest(2, TimeUnit.SECONDS)!!
            val redirected = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/dav/", redirected.path)
            assertEquals("PROPFIND", redirected.method)
            assertEquals("1", redirected.getHeader("Depth"))
            assertEquals(body, redirected.body.readUtf8())
            assertTrue(first.getHeader("Authorization") == redirected.getHeader("Authorization"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun hrefsResolveAgainstFinalRedirectPath() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/dav/folder/"))
            server.enqueue(success())
            assertEquals("/dav/folder/song [1].mp3", WebDavClientHelper.listHttpFiles(http, request(server.url("/dav"))).single().path)
        }
    }

    @Test fun redirectsToOtherOriginsAndHttpsDowngradesAreRejected() {
        MockWebServer().use { origin -> MockWebServer().use { other ->
            other.start()
            origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/dav/")))
            val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.listHttpFiles(http, request(origin.url("/dav"))) }
            assertTrue(error.message!!.contains("HTTP 302"))
            assertTrue(error.message!!.contains("URL·경로 오류"))
            assertEquals(0, other.requestCount)
        } }
        assertFalse(WebDavTransport.sameOrigin("https://example.test/dav".toHttpUrl(), "http://example.test/dav/".toHttpUrl()))
    }

    @Test fun redirectLoopIsBounded() {
        MockWebServer().use { server ->
            repeat(6) { server.enqueue(MockResponse().setResponseCode(301).setHeader("Location", "/dav/")) }
            val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.listHttpFiles(http, request(server.url("/dav"))) }
            assertTrue(error.message!!.contains("리다이렉트가 반복"))
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun digestMd5AndSha256ChallengeUsesPropfindMethodAndEncodedUri() {
        for (algorithm in listOf("MD5", "SHA-256", "MD5-sess", "SHA-256-sess")) MockWebServer().use { server ->
            val nonce = UUID.randomUUID().toString()
            server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Digest realm=\"alist\", nonce=\"$nonce\", algorithm=$algorithm, qop=\"auth,auth-int\""))
            server.enqueue(success())
            val target = server.url("/dav/album%20%5B1%5D/")
            WebDavClientHelper.listHttpFiles(http, request(target))
            server.takeRequest(2, TimeUnit.SECONDS)
            val authenticated = server.takeRequest(2, TimeUnit.SECONDS)!!
            val header = authenticated.getHeader("Authorization")!!
            assertTrue(header.startsWith("Digest "))
            fun parameter(name: String): String = Regex("(?:^|, )$name=(?:\"([^\"]*)\"|([^, ]+))").find(header.removePrefix("Digest "))!!.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            assertTrue(parameter("username") == account.username)
            assertEquals(target.encodedPath, parameter("uri"))
            assertEquals("00000001", parameter("nc"))
            assertEquals("auth", parameter("qop"))
            val digest = if (algorithm.startsWith("SHA")) "SHA-256" else "MD5"
            fun hash(value: String) = MessageDigest.getInstance(digest).digest(value.toByteArray(Charsets.ISO_8859_1)).joinToString("") { "%02x".format(it.toInt() and 255) }
            val initialA1 = hash("${account.username}:alist:$password")
            val a1 = if (algorithm.endsWith("-sess")) hash("$initialA1:$nonce:${parameter("cnonce")}") else initialA1
            val a2 = hash("PROPFIND:${target.encodedPath}")
            assertTrue(parameter("response") == hash("$a1:$nonce:00000001:${parameter("cnonce")}:auth:$a2"))
            assertFalse(AppLog.redact(header).contains(parameter("response")))
        }
    }

    @Test fun repeatedDigest401StopsAndUnsupportedChallengeReports401() {
        for (challenge in listOf("Digest realm=\"alist\", nonce=\"n\", qop=\"auth\"", "Digest realm=\"alist\", nonce=\"n\", algorithm=unsupported")) MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", challenge)) }
            val error = assertThrows(WebDavHttpException::class.java) { WebDavClientHelper.listHttpFiles(http, request(server.url("/dav/"))) }
            assertTrue(error.message!!.contains("401"))
            assertTrue(server.requestCount in 1..2)
        }
    }

    @Test fun mixedChallengesAfterBasicRedirectStartDigestNonceCountAtOne() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(301).setHeader("Location", "/dav/"))
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"alist\"")
                .addHeader("WWW-Authenticate", "Digest realm=\"alist\", nonce=\"fresh\", qop=\"auth\""))
            server.enqueue(success())
            WebDavClientHelper.listHttpFiles(http, request(server.url("/dav")))
            repeat(2) { server.takeRequest(2, TimeUnit.SECONDS) }
            val header = server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization")!!
            assertTrue(header.startsWith("Digest "))
            assertTrue(header.contains("nc=00000001"))
        }
    }

    @Test fun digestRedirectRecomputesUriAndStaleNonceRestartsCounter() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Digest realm=\"alist\", nonce=\"first\", qop=\"auth\""))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/dav/"))
            server.enqueue(MockResponse().setResponseCode(401).setHeader("WWW-Authenticate", "Digest realm=\"alist\", nonce=\"second\", stale=true, qop=\"auth\""))
            server.enqueue(success())
            WebDavClientHelper.listHttpFiles(http, request(server.url("/dav")))
            val requests = (1..4).map { server.takeRequest(2, TimeUnit.SECONDS)!! }
            assertTrue(requests[1].getHeader("Authorization")!!.contains("uri=\"/dav\""))
            assertTrue(requests[2].getHeader("Authorization")!!.contains("uri=\"/dav/\""))
            assertTrue(requests[2].getHeader("Authorization")!!.contains("nc=00000002"))
            assertTrue(requests[3].getHeader("Authorization")!!.contains("nc=00000001"))
        }
    }

    @Test fun fullAuthorizationValueIsMaskedBeforeOverlappingSecrets() {
        repeat(20) {
            val fragment = UUID.randomUUID().toString()
            val header = "Digest nonce=\"$fragment\", response=\"${UUID.randomUUID()}\""
            AppLog.registerSecret(fragment)
            AppLog.registerSecret(header)
            assertFalse(AppLog.redact(header).contains("response="))
        }
    }

    @Test fun emptyResponseDisconnectTimeoutAndTlsHaveConnectionErrorMessages() {
        for (response in listOf(MockResponse().setResponseCode(207).setBody(""), MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))) MockWebServer().use { server ->
            server.enqueue(response)
            val error = assertThrows(IOException::class.java) { WebDavClientHelper.listHttpFiles(http, request(server.url("/dav/"))) }
            assertTrue(error.message!!.contains("연결 오류"))
        }
        assertTrue(WebDavTransport.connectionError(SocketTimeoutException()).message!!.contains("시간 초과"))
        assertTrue(WebDavTransport.connectionError(SSLHandshakeException("fixture")).message!!.contains("TLS"))
    }

    @Test fun authorizationHeaderRedactionCoversDigestAndProxyFields() {
        val value = UUID.randomUUID().toString()
        for (scheme in listOf("Basic", "Digest", "Bearer")) {
            val redacted = AppLog.redact("Authorization: $scheme $value\nProxy-Authorization: $scheme $value\nHTTP 401")
            assertFalse(redacted.contains(value))
            assertTrue(redacted.contains("HTTP 401"))
        }
    }
}
