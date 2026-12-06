package com.siroloki.slmusic.domain.player

import android.content.Context
import android.net.Uri
import com.siroloki.slmusic.data.log.AppLog
import org.videolan.libvlc.*
import org.videolan.libvlc.interfaces.IMedia

class VlcAudioPlayerEngine(context: Context, sessionId: Int = 0, nightCompression: Boolean = false, private val onEvent: (Int) -> Unit) : AudioPlayerEngine {
    // 2026-11-02: force decoded PCM onto the shared Android FX session for uncommon codecs too.
    private val vlc = LibVLC(context.applicationContext, arrayListOf("--no-video", "--audio-time-stretch", "--network-caching=1000", "--http-reconnect",
        "--aout=android_audiotrack", "--audiotrack-session-id=$sessionId", "--no-spdif").apply {
        if (nightCompression) addAll(listOf("--audio-filter=compressor", "--compressor-threshold=-20", "--compressor-ratio=2", "--compressor-attack=5", "--compressor-release=160", "--compressor-makeup-gain=4"))
    })
    private val player = MediaPlayer(vlc)
    private var pendingPosition = 0L
    init { player.setAudioDigitalOutputEnabled(false); player.setEventListener { event ->
        if (event.type == MediaPlayer.Event.Playing && pendingPosition > 0) { player.time = pendingPosition; pendingPosition = 0 }
        if (event.type == MediaPlayer.Event.EncounteredError) AppLog.playbackError("LibVLC.EncounteredError · 오디오 디코딩 또는 스트림 오류")
        onEvent(event.type)
    } }
    override val time get() = player.time.coerceAtLeast(0)
    override val duration get() = player.length.coerceAtLeast(0)
    override val playing get() = player.isPlaying
    override fun load(url: String, position: Long) {
        player.stop(); pendingPosition = position
        val media = Media(vlc, Uri.parse(url))
        try { media.addOption(":no-video"); player.media = media } finally { media.release() }
        player.play()
    }
    override fun play() { player.play() }
    override fun pause() { player.pause() }
    override fun seek(position: Long) { player.time = position.coerceAtLeast(0); pendingPosition = 0 }
    override fun volume(value: Int) { player.volume = value.coerceIn(0, 100) }
    override fun metadata(key: Int): String? = player.media?.let { media -> try { media.getMeta(key) } finally { media.release() } }
    override fun audioInfo(): String = player.media?.let { media ->
        try {
            val track = (0 until media.trackCount).map { media.getTrack(it) }.filterIsInstance<IMedia.AudioTrack>().firstOrNull()
            track?.let {
                formatAudioInfo(it.codec, it.rate, it.channels, it.bitrate)
            }.orEmpty()
        } finally { media.release() }
    }.orEmpty()
    override fun close() { player.setEventListener(null); player.stop(); player.release(); vlc.release() }
}
