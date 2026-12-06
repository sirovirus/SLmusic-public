package com.siroloki.slmusic.domain.player

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.*
import androidx.media3.exoplayer.audio.*
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.MediaItem as BrowserItem
import org.videolan.libvlc.MediaPlayer.Event
import org.videolan.libvlc.interfaces.IMedia

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class ExoAudioPlayerEngine(private val context: Context, private val onSession: (Int, Boolean) -> Unit, private val onTransition: (String) -> Unit = {},
    private val fallbackEngine: (Int, Boolean, (Int) -> Unit) -> AudioPlayerEngine = { id, night, events -> VlcAudioPlayerEngine(context, id, night, events) },
    private val onEvent: (Int) -> Unit) : AudioPlayerEngine {
    private val handler = Handler(Looper.getMainLooper())
    private val sessionId = (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId().coerceAtLeast(0)
    private val nightProcessor = NightAudioProcessor()
    private val vocalProcessor = VocalFocusProcessor()
    private val renderers = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            // 2026-11-02: 1.5.1's context builder replaces supplied capabilities on HDMI changes.
            @Suppress("DEPRECATION")
            DefaultAudioSink.Builder().setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                .setEnableFloatOutput(false).setAudioProcessors(arrayOf(vocalProcessor, nightProcessor)).build()
    }
    private val selector = DefaultTrackSelector(context).apply {
        parameters = buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).setTunnelingEnabled(false)
            .setAudioOffloadPreferences(TrackSelectionParameters.AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED).build()).build()
    }
    private val player = ExoPlayer.Builder(context, renderers).setTrackSelector(selector).build()
    private var fallback: AudioPlayerEngine? = null
    private var url = ""
    private var volume = 100
    private var fallbackNight = false
    private var closed = false
    private var fallbackGeneration = 0L
    private val ticker = object : Runnable {
        override fun run() { if (!closed) { if (fallback == null && player.playWhenReady) onEvent(Event.TimeChanged); handler.postDelayed(this, 250) } }
    }
    init {
        // 2026-11-03: buffer the next track before transition instead of only preparing its source.
        player.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(10_000_000L))
        player.setAudioSessionId(sessionId)
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (!closed && fallback == null && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && mediaItem != null) {
                    url = mediaItem.localConfiguration?.uri.toString()
                    onTransition(mediaItem.mediaId)
                }
            }
            override fun onAudioSessionIdChanged(audioSessionId: Int) { if (!closed && fallback == null) onSession(audioSessionId, false) }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (closed || fallback != null) return
                when (playbackState) {
                    Player.STATE_READY -> { onSession(player.audioSessionId, false); onEvent(Event.LengthChanged); if (player.playWhenReady) onEvent(Event.Playing) }
                    Player.STATE_ENDED -> onEvent(Event.EndReached)
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!closed && fallback == null && (isPlaying || !player.playWhenReady)) onEvent(if (isPlaying) Event.Playing else Event.Paused)
            }
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) { if (!closed && fallback == null && player.isPlaying) onEvent(Event.Playing) }
            override fun onPlayerError(error: PlaybackException) {
                if (closed || fallback != null) return
                // 2026-11-02: runtime checks are code 1004, outside the decoder error range.
                AppLog.playbackError("ExoPlayer 재생 실패 · 코드=${error.errorCode} (${error.errorCodeName})", error)
                if (error.errorCode in 3000..4999 || error.errorCode == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
                    startFallback(time, player.playWhenReady)
                else onEvent(Event.EncounteredError)
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
                if (!closed && fallback == null) onSession(player.audioSessionId, true)
            }
        })
        onSession(sessionId, false); handler.post(ticker)
    }
    override val time get() = fallback?.time ?: player.currentPosition.coerceAtLeast(0)
    override val duration get() = fallback?.duration ?: player.duration.coerceAtLeast(0)
    override val playing get() = fallback?.playing ?: player.isPlaying
    override fun load(url: String, position: Long) {
        loadTrack(url, position, url)
    }
    fun loadTrack(url: String, position: Long, key: String) {
        fallbackGeneration++
        this.url = url
        fallback?.close(); fallback = null; player.stop(); nightProcessor.compress = fallbackNight
        val uri = android.net.Uri.parse(url)
        val extension = BrowserItem.extension(uri.getQueryParameter("path") ?: uri.lastPathSegment.orEmpty())
        if (extension in setOf("ape", "wma", "dsf", "dff", "aif", "aiff", "wv", "mpc", "alac")) startFallback(position)
        else {
            // 2026-11-02: default extractors retain MP3 LAME/iTunSMPB and MP4 AAC delay/padding.
            player.setMediaItem(MediaItem.Builder().setUri(url).setMediaId(key).build(), position); player.prepare(); player.play()
            onSession(player.audioSessionId.takeIf { it > 0 } ?: sessionId, false)
        }
    }
    fun upcoming(url: String?, key: String?) {
        if (fallback != null || closed) return
        val current = player.currentMediaItemIndex
        if (current < 0) return
        if (current > 0) player.removeMediaItems(0, current)
        if (player.mediaItemCount > 1 && player.getMediaItemAt(1).mediaId == key) return
        if (player.mediaItemCount > 1) player.removeMediaItems(1, player.mediaItemCount)
        if (url != null && key != null) player.addMediaItem(MediaItem.Builder().setUri(url).setMediaId(key).build())
    }
    private fun startFallback(position: Long, autoPlay: Boolean = true) {
        val expected = ++fallbackGeneration
        try {
            val next = fallbackEngine(sessionId, fallbackNight) {
                val event = it
                // 2026-11-02: serialize FX/engine changes and discard queued events from replaced VLCs.
                handler.post {
                    if (!closed && expected == fallbackGeneration) {
                        if (event == Event.Playing) onSession(sessionId, true)
                        onEvent(event)
                    }
                }
            }
            fallback = next; player.stop(); onSession(sessionId, false)
            next.volume(volume); next.load(url, position); if (!autoPlay) next.pause()
        } catch (e: Exception) {
            fallback?.close(); fallback = null
            AppLog.playbackError("대체 오디오 디코더 초기화 실패", e); onEvent(Event.EncounteredError)
        }
    }
    /** 2026-11-16: 보컬 강조 미드/사이드 처리. ExoPlayer 경로에만 있고 VLC 대체 경로는 DP EQ만 적용된다. */
    fun setVocalFocus(enabled: Boolean) { vocalProcessor.enabled = enabled }
    fun setFallbackNight(enabled: Boolean) {
        if (fallbackNight == enabled) return
        fallbackNight = enabled; nightProcessor.compress = enabled
        fallback?.let { old -> val position = old.time; val play = old.playing; fallback = null; old.close(); startFallback(position, play) }
    }
    override fun play() { fallback?.play() ?: player.play() }
    override fun pause() { fallback?.pause() ?: player.pause() }
    override fun seek(position: Long) { fallback?.seek(position) ?: player.seekTo(position.coerceAtLeast(0)) }
    override fun volume(value: Int) { volume = value.coerceIn(0, 100); fallback?.volume(volume); player.volume = volume / 100f }
    override fun metadata(key: Int): String? {
        fallback?.let { return it.metadata(key) }
        return when (key) {
        IMedia.Meta.Title -> player.mediaMetadata.title?.toString()
        IMedia.Meta.Artist -> player.mediaMetadata.artist?.toString()
        IMedia.Meta.Album -> player.mediaMetadata.albumTitle?.toString()
        IMedia.Meta.ArtworkURL -> player.mediaMetadata.artworkUri?.toString()
        else -> null
        }
    }
    override fun audioInfo(): String = fallback?.audioInfo() ?: player.audioFormat?.let {
        formatAudioInfo(it.sampleMimeType?.substringAfter('/') ?: "PCM", it.sampleRate, it.channelCount, it.bitrate)
    }.orEmpty()
    fun artworkData(): ByteArray? = if (fallback == null) player.mediaMetadata.artworkData else null
    override fun close() { closed = true; handler.removeCallbacks(ticker); fallback?.close(); fallback = null; player.release() }
}
