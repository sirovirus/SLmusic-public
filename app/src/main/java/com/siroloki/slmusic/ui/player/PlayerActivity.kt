package com.siroloki.slmusic.ui.player

import android.content.res.Configuration
import android.os.Bundle
import android.view.*
import android.widget.*
import androidx.lifecycle.*
import androidx.recyclerview.widget.*
import coil.load
import com.siroloki.slmusic.R
import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.domain.lyrics.LyricsSynchronizer
import com.siroloki.slmusic.domain.lyrics.LyricsResult
import com.siroloki.slmusic.domain.lyrics.lyricsStatusText
import com.siroloki.slmusic.domain.player.EqPreset
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.siroloki.slmusic.service.MusicPlaybackService
import com.siroloki.slmusic.ui.common.*
import com.siroloki.slmusic.ui.browser.MiniPlayerView
import kotlinx.coroutines.launch

class PlayerActivity : MusicActivity() {
    private lateinit var title: TextView
    private lateinit var detail: TextView
    private lateinit var elapsed: TextView
    private lateinit var play: ImageButton
    private lateinit var repeat: ImageButton
    private lateinit var shuffle: ImageButton
    private lateinit var seek: SeekBar
    private lateinit var art: ImageView
    private lateinit var lyricStatus: TextView
    private lateinit var lyricList: RecyclerView
    private lateinit var lyrics: LyricsAdapter
    private lateinit var syncControls: LinearLayout
    private lateinit var syncOffset: TextView
    private var seeking = false
    private var artwork: String? = null
    private var artworkData: ByteArray? = null
    private var lastError: String? = null
    private var showingLyrics = false
    private var lyricMini: MiniPlayerView? = null
    private lateinit var eqStatus: TextView
    private val eqChips = mutableMapOf<EqPreset, Chip>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); val top = header("재생 중")
        top.addView(button("오류·로그") { startActivity(android.content.Intent(this, com.siroloki.slmusic.ui.log.LogViewerActivity::class.java)) })
        // 2026-11-02: presets stay visible in artwork and lyrics modes; sliders require Advanced.
        val chips = ChipGroup(this).apply { isSingleLine = true; isSingleSelection = true }
        EqPreset.oneTouch.forEach { preset ->
            val chip = Chip(this).apply {
                id = View.generateViewId(); text = preset.label; isCheckable = true
                setEnsureMinTouchTargetSize(true)
                setOnClickListener { isChecked = true; music?.selectEq(preset) }
            }
            eqChips[preset] = chip; chips.addView(chip)
        }
        val eqScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
        val eqOptions = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        eqStatus = label("원음(끔)", 12f).apply { setTextColor(MUTED); maxLines = 2 }
        eqOptions.addView(eqStatus, LinearLayout.LayoutParams(0, -2, 1f))
        eqOptions.addView(button("EQ 설정") { showEqSettings() })
        val television = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION
        val wide = television || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (!wide) { root.addRow(eqScroll); root.addRow(eqOptions) }
        val body = LinearLayout(this).apply { orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // 2026-11-02: landscape EQ uses the lyrics column to preserve transport button height.
        if (wide) { right.addRow(eqScroll); right.addRow(eqOptions) }
        if (wide) { body.addView(left, LinearLayout.LayoutParams(0, -1, .48f)); body.addView(right, LinearLayout.LayoutParams(0, -1, .52f)) }
        else { body.addView(left, LinearLayout.LayoutParams(-1, 0, 1f)); body.addView(right, LinearLayout.LayoutParams(-1, 0, 1f)) }
        // 2026-11-01: artwork uses remaining height; transport never scrolls off-screen on phone/TV.
        art = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setImageResource(R.drawable.ic_album); contentDescription = "앨범아트" }
        // 2026-11-02: clip the sliding image inside its own touch surface, above seek/transport.
        val artworkSurface = object : FrameLayout(this) {
            override fun performClick(): Boolean = super.performClick()
        }.apply {
            clipChildren = true; addView(art, FrameLayout.LayoutParams(-1, -1))
            contentDescription = "앨범아트 · 왼쪽: 다음 곡 · 오른쪽: 이전 곡"
        }
        artworkSurface.setOnTouchListener(ArtworkSwipe(artworkSurface, art,
            { music != null && MusicPlaybackService.state.value.track != null },
            { next -> if (next) music?.next() else music?.previousTrack() }))
        left.addView(artworkSurface, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })
        title = label("음악을 선택해 주세요", if (television) 24f else 21f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(12), dp(4), dp(12), dp(4)); setTypeface(null, android.graphics.Typeface.BOLD); gravity = Gravity.CENTER }; left.addRow(title)
        detail = label("", 13f).apply { setTextColor(MUTED); gravity = Gravity.CENTER; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(12), dp(2), dp(12), dp(2)) }; left.addRow(detail)
        seek = SeekBar(this).apply { max = 10000; progressTintList = android.content.res.ColorStateList.valueOf(BLUE); thumbTintList = android.content.res.ColorStateList.valueOf(BLUE); contentDescription = "재생 위치"; focus(this, true) }; left.addRow(seek)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { seeking = true }
            override fun onStopTrackingTouch(bar: SeekBar) { music?.seek(MusicPlaybackService.state.value.duration * bar.progress / 10000); seeking = false }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) { if (fromUser && !seeking) music?.seek(MusicPlaybackService.state.value.duration * progress / 10000) }
        })
        elapsed = label("0:00 / 0:00", 12f).apply { setTextColor(MUTED); gravity = Gravity.CENTER; setPadding(dp(12), dp(2), dp(12), dp(2)) }; left.addRow(elapsed)
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        controls.addView(iconButton(R.drawable.ic_replay_10, "10초 뒤로") { music?.seek(MusicPlaybackService.state.value.time - 10000) })
        controls.addView(iconButton(R.drawable.ic_previous, "이전 곡") { music?.previous() })
        play = iconButton(R.drawable.ic_play, "재생") { music?.let { if (MusicPlaybackService.state.value.playing) it.pause() else it.resume() } }
        controls.addView(play, LinearLayout.LayoutParams(dp(64), dp(64)))
        controls.addView(iconButton(R.drawable.ic_next, "다음 곡") { music?.next() })
        controls.addView(iconButton(R.drawable.ic_forward_10, "10초 앞으로") { music?.seek(MusicPlaybackService.state.value.time + 10000) }); left.addRow(controls)
        val modes = LinearLayout(this).apply { gravity = Gravity.CENTER }
        shuffle = iconButton(R.drawable.ic_shuffle, "셔플 꺼짐") { music?.toggleShuffle(); updateModes() }
        repeat = iconButton(R.drawable.ic_repeat, "반복 꺼짐") { music?.cycleRepeat(); updateModes() }
        modes.addView(shuffle); modes.addView(repeat); modes.addView(iconButton(R.drawable.ic_queue, "재생 큐") { music?.let { QueueDialog.show(this, it) } }); left.addRow(modes)
        lyricStatus = label("가사", 12f).apply { setTextColor(MUTED) }; right.addRow(lyricStatus)
        right.addRow(LinearLayout(this).apply {
            addView(button("다시 찾기") { music?.findLyrics() })
            addView(button("수동 검색") { showLyricsSearch() })
        })
        syncControls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        syncControls.addView(button("−0.5초") { music?.adjustLyricOffset(-500) }.apply { contentDescription = "가사를 0.5초 빠르게" })
        syncOffset = label("0.0초", 13f).apply { gravity = Gravity.CENTER; setTextColor(MUTED) }
        syncControls.addView(syncOffset, LinearLayout.LayoutParams(0, -2, 1f))
        syncControls.addView(button("+0.5초") { music?.adjustLyricOffset(500) }.apply { contentDescription = "가사를 0.5초 늦게" })
        right.addRow(syncControls)
        lyrics = LyricsAdapter({ key, line -> music?.seekLyric(key, line) },
            { key, line -> music?.syncLyricToNow(key, line) })
        lyricList = RecyclerView(this).apply { layoutManager = LinearLayoutManager(this@PlayerActivity); adapter = lyrics; clipToPadding = false; setPadding(0, dp(16), 0, dp(16)) }
        right.addView(lyricList, LinearLayout.LayoutParams(-1, 0, 1f))
        if (wide) play.nextFocusRightId = lyricList.id.takeIf { it != View.NO_ID } ?: View.generateViewId().also { lyricList.id = it }
        else {
            showingLyrics = savedInstanceState?.getBoolean("showingLyrics") ?: false
            val tabs = iconButton(R.drawable.ic_subtitles, "가사 보기") {}
            fun showLyrics(show: Boolean) {
                showingLyrics = show; left.visibility = if (show) View.GONE else View.VISIBLE; right.visibility = if (show) View.VISIBLE else View.GONE
                tabs.setImageResource(if (show) R.drawable.ic_audio else R.drawable.ic_subtitles)
                tabs.contentDescription = if (show) "앨범아트 보기" else "가사 보기"
                // 2026-11-02: a hidden RecyclerView may have missed the last highlight scroll.
                if (show) lyricList.post {
                    if (showingLyrics && lyrics.active >= 0)
                        (lyricList.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(lyrics.active, lyricList.height / 2)
                }
            }
            tabs.setOnClickListener { showLyrics(!showingLyrics) }; top.addView(tabs)
            lyricMini = MiniPlayerView(this, { showLyrics(false) }, { music?.let { if (MusicPlaybackService.state.value.playing) it.pause() else it.resume() } }, { music?.next() })
            right.addRow(lyricMini!!); showLyrics(showingLyrics)
        }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { MusicPlaybackService.state.collect { render(it) } } }
    }
    override fun connected() { updateModes() }
    private fun updateModes() { music?.queue?.let {
        shuffle.contentDescription = "셔플 ${if (it.shuffle) "켜짐" else "꺼짐"}"
        shuffle.imageTintList = android.content.res.ColorStateList.valueOf(if (it.shuffle) BLUE else MUTED)
        repeat.setImageResource(if (it.repeat.name == "ONE") R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        repeat.contentDescription = "반복 ${when (it.repeat.name) { "ONE" -> "한 곡"; "ALL" -> "전체"; else -> "꺼짐" }}"
        repeat.imageTintList = android.content.res.ColorStateList.valueOf(if (it.repeat.name == "OFF") MUTED else BLUE)
    } }
    private fun render(state: MusicPlaybackService.State) {
        eqChips.forEach { (preset, chip) -> chip.isChecked = state.eq.preset == preset }
        eqStatus.text = "${if (state.eq.enabled) state.eq.preset.label + " · " else ""}${state.eqStatus}${if (state.eqRememberTracks) " · 곡별 기억" else ""}"
        lyricMini?.update(state)
        title.text = state.track?.title ?: "음악을 선택해 주세요"
        detail.text = listOfNotNull(state.audioInfo.ifEmpty { state.track?.title?.let { MediaItem.extension(it).uppercase() }.orEmpty() }, state.artist.takeIf { it.isNotEmpty() }, state.album.takeIf { it.isNotEmpty() }).joinToString(" · ")
        elapsed.text = "${timeText(state.time)} / ${timeText(state.duration)}${if (state.loading) " · 불러오는 중…" else ""}"
        play.setImageResource(if (state.playing) R.drawable.ic_pause else R.drawable.ic_play)
        play.contentDescription = if (state.playing) "일시정지" else "재생"
        if (!seeking) seek.progress = if (state.duration > 0) (state.time * 10000 / state.duration).toInt().coerceIn(0, 10000) else 0
        if (artwork != state.artwork || artworkData !== state.artworkData) {
            artwork = state.artwork; artworkData = state.artworkData
            art.load(artworkData ?: artwork) { placeholder(R.drawable.ic_album); error(R.drawable.ic_album) }
        }
        lyrics.submit(state.lyrics, state.lyricOffsetMs, state.track?.key.orEmpty())
        syncControls.visibility = if (state.lyrics.firstOrNull()?.timeMs?.let { it >= 0 } == true) View.VISIBLE else View.GONE
        syncOffset.text = String.format(java.util.Locale.getDefault(), "%+.1f초", state.lyricOffsetMs / 1000.0)
        syncOffset.contentDescription = "가사 보정 ${syncOffset.text}, 음수는 빠르게 양수는 늦게"
        lyricStatus.text = if (state.lyricsCancelled && state.lyrics.isEmpty()) "가사 검색 중단 · 다시 찾기" else
            lyricsStatusText(state.lyricsLoading, LyricsResult(state.lyrics, state.lyricsSource), state.track != null, state.time, state.lyricOffsetMs)
        val active = LyricsSynchronizer.indexAt(state.lyrics, state.time, state.lyricOffsetMs)
        if (lyrics.highlight(active) && active >= 0 && !lyricList.hasFocus() && lyricList.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
            val scroller = object : LinearSmoothScroller(this) {
                override fun calculateDtToFit(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int) = (boxStart + boxEnd) / 2 - (viewStart + viewEnd) / 2
            }.apply { targetPosition = active }
            lyricList.layoutManager?.startSmoothScroll(scroller)
        }
        if (state.error != null && state.error != lastError) Toast.makeText(this, state.error, Toast.LENGTH_LONG).show()
        lastError = state.error; updateModes()
    }
    private fun showLyricsSearch() {
        val service = music ?: return
        val key = MusicPlaybackService.state.value.track?.key ?: return
        val query = service.currentLyricsQuery()
        val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        fields.addView(label("아티스트", 13f))
        val artist = EditText(this).apply { setSingleLine(); setText(query.artist); contentDescription = "검색 아티스트" }
        fields.addView(artist); fields.addView(label("제목", 13f))
        val song = EditText(this).apply { setSingleLine(); setText(query.title); contentDescription = "검색 제목" }
        fields.addView(song)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("가사 수동 검색")
            .setView(fields).setNegativeButton("취소", null).setPositiveButton("검색", null).create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (song.text.isNullOrBlank()) { song.error = "제목을 입력해 주세요"; return@setOnClickListener }
                if (MusicPlaybackService.state.value.track?.key == key) music?.findLyrics(artist.text.toString(), song.text.toString())
                dialog.dismiss()
            }
        }
        dialog.show()
    }
    private fun showEqSettings() {
        val current = MusicPlaybackService.state.value
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), 0) }
        content.addView(androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "곡별 기억"; isChecked = current.eqRememberTracks; minHeight = dp(48)
            setOnCheckedChangeListener { _, checked -> music?.rememberEqTracks(checked) }
        })
        content.addView(label("곡별 기억을 켜면 각 곡에서 마지막으로 고른 프리셋을 복원합니다.", 13f))
        val advanced = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        content.addView(button("고급 · 수동 EQ") { advanced.visibility = if (advanced.visibility == View.GONE) View.VISIBLE else View.GONE })
        content.addView(advanced)
        val gains = current.eq.gains.toMutableList()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setTitle("EQ 설정")
            .setView(ScrollView(this).apply { addView(content) }).setPositiveButton("닫기", null).create()
        advanced.addView(label("수동 조절 시 ‘직접 조절’로 바뀝니다. 음량 여유는 자동으로 확보합니다.", 12f))
        EqPreset.frequencies.forEachIndexed { index, hz ->
            val caption = label("${hz.toInt()} Hz · ${gains[index].toInt()} dB", 12f)
            advanced.addView(caption)
            advanced.addView(SeekBar(this).apply {
                max = 24; progress = gains[index].toInt() + 12; contentDescription = "${hz.toInt()} Hz EQ"; focus(this, true)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
                    override fun onProgressChanged(seekBar: SeekBar, value: Int, fromUser: Boolean) {
                        if (fromUser) { gains[index] = (value - 12).toFloat(); caption.text = "${hz.toInt()} Hz · ${value - 12} dB" }
                    }
                })
            })
        }
        advanced.addView(button("수동 EQ 적용") {
            if (MusicPlaybackService.state.value.track?.key == current.track?.key) music?.setCustomEq(gains.toList())
            dialog.dismiss()
        })
        dialog.show()
    }
    override fun onSaveInstanceState(outState: Bundle) { outState.putBoolean("showingLyrics", showingLyrics); super.onSaveInstanceState(outState) }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> music?.resume()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> music?.pause()
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> music?.let { if (MusicPlaybackService.state.value.playing) it.pause() else it.resume() }
            KeyEvent.KEYCODE_MEDIA_NEXT -> music?.next()
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> music?.previous()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> music?.seek(MusicPlaybackService.state.value.time + 10000)
            KeyEvent.KEYCODE_MEDIA_REWIND -> music?.seek(MusicPlaybackService.state.value.time - 10000)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }
}
