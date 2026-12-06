package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.security.ServerCertificateStore
import com.siroloki.slmusic.data.security.UntrustedCertificateException
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.SAXException

/** 2026-11-01: retain the configured DNS name for TLS verification, SNI, and HTTP Host. */
internal object TlsHostFallback {
    private val failedAt = ConcurrentHashMap<String, Long>()
    fun <T> tryHosts(server: ServerEntity, protocol: String, recordFailure: Boolean = true,
                     now: () -> Long = System::currentTimeMillis, action: (String, Int) -> T): T {
        val all = NetworkConnection.candidates(server)
        if (all.isEmpty()) throw IOException("$protocol 호스트가 비어 있습니다.")
        val key = "${server.id}|${server.internalHost}|${server.port}|$protocol"
        val backoff = failedAt[key]?.let { now() - it < 120_000L } == true
        val ordered = if (backoff) all.sortedBy { if (it.internal) 1 else 0 } else all
        val failures = mutableListOf<Throwable>()
        for (candidate in ordered) {
            try {
                val result = action(candidate.host, candidate.connectTimeoutMs)
                if (candidate.internal && recordFailure) failedAt.remove(key)
                AppLog.i("Network", "$protocol ${candidate.label} ${candidate.host} 연결 성공")
                return result
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // The UI must receive the certificate itself, even when TLS wraps the exception.
                val untrusted = generateSequence<Throwable>(e) { it.cause }.take(20).filterIsInstance<UntrustedCertificateException>().firstOrNull()
                if (untrusted != null) throw untrusted
                if (candidate.internal && recordFailure) failedAt[key] = now()
                // 2026-11-01: a blank internal IP means one host; do not mention fallback hosts.
                if (ordered.size == 1) {
                    AppLog.w("Network", "$protocol ${candidate.host} 실패", e)
                    throw IOException("$protocol ${candidate.host} 연결 실패: ${e.message}", e)
                }
                failures += IOException("${candidate.label} ${candidate.host}: ${e.message}", e)
                AppLog.w("Network", "$protocol ${candidate.label} ${candidate.host} 실패" + if (candidate === ordered.last()) "" else ", 다음 호스트 시도", e)
            }
        }
        throw IOException("$protocol 모든 호스트 연결 실패\n" + failures.joinToString("\n") { it.message.orEmpty() }).apply { failures.forEach { addSuppressed(it) } }
    }
}

object WebDavClientHelper {
    private const val XML_LIMIT = 4 * 1024 * 1024
    private const val PROPFIND = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""

    /** Scheme typed before the address (`http://nas` / `https://nas`); null when only a host name is stored. */
    internal fun configuredScheme(server: ServerEntity): String? = listOf(server.host, server.internalHost)
        .firstNotNullOfOrNull { NetworkConnection.SCHEME_PREFIX.find(it.trim())?.groupValues?.get(1)?.lowercase() }

    // 2026-11-01: blank port follows the typed scheme (http 80, otherwise https 443).
    internal fun port(server: ServerEntity): Int = if (server.port > 0) server.port else if (configuredScheme(server) == "http") 80 else 443

    // 2026-11-01: 80 is always http and 443 always https (no https forced on 80); other ports use
    // the scheme typed with the address, defaulting to https as before.
    internal fun scheme(server: ServerEntity): String = when (port(server)) {
        80 -> "http"
        443 -> "https"
        else -> configuredScheme(server) ?: "https"
    }

    internal fun url(server: ServerEntity, host: String, path: String): HttpUrl = HttpUrl.Builder()
        // The URL keeps the configured DNS name, so OkHttp sends it as SNI and Host and verifies it.
        .scheme(scheme(server)).host(NetworkConnection.bareHost(host).removePrefix("[").removeSuffix("]"))
        .port(port(server))
        .apply {
            require(!path.split('/').any { it == "." || it == ".." }) { "상대 경로 구성요소는 허용하지 않습니다." }
            addPathSegments(path.split('/').filter { it.isNotEmpty() }.joinToString("/"))
            if (path.endsWith('/') && path.any { it != '/' }) addPathSegment("")
            // OkHttp accepts literal brackets in paths, but DAV servers may require their URI encoding.
            encodedPath(build().encodedPath.replace("[", "%5B").replace("]", "%5D"))
        }.build()

