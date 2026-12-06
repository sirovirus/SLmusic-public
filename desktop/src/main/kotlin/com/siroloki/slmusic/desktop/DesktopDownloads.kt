package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.source.DownloadEntry
import com.siroloki.slmusic.data.source.DownloadTasks
import com.siroloki.slmusic.data.source.RangeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import javax.swing.SwingUtilities

/** DownloadTasks is confined to Swing; all storage/network work runs on IO. */
class DesktopDownloads(
    val storage: DesktopOfflineStorage,
    private val serverFor: (Long) -> ServerEntity?,
    private val list: (ServerEntity, String) -> List<MediaItem>,
    private val source: (ServerEntity, String) -> RangeSource,
    private val onError: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing + CoroutineExceptionHandler { _, _ ->
        onError("다운로드 상태를 저장하지 못했습니다. 저장 폴더 권한과 공간을 확인해 주세요.")
    })
    private val tasks = DownloadTasks()
    private val streams = ConcurrentHashMap<String, InputStream>()
    private val slots = Semaphore(1)
    private var closing = false
    val idle: Boolean get() { checkUi(); return tasks.idle }
    private fun checkUi() = check(SwingUtilities.isEventDispatchThread()) { "다운로드 명령은 Swing에서 실행해야 합니다." }

    fun enqueue(track: AudioTrack, folder: Boolean = false, parent: String? = null): Job? {
        checkUi()
        if (closing || tasks.contains(track.key)) return null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val complete = withContext(Dispatchers.IO) { !folder && storage.local(track) != null }
                if (complete) return@launch
                val server = serverFor(track.serverId) ?: error("서버 없음")
                if (folder) {
                    withContext(Dispatchers.IO) { storage.update(DownloadEntry(track, "폴더 탐색 중", folder = true)) }
                    val seen = mutableSetOf<String>()
                    suspend fun visit(path: String, depth: Int) {
                        currentCoroutineContext().ensureActive()
                        check(depth <= 64 && seen.size < 10_000) { "폴더 탐색 한도 초과" }
                        if (!seen.add(path)) return
                        val items = withContext(Dispatchers.IO) { list(server, path) }
                        for (item in items) {
                            yield()
                            if (item.isDirectory) visit(item.path, depth + 1)
                            else if (item.isAudio) enqueue(AudioTrack("${server.id}|${item.path}", server.id, item.path, item.name), parent = track.key)
                            // Android parity: ZIP files are entered explicitly, not recursively expanded here.
                        }
                    }
                    visit(track.path, 0)
                    withContext(Dispatchers.IO) { storage.delete(track) }
                } else transfer(track, server)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                withContext(NonCancellable + Dispatchers.IO) {
                    storage.update(DownloadEntry(track, "실패", error = "저장 실패 · 서버 연결과 저장 공간을 확인해 주세요.", folder = folder))
                }
                onError("오프라인 저장 실패 · 서버 연결과 저장 공간을 확인해 주세요.")
            } finally {
                try {
                    if (!isActive) withContext(NonCancellable + Dispatchers.IO) {
                        storage.entries.value.firstOrNull { it.track.key == track.key && it.status != "완료" }
                            ?.let { storage.update(it.copy(status = "취소", bytes = 0, error = "")) }
                    }
                } catch (_: Exception) { onError("다운로드 상태를 저장하지 못했습니다. 원본 목록을 보존했습니다.") }
                finally { tasks.finish(track.key) }
            }
        }
        tasks.register(track.key, job, parent)
        // A coroutine cancelled before its body starts never reaches that body's finally block.
        job.invokeOnCompletion {
            SwingUtilities.invokeLater { if (tasks.job(track.key) === job) tasks.finish(track.key) }
        }
        job.start()
        return job
    }

    private suspend fun transfer(track: AudioTrack, server: ServerEntity) {
        val job = currentCoroutineContext().job
        withContext(Dispatchers.IO) { storage.update(DownloadEntry(track)) }
        slots.withPermit {
            withContext(Dispatchers.IO) {
                storage.download(track, source(server, track.path), { !job.isActive }) { input ->
                    if (input == null) streams.remove(track.key)
                    else { streams[track.key] = input; if (!job.isActive) input.close() }
                }
            }
        }
    }

    private fun cancelTask(key: String) = tasks.cancel(key) { target ->
        streams.remove(target)?.let { input -> scope.launch(Dispatchers.IO) { runCatching { input.close() } } }
    }

    fun cancelAll() { checkUi(); tasks.keys.forEach(::cancelTask) }

    /** The operation barrier outlives the old job; a fast retry cannot overtake its final registry write. */
    fun change(track: AudioTrack, delete: Boolean): Job? {
        checkUi()
        if (closing) return null
        tasks.beginOperation(track.key)
        val old = tasks.job(track.key)
        cancelTask(track.key)
        return scope.launch {
            try {
                old?.join()
                withContext(Dispatchers.IO) {
                    if (delete) storage.delete(track)
                    else storage.entries.value.firstOrNull { it.track.key == track.key && it.status != "완료" }
                        ?.let { storage.update(it.copy(status = "취소", bytes = 0, error = "")) }
                }
            } catch (_: Exception) {
                onError(if (delete) "삭제하지 못했습니다. 재생·읽기 중인 곡은 다른 곡을 선택한 뒤 삭제해 주세요." else "취소 상태를 저장하지 못했습니다.")
            } finally { tasks.endOperation(track.key) }
        }
    }

    suspend fun awaitIdle() {
        checkUi()
        while (!tasks.idle) delay(10)
    }

    /** Called on Swing, suspends rather than blocking EDT while transfer cleanup finishes. */
    suspend fun shutdown() {
        checkUi()
        closing = true
        cancelAll()
        awaitIdle()
        val children = scope.coroutineContext.job.children.toList()
        children.joinAll()
        scope.cancel()
    }
}
