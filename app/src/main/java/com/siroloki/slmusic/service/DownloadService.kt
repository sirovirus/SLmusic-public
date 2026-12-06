package com.siroloki.slmusic.service

import android.app.*
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.siroloki.slmusic.R
import com.siroloki.slmusic.SLMusicApplication
import com.siroloki.slmusic.data.db.AppDatabase
import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.data.source.DownloadEntry
import com.siroloki.slmusic.data.source.DownloadTasks
import com.siroloki.slmusic.ui.download.DownloadsActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

// 2026-11-02: user-initiated transfers continue when the browser leaves the foreground.
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error ->
        com.siroloki.slmusic.data.log.AppLog.w("Download", "저장소 작업 실패", error)
    })
    private val slots = Semaphore(1)
    private val tasks = DownloadTasks()
    private val streams = ConcurrentHashMap<String, InputStream>()
    private val app get() = application as SLMusicApplication
    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("downloads", "오프라인 저장", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        notifyProgress("다운로드 준비 중")
        val path = intent?.getStringExtra("path").orEmpty()
        val id = intent?.getLongExtra("server", -1) ?: -1
        val key = "$id|$path"
        when (intent?.action) {
            "cancelAll" -> tasks.keys.forEach(::cancel)
            "cancel", "delete" -> {
                tasks.beginOperation(key)
                val old = tasks.job(key); cancel(key)
                scope.launch {
                    try {
                        old?.join()
                        if (intent.action == "delete") withContext(Dispatchers.IO) { app.offline.delete(track(intent)) }
                        else app.offline.entries.value.firstOrNull { it.track.key == key && it.status != "완료" }
                            ?.let { app.offline.update(it.copy(status = "취소", bytes = 0)) }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { android.widget.Toast.makeText(this@DownloadService, "저장 파일 처리 실패 · 오류·로그를 확인하세요.", android.widget.Toast.LENGTH_LONG).show(); throw e }
                    finally { tasks.endOperation(key); finishIfIdle() }
                }
            }
            else -> if (id > 0 && !tasks.contains(key)) {
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val server = withContext(Dispatchers.IO) { AppDatabase.get(this@DownloadService).servers().get(id) }
                            ?: error("서버가 삭제되었습니다.")
                        if (intent?.getBooleanExtra("folder", false) == true) {
                            withContext(Dispatchers.IO) { app.offline.update(DownloadEntry(track(intent), "폴더 탐색 중", folder = true)) }
                            val seen = mutableSetOf<String>()
                            suspend fun visit(folder: String, depth: Int) {
                                ensureActive(); check(depth <= 64 && seen.size < 10000) { "폴더 탐색 한도 초과" }
                                if (!seen.add(folder)) return
                                val items = withContext(Dispatchers.IO) { app.sources.list(server, folder) }
                                for (item in items) {
                                    ensureActive(); yield()
                                    if (item.isDirectory) visit(item.path, depth + 1)
                                    else if (item.isAudio) enqueue(AudioTrack("$id|${item.path}", id, item.path, item.name), server, key)
                                }
                            }
                            visit(path, 0)
                            withContext(Dispatchers.IO) { app.offline.delete(track(intent)) }
                        } else transfer(track(intent!!), server)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        app.offline.update(DownloadEntry(track(intent!!), "실패", error = com.siroloki.slmusic.data.log.AppLog.redact(e.message ?: "저장 실패"), folder = intent.getBooleanExtra("folder", false)))
                    } finally {
                        try {
                            if (!isActive && intent?.getBooleanExtra("folder", false) == true) withContext(NonCancellable + Dispatchers.IO) {
                                app.offline.entries.value.firstOrNull { it.track.key == key && it.folder }
                                    ?.let { app.offline.update(it.copy(status = "취소")) }
                            }
                        } finally { tasks.finish(key); finishIfIdle() }
                    }
                }
                tasks.register(key, job); job.start()
            }
        }
        finishIfIdle()
        return START_NOT_STICKY
    }
    private fun track(intent: Intent) = AudioTrack("${intent.getLongExtra("server", -1)}|${intent.getStringExtra("path").orEmpty()}",
        intent.getLongExtra("server", -1), intent.getStringExtra("path").orEmpty(), intent.getStringExtra("title").orEmpty())
    private fun enqueue(t: AudioTrack, server: ServerEntity, parent: String) {
        if (tasks.contains(t.key) || app.offline.local(t) != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { transfer(t, server) }
            finally { tasks.finish(t.key); finishIfIdle() }
        }
        tasks.register(t.key, job, parent); job.start()
    }
    private suspend fun transfer(t: AudioTrack, server: ServerEntity) {
        val transferJob = currentCoroutineContext().job
        try {
            withContext(Dispatchers.IO) { app.offline.update(DownloadEntry(t)) }
            slots.withPermit {
                notifyProgress(t.title)
                withContext(Dispatchers.IO) {
                    app.offline.download(t, app.sources.source(server, t.path), { !transferJob.isActive }) {
                        if (it == null) streams.remove(t.key) else { streams[t.key] = it; if (!transferJob.isActive) it.close() }
                    }
                }
            }
        } finally {
            if (!transferJob.isActive) withContext(NonCancellable + Dispatchers.IO) {
                app.offline.entries.value.firstOrNull { it.track.key == t.key && it.status != "완료" }
                    ?.let { app.offline.update(it.copy(status = "취소", bytes = 0)) }
            }
        }
    }
    private fun cancel(key: String) {
        tasks.cancel(key) { target -> streams.remove(target)?.let { CoroutineScope(Dispatchers.IO).launch { runCatching { it.close() } } } }
    }
    private fun notifyProgress(text: String) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, DownloadsActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 0, Intent(this, DownloadService::class.java).setAction("cancelAll"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, "downloads").setSmallIcon(R.drawable.ic_music)
            .setContentTitle("오프라인 저장").setContentText(text).setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "모두 취소", cancel).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(8, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(8, notification)
    }
    private fun finishIfIdle() { if (tasks.idle) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
    override fun onTimeout(startId: Int, fgsType: Int) { tasks.keys.forEach(::cancel); stopSelf() }
    override fun onDestroy() { tasks.keys.forEach(::cancel); scope.cancel(); super.onDestroy() }
}