    // 2026-11-01: relative DAV hrefs must resolve inside this directory, even for a slashless root setting.
    internal fun directoryUrl(server: ServerEntity, host: String, path: String) = url(server, host, path.trimEnd('/') + "/")

    internal fun client(server: ServerEntity, host: String, timeout: Int,
                        trust: X509TrustManager = ServerCertificateStore.trustManager(server, host),
                        verifier: HostnameVerifier = ServerCertificateStore.hostnameVerifier(server, host),
                        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName): OkHttpClient {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, trust)
            // Default hostname verification stays on; 2026-11-01: only a source that opted in may accept a
            // name mismatch, and only for its pinned certificate (see ServerCertificateStore.hostnameVerifier).
            .hostnameVerifier(verifier)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .dns(object : Dns { override fun lookup(hostname: String) = NetworkConnection.resolve(hostname, "WebDAV", resolver) })
            .connectTimeout(timeout.toLong(), TimeUnit.MILLISECONDS).readTimeout(15, TimeUnit.SECONDS)
            // A call timeout would also abort an actively playing long track; use idle deadlines.
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    internal fun request(server: ServerEntity, password: String, url: HttpUrl): Request.Builder {
        val auth = WebDavAuthentication(server.username, password)
        return Request.Builder().url(url).tag(WebDavAuthentication::class.java, auth)
            .header("Authorization", auth.basic()).header("Accept-Encoding", "identity")
    }

    fun listFiles(server: ServerEntity, password: String, path: String): List<MediaItem> =
        TlsHostFallback.tryHosts(server, "WebDAV") { host, timeout ->
            AppLog.registerSecret(password)
            val target = directoryUrl(server, host, path)
            AppLog.i("WebDAV", "명령 > PROPFIND $target Depth=1")
            val call = request(server, password, target).header("Depth", "1")
                .method("PROPFIND", PROPFIND.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()
            val http = client(server, host, timeout)
            try { listHttpFiles(http, call).also { ListingDiagnostics.items("WebDAV", path, it) } }
            finally { http.connectionPool.evictAll() }
        }

    internal fun listHttpFiles(http: OkHttpClient, call: Request): List<MediaItem> =
        WebDavTransport.execute(http, call).use { response ->
            if (response.code != 207) throw WebDavTransport.httpError(response)
            val body = response.body ?: throw IOException("WebDAV 연결 오류 · 빈 목록 응답")
            if (body.contentLength() == 0L) throw IOException("WebDAV 연결 오류 · 빈 목록 응답")
            if (body.contentLength() > XML_LIMIT) throw IOException("WebDAV XML 크기 제한 초과")
            // Relative hrefs are relative to the final collection URI, including slash redirects.
            val base = response.request.url.newBuilder().apply {
                if (!response.request.url.encodedPath.endsWith('/')) addPathSegment("")
            }.build()
            parseListing(body.byteStream(), base)
        }

    // 2026-11-01: metadata probes should not request the track body before the actual playback GET.
    fun fileLength(server: ServerEntity, password: String, path: String, sidecar: Boolean = false): Long =
        TlsHostFallback.tryHosts(server, "WebDAV", recordFailure = !sidecar) { host, timeout ->
            val http = client(server, host, timeout)
            try { playbackStep("크기 조회", sidecar) { httpLength(http, request(server, password, url(server, host, path))) } }
            finally { http.connectionPool.evictAll() }
        }

    // 2026-11-01: phone logs showed only a generic VLC error; record class/status/final host per failed request.
    private inline fun <T> playbackStep(step: String, sidecar: Boolean, action: () -> T): T = try { action() } catch (e: Exception) {
        if (e !is CancellationException && !sidecar) AppLog.playbackError("WebDAV 재생 $step 실패", e)
        throw e
    }

    internal fun httpLength(http: OkHttpClient, base: Request.Builder): Long {
        WebDavTransport.execute(http, base.head().build()).use { response ->
            if (response.code == 200) {
                response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }?.let { return it }
            // 2026-11-01: 401/404 are definitive; anything else (405/501 without HEAD, or 403 from a GET-only
            // signed storage link after an alist redirect) falls back to the one-time Range GET below.
            } else if (response.code == 401 || response.code == 404) throw WebDavTransport.httpError(response)
        }
        // Older DAV servers may not implement HEAD; retain their one-time GET metadata fallback.
        return openHttpStream(http, base, 0).use { it.totalLength }
    }

