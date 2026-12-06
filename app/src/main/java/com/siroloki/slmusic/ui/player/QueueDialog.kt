package com.siroloki.slmusic.ui.player

import android.content.Context
import android.content.res.Configuration
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.siroloki.slmusic.service.MusicPlaybackService
import com.siroloki.slmusic.ui.common.*

object QueueDialog {
    fun show(context: Context, music: MusicPlaybackService) {
        // 2026-11-01: queue actions inherit borderless controls and the dark source-list palette.
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(context.dp(12), 0, context.dp(12), context.dp(8)); setBackgroundColor(SURFACE) }
        val list = ListView(context).apply { choiceMode = ListView.CHOICE_MODE_SINGLE }
        var selected = music.queue.index.coerceAtLeast(0)
        fun refresh() {
            list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_single_choice, music.queue.tracks.mapIndexed { i, track -> "${if (i == music.queue.index) "▶ " else ""}${track.title}" })
            selected = selected.coerceIn(0, (music.queue.tracks.size - 1).coerceAtLeast(0)); list.setItemChecked(selected, true)
        }
        list.setOnItemClickListener { _, _, position, _ -> selected = position }
        // 2026-11-01: use the available display height and reserve room for dialog controls.
        val config = context.resources.configuration
        val tv = config.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION
        body.addView(list, LinearLayout.LayoutParams(-1, context.dp(queueListHeight(config.screenHeightDp, tv))))
        val actions = LinearLayout(context)
        actions.addView(context.button("선택 재생") { music.select(selected); refresh() }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(context.button("위로") { if (selected > 0) { music.move(selected, selected - 1); selected--; refresh() } }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(context.button("아래로") { if (selected < music.queue.tracks.lastIndex) { music.move(selected, selected + 1); selected++; refresh() } }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(context.button("제거") { music.remove(selected); refresh() }, LinearLayout.LayoutParams(0, -2, 1f)); body.addRow(actions)
        refresh(); AlertDialog.Builder(context).setTitle("재생 큐 · ${music.queue.tracks.size}곡").setView(body).setPositiveButton("닫기", null).show()
    }
}

internal fun queueListHeight(screenHeightDp: Int, tv: Boolean): Int =
    (screenHeightDp * if (tv) .60 else .45).toInt().coerceIn(80, maxOf(80, screenHeightDp - 180))
