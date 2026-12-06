package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.ServerEntity
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

// 2026-11-01: Android may return NAT64 IPv6 first even when the IPv4 route works.
internal object NetworkConnection {
    const val TIMEOUT_MS = 15_000
    /** LAN address should answer at once; a short limit keeps the external fallback quick. */
    const val INTERNAL_TIMEOUT_MS = 2_000
    /** After the internal host fails, try it last for a while so each stream seek is not delayed. */
    private const val INTERNAL_BACKOFF_MS = 120_000L

    data class HostCandidate(val host: String, val label: String, val connectTimeoutMs: Int, val internal: Boolean)

    private val internalFailedAt = ConcurrentHashMap<String, Long>()

    /** Optional WebDAV scheme typed before the address. */
    val SCHEME_PREFIX = Regex("^(?i)(https?)://")

    /** 2026-11-01: address fields may carry `http://`/`https://` for WebDAV; connect to the bare name. */
    fun bareHost(raw: String): String = raw.trim().replace(SCHEME_PREFIX, "").trim()

    /** Internal host first (short timeout), then the external host. Duplicates and blanks are skipped. */
    fun candidates(server: ServerEntity): List<HostCandidate> {
        val external = bareHost(server.host)
        // Same address in both fields is a single host and keeps the normal (long) timeout.
        val internal = bareHost(server.internalHost).takeUnless { it.equals(external, ignoreCase = true) }.orEmpty()
        val list = mutableListOf<HostCandidate>()
        if (internal.isNotEmpty()) list += HostCandidate(internal, "내부 호스트", INTERNAL_TIMEOUT_MS, true)
        if (external.isNotEmpty()) {
            list += HostCandidate(external, if (internal.isNotEmpty()) "외부 호스트" else "호스트", TIMEOUT_MS, false)
        }
        return list
    }

    fun resolve(host: String, protocol: String, resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName): List<InetAddress> {
        val addresses = try {
            resolver(host.trim()).distinctBy { it.hostAddress }.sortedBy { if (it is Inet4Address) 0 else 1 }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw IOException("$protocol DNS 주소 해석 실패 ($host): ${details(e)}", e)
        }
        if (addresses.isEmpty()) throw IOException("$protocol DNS 주소 없음 ($host)")
        return addresses
    }

    fun <T> tryServer(
        server: ServerEntity,
        port: Int,
        protocol: String,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
        now: () -> Long = System::currentTimeMillis,
        // 2026-11-01: sidecar (subtitle) fetches must not reorder the hosts the video stream uses.
        recordFailure: Boolean = true,
        action: (InetAddress, Int) -> T
    ): T {
        val all = candidates(server)
        if (all.isEmpty()) throw IOException("$protocol 호스트가 비어 있습니다. 서버 편집에서 주소를 입력해 주세요.")
        if (all.size == 1) {
            val only = all.single()
            return tryAddresses(only.host, port, protocol, resolver) { action(it, only.connectTimeoutMs) }
        }
        val key = "${server.internalHost.trim().lowercase()}:$port"
        val recentlyFailed = internalFailedAt[key]?.let { now() - it < INTERNAL_BACKOFF_MS } == true
        val ordered = if (recentlyFailed) all.sortedBy { if (it.internal) 1 else 0 } else all
        val failures = mutableListOf<IOException>()
        for (candidate in ordered) {
            try {
                val result = tryAddresses(candidate.host, port, protocol, resolver) { action(it, candidate.connectTimeoutMs) }
                if (candidate.internal && recordFailure) internalFailedAt.remove(key)
                return result
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (candidate.internal && recordFailure) internalFailedAt[key] = now()
                AppLog.w("Network", "$protocol ${candidate.label} ${candidate.host} 실패, 다음 호스트 시도", e)
                failures.add(IOException("[${candidate.label} ${candidate.host}]\n${e.message.orEmpty()}", e))
            }
        }
        throw IOException("$protocol 모든 호스트 연결 실패\n\n" + failures.joinToString("\n\n") { it.message.orEmpty() }).apply {
            failures.forEach { addSuppressed(it) }
        }
    }

    fun <T> tryAddresses(
        host: String,
        port: Int,
        protocol: String,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
        action: (InetAddress) -> T
    ): T {
        val addresses = resolve(host, protocol, resolver)
        val failures = mutableListOf<IOException>()
        for (address in addresses) {
            try {
                return action(address)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failures.add(IOException("${endpoint(address, port)}\n${details(e)}", e))
            }
        }
        throw IOException("$protocol 연결/작업 실패 ($host:$port)\n" +
            failures.joinToString("\n\n") { it.message.orEmpty() }).apply {
            failures.forEach { addSuppressed(it) }
        }
    }

    fun endpoint(address: InetAddress, port: Int): String {
        val ip = address.hostAddress.orEmpty()
        return if (':' in ip) "[$ip]:$port" else "$ip:$port"
    }

    fun details(error: Throwable): String {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        return generateSequence(error) { it.cause }.takeWhile { seen.add(it) }
            .joinToString("\n원인: ") { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
    }

    /** Short Korean reason for the innermost network failure (used by the connection test). */
    fun reason(error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.take(10).toList()
        return when {
            chain.any { it is SocketTimeoutException } -> "시간 초과 (응답 없음 — 주소·포트·방화벽·헤어핀 NAT 확인)"
            chain.any { it is UnknownHostException } -> "DNS 이름을 찾을 수 없음"
            chain.any { it is NoRouteToHostException } -> "경로 없음 (네트워크 도달 불가)"
            chain.any { it is ConnectException } -> "연결 거부 (포트가 닫혀 있거나 서비스 꺼짐)"
            else -> chain.last().let { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }
        }
    }
}

// 2026-11-01: SMBJ's default createSocket(host, port) has no TCP connect deadline.
internal class TimedSocketFactory(private val timeoutMs: Int = NetworkConnection.TIMEOUT_MS) : SocketFactory() {
    override fun createSocket(): Socket = Socket()
    override fun createSocket(host: String, port: Int): Socket = connect(InetAddress.getByName(host), port)
    override fun createSocket(host: InetAddress, port: Int): Socket = connect(host, port)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        connect(InetAddress.getByName(host), port, local, localPort)
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        connect(host, port, local, localPort)

    private fun connect(host: InetAddress, port: Int, local: InetAddress? = null, localPort: Int = 0): Socket {
        val socket = Socket()
        try {
            if (local != null) socket.bind(InetSocketAddress(local, localPort))
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }
}