    fun openFileStream(server: ServerEntity, password: String, path: String, startOffset: Long = 0L,
                       sidecar: Boolean = false): HttpStreamResource {
        require(startOffset >= 0)
        return TlsHostFallback.tryHosts(server, "WebDAV", recordFailure = !sidecar) { host, timeout ->
            val http = client(server, host, timeout)
            val target = url(server, host, path)
            try { playbackStep("데이터 요청(offset=$startOffset)", sidecar) { openHttpStream(http, request(server, password, target), startOffset) } }
            catch (e: Exception) { http.connectionPool.evictAll(); throw e }
        }
    }

    // 2026-11-02: w1 returns 500 for open-ended GETs; consume bounded slices as one continuous stream.
    internal fun rangeEnd(offset: Long, chunkSize: Long = 1024L * 1024): Long =
        offset + minOf(chunkSize - 1 - offset % chunkSize, Long.MAX_VALUE - offset)

    private data class Slice(val response: Response, val length: Long, val end: Long?)

    internal fun openHttpStream(http: OkHttpClient, base: Request.Builder, startOffset: Long): HttpStreamResource {
        var chunkSize = 1024L * 1024
        fun fetch(offset: Long): Slice {
            var retries = 0
            while (true) {
                val end = rangeEnd(offset, chunkSize)
                AppLog.i("WebDAV", "재생 Range bytes=$offset-$end · 호스트=${base.build().url.host}")
                val response = WebDavTransport.execute(http, base.header("Range", "bytes=$offset-$end").get().build())
                // The upstream can also reject large bounded ranges; reduce only on transient server errors.
                if (response.code in setOf(500, 502, 503, 504) && (chunkSize > 16 * 1024 || retries < 3)) {
                    response.close()
                    if (chunkSize > 16 * 1024) chunkSize /= 4
                    else { retries++; Thread.sleep(250L * retries) }
                    continue
                }
                try {
                    if (response.code != 200 && response.code != 206) throw WebDavTransport.httpError(response)
                    val length = validateRange(response.code, response.header("Content-Range"), response.body?.contentLength() ?: -1, offset, end)
                    val actualEnd = response.takeIf { it.code == 206 }?.header("Content-Range")?.substringAfter('-')?.substringBefore('/')?.toLong()
                    return Slice(response, length, actualEnd)
                } catch (e: Exception) {
                    response.close()
                    if (e is WebDavHttpException) throw e
                    throw WebDavHttpException(response.code, "WebDAV 범위 응답 오류", response.request.url.host).apply { initCause(e) }
                }
            }
        }
        val initial = fetch(startOffset)
        return object : HttpStreamResource {
            private val owner = this
            override val totalLength = initial.length
            @Volatile private var slice: Slice? = initial
            private var opened = false
            @Volatile private var closed = false

            private fun moveTo(offset: Long): Slice {
                slice?.response?.close()
                val next = fetch(offset)
                synchronized(owner) {
                    if (closed) { next.response.close(); throw IOException("WebDAV 스트림이 닫혔습니다.") }
                    slice = next
                }
                if (next.length >= 0 && totalLength >= 0 && next.length != totalLength) {
                    val error = WebDavHttpException(next.response.code, "WebDAV 파일 크기가 변경되었습니다.", next.response.request.url.host)
                    close()
                    throw error
                }
                return next
            }

            @Synchronized override fun openStream(offset: Long): InputStream {
                check(!closed && !opened)
                require(offset >= 0 && (totalLength < 0 || offset <= totalLength))
                if (offset != startOffset) moveTo(offset)
                opened = true
                return object : InputStream() {
                    private var position = offset
                    private var input = slice!!.response.body!!.byteStream()
                    private val singleByte = ByteArray(1)

                    override fun read(): Int = if (read(singleByte, 0, 1) == -1) -1 else singleByte[0].toInt() and 255

                    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                        require(off >= 0 && len >= 0 && off <= buffer.size - len)
                        if (len == 0) return 0
                        check(!closed) { "WebDAV 스트림이 닫혔습니다." }
                        if (totalLength >= 0 && position == totalLength) return -1
                        try {
                            if (slice?.end?.let { position > it } == true) input = moveTo(position).response.body!!.byteStream()
                            val count = input.read(buffer, off, slice?.end?.let { minOf(len.toLong(), it - position + 1).toInt() } ?: len)
                            if (count < 0 && totalLength >= 0 && position < totalLength)
                                throw java.io.EOFException("WebDAV 범위 응답이 중간에 끊겼습니다.")
                            if (count > 0) position += count
                            return count
                        } catch (e: IOException) {
                            val current = slice?.response
                            val failure = if (e is WebDavHttpException || e is WebDavConnectionException) e else
                                WebDavHttpException(current?.code ?: 0, "WebDAV 데이터 읽기 실패", current?.request?.url?.host.orEmpty()).apply { initCause(e) }
                            close()
                            throw failure
                        }
                    }

                    override fun close() = owner.close()
                }
            }

            @Synchronized override fun close() { closed = true; slice?.response?.close(); slice = null; http.connectionPool.evictAll() }
        }
    }

    internal fun validateRange(code: Int, contentRange: String?, contentLength: Long, offset: Long, requestedEnd: Long? = null): Long {
        if (code == 200 && offset == 0L) return contentLength
        if (code != 206) throw IOException("WebDAV Range 요청 거부: HTTP $code (offset=$offset)")
        val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE).matchEntire(contentRange.orEmpty())
            ?: throw IOException("WebDAV Content-Range가 없거나 올바르지 않습니다.")
        val values = match.groupValues.drop(1).map { it.toLongOrNull() ?: throw IOException("WebDAV Range 숫자 범위 초과") }
        val (start, end, total) = values
        if (start != offset || end < start || end >= total || total <= 0 || (contentLength >= 0 && contentLength != end - start + 1))
            throw IOException("WebDAV Content-Range가 요청 범위와 다릅니다.")
        if (requestedEnd == null && end != total - 1 || requestedEnd != null && end > requestedEnd)
            throw IOException("WebDAV Range 응답이 요청한 끝 위치와 다릅니다.")
        return total
    }

    internal fun parseListing(input: InputStream, base: HttpUrl): List<MediaItem> {
        val bytes = try { input.readNBytesBounded(XML_LIMIT) } catch (e: IOException) {
            if (e.message == "WebDAV XML 크기 제한 초과") throw e
            throw WebDavTransport.connectionError(e)
        }
        if (bytes.isEmpty()) throw IOException("WebDAV 연결 오류 · 빈 목록 응답")
        val text = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> bytes.toString(Charsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> bytes.toString(Charsets.UTF_16BE)
            else -> bytes.toString(Charsets.UTF_8)
        }
        val markup = bytes.toString(Charsets.ISO_8859_1).replace("\u0000", "")
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true) || markup.contains("<!DOCTYPE", ignoreCase = true) || markup.contains("<!ENTITY", ignoreCase = true)) throw IOException("WebDAV XML DTD/엔티티 금지")
        try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                runCatching { isXIncludeAware = false }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            }
            val builder = factory.newDocumentBuilder().apply { setEntityResolver { _, _ -> throw SAXException("외부 엔티티 금지") } }
            val document = builder.parse(bytes.inputStream())
            if (document.doctype != null) throw IOException("WebDAV XML DTD 금지")
            val root = document.documentElement
            if (!root.dav("multistatus")) throw IOException("WebDAV XML 분석 실패: multistatus 응답이 아닙니다.")
            val responses = root.direct("response")
            if (responses.size > 20_000) throw IOException("WebDAV 항목 수 제한 초과")
            val directory = base.pathSegments.filter { it.isNotEmpty() }
            val items = linkedMapOf<String, MediaItem>()
            fun excluded(reason: String) { AppLog.i("WebDAV", "PROPFIND 필터 제외 사유=$reason") }
            for (response in responses) {
                val href = response.direct("href").firstOrNull()?.textContent?.trim()
                if (href == null) { excluded("href 없음"); continue }
                val resolved = base.resolve(href)
                if (resolved == null) { excluded("잘못된 href"); continue }
                if (resolved.scheme != base.scheme || resolved.host != base.host || resolved.port != base.port || resolved.username.isNotEmpty() || resolved.password.isNotEmpty() || resolved.query != null || resolved.fragment != null) { excluded("동일 출처/경로 규칙 불일치"); continue }
                val segments = resolved.pathSegments.filter { it.isNotEmpty() }
                if (segments.size != directory.size + 1 || segments.take(directory.size) != directory) { excluded("자기 자신 또는 직계 하위 항목 아님"); continue }
                val name = segments.last()
                if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name || '\u0000' in name) { excluded("유효하지 않은 이름"); continue }
                val successful = response.direct("propstat").filter { Regex("HTTP/\\S+ 2[0-9]{2}(?: .*|$)").matches(it.direct("status").firstOrNull()?.textContent?.trim().orEmpty()) }
                if (successful.isEmpty()) { excluded("성공한 propstat 없음 이름=$name"); continue }
                val props = successful.flatMap { it.direct("prop") }
                val isDirectory = props.any { prop -> prop.direct("resourcetype").any { it.direct("collection").isNotEmpty() } }
                val size = props.firstNotNullOfOrNull { it.direct("getcontentlength").firstOrNull()?.textContent?.trim()?.toLongOrNull() }?.coerceAtLeast(0) ?: 0
                val modified = props.firstNotNullOfOrNull { it.direct("getlastmodified").firstOrNull()?.textContent }?.let {
                    runCatching { SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(it)?.time }.getOrNull()
                } ?: 0
                val path = "/" + segments.joinToString("/")
                items[path] = MediaItem(name, path, isDirectory, size, !isDirectory && MediaItem.isAudioFile(name), modified)
            }
            AppLog.i("WebDAV", "PROPFIND 원본=${responses.size} 유효=${items.size} 제외=${responses.size - items.size}")
            return items.values.sortedWith(compareBy<MediaItem> { !it.isDirectory }.thenBy { it.name.lowercase() })
        } catch (e: IOException) { throw e } catch (e: Exception) { throw IOException("WebDAV XML 분석 실패", e) }
    }

    // 2026-11-01: accept DAV prefixes/default namespace and legacy unqualified elements, not foreign namespaces.
    private fun Element.dav(local: String) = (namespaceURI.isNullOrEmpty() || namespaceURI == "DAV:") && (localName ?: tagName) == local
    private fun Element.direct(local: String): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
        .filter { it.dav(local) }
    private fun InputStream.readNBytesBounded(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count == -1) return output.toByteArray()
            if (count == 0) continue
            if (output.size() + count > limit) throw IOException("WebDAV XML 크기 제한 초과")
            output.write(buffer, 0, count)
        }
    }
}
