package com.siroloki.slmusic.data.source

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.data.network.*
import com.siroloki.slmusic.data.security.CredentialManager
import com.siroloki.slmusic.data.zip.*
import java.io.*
import java.util.concurrent.atomic.AtomicLong

class MediaSourceResolver(private val context: Context, private val offline: OfflineLibrary? = null,
                          private val nanoTime: () -> Long = System::nanoTime,
                          private val passwordFor: ((Long) -> String)? = null) : AutoCloseable {
    private val credentials by lazy { CredentialManager.getInstance(context) }
    private fun password(id: Long) = passwordFor?.invoke(id) ?: credentials.getPassword(id).orEmpty()
    private val zipCache = ZipStreamCache(File(context.cacheDir, "zip_cache"))
    private val byteCache = SharedRangeCache(File(context.cacheDir, "stream_read_ahead"))
    fun newReadAhead() = NextReadAhead(byteCache)
    fun readAheadSource(server: ServerEntity, path: String): RangeSource {
        val source = source(server, path)
        return if (source is ZipStreamResource) source.compressedPrefix(byteCache.blockBytes) else source
    }
    private data class Archive(val source: RangeSource, val entries: List<ZipEntryInfo>)
    private val archives = BoundedCache<String, Archive>(8, 8L * 1024 * 1024) { archive ->
        archive.entries.sumOf { 160L + it.name.length * 2L }
    }
    private data class RemoteKey(val server: ServerEntity, val path: String, val sidecar: Boolean, val password: String)
    private val remoteSources = BoundedCache<RemoteKey, RangeSource>(64)
    private data class Revision(val value: SharedRangeCache.Stamp?, val checkedAt: Long, val epoch: Long)
    private class RevisionState { var revision: Revision? = null }
    private val revisions = BoundedCache<RemoteKey, RevisionState>(64)
    private val revisionEpoch = AtomicLong()

    fun list(server: ServerEntity, path: String): List<MediaItem> {
        if ("!/" in path) {
            val zip = path.substringBefore("!/")
            val prefix = path.substringAfter("!/").trimStart('/').let { if (it.isEmpty() || it.endsWith('/')) it else "$it/" }
            val entries = archive(server, zip).entries
            return entries.filter { it.name.startsWith(prefix) && it.name != prefix }.map { entry ->
                val suffix = entry.name.removePrefix(prefix)
                val first = suffix.substringBefore('/')
                val folder = '/' in suffix || entry.isDirectory
                MediaItem(first, "$zip!/$prefix$first${if (folder) "/" else ""}", folder, if (folder) 0 else entry.uncompressedSize, !folder && MediaItem.isAudioFile(first))
            }.distinctBy { it.path }.sortedWith(compareBy<MediaItem> { !it.isDirectory }.thenBy { it.name.lowercase() })
        }
        val password = password(server.id)
        return when (server.type) {
            ServerType.SMB -> SmbClientHelper.listFiles(server, password, path)
            ServerType.FTP -> FtpClientHelper.listFiles(server, password, remotePath(server, path))
            ServerType.WEBDAV -> WebDavClientHelper.listFiles(server, password, path)
            ServerType.LOCAL -> localList(path.ifEmpty { server.rootPath })
        }
    }

    private fun localList(path: String): List<MediaItem> {
        if (path == "media://audio") {
            val result = mutableListOf<MediaItem>()
            context.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_MODIFIED), null, null, "${MediaStore.Audio.Media.DISPLAY_NAME} ASC")?.use { cursor ->
                while (cursor.moveToNext()) result += MediaItem(cursor.getString(1), Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0).toString()).toString(), false, cursor.getLong(2), true, cursor.getLong(3) * 1000)
            }
            return result
        }
        if (path.startsWith("content:")) {
            val uri = Uri.parse(path)
            // 2026-11-01: SingleDocumentFile cannot enumerate children; keep the granted tree URI.
            val documentId = if (DocumentsContract.isDocumentUri(context, uri)) DocumentsContract.getDocumentId(uri) else DocumentsContract.getTreeDocumentId(uri)
            return documentChildren(uri, documentId)
        }
        return File(path).listFiles()?.map { MediaItem(it.name, it.absolutePath, it.isDirectory, it.length(), MediaItem.isAudioFile(it.name), it.lastModified()) }.orEmpty()
    }

    fun source(server: ServerEntity, path: String, sidecar: Boolean = false): RangeSource {
        // 2026-11-03: completed user downloads win before any credentials, listing, or remote metadata access.
        offline?.local(AudioTrack("${server.id}|$path", server.id, path, ""))?.let {
            return LocalStreamResource(context, it.absolutePath)
        }
        if ("!/" in path) {
            val zipPath = path.substringBefore("!/")
            val archive = archive(server, zipPath)
            val entry = archive.entries.firstOrNull { it.name == path.substringAfter("!/") } ?: throw FileNotFoundException(path)
            require(!entry.isDirectory) { "ZIP 폴더는 재생할 수 없습니다." }
            return ZipStreamResource(archive.source, entry, zipCache)
        }
        if (server.type == ServerType.LOCAL) return LocalStreamResource(context, path)
        val password = password(server.id)
        return remoteSources.getOrPut(RemoteKey(server, path, sidecar, password)) {
            byteCache.source(byteCache.identity(server, path, sidecar, password),
                { stamp(server, path, password) }, { invalidateStamp(server, path, password) }) {
                val probe = if (server.type == ServerType.WEBDAV) {
                    { WebDavClientHelper.fileLength(server, password, path, sidecar) }
                } else null
                RemoteRangeSource(probe) { offset ->
                    when (server.type) {
                        ServerType.SMB -> SmbClientHelper.openFileStream(server, password, path, offset, sidecar)
                        ServerType.FTP -> FtpClientHelper.openFileStream(server, password, remotePath(server, path), offset, sidecar)
                        ServerType.WEBDAV -> WebDavClientHelper.openFileStream(server, password, path, offset, sidecar)
                        else -> error("Not remote")
                    }
                }
            }
        }
    }

    // 2026-11-03: ranges and ZIP entries share a 30s revision window, scoped to this server/account/path.
    private fun stamp(server: ServerEntity, path: String, password: String): SharedRangeCache.Stamp? =
        revision(server, path, password).value
    private fun revision(server: ServerEntity, path: String, password: String): Revision {
        val state = revisions.getOrPut(RemoteKey(server, path, false, password)) { RevisionState() }
        return synchronized(state) {
            state.revision?.takeIf { nanoTime() - it.checkedAt in 0 until 30_000_000_000L }?.let { return@synchronized it }
            // Missing/failed metadata also has a bounded window; unknown ZIPs retain one inflate identity within it.
            val value = runCatching { loadStamp(server, path, password) }.getOrNull()
            Revision(value, nanoTime(), revisionEpoch.incrementAndGet()).also { state.revision = it }
        }
    }
    private fun invalidateStamp(server: ServerEntity, path: String, password: String) {
        val state = revisions.getOrPut(RemoteKey(server, path, false, password)) { RevisionState() }
        synchronized(state) { state.revision = null }
    }
    // No reliable revision means no speculative byte reuse; existing direct protocol validation still applies.
    private fun loadStamp(server: ServerEntity, path: String, password: String): SharedRangeCache.Stamp? {
        val normalized = path.replace('\\', '/')
        val parent = normalized.substringBeforeLast('/', "").ifEmpty { "/" }
        val items = when (server.type) {
            ServerType.SMB -> SmbClientHelper.listFiles(server, password, parent)
            ServerType.FTP -> FtpClientHelper.listFiles(server, password, remotePath(server, parent))
            ServerType.WEBDAV -> WebDavClientHelper.listFiles(server, password, parent)
            else -> emptyList()
        }
        val item = items
            .firstOrNull { !it.isDirectory && it.name == normalized.substringAfterLast('/') }
        return item?.takeIf { it.modified > 0 && it.size >= 0 }?.let { SharedRangeCache.Stamp(it.size, "${it.modified}|${it.size}") }
    }

    // 2026-11-01: a stable archive source lets later HTTP ranges share the inflating track cache.
    private fun archive(server: ServerEntity, path: String): Archive {
        val password = if (server.type == ServerType.LOCAL) "" else password(server.id)
        val fileRevision = if (server.type == ServerType.LOCAL) {
            val file = File(path)
            file.takeIf { it.isFile && it.lastModified() > 0 }?.let { SharedRangeCache.Stamp(it.length(), it.lastModified().toString()) }
        } else null
        val revision = fileRevision ?: revision(server, path, password).let { it.value ?: "unversioned:${it.epoch}" }
        val create = {
            val shared = source(server, path)
            // 2026-11-03: ZipStreamCache keys source identity, so each archive revision needs its own facade.
            val source = object : RangeSource by shared {}
            Archive(source, ZipArchiveParser(source).entries())
        }
        return archives.getOrPut(byteCache.identity(server, path, password, revision), create)
    }

    private fun documentChildren(tree: Uri, parentId: String): List<MediaItem> {
        val fields = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        return buildList {
            context.contentResolver.query(children, fields, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1).orEmpty()
                    val directory = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    add(MediaItem(name, DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)).toString(), directory, cursor.getLong(3), !directory && MediaItem.isAudioFile(name), cursor.getLong(4)))
                }
            }
        }
    }

    fun sidecar(server: ServerEntity, path: String): RangeSource? {
        val name = if (path.startsWith("content:") && "!/" !in path) DocumentFile.fromSingleUri(context, Uri.parse(path))?.name ?: return null else path.substringAfterLast('/').substringAfterLast('\\')
        val siblingName = name.substringBeforeLast('.', name) + ".lrc"
        val sibling = if ("!/" in path) path.substringBeforeLast('/') + "/" + siblingName else if (path.startsWith("content:")) {
            val uri = Uri.parse(path)
            // MediaStore IDs are not SAF document IDs. Embedded tags remain available without a tree grant.
            if (!DocumentsContract.isDocumentUri(context, uri) || !DocumentsContract.isTreeUri(uri)) return null
            val id = android.provider.DocumentsContract.getDocumentId(uri)
            val parent = id.substringBeforeLast('/', "")
            if (parent.isEmpty()) return null
            documentChildren(uri, parent).firstOrNull { it.name.equals(siblingName, ignoreCase = true) }?.path ?: return null
        } else path.substringBeforeLast('/', path.substringBeforeLast('\\', "")) + "/" + siblingName
        return runCatching { source(server, sibling, sidecar = true) }.getOrNull()
    }

    // 2026-11-02: enumerate siblings to preserve case and SAF/ZIP virtual paths.
    fun folderArtwork(server: ServerEntity, path: String): ByteArray? {
        val siblings = if (path.startsWith("content:") && "!/" !in path) {
            val uri = Uri.parse(path)
            if (!DocumentsContract.isDocumentUri(context, uri) || !DocumentsContract.isTreeUri(uri)) return null
            val parent = DocumentsContract.getDocumentId(uri).substringBeforeLast('/', DocumentsContract.getTreeDocumentId(uri))
            documentChildren(uri, parent)
        } else list(server, ArtworkFiles.parent(path))
        for (item in ArtworkFiles.candidates(siblings)) {
            val data = source(server, item.path, sidecar = true).open().use { it.readBytesBounded(8 * 1024 * 1024) }
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) return data
        }
        return null
    }

    private fun remotePath(server: ServerEntity, path: String): String {
        val root = server.rootPath.trim('/')
        return if (root.isEmpty() || path.trimStart('/').startsWith("$root/" ) || path.trim('/') == root) path.ifEmpty { "/" } else "/$root/${path.trimStart('/')}"
    }
    override fun close() { archives.clear(); remoteSources.clear(); revisions.clear(); zipCache.close(); byteCache.close() }
}

private fun InputStream.readBytesBounded(limit: Int): ByteArray {
    val out = ByteArrayOutputStream(); val buffer = ByteArray(16384)
    while (true) { val n = read(buffer); if (n < 0) break; require(out.size() + n <= limit) { "표지 크기 초과" }; out.write(buffer, 0, n) }
    return out.toByteArray()
}
