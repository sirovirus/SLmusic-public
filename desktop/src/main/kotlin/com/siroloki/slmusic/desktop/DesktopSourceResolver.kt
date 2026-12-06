// 2026-11-15: 데스크톱 음원 경로와 ZIP·원격 소스를 해석한다.
package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.data.network.*
import com.siroloki.slmusic.data.source.*
import com.siroloki.slmusic.data.zip.*
import java.io.*
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

class DesktopSourceResolver(
    cacheDir: File,
    private val passwordFor: (Long) -> String,
    private val nanoTime: () -> Long = System::nanoTime,
    private val offline: DesktopOfflineStorage? = null,
) : AutoCloseable {
    private fun password(id: Long) = passwordFor(id)
    private val zipCache = ZipStreamCache(File(cacheDir, "zip_cache"))
    private val byteCache = SharedRangeCache(File(cacheDir, "stream_read_ahead"))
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
        return File(path).listFiles()?.map { MediaItem(it.name, it.absolutePath, it.isDirectory, it.length(), MediaItem.isAudioFile(it.name), it.lastModified()) }.orEmpty()
    }

    fun source(server: ServerEntity, path: String, sidecar: Boolean = false): RangeSource {
        if (!sidecar) offline?.source(AudioTrack("${server.id}|$path", server.id, path, ""))?.let { return it }
        return downloadSource(server, path, sidecar)
    }

    /** Permanent downloads bypass only the completed-file shortcut; range/ZIP caches remain shared. */
    fun downloadSource(server: ServerEntity, path: String, sidecar: Boolean = false): RangeSource {
        if ("!/" in path) {
            val zipPath = path.substringBefore("!/")
            val archive = archive(server, zipPath)
            val entry = archive.entries.firstOrNull { it.name == path.substringAfter("!/") } ?: throw FileNotFoundException(path)
            require(!entry.isDirectory) { "ZIP 폴더는 재생할 수 없습니다." }
            return ZipStreamResource(archive.source, entry, zipCache)
        }
        if (server.type == ServerType.LOCAL) return LocalFileSource(File(path))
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

    fun playbackSource(track: AudioTrack, server: ServerEntity?): RangeSource =
        offline?.source(track) ?: source(server ?: throw FileNotFoundException("서버가 삭제되었습니다."), track.path)

    fun hasOffline(track: AudioTrack): Boolean = offline?.local(track) != null
    fun retainPlayback(track: AudioTrack): AutoCloseable? = offline?.retain(track.key)

    // 범위 읽기와 ZIP은 서버·계정·경로별 30초 갱신 창을 공유한다.
    private fun stamp(server: ServerEntity, path: String, password: String): SharedRangeCache.Stamp? =
        revision(server, path, password).value
    private fun revision(server: ServerEntity, path: String, password: String): Revision {
        val state = revisions.getOrPut(RemoteKey(server, path, false, password)) { RevisionState() }
        return synchronized(state) {
            state.revision?.takeIf { nanoTime() - it.checkedAt in 0 until 30_000_000_000L }?.let { return@synchronized it }
            // 메타데이터 실패도 같은 창 안에서 재사용한다.
            val value = runCatching { loadStamp(server, path, password) }.getOrNull()
            Revision(value, nanoTime(), revisionEpoch.incrementAndGet()).also { state.revision = it }
        }
    }
    private fun invalidateStamp(server: ServerEntity, path: String, password: String) {
        val state = revisions.getOrPut(RemoteKey(server, path, false, password)) { RevisionState() }
        synchronized(state) { state.revision = null }
    }
    // 갱신 정보를 모르면 추측한 바이트를 재사용하지 않는다.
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

    // 같은 아카이브 판본의 압축 해제 캐시를 공유한다.
    private fun archive(server: ServerEntity, path: String): Archive {
        val password = if (server.type == ServerType.LOCAL) "" else password(server.id)
        val fileRevision = if (server.type == ServerType.LOCAL) {
            val file = File(path)
            file.takeIf { it.isFile && it.lastModified() > 0 }?.let { SharedRangeCache.Stamp(it.length(), it.lastModified().toString()) }
        } else null
        val revision = fileRevision ?: revision(server, path, password).let { it.value ?: "unversioned:${it.epoch}" }
        val create = {
            val shared = source(server, path)
            // 판본마다 별도 소스 식별자를 쓴다.
            val source = object : RangeSource by shared {}
            Archive(source, ZipArchiveParser(source).entries())
        }
        return archives.getOrPut(byteCache.identity(server, path, password, revision), create)
    }

    fun sidecar(server: ServerEntity, path: String): RangeSource? {
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        val siblingName = name.substringBeforeLast('.', name) + ".lrc"
        val sibling = when {
            "!/" in path -> path.substringBeforeLast('/') + "/" + siblingName
            server.type == ServerType.LOCAL -> File(File(path).parentFile, siblingName).path
            else -> path.substringBeforeLast('/', path.substringBeforeLast('\\', "")) + "/" + siblingName
        }
        return runCatching { source(server, sibling, sidecar = true) }.getOrNull()
    }

    // 후보 이름과 ZIP 가상 경로를 보존한다.
    fun folderArtwork(server: ServerEntity, path: String): ByteArray? {
        val parent = if (server.type == ServerType.LOCAL && "!/" !in path) {
            File(path).parent.orEmpty()
        } else ArtworkFiles.parent(path)
        for (item in ArtworkFiles.candidates(list(server, parent))) {
            val data = runCatching {
                val bytes = source(server, item.path, sidecar = true).open().use { it.readBytesBounded(8 * 1024 * 1024) }
                bytes.takeIf { ImageIO.read(it.inputStream()) != null }
            }.getOrNull()
            if (data != null) return data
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

private class LocalFileSource(private val file: File) : RangeSource {
    init { if (!file.isFile) throw FileNotFoundException(file.path) }
    override val length: Long get() = file.length()
    override fun open(offset: Long): InputStream {
        require(offset in 0..length) { "파일 읽기 범위를 벗어났습니다." }
        val input = FileInputStream(file)
        try {
            input.channel.position(offset)
            return input
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }
}
