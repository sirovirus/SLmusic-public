package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.log.AppLog
import okhttp3.Challenge
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.UUID
import javax.net.ssl.SSLException

// 2026-11-01: `host` is the final request host (after redirects) for playback diagnostics; never the URL/query.
internal class WebDavHttpException(val code: Int, message: String, val host: String = "") : IOException(message)
internal class WebDavConnectionException(val host: String, message: String, cause: Throwable) : IOException(message, cause)

// 2026-11-01: replay DAV methods on same-origin redirects; never forward credentials to another origin.
internal object WebDavTransport {
    fun sameOrigin(a: HttpUrl, b: HttpUrl) = a.scheme == b.scheme && a.host == b.host && a.port == b.port &&
        b.username.isEmpty() && b.password.isEmpty()

    fun httpError(response: Response, detail: String = ""): WebDavHttpException {
        val hint = when (response.code) {
            401 -> "아이디/비밀번호 오류: 사용자 이름과 비밀번호를 확인해 주세요."
            403 -> "WebDAV 권한 없음: alist 사용자 WebDAV 읽기 권한을 확인해 주세요."
            404 -> "URL·경로 오류: 서버 주소와 시작 폴더를 확인해 주세요."
            in 300..399 -> "URL·경로 오류: 리다이렉트 주소와 시작 폴더를 확인해 주세요."
            else -> "서버 요청 오류"
        }
        val status = response.message.ifBlank { when (response.code) {
            401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 207 -> "Multi-Status"; else -> response.protocol.toString()
        } }
        return WebDavHttpException(response.code, AppLog.redact("WebDAV HTTP ${response.code} $status · $hint${if (detail.isEmpty()) "" else " ($detail)"}"),
            response.request.url.host)
    }

    /** 2026-11-01: one log line per playback failure: exception classes, HTTP status, final host (no URL/query/credentials). */
    fun diagnostic(error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.take(20).toList()
        val code = chain.filterIsInstance<WebDavHttpException>().firstOrNull()?.code
        val host = chain.firstNotNullOfOrNull { (it as? WebDavHttpException)?.host?.ifEmpty { null } ?: (it as? WebDavConnectionException)?.host }
        return "예외=${chain.joinToString(" ← ") { it.javaClass.simpleName }.ifEmpty { "없음" }} · HTTP=${code ?: "없음"} · 최종 호스트=${host ?: "알 수 없음"}"
    }

    fun connectionError(error: IOException, host: String = ""): IOException {
        if (error is WebDavHttpException || error is WebDavConnectionException) return error
        val chain = generateSequence<Throwable>(error) { it.cause }.take(20).toList()
        val reason = when {
            chain.any { it is SocketTimeoutException } -> "시간 초과: 서버 주소·포트와 네트워크를 확인해 주세요."
            // 2026-11-01: OkHttp reports a certificate-name mismatch as SSLPeerUnverifiedException.
            chain.any { it is javax.net.ssl.SSLPeerUnverifiedException } -> "TLS 인증서 이름이 주소와 다름: 이 서버를 믿는다면 소스 편집에서 '인증서 이름 불일치 허용(이 소스만)'을 켜 주세요."
            chain.any { it is SSLException } -> "TLS 인증서 또는 보안 연결 실패: HTTPS 포트(443)·http/https 구분과 인증서를 확인해 주세요."
            chain.any { it is EOFException || it.message.orEmpty().contains("unexpected end of stream", true) } -> "빈 응답 또는 연결 끊김: 서버 주소·포트를 확인해 주세요."
            else -> NetworkConnection.reason(error)
        }
        // 2026-11-01: keep the real exception classes and messages (cause chain) for phone diagnostics.
        return WebDavConnectionException(host, AppLog.redact("WebDAV 연결 오류 · $reason\n예외: ${NetworkConnection.details(error)}"), error)
    }

