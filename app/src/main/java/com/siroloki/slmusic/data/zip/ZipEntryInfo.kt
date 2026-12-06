package com.siroloki.slmusic.data.zip

class ZipEntryInfo internal constructor(
    val name: String,
    val uncompressedSize: Long,
    val compressedSize: Long,
    val compressionMethod: Int,
    val crc32: Long,
    val localHeaderOffset: Long,
    val flags: Int,
    private val dataOffsetResolver: () -> Long
) {
    val isDirectory: Boolean get() = name.endsWith('/')
    // Local headers are fetched only for a selected entry, avoiding a network request per listed song.
    val dataOffset: Long by lazy(dataOffsetResolver)
}
