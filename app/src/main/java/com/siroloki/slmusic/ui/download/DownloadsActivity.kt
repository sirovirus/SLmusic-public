package com.siroloki.slmusic.ui.download

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.recyclerview.widget.*
import androidx.recyclerview.widget.ListAdapter
import com.siroloki.slmusic.SLMusicApplication
import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.source.DownloadEntry
import com.siroloki.slmusic.service.DownloadService
import com.siroloki.slmusic.ui.common.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.sample

@OptIn(FlowPreview::class)
class DownloadsActivity : MusicActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); header("오프라인 저장")
        val usage = label(""); root.addRow(usage)
        root.addRow(button("모두 취소") { command("cancelAll", AudioTrack("", -1, "", "")) })
        val library = (application as SLMusicApplication).offline
        val adapter = DownloadAdapter { action, e ->
            if (action == "play") {
                val tracks = library.entries.value.filter { it.status == "완료" }.map { it.track }
                music?.playTracks(tracks, tracks.indexOf(e.track))
                startActivity(Intent(this, com.siroloki.slmusic.ui.player.PlayerActivity::class.java))
            } else command(action, e.track, e.folder)
        }
        root.addView(RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DownloadsActivity); this.adapter = adapter
            itemAnimator = null
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { library.entries.sample(500).collect { entries ->
            val used = withContext(Dispatchers.IO) { library.usedBytes() }
            usage.text = "사용 용량 ${sizeText(used)} · ${entries.count { it.status == "완료" }}곡\n앱 전용 저장소 · 앱 삭제 시 함께 삭제됩니다.${if (entries.isEmpty()) "\nNAS의 곡이나 폴더를 길게 눌러 저장하세요." else ""}"
            adapter.submitList(entries)
        } } }
    }
    private fun command(action: String, t: AudioTrack, folder: Boolean = false) {
        ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java).setAction(action)
            .putExtra("server", t.serverId).putExtra("path", t.path).putExtra("title", t.title).putExtra("folder", folder))
    }
}

// 2026-11-02: progress updates must not recreate every row in a large downloaded folder.
private class DownloadAdapter(private val action: (String, DownloadEntry) -> Unit) :
    ListAdapter<DownloadEntry, DownloadAdapter.Holder>(object : DiffUtil.ItemCallback<DownloadEntry>() {
        override fun areItemsTheSame(a: DownloadEntry, b: DownloadEntry) = a.track.key == b.track.key
        override fun areContentsTheSame(a: DownloadEntry, b: DownloadEntry) = a == b
    }) {
    class Holder(val row: LinearLayout, val title: TextView, val detail: TextView, val buttons: LinearLayout) : RecyclerView.ViewHolder(row) {
        var key = ""
        var status = ""
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        val title = context.label("", 16f).apply { maxLines = 2 }
        val detail = context.label("", 13f).apply { maxLines = 3 }
        val buttons = LinearLayout(context)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; layoutParams = RecyclerView.LayoutParams(-1, -2)
            addView(title); addView(detail); addView(buttons)
        }
        return Holder(row, title, detail, buttons)
    }
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val e = getItem(position); val context = holder.row.context
        val percent = if (e.total > 0) "${(e.bytes.toDouble() * 100 / e.total).toInt().coerceIn(0, 100)}%" else sizeText(e.bytes)
        holder.title.text = e.track.title
        holder.detail.text = "${e.status} · $percent${if (e.error.isEmpty()) "" else "\n${e.error}"}"
        if (holder.key == e.track.key && holder.status == e.status) return
        holder.key = e.track.key; holder.status = e.status
        val focused = holder.buttons.hasFocus()
        holder.buttons.removeAllViews()
        fun add(label: String, name: String) { holder.buttons.addView(context.button(label) { action(name, e) }) }
        when (e.status) {
            "완료" -> add("재생", "play")
            "대기", "다운로드 중", "폴더 탐색 중" -> add("취소", "cancel")
            else -> add("재시도", "download")
        }
        add("삭제", "delete")
        if (focused) holder.buttons.getChildAt(0)?.requestFocus()
    }
}
