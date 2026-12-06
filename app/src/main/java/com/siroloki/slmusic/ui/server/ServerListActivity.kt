package com.siroloki.slmusic.ui.server

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.appcompat.app.AlertDialog
import com.siroloki.slmusic.R
import com.siroloki.slmusic.data.db.AppDatabase
import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.service.MusicPlaybackService
import com.siroloki.slmusic.ui.common.*
import com.siroloki.slmusic.ui.browser.FileBrowserActivity
import com.siroloki.slmusic.ui.browser.MiniPlayerView
import com.siroloki.slmusic.ui.log.LogViewerActivity
import com.siroloki.slmusic.ui.player.PlayerActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

class ServerListActivity : MusicActivity() {
    private val model by lazy { ViewModelProvider(this)[ServerViewModel::class.java] }
    private lateinit var list: LinearLayout
    private lateinit var favorites: LinearLayout
    private val localPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) open(-1, "media://audio") else error(IllegalStateException("음악 접근 권한이 필요합니다. 폴더 선택으로도 열 수 있습니다.")) }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val folder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            lifecycleScope.launch { AppDatabase.get(this@ServerListActivity).servers().save(ServerEntity(name = androidx.documentfile.provider.DocumentFile.fromTreeUri(this@ServerListActivity, uri)?.name ?: "로컬 폴더", type = ServerType.LOCAL, host = "", port = 0, rootPath = uri.toString())) }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val top = header("SLmusic", false)
        top.addView(iconButton(R.drawable.ic_log, "접속 로그") { startActivity(Intent(this, LogViewerActivity::class.java)) })
        // 2026-11-02: persist online fallback independently of the existing volume control.
        top.addView(iconButton(R.drawable.ic_settings, "설정") {
            val prefs = com.siroloki.slmusic.data.prefs.PlayerPrefs(this)
            val volume = SeekBar(this).apply { max = 100; progress = prefs.volume; focus(this) }
            val online = androidx.appcompat.widget.SwitchCompat(this).apply {
                text = "온라인 가사"; isChecked = prefs.onlineLyrics; focus(this)
            }
            val settings = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addRow(label("앱 재생 음량")); addRow(volume); addRow(online)
                addRow(label("가사가 없으면 벅스 → 알송 → LRCLIB 순서로 검색합니다. 저장한 가사는 오프라인에서도 사용합니다.", 13f))
            }
            AlertDialog.Builder(this).setTitle("설정").setView(settings).setNegativeButton("취소", null)
                .setPositiveButton("적용") { _, _ ->
                    prefs.volume = volume.progress; music?.setVolume(volume.progress)
                    if (prefs.onlineLyrics != online.isChecked) {
                        prefs.onlineLyrics = online.isChecked; music?.setOnlineLyrics(online.isChecked)
                    }
                }.show()
        })
        // 2026-11-01: local and network sources share quiet icon rows and scroll together on small phones.
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { isFillViewport = true; addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(section("내 라이브러리"))
        content.addView(LibraryRow(this).apply { bind("오프라인 저장", "다운로드 목록 · 재시도 · 사용 용량", R.drawable.ic_folder) {
            startActivity(Intent(this@ServerListActivity, com.siroloki.slmusic.ui.download.DownloadsActivity::class.java))
        } })
        content.addView(LibraryRow(this).apply { bind("기기의 음악", "휴대폰에 저장된 모든 음악", R.drawable.ic_audio) {
            val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(this@ServerListActivity, permission) == PackageManager.PERMISSION_GRANTED) open(-1, "media://audio") else localPermission.launch(permission)
        } })
        content.addView(LibraryRow(this).apply { bind("폴더 열기", "로컬 폴더 · USB 저장소", R.drawable.ic_folder) { folder.launch(null) } })
        content.addView(section("즐겨찾기"))
        favorites = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; content.addView(favorites)
        val sources = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        sources.addView(section("음악 소스"), LinearLayout.LayoutParams(0, -2, 1f))
        sources.addView(iconButton(R.drawable.ic_add, "NAS 서버 추가") { ServerEditDialog.show(this, null) })
        content.addView(sources)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; content.addView(list)
        val mini = MiniPlayerView(this, { startActivity(Intent(this, PlayerActivity::class.java)) }, {
            music?.let { if (MusicPlaybackService.state.value.playing) it.pause() else it.resume() }
        }, { music?.next() })
        root.addRow(mini)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { MusicPlaybackService.state.collect { mini.update(it) } }
            launch { combine(model.favorites, model.servers) { entries, servers -> entries to servers }.collectLatest { (entries, servers) ->
                favorites.removeAllViews()
                if (entries.isEmpty()) favorites.addView(label("폴더를 길게 눌러 즐겨찾기에 추가하세요", 14f).apply { setTextColor(MUTED) })
                entries.forEach { entry ->
                    val sourceName = if (entry.serverId == MusicPlaybackService.LOCAL_ID) "내 음악" else servers.firstOrNull { it.id == entry.serverId }?.name ?: "삭제된 소스"
                    val row = LinearLayout(this@ServerListActivity).apply { gravity = Gravity.CENTER_VERTICAL }
                    row.addView(LibraryRow(this@ServerListActivity).apply {
                        bind(entry.name, "$sourceName · ${entry.path}", R.drawable.ic_folder) { openFavorite(entry) }
                        setOnLongClickListener { favoriteMenu(entry); true }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(iconButton(R.drawable.ic_edit, "${entry.name} 즐겨찾기 관리") { favoriteMenu(entry) })
                    favorites.addView(row)
                }
            } }
            launch { model.servers.collectLatest { servers ->
                val selected = currentFocus?.tag as? Long
                list.removeAllViews()
                if (servers.isEmpty()) list.addView(label("+ 버튼으로 NAS의 음악을 연결하세요", 14f).apply { setTextColor(MUTED) })
                servers.forEach { server ->
                    val row = LinearLayout(this@ServerListActivity).apply { gravity = Gravity.CENTER_VERTICAL }
                    val source = LibraryRow(this@ServerListActivity).apply {
                        bind(server.name, "${server.type} · ${if (server.type == ServerType.LOCAL) "로컬 폴더" else server.host + ":" + server.port}", if (server.type == ServerType.LOCAL) R.drawable.ic_folder else R.drawable.ic_server) {
                            open(server.id, server.rootPath.ifEmpty { if (server.type == ServerType.SMB) "" else "/" })
                        }; tag = server.id
                    }
                    row.addView(source, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(iconButton(R.drawable.ic_edit, "${server.name} 편집") { ServerEditDialog.show(this@ServerListActivity, server) })
                    list.addView(row); if (selected == server.id) source.requestFocus()
                }
            } }
        } }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            try { AppDatabase.get(this@ServerListActivity).favorites().removeOrphans() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error(e) }
        }
    }
    private fun openFavorite(entry: FolderFavorite) {
        lifecycleScope.launch {
            try {
                val db = AppDatabase.get(this@ServerListActivity)
                // 2026-11-02: recheck the live source rather than opening a stale/recreated source by name.
                if (entry.serverId != MusicPlaybackService.LOCAL_ID && db.servers().get(entry.serverId) == null) {
                    db.favorites().delete(entry.id)
                    Toast.makeText(this@ServerListActivity, "삭제된 소스의 즐겨찾기를 정리했습니다.", Toast.LENGTH_SHORT).show()
                } else open(entry.serverId, entry.path)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error(e) }
        }
    }
    private fun favoriteMenu(entry: FolderFavorite) {
        AlertDialog.Builder(this).setTitle(entry.name).setItems(arrayOf("이름 변경", "즐겨찾기 삭제")) { _, which ->
            if (which == 0) renameFavorite(entry) else lifecycleScope.launch {
                try { AppDatabase.get(this@ServerListActivity).favorites().delete(entry.id) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error(e) }
            }
        }.show()
    }
    private fun renameFavorite(entry: FolderFavorite) {
        val input = EditText(this).apply { setSingleLine(); setText(entry.name); selectAll() }
        val dialog = AlertDialog.Builder(this).setTitle("즐겨찾기 이름 변경").setView(input)
            .setNegativeButton("취소", null).setPositiveButton("저장", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isEmpty()) input.error = "이름을 입력해 주세요." else lifecycleScope.launch {
                    try { AppDatabase.get(this@ServerListActivity).favorites().rename(entry.id, name); dialog.dismiss() }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error(e) }
                }
            }
        }
        dialog.show()
    }
    private fun open(id: Long, path: String) { startActivity(Intent(this, FileBrowserActivity::class.java).putExtra("serverId", id).putExtra("path", path)) }
}
