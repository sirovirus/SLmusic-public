package com.siroloki.slmusic.data.text

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object TextDecoding {
    val koreanCharset: Charset = Charset.forName("MS949")

    fun decode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val charset: Charset
        val start: Int
        when {
            bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte() -> {
                charset = Charsets.UTF_8; start = 3
            }
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> {
                charset = Charsets.UTF_16LE; start = 2
            }
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> {
                charset = Charsets.UTF_16BE; start = 2
            }
            else -> {
                val utf16 = utf16Pattern(bytes)
                if (utf16 != null) return String(bytes, utf16).trimEnd('\u0000')
                val utf8 = runCatching {
                    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                }.getOrNull()
                return (utf8 ?: String(bytes, koreanCharset)).trimEnd('\u0000')
            }
        }
        return String(bytes, start, bytes.size - start, charset).trimEnd('\u0000')
    }

    private fun utf16Pattern(bytes: ByteArray): Charset? {
        if (bytes.size < 4 || bytes.size % 2 != 0) return null
        val pairs = minOf(bytes.size / 2, 256)
        var evenZero = 0
        var oddZero = 0
        for (i in 0 until pairs) {
            if (bytes[i * 2] == 0.toByte()) evenZero++
            if (bytes[i * 2 + 1] == 0.toByte()) oddZero++
        }
        return when {
            oddZero >= 2 && oddZero * 4 >= pairs && evenZero * 4 < oddZero -> Charsets.UTF_16LE
            evenZero >= 2 && evenZero * 4 >= pairs && oddZero * 4 < evenZero -> Charsets.UTF_16BE
            else -> null
        }
    }
}
