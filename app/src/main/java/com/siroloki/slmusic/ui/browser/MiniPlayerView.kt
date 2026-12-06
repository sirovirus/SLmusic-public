package com.siroloki.slmusic.ui.browser

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.*
import coil.load
import com.siroloki.slmusic.R
import com.siroloki.slmusic.service.MusicPlaybackService
import com.siroloki.slmusic.ui.common.*

/** 2026-11-01: compact persistent transport with artwork and a thin progress indicator. */
class MiniPlayerView(context: Context, open: () -> Unit, toggle: () -> Unit, next: () -> Unit) : LinearLayout(context) {
    private val art = ImageView(context).apply { setImageResource(R.drawable.ic_album); scaleType = ImageView.ScaleType.CENTER_CROP; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val title = context.label("재생할 음악을 선택해 주세요", 14f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, 0) }
    private val artist = context.label("내 음악에서 시작하세요", 12f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(MUTED); setPadding(0, context.dp(4), 0, 0) }
    private val play = context.iconButton(R.drawable.ic_play, "재생", toggle)
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 10000; progressTintList = ColorStateList.valueOf(BLUE); progressBackgroundTintList = ColorStateList.valueOf(0x18ffffff); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val info = LinearLayout(context)
    private var artwork: String? = null
    init {
        orientation = VERTICAL; background = context.panel(); setPadding(context.dp(8), context.dp(4), context.dp(8), 0)
        val transport = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        info.apply {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = context.dp(64); focus(this)
            addView(art, LayoutParams(context.dp(44), context.dp(44)).apply { rightMargin = context.dp(12); leftMargin = context.dp(8) })
            addView(LinearLayout(context).apply { orientation = VERTICAL; addView(title); addView(artist) }, LayoutParams(0, -2, 1f))
            setOnClickListener { open() }
        }
        transport.addView(info, LayoutParams(0, -2, 1f)); transport.addView(play)
        transport.addView(context.iconButton(R.drawable.ic_next, "다음 곡", next))
        addView(transport); addView(progress, LayoutParams(-1, context.dp(3)))
    }
    fun update(state: MusicPlaybackService.State) {
        title.text = state.track?.title ?: "재생할 음악을 선택해 주세요"
        artist.text = state.artist.ifEmpty { if (state.track == null) "내 음악에서 시작하세요" else "${timeText(state.time)} · ${timeText(state.duration)}" }
        info.contentDescription = "${title.text} · 플레이어 열기"
        play.setImageResource(if (state.playing) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = if (state.playing) "일시정지" else "재생"
        progress.progress = if (state.duration > 0) (state.time * 10000 / state.duration).toInt().coerceIn(0, 10000) else 0
        if (artwork != state.artwork) { artwork = state.artwork; art.load(artwork) { placeholder(R.drawable.ic_album); error(R.drawable.ic_album) } }
    }
}
