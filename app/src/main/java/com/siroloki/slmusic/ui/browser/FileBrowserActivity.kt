package com.siroloki.slmusic.ui.browser

import android.content.Intent
import android.os.Bundle
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.*
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.siroloki.slmusic.data.db.AppDatabase
import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.service.MusicPlaybackService
import com.siroloki.slmusic.ui.common.*
import com.siroloki.slmusic.ui.player.PlayerActivity
import com.siroloki.slmusic.R
import kotlinx.coroutines.*
import java.util.Locale

class FileBrowserActivity : MusicActivity() {
    private lateinit var server: ServerEntity
    private lateinit var navigation: BrowserNavigation
    private lateinit var crumbs: LinearLayout
    private lateinit var status: TextView
    private lateinit var mini: MiniPlayerView
    private lateinit var files: FileAdapter
    private lateinit var recycler: RecyclerView
    private var items = emptyList<MediaItem>()
    private var sort = BrowserNavigation.Sort.NAME
    private var loading: Job? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); header("파일").addView(button("오류·로그") {
            startActivity(Intent(this, com.siroloki.slmusic.ui.log.LogViewerActivity::class.java))
        })
        crumbs = LinearLayout(this)
        root.addRow(HorizontalScrollView(this).apply { addView(crumbs) })
        val controls = LinearLayout(this)
        controls.gravity = android.view.Gravity.CENTER_VERTICAL
        controls.addView(button("폴더 전체 재생") { play(BrowserNavigation.audio(items).firstOrNull()) }.apply {
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_play, 0, 0, 0); compoundDrawablePadding = dp(8); gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        controls.addView(iconButton(R.drawable.ic_sort, "정렬") { AlertDialog.Builder(this).setTitle("정렬").setSingleChoiceItems(arrayOf("이름", "날짜 (최신)", "크기 (큰 순)"), sort.ordinal) { d, which -> sort = BrowserNavigation.Sort.entries[which]; showItems(); d.dismiss() }.show() })
        val downloadFolder = iconButton(android.R.drawable.stat_sys_download, "현재 폴더 오프라인 저장") {
            if (::navigation.isInitialized) download(navigation.path, navigation.crumbs.last().second, true)
        }.apply { visibility = android.view.View.GONE }
        controls.addView(downloadFolder)
        controls.addView(iconButton(R.drawable.ic_refresh, "새로고침") { load() }); root.addRow(controls)
        status = label("불러오는 중…", 14f); root.addRow(status)
        files = FileAdapter(click = { item ->
            when {
                item.isDirectory -> { navigation.enter(item.path, item.name); load() }
                item.isZip -> { navigation.enter(item.path + "!/", item.name); load() }
                item.isAudio -> play(item)
            }
        }, longClick = longClick@ { item ->
            if (!item.isDirectory && server.type == ServerType.LOCAL) return@longClick
            val canDownload = server.type != ServerType.LOCAL && (item.isDirectory || item.isAudio)
            val actions = if (canDownload && item.isDirectory) arrayOf("오프라인 저장", "즐겨찾기에 추가")
                else if (canDownload) arrayOf("오프라인 저장") else arrayOf("즐겨찾기에 추가")
            AlertDialog.Builder(this).setTitle(item.name).setItems(actions) { _, which ->
                if (canDownload && which == 0) {
                    download(item.path, item.name, item.isDirectory)
                    return@setItems
                }
                lifecycleScope.launch {
                    try {
                        val result = AppDatabase.get(this@FileBrowserActivity).favorites().add(
                            FolderFavorite(serverId = server.id, path = item.path, name = item.name)
                        )
                        Toast.makeText(this@FileBrowserActivity, when (result) {
                            0L -> "소스가 삭제되었습니다."
                            -1L -> "이미 즐겨찾기에 있습니다."
                            else -> "즐겨찾기에 추가했습니다."
                        }, Toast.LENGTH_SHORT).show()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error(e) }
                }
            }.show()
        })
        recycler = RecyclerView(this).apply { layoutManager = LinearLayoutManager(this@FileBrowserActivity); adapter = files }
        root.addView(recycler, LinearLayout.LayoutParams(-1, 0, 1f))
        mini = MiniPlayerView(this, { startActivity(Intent(this, PlayerActivity::class.java)) }, { music?.let { if (MusicPlaybackService.state.value.playing) it.pause() else it.resume() } }, { music?.next() })
        root.addRow(mini)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { MusicPlaybackService.state.collect { mini.update(it) } } }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() { if (::navigation.isInitialized && navigation.back()) load() else finish() } })
        lifecycleScope.launch {
            try {
                val id = intent.getLongExtra("serverId", MusicPlaybackService.LOCAL_ID)
                server = withContext(Dispatchers.IO) { if (id == MusicPlaybackService.LOCAL_ID) ServerEntity(id = id, name = "내 음악", type = ServerType.LOCAL, host = "", port = 0) else AppDatabase.get(this@FileBrowserActivity).servers().get(id) ?: error("소스가 삭제되었습니다.") }
                downloadFolder.visibility = if (server.type == ServerType.LOCAL) android.view.View.GONE else android.view.View.VISIBLE
                navigation = BrowserNavigation(intent.getStringExtra("path") ?: server.rootPath, server.name)
                val paths = savedInstanceState?.getStringArrayList("paths")
                val titles = savedInstanceState?.getStringArrayList("titles")
                if (paths != null && titles != null) paths.indices.drop(1).forEach { navigation.enter(paths[it], titles[it]) }
                sort = BrowserNavigation.Sort.entries[savedInstanceState?.getInt("sort") ?: 0]
                load()
            } catch (e: Exception) { status.text = "소스를 열 수 없습니다."; error(e) }
        }
    }
    private fun load() {
        if (!::navigation.isInitialized) return
        loading?.cancel(); val path = navigation.path
        crumbs.removeAllViews()
        navigation.crumbs.forEachIndexed { index, (_, title) ->
            if (index > 0) crumbs.addView(label("/", 14f).apply { setTextColor(MUTED) })
            crumbs.addView(button(title) { navigation.go(index); load() }.apply {
                setTextColor(if (index == navigation.crumbs.lastIndex) android.graphics.Color.WHITE else MUTED)
                maxLines = 1; maxWidth = dp(260); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
        }
        status.text = "불러오는 중…"; files.update(emptyList(), emptySet())
        loading = lifecycleScope.launch {
            try {
                val started = System.nanoTime()
                val result = withContext(Dispatchers.IO) { sources.list(server, path) }
                ensureActive(); items = result; showItems()
                AppLog.i("Browser", "${server.type} 목록 ${items.size}개 · ${(System.nanoTime() - started) / 1_000_000}ms")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status.text = "접속 실패 · 새로고침으로 재시도"; AppLog.w("Browser", "목록 읽기 실패", e); error(e, server) { server = it; load() } }
        }
    }
    private fun showItems() {
        items = BrowserNavigation.sorted(items, sort)
        files.update(items, BrowserNavigation.lyricStems(items))
        status.text = if (items.isEmpty()) "비어 있는 폴더입니다." else "${items.size}개 항목 · 음악 ${BrowserNavigation.audio(items).size}곡"
    }
    private fun play(item: MediaItem?) {
        if (item == null) return
        val service = music ?: return
        val audio = BrowserNavigation.audio(items)
        service.playTracks(audio.map { AudioTrack("${server.id}|${it.path}", server.id, it.path, it.name) }, audio.indexOf(item).coerceAtLeast(0))
        startActivity(Intent(this, PlayerActivity::class.java))
    }
    private fun download(path: String, title: String, folder: Boolean) {
        if (!::server.isInitialized || server.type == ServerType.LOCAL) return
        androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, com.siroloki.slmusic.service.DownloadService::class.java)
            .putExtra("server", server.id).putExtra("path", path).putExtra("title", title).putExtra("folder", folder))
        startActivity(Intent(this, com.siroloki.slmusic.ui.download.DownloadsActivity::class.java))
    }
    override fun onSaveInstanceState(out: Bundle) {
        if (::navigation.isInitialized) { out.putStringArrayList("paths", ArrayList(navigation.crumbs.map { it.first })); out.putStringArrayList("titles", ArrayList(navigation.crumbs.map { it.second })); out.putInt("sort", sort.ordinal) }
        super.onSaveInstanceState(out)
    }
}

