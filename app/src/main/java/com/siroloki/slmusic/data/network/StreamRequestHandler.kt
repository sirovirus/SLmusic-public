package com.siroloki.slmusic.data.network

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URI
import java.net.URLDecoder

interface HttpStreamResource : AutoCloseable {
    val totalLength: Long
    fun openStream(offset: Long): InputStream
}

// 2026-11-01: Keep HTTP byte boundaries independent of the remote protocol and testable on JVM.
internal class StreamRequestHandler(
    private val token: String,
    private val onRemoteError: (Long, String, Throwable) -> Unit = { _, _, _ -> },
    private val opener: suspend (Long, String) -> HttpStreamResource
) {
    suspend fun handle(socket: Socket) {
        var headersSent = false
        socket.use {
            val out = socket.getOutputStream()
            fun reply(status: String, headers: String = "") {
                headersSent = true
                out.write(("HTTP/1.1 $status\r\n${headers}Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                out.flush()
            }
            try {
                socket.soTimeout = 15000
                val input = socket.getInputStream()
                val request = readLine(input)?.split(' ') ?: return
                if (request.size != 3 || request[2] !in listOf("HTTP/1.0", "HTTP/1.1")) {
                    reply("400 Bad Request"); return
                }
                val method = request[0]
                if (method != "GET" && method != "HEAD") {
                    reply("405 Method Not Allowed", "Allow: GET, HEAD\r\n"); return
                }
                var range: String? = null
                var count = 0
                while (true) {
                    val line = readLine(input) ?: throw IllegalArgumentException("Incomplete headers")
                    if (line.isEmpty()) break
                    require(++count <= 64)
                    val colon = line.indexOf(':')
                    require(colon > 0)
                    if (line.substring(0, colon).equals("Range", ignoreCase = true)) {
                        require(range == null)
                        range = line.substring(colon + 1).trim()
                    }
                }
                val uri = URI(request[1])
                require(!uri.isAbsolute && uri.rawPath == "/stream")
                val query = uri.rawQuery.orEmpty().split('&').associate {
                    val pair = it.split('=', limit = 2)
                    pair[0] to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
                }
                // 2026-11-01: Loopback is reachable by other apps; require an unpredictable capability.
                if (query["token"] != token) { reply("403 Forbidden"); return }
                val id = query["serverId"]?.toLongOrNull() ?: throw IllegalArgumentException()
                val path = query["path"]?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException()
                // 2026-11-01: Preserve protocol diagnostics for the player before replying with generic HTTP 502.
                val remote = try {
                    opener(id, path)
                } catch (e: Exception) {
                    onRemoteError(id, path, e)
                    throw java.io.IOException("Remote open failed", e)
                }
                remote.use { resource ->
                    val size = resource.totalLength
                    val selection = if (method == "GET" && size >= 0) selectRange(range, size) else null
                    if (selection != null && selection.isEmpty()) {
                        reply("416 Range Not Satisfiable", "Content-Range: bytes */$size\r\n"); return
                    }
                    val offset = selection?.first ?: 0L
                    val length = selection?.let { it.last - it.first + 1 } ?: size
                    // Open before sending success so remote failures still produce an HTTP error.
                    val stream = if (method == "GET" && length != 0L) {
                        try {
                            resource.openStream(offset)
                        } catch (e: Exception) {
                            onRemoteError(id, path, e)
                            throw java.io.IOException("Remote data connection failed", e)
                        }
                    } else null
                    val headers = buildString {
                        append(if (selection != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                        if (selection != null) append("Content-Range: bytes ${selection.first}-${selection.last}/$size\r\n")
                        if (length >= 0) append("Content-Length: $length\r\n")
                        append("Content-Type: application/octet-stream\r\n")
                        if (size >= 0) append("Accept-Ranges: bytes\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    headersSent = true
                    out.write(headers.toByteArray())
                    if (stream != null) copy(stream, out, length) { onRemoteError(id, path, it) }
                    out.flush()
                }
            } catch (_: IllegalArgumentException) {
                if (!headersSent) reply("400 Bad Request")
            } catch (_: java.io.FileNotFoundException) {
                if (!headersSent) reply("404 Not Found")
            } catch (_: Exception) {
                // A disconnected player is normal during a seek. Never append a second response.
                if (!headersSent) runCatching { reply("502 Bad Gateway") }
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch == -1) return if (line.isEmpty()) null else throw IllegalArgumentException()
            if (ch == 10) return line.toString().removeSuffix("\r")
            require(line.length < 8192)
            line.append(ch.toChar())
        }
    }

    private fun selectRange(header: String?, size: Long): LongRange? {
        if (header == null) return null
        // A single range is supported. Ignore malformed syntax/other units/multipart per HTTP.
        val match = Regex("bytes=(\\d*)-(\\d*)", RegexOption.IGNORE_CASE).matchEntire(header) ?: return null
        val (first, last) = match.destructured
        if (first.isEmpty() && last.isEmpty()) return null
        if (size == 0L) return LongRange.EMPTY
        if (first.isEmpty()) {
            val suffix = last.toLongOrNull() ?: Long.MAX_VALUE
            if (suffix == 0L) return LongRange.EMPTY
            return (size - suffix.coerceAtMost(size))..(size - 1)
        }
        val start = first.toLongOrNull() ?: return LongRange.EMPTY
        val end = if (last.isEmpty()) size - 1 else last.toLongOrNull() ?: Long.MAX_VALUE
        if (start >= size || start > end) return LongRange.EMPTY
        return start..end.coerceAtMost(size - 1)
    }

    private fun copy(input: InputStream, out: OutputStream, length: Long, onReadError: (Exception) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining != 0L) {
            // 2026-11-01: report source failures, while a player's closed output socket is normal on seek.
            val count = try { input.read(buffer, 0, if (remaining < 0) buffer.size else minOf(remaining, buffer.size.toLong()).toInt()) }
                catch (e: Exception) { onReadError(e); throw e }
            if (count == -1) {
                if (remaining > 0) throw EOFException("Remote file truncated").also { onReadError(it) }
                return
            }
            out.write(buffer, 0, count)
            if (remaining > 0) remaining -= count
        }
    }
}