    fun execute(http: OkHttpClient, initial: Request): Response {
        var request = initial
        val auth = initial.tag(WebDavAuthentication::class.java)
        var challenge: Challenge? = null
        var authAttempts = 0
        var redirects = 0
        var nonceCount = 0
        // 2026-11-01: alist answers a file GET with 302 to the storage's direct link (other host/scheme).
        // Playback GET/HEAD follows it like a browser, but credentials stay with the configured origin.
        val followsForeign = initial.method == "GET" || initial.method == "HEAD"
        var foreign = false
        // All production and fixture calls share the same explicit redirect policy.
        val direct = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
        try {
            while (true) {
                val response = direct.newCall(request).execute()
                AppLog.i("WebDAV", "${request.method} HTTP ${response.code} ${AppLog.redact(response.message)} · ${response.protocol} · 호스트=${request.url.host}")
                if (response.code == 401 && auth != null && !foreign && authAttempts < 2) {
                    val next = response.challenges().filter { auth.supports(it) }
                        .sortedBy { if (it.scheme.equals("Digest", true)) 0 else 1 }
                        .firstNotNullOfOrNull { candidate ->
                            if (challenge != null && !candidate.authParams["stale"].equals("true", true)) return@firstNotNullOfOrNull null
                            val count = if (candidate.authParams["nonce"] == challenge?.authParams?.get("nonce")) nonceCount + 1 else 1
                            val header = auth.header(request, candidate, count)
                            if (header == null || header == request.header("Authorization")) null else Triple(candidate, header, count)
                        }
                    if (next != null) {
                            val (nextChallenge, header, count) = next
                            challenge = nextChallenge
                            nonceCount = count
                            authAttempts++
                            response.close()
                            request = request.newBuilder().header("Authorization", header).build()
                            continue
                    }
                }
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    try {
                        val target = response.header("Location")?.let { request.url.resolve(it) }?.newBuilder()?.fragment(null)?.build()
                        val leaving = target != null && (foreign || !sameOrigin(initial.url, target))
                        if (target == null || (leaving && !followsForeign))
                            throw httpError(response, "인증 보호를 위해 동일한 HTTPS 서버의 경로 이동만 허용합니다.")
                        if (++redirects > 5) throw httpError(response, "리다이렉트가 반복됩니다.")
                        if (leaving && !foreign) AppLog.i("WebDAV", "${request.method} 리다이렉트 HTTP ${response.code} → 다른 서버 ${target.host}(${target.scheme}), 인증 헤더 제거")
                        foreign = leaving
                        request = request.newBuilder().url(target).apply {
                            // Never forward Basic/Digest (or anything derived from them) to another origin.
                            if (foreign) removeHeader("Authorization")
                            // A Digest response binds the method and URI; recompute it after a path change.
                            else if (auth != null) {
                                if (challenge?.scheme.equals("Digest", true)) nonceCount++
                                header("Authorization", auth.header(build(), challenge, nonceCount) ?: auth.basic())
                            }
                        }.build()
                    } finally { response.close() }
                    continue
                }
                return response
            }
        } catch (error: IOException) { throw connectionError(error, request.url.host) }
    }
}

internal class WebDavAuthentication(private val username: String, private val password: String) {
    init { AppLog.registerSecret(password) }

    private fun protected(value: String): String {
        AppLog.registerSecret(value)
        if (value.startsWith("Basic ")) AppLog.registerSecret(value.substringAfter(' '))
        return value
    }

    fun basic() = protected(Credentials.basic(username, password, Charsets.UTF_8))

    fun supports(challenge: Challenge): Boolean = when {
        challenge.scheme.equals("Basic", true) -> true
        challenge.scheme.equals("Digest", true) -> {
            val algorithm = challenge.authParams["algorithm"].orEmpty().ifEmpty { "MD5" }.uppercase()
            val qop = challenge.authParams["qop"]
            algorithm in setOf("MD5", "MD5-SESS", "SHA-256", "SHA-256-SESS") &&
                (qop == null || qop.split(',').any { it.trim().equals("auth", true) }) &&
                challenge.authParams["nonce"] != null && challenge.realm != null && challenge.authParams["userhash"] != "true"
        }
        else -> false
    }

    // RFC 7616: qop=auth and legacy Digest; generated values are registered only in memory for redaction.
    fun header(request: Request, challenge: Challenge?, count: Int): String? {
        if (challenge == null) return basic()
        if (!supports(challenge)) return null
        if (challenge.scheme.equals("Basic", true)) return protected(Credentials.basic(username, password, challenge.charset))
        val realm = challenge.realm ?: return null
        val nonce = challenge.authParams["nonce"] ?: return null
        val algorithm = challenge.authParams["algorithm"] ?: "MD5"
        val session = algorithm.endsWith("-sess", true)
        val digest = if (algorithm.startsWith("SHA-256", true)) "SHA-256" else "MD5"
        val charset = if (challenge.authParams["charset"].equals("UTF-8", true)) Charsets.UTF_8 else Charsets.ISO_8859_1
        fun hash(text: String) = MessageDigest.getInstance(digest).digest(text.toByteArray(charset)).joinToString("") { "%02x".format(it.toInt() and 255) }
        fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "") + "\""
        val uri = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
        val cnonce = UUID.randomUUID().toString().replace("-", "")
        val nc = "%08x".format(count)
        val qop = challenge.authParams["qop"] != null
        val original = hash("$username:$realm:$password")
        val a1 = if (session) hash("$original:$nonce:$cnonce") else original
        val a2 = hash("${request.method}:$uri")
        val response = if (qop) hash("$a1:$nonce:$nc:$cnonce:auth:$a2") else hash("$a1:$nonce:$a2")
        return protected("Digest " + listOfNotNull(
            "username=${quoted(username)}", "realm=${quoted(realm)}", "nonce=${quoted(nonce)}",
            "uri=${quoted(uri)}", "response=${quoted(response)}", "algorithm=$algorithm",
            challenge.authParams["opaque"]?.let { "opaque=${quoted(it)}" },
            if (qop) "qop=auth, nc=$nc, cnonce=${quoted(cnonce)}" else if (session) "cnonce=${quoted(cnonce)}" else null
        ).joinToString(", "))
    }
}
