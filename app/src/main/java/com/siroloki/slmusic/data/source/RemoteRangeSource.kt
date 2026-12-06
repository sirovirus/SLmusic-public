package com.siroloki.slmusic.data.source

import com.siroloki.slmusic.data.network.HttpStreamResource
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** 2026-11-01: probe size once; each seek opens exactly its requested range and owns the resource. */
internal class RemoteRangeSource(private val lengthProbe: (() -> Long)? = null,
                                 private val connect: (Long) -> HttpStreamResource) : RangeSource {
    @Volatile private var knownLength: Long? = null
    override val length: Long
        get() = knownLength ?: synchronized(this) {
            knownLength ?: if (lengthProbe != null) checkedLength(lengthProbe.invoke())
                else connect(0).use { checkedLength(it.totalLength) }
        }

    @Synchronized private fun checkedLength(size: Long): Long {
        if (size < 0) throw IOException("서버가 파일 크기를 제공하지 않습니다.")
        if (knownLength != null && knownLength != size) throw IOException("원격 파일 크기가 변경되었습니다.")
        knownLength = size
        return size
    }

    override fun open(offset: Long): InputStream {
        val size = knownLength
        require(offset >= 0 && (size == null || offset <= size))
        val resource = try { connect(offset) } catch (e: Exception) { knownLength = null; throw e }
        return try {
            // 2026-11-01: a 200 reply without Content-Length (chunked) is fine once HEAD gave the size.
            if (resource.totalLength >= 0 || size == null) checkedLength(resource.totalLength)
            object : FilterInputStream(resource.openStream(offset)) {
                private var closed = false
                override fun close() {
                    if (!closed) { closed = true; try { super.close() } finally { resource.close() } }
                }
            }
        } catch (e: Exception) { knownLength = null; resource.close(); throw e }
    }
}
