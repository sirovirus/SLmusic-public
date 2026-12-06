package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.source.RangeSource
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InterruptedIOException

/** Each VLC URL names one generation. Old HTTP requests cannot resolve the next track's source. */
internal class PlaybackStreamSession(val serverId: Long, val token: String, private val source: RangeSource) : RangeSource {
    @Volatile private var valid = true
    fun invalidate() { valid = false }
    private fun checkValid() { if (!valid) throw InterruptedIOException("지난 재생 요청입니다.") }
    override val length: Long get() { checkValid(); return source.length.also { checkValid() } }
    override fun open(offset: Long): InputStream {
        checkValid()
        val input = source.open(offset)
        try { checkValid() } catch (e: Exception) { input.close(); throw e }
        return object : FilterInputStream(input) {
            override fun read(): Int { checkValid(); return super.read().also { checkValid() } }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                checkValid()
                return super.read(b, off, len).also { checkValid() }
            }
        }
    }
}
