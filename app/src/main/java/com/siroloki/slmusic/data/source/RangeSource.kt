package com.siroloki.slmusic.data.source

import java.io.InputStream

/** Reopenable source; each returned stream owns and closes its connection. */
interface RangeSource {
    val length: Long
    fun open(offset: Long = 0): InputStream
}
