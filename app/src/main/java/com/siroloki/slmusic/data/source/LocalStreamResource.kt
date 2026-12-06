package com.siroloki.slmusic.data.source

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.*

class LocalStreamResource(private val context: Context, private val path: String) : RangeSource {
    override val length: Long = if (!path.startsWith("content:")) File(path).length() else {
        context.contentResolver.openFileDescriptor(Uri.parse(path), "r")?.use { descriptor ->
            if (descriptor.statSize >= 0) descriptor.statSize else context.contentResolver.query(Uri.parse(path), arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L
        } ?: throw FileNotFoundException(path)
    }
    override fun open(offset: Long): InputStream {
        require(offset in 0..length) { "Invalid local range" }
        if (!path.startsWith("content:")) return FileInputStream(path).apply { channel.position(offset) }
        val descriptor = context.contentResolver.openFileDescriptor(Uri.parse(path), "r") ?: throw FileNotFoundException(path)
        return try { android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).apply { channel.position(offset) } }
        catch (e: Exception) { descriptor.close(); throw e }
    }
}