class FileAdapter(private val click: (MediaItem) -> Unit, private val longClick: (MediaItem) -> Unit) : RecyclerView.Adapter<FileAdapter.Holder>() {
    private var items = emptyList<MediaItem>()
    private var lyrics = emptySet<String>()
    class Holder(val row: LibraryRow) : RecyclerView.ViewHolder(row)
    fun update(values: List<MediaItem>, stems: Set<String>) { items = values; lyrics = stems; notifyDataSetChanged() }
    override fun getItemCount() = items.size
    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder = Holder(LibraryRow(parent.context).apply {
        layoutParams = RecyclerView.LayoutParams(-1, -2)
    })
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val badge = when { item.isDirectory -> "폴더"; item.isZip -> "ZIP 아카이브"; item.isAudio -> MediaItem.extension(item.name).uppercase(Locale.ROOT); item.isLyric -> "가사 LRC"; else -> "파일" }
        val lrc = if (item.isAudio && item.name.substringBeforeLast('.').lowercase(Locale.ROOT) in lyrics) " · 가사" else ""
        val icon = when { item.isDirectory || item.isZip -> R.drawable.ic_folder; item.isAudio -> R.drawable.ic_audio; else -> R.drawable.ic_file }
        holder.row.bind(item.name, "$badge${if (item.isDirectory) "" else " · ${sizeText(item.size)}"}$lrc", icon) { click(item) }
        // 2026-11-02: reset recycled listeners so audio/file rows cannot inherit a folder action.
        holder.row.setOnLongClickListener(if (item.isDirectory || item.isAudio) android.view.View.OnLongClickListener { longClick(item); true } else null)
        holder.row.isLongClickable = item.isDirectory || item.isAudio
    }
}
