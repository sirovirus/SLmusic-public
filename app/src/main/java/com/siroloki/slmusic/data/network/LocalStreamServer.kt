package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.source.RangeSource
import kotlinx.coroutines.*
import java.net.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class LocalStreamServer(private val opener: suspend (Long, String) -> RangeSource) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val token = UUID.randomUUID().toString()
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val handler = StreamRequestHandler(token, { _, _, error -> AppLog.playbackError("소스 읽기 실패", error) }) { id, path ->
        val source = opener(id, path)
        object : HttpStreamResource {
            override val totalLength = source.length
            private var stream: java.io.InputStream? = null
            override fun openStream(offset: Long) = source.open(offset).also { stream = it; AppLog.i("Range", "206 offset=$offset size=$totalLength") }
            override fun close() { stream?.close() }
        }
    }
    init {
        scope.launch {
            while (isActive) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                clients += client
                launch { try { handler.handle(client) } finally { clients -= client; runCatching { client.close() } } }
            }
        }
    }
    fun url(serverId: Long, path: String) = "http://127.0.0.1:${socket.localPort}/stream?token=$token&serverId=$serverId&path=${URLEncoder.encode(path, "UTF-8")}"
    override fun close() { socket.close(); clients.forEach { runCatching { it.close() } }; scope.cancel() }
}
