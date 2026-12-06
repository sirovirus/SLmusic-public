package com.siroloki.slmusic.ui.player

import android.graphics.Color
import android.graphics.Typeface
import android.view.*
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.domain.lyrics.LyricsSynchronizer
import com.siroloki.slmusic.ui.common.*

class LyricsAdapter(private val seek: (String, LyricLine) -> Unit, private val syncToNow: (String, LyricLine) -> Unit) : RecyclerView.Adapter<LyricsAdapter.Holder>() {
    private var lines = emptyList<LyricLine>()
    private var songKey = ""
    private var offsetMs = 0L
    var active = -1; private set
    class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
    fun submit(value: List<LyricLine>, offset: Long, key: String) {
        if (value == lines && offset == offsetMs && key == songKey) return
        if (value != lines || key != songKey) active = -1
        lines = value; offsetMs = offset; songKey = key; notifyDataSetChanged()
    }
    fun highlight(index: Int): Boolean {
        if (active == index) return false
        val old = active; active = index
        if (old in lines.indices) notifyItemChanged(old)
        if (index in lines.indices) notifyItemChanged(index)
        return true
    }
    override fun getItemCount() = lines.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(parent.context.label("", 20f).apply {
        // 2026-11-01: lyrics remain typographic, with the shared circular TV focus indication.
        gravity = Gravity.CENTER; minHeight = context.dp(56); focus(this, true)
        layoutParams = RecyclerView.LayoutParams(-1, -2).apply { setMargins(4, 4, 4, 4) }
    })
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val line = lines[position]
        val boundKey = songKey
        holder.text.apply {
            text = line.text.ifBlank { "♪" }; setTextColor(if (position == active) Color.WHITE else MUTED)
            textSize = if (position == active) 23f else 19f
            setTypeface(null, if (position == active) Typeface.BOLD else Typeface.NORMAL)
            contentDescription = "${line.text}${if (line.timeMs >= 0) " · ${timeText(LyricsSynchronizer.seekTime(line, offsetMs) ?: 0)}로 이동 · 길게 눌러 현재 재생 위치에 맞추기" else ""}"
            // 2026-11-02: long press consumes the gesture so syncing never also seeks.
            setOnLongClickListener { if (line.timeMs >= 0) { syncToNow(boundKey, line); true } else false }
            setOnClickListener { if (line.timeMs >= 0) seek(boundKey, line) }
        }
    }
}
