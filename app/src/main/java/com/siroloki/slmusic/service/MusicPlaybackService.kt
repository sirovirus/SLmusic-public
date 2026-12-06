package com.siroloki.slmusic.service

import android.app.*
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.content.*
import android.media.*
import android.net.wifi.WifiManager
import android.os.*
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import com.siroloki.slmusic.R
import com.siroloki.slmusic.SLMusicApplication
import com.siroloki.slmusic.data.db.AppDatabase
import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.network.LocalStreamServer
import com.siroloki.slmusic.data.prefs.PlaybackSnapshot
import com.siroloki.slmusic.data.prefs.PlaybackSnapshotStore
import com.siroloki.slmusic.data.prefs.PlayerPrefs
import com.siroloki.slmusic.data.prefs.EqPreferences
import com.siroloki.slmusic.data.prefs.AndroidEqStore
import com.siroloki.slmusic.data.source.MediaSourceResolver
import com.siroloki.slmusic.data.text.TextDecoding
import com.siroloki.slmusic.domain.lyrics.*
import com.siroloki.slmusic.domain.player.*
import com.siroloki.slmusic.ui.player.PlayerActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.MediaPlayer

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class MusicPlaybackService : Service() {
    data class State(val track: AudioTrack? = null, val playing: Boolean = false, val loading: Boolean = false, val time: Long = 0, val duration: Long = 0, val lyrics: List<LyricLine> = emptyList(), val queue: List<AudioTrack> = emptyList(), val error: String? = null, val artist: String = "", val album: String = "", val artwork: String? = null, val audioInfo: String = "", val lyricOffsetMs: Long = 0, val lyricsLoading: Boolean = false, val lyricsSource: String = "", val lyricsCancelled: Boolean = false, val eq: EqProfile = EqProfile(EqPreset.OFF), val eqRememberTracks: Boolean = false, val eqStatus: String = "원음(끔)", val artworkData: ByteArray? = null)
    inner class LocalBinder : Binder() { val service get() = this@MusicPlaybackService }
    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val retry = PlaybackRetry(scope)
    private lateinit var engine: ExoAudioPlayerEngine
    private lateinit var equalizer: SessionEqualizer
    private lateinit var eqPrefs: EqPreferences
    private var eqProfile = EqProfile(EqPreset.OFF)
    private var eqStatus = "원음(끔)"
    private var fallbackNight = false
    private var vocalFocus = false
    private var ducking = false
    private lateinit var resolver: MediaSourceResolver
    private lateinit var readAhead: com.siroloki.slmusic.data.source.NextReadAhead
    private lateinit var proxy: LocalStreamServer
    private lateinit var database: AppDatabase
    private lateinit var session: MediaSessionCompat
    private lateinit var prefs: PlayerPrefs
    private lateinit var audio: AudioManager
    private lateinit var wake: PowerManager.WakeLock
    private lateinit var wifi: WifiManager.WifiLock
    private var focus: AudioFocusRequest? = null
    private var resumeOnGain = false
    private var loadJob: Job? = null
    private var lyricsJob: Job? = null
    private lateinit var lyricsStorage: LyricsStorage
    private lateinit var onlineLyrics: OnlineLyricsRepository
    private val offsetWrites = Mutex()
    private val offsets = mutableMapOf<String, Long>()
    private var foreground = false
    private var generation = 0L
    private var retryCount = 0
    private var lastSessionUpdate = 0L
    private var lastSave = 0L
    private var loadedKey: String? = null
    private lateinit var snapshots: PlaybackSnapshotStore
    private var saveSequence = 0L
    private val snapshotScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var artworkRepository: ArtworkRepository
    private val coverArtClient get() = (application as SLMusicApplication).coverArtClient
    private var artworkJob: Job? = null
    private var artworkToken = ""
    private val offline get() = (application as SLMusicApplication).offline
    private var restored = false
    private var pendingCommand: Intent? = null
    val queue = PlaybackQueueManager()
    private val noisy = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) { pause() } }
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnGain = false; pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { resumeOnGain = engine.playing; pause(abandonFocus = false) }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> { ducking = true; applyVolume() }
            AudioManager.AUDIOFOCUS_GAIN -> { ducking = false; applyVolume(); if (resumeOnGain) { resumeOnGain = false; resume() } }
        }
    }
    override fun onCreate() {
        super.onCreate()
        prefs = PlayerPrefs(this); database = AppDatabase.get(this); resolver = (application as SLMusicApplication).sources
        readAhead = resolver.newReadAhead()
        eqPrefs = EqPreferences(AndroidEqStore(this))
        eqProfile = eqPrefs.restore(null)
        equalizer = SessionEqualizer { status, night, focus ->
            eqStatus = status; fallbackNight = night; vocalFocus = focus
            // FX callbacks can arrive from AudioEffect's event thread.
            scope.launch { if (::engine.isInitialized) { engine.setFallbackNight(fallbackNight); engine.setVocalFocus(vocalFocus) }; publishEq() }
        }
        snapshots = PlaybackSnapshotStore(File(filesDir, "playback.json"))
        artworkRepository = ArtworkRepository(File(filesDir, "artwork"))
        lyricsStorage = LyricsStorage(File(filesDir, "lyrics"))
        // 2026-11-02: preserve local/cache priority and isolate failures in each online provider.
        onlineLyrics = OnlineLyricsRepository(lyricsStorage, listOf(BugsLyricsClient(), AlsongLyricsClient(), LrclibClient()))
        proxy = LocalStreamServer { id, path ->
            val local = offline.local(AudioTrack("$id|$path", id, path, ""))
            if (local != null) com.siroloki.slmusic.data.source.LocalStreamResource(this, local.absolutePath)
            else resolver.source(server(id), path)
        }
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SLmusic:playback").apply { setReferenceCounted(false) }
        wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SLmusic:stream").apply { setReferenceCounted(false) }
        engine = ExoAudioPlayerEngine(this, { id, force -> equalizer.attach(id, force) }, ::onGaplessTransition) { type -> scope.launch { onEngineEvent(type) } }
        engine.volume(prefs.volume); engine.setFallbackNight(fallbackNight); engine.setVocalFocus(vocalFocus)
        equalizer.apply(eqProfile)
        session = MediaSessionCompat(this, "SLmusic").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { resume() }
                override fun onPause() { pause() }
                override fun onStop() { stopPlayback() }
                override fun onSkipToNext() { next() }
                override fun onSkipToPrevious() { previous() }
                override fun onSeekTo(pos: Long) { seek(pos) }
                override fun onFastForward() { seek(engine.time + 10_000) }
                override fun onRewind() { seek(engine.time - 10_000) }
            })
            setSessionActivity(playerIntent())
            isActive = true
        }
        if (Build.VERSION.SDK_INT >= 26) (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(NotificationChannel(CHANNEL, "음악 재생", NotificationManager.IMPORTANCE_LOW))
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        queue.shuffle = prefs.shuffle
        queue.repeat = runCatching { PlaybackQueueManager.Repeat.valueOf(prefs.repeat) }.getOrDefault(PlaybackQueueManager.Repeat.OFF)
        mutableState.value = State(eq = eqProfile, eqRememberTracks = eqPrefs.rememberTracks, eqStatus = eqStatus)
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                snapshots.read() ?: database.playlists().queue().let { tracks ->
                    PlaybackSnapshot(tracks, tracks.indexOfFirst { it.key == prefs.lastKey }.coerceAtLeast(0), prefs.position).normalized()
                }
            }
            // 2026-11-02: a slow restore must not overwrite a new user-selected queue.
            if (generation == 0L && queue.tracks.isEmpty() && saved.tracks.isNotEmpty()) {
                queue.replace(saved.tracks, saved.index)
                mutableState.value = State(track = queue.current, playing = saved.playing, time = saved.positionMs, duration = queue.current?.durationMs ?: 0,
                    queue = queue.tracks, eq = eqProfile, eqRememberTracks = eqPrefs.rememberTracks, eqStatus = eqStatus)
                restoreEq(); updateSession()
            }
            restored = true
            pendingCommand?.let { pendingCommand = null; handleCommand(it) }
        }
    }
    private suspend fun server(id: Long): ServerEntity = if (id == LOCAL_ID) ServerEntity(id = LOCAL_ID, name = "로컬", type = ServerType.LOCAL, host = "", port = 0) else database.servers().get(id) ?: error("서버가 삭제되었습니다.")
    override fun onBind(intent: Intent): IBinder = binder
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            // 2026-11-01: media keys can cold-start the service before Room has restored the queue.
            showNotification()
            if (restored) handleCommand(intent) else pendingCommand = intent
        }
        return START_NOT_STICKY
    }
    private fun handleCommand(intent: Intent) {
        if (intent.action == Intent.ACTION_MEDIA_BUTTON) MediaButtonReceiver.handleIntent(session, intent)
        when (intent.action) {
            PLAY -> { showNotification(); if (loadedKey != queue.current?.key || engine.duration == 0L) playCurrent(mutableState.value.time) else if (engine.playing) publish() else resumeEngine() }
            PAUSE -> pause()
            NEXT -> next()
            PREVIOUS -> previous()
            STOP -> stopPlayback()
        }
    }
    fun playTracks(tracks: List<AudioTrack>, start: Int = 0) {
        // 2026-11-01: queue state changes before the service command; compare the engine's loaded key.
        // 2026-11-02: invalidate old I/O before the asynchronous PLAY service command arrives.
        savePosition(); retry.cancel(); loadJob?.cancel(); lyricsJob?.cancel(); generation++; queue.replace(tracks, start); retryCount = 0; loadedKey = null
        mutableState.value = State(track = queue.current, queue = queue.tracks, loading = true, eq = eqProfile, eqRememberTracks = eqPrefs.rememberTracks, eqStatus = eqStatus)
        restoreEq()
        persistQueue()
        ContextCompat.startForegroundService(this, Intent(this, MusicPlaybackService::class.java).setAction(PLAY))
    }
    fun resume() {
        if (queue.current == null) return
        ContextCompat.startForegroundService(this, Intent(this, MusicPlaybackService::class.java).setAction(PLAY))
    }
    private fun resumeEngine() {
        if (!requestFocus()) { fail("다른 앱이 오디오를 사용하고 있습니다."); return }
        locks(true); engine.play(); publish(); showNotification()
    }
    fun pause(abandonFocus: Boolean = true) {
        readAhead.cancel()
        retry.cancel(); loadJob?.cancel(); lyricsJob?.cancel(); generation++
        engine.pause(); locks(false); savePosition()
        if (abandonFocus) abandonFocus()
        mutableState.update { it.copy(playing = false, loading = false, lyricsCancelled = it.lyricsLoading, lyricsLoading = false) }
        updateSession(); if (foreground) showNotification()
    }
    fun seek(position: Long) {
        if (loadedKey == queue.current?.key) { engine.seek(position.coerceIn(0, engine.duration.coerceAtLeast(0))); publish() }
        else mutableState.update { it.copy(time = position.coerceAtLeast(0).let { p -> if (it.duration > 0) p.coerceAtMost(it.duration) else p }) }
        savePosition()
    }
    fun next() { if (queue.next() != null) { retryCount = 0; playCurrent() } else pause() }
    fun previousTrack() { if (queue.previous() != null) { retryCount = 0; playCurrent() } }
    fun previous() { if (mutableState.value.time > 3_000) seek(0) else if (queue.previous() != null) { retryCount = 0; playCurrent() } }
    fun select(index: Int) { if (queue.select(index) != null) { retryCount = 0; playCurrent() } }
    fun remove(index: Int) {
        val key = queue.current?.key; queue.remove(index)
        if (queue.current == null) stopPlayback() else if (key != queue.current?.key) playCurrent()
        publish(); persistQueue(); prepareUpcoming()
    }
    fun move(from: Int, to: Int) { queue.move(from, to); publish(); persistQueue(); prepareUpcoming() }
    fun toggleShuffle() { queue.shuffle = !queue.shuffle; prefs.shuffle = queue.shuffle; publish(); prepareUpcoming(); savePosition() }
    fun cycleRepeat() { queue.repeat = PlaybackQueueManager.Repeat.entries[(queue.repeat.ordinal + 1) % 3]; prefs.repeat = queue.repeat.name; publish(); prepareUpcoming(); savePosition() }
    fun setVolume(volume: Int) { prefs.volume = volume.coerceIn(0, 100); applyVolume() }
    private fun applyVolume() { engine.volume(if (ducking) prefs.volume / 4 else prefs.volume) }
    fun selectEq(preset: EqPreset) { setEq(EqProfile(preset)) }
    fun setCustomEq(gains: List<Float>) { setEq(EqProfile(EqPreset.CUSTOM, gains)) }
    private fun setEq(profile: EqProfile) {
        eqProfile = profile; eqPrefs.select(profile, queue.current?.key); equalizer.apply(profile); publishEq()
    }
    fun rememberEqTracks(enabled: Boolean) {
        eqPrefs.rememberTracks = enabled
        restoreEq()
    }
    private fun restoreEq() {
        val profile = eqPrefs.restore(queue.current?.key)
        if (eqProfile != profile) { eqProfile = profile; equalizer.apply(profile) }
        publishEq()
    }
    private fun publishEq() { mutableState.update { it.copy(eq = eqProfile, eqRememberTracks = eqPrefs.rememberTracks, eqStatus = eqStatus) } }
    private fun playCurrent(position: Long = 0) {
        val track = queue.current ?: run { readAhead.cancel(); return }
        readAhead.current(track.key); readAhead.select(null)
        retry.cancel(); loadJob?.cancel(); lyricsJob?.cancel(); artworkJob?.cancel(); val currentGeneration = ++generation
        loadedKey = null
        engine.pause()
        if (!requestFocus()) { fail("오디오 포커스를 얻지 못했습니다."); return }
        showNotification(); locks(true)
        mutableState.value = State(track = track, queue = queue.tracks, loading = true, time = position, lyricOffsetMs = offsets[track.key] ?: 0, lyricsLoading = true, eq = eqProfile, eqRememberTracks = eqPrefs.rememberTracks, eqStatus = eqStatus)
        restoreEq()
        savePosition()
        loadJob = scope.launch {
            try {
                val savedOffset = offsets[track.key] ?: withContext(Dispatchers.IO) { lyricsStorage.offset(track.key) }
                ensureActive()
                if (currentGeneration != generation) return@launch
                offsets[track.key] = savedOffset
                mutableState.update { it.copy(lyricOffsetMs = savedOffset) }
                val local = offline.local(track)
                val sourceServer = withContext(Dispatchers.IO) { if (local != null) server(LOCAL_ID) else server(track.serverId) }
                val sourceTrack = if (local != null) track.copy(serverId = LOCAL_ID, path = local.absolutePath) else track
                // Opening the source before VLC yields actionable protocol errors instead of a generic decoder failure.
                withContext(Dispatchers.IO) { resolver.source(sourceServer, sourceTrack.path).length }
                ensureActive(); if (currentGeneration != generation) return@launch
                engine.loadTrack(playbackUrl(track), position, track.key); loadedKey = track.key
                prepareUpcoming()
                persistQueue(); updateSession(); showNotification()
                startLyrics(sourceTrack, sourceServer, currentGeneration, track.key)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (currentGeneration == generation) fail(AppLog.redact(e.message ?: "재생 실패")); AppLog.playbackError("재생 준비 실패", e) }
        }
    }
    // 2026-11-02: one owner launches/cancels a search; the suspending worker never cancels its caller.
    private fun startLyrics(track: AudioTrack, sourceServer: ServerEntity, expected: Long, originalKey: String = track.key) {
        lyricsJob?.cancel()
        mutableState.update { it.copy(lyricsLoading = true, lyricsCancelled = false) }
        lyricsJob = scope.launch { fetchLyricsForTrack(track, sourceServer, expected, originalKey) }
    }
    private suspend fun fetchLyricsForTrack(track: AudioTrack, sourceServer: ServerEntity, expected: Long,
                                           originalKey: String, force: Boolean = false, manual: LyricsQuery? = null) {
        try {
            var localSource = "파일 내장"
            val local = if (manual != null) emptyList() else try {
                LyricsLoader.loadForTrack({ resolver.sidecar(sourceServer, track.path) },
                    { resolver.source(sourceServer, track.path) }, onSource = { localSource = it })
            } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            // Show usable local text while looking for synchronized lyrics.
            if (local.isNotEmpty() && expected == generation && queue.current?.key == originalKey)
                mutableState.update { it.copy(lyrics = local, lyricsSource = localSource) }
            val result = LyricsLoader.preferTimed(LyricsResult(local, localSource), forceOnline = force) {
                withTimeoutOrNull(8_000) { state.first { it.duration > 0 && !it.loading || it.error != null } }
                currentCoroutineContext().ensureActive()
                if (expected != generation) return@preferTimed LyricsResult()
                val query = currentLyricsQuery()
                withContext(Dispatchers.IO) {
                    onlineLyrics.loadResult(manual ?: query, prefs.onlineLyrics || force, force).also {
                        if (manual != null && it.lines.isNotEmpty()) lyricsStorage.write(query, it.lines, it.source)
                    }
                }
            }
            if (expected == generation && queue.current?.key == originalKey) mutableState.update { it.copy(lyrics = result.lines, lyricsSource = result.source, lyricsLoading = false) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (expected == generation) mutableState.update { it.copy(lyricsLoading = false) } }
    }
    fun currentLyricsQuery(): LyricsQuery {
        val track = queue.current ?: return LyricsQuery("", "", "", 0)
        return LyricsQuery.from(track.title, engine.metadata(IMedia.Meta.Title).orEmpty(),
            engine.metadata(IMedia.Meta.Artist).orEmpty().ifEmpty { track.artist },
            engine.metadata(IMedia.Meta.Album).orEmpty(), engine.duration.takeIf { it > 0 } ?: track.durationMs)
    }
    // 2026-11-02: explicit search bypasses missing/success cache and can run while paused.
    fun findLyrics(artist: String? = null, title: String? = null) {
        val track = queue.current ?: return
        val expected = generation
        val manual = title?.trim()?.takeIf { it.isNotEmpty() }?.let {
            LyricsQuery.manual(artist.orEmpty(), it)
        }
        lyricsJob?.cancel()
        mutableState.update { it.copy(lyricsLoading = true, lyricsCancelled = false) }
        lyricsJob = scope.launch {
            try {
                val local = offline.local(track)
                val source = withContext(Dispatchers.IO) { server(if (local != null) LOCAL_ID else track.serverId) }
                ensureActive()
                if (expected == generation && queue.current?.key == track.key)
                    fetchLyricsForTrack(if (local != null) track.copy(path = local.absolutePath, serverId = LOCAL_ID) else track,
                        source, expected, track.key, force = true, manual = manual)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (expected == generation) mutableState.update { it.copy(lyricsLoading = false) } }
        }
    }
    fun setOnlineLyrics(enabled: Boolean) {
        prefs.onlineLyrics = enabled
        lyricsJob?.cancel()
        val track = queue.current ?: return
        val expected = generation
        // Cancel the active request immediately, including when playback is paused.
        scope.launch {
            val source = withContext(Dispatchers.IO) { runCatching { server(track.serverId) }.getOrNull() } ?: return@launch
            if (expected == generation) startLyrics(track, source, expected)
        }
    }
    fun adjustLyricOffset(deltaMs: Long) {
        val current = mutableState.value
        if (current.lyrics.firstOrNull()?.timeMs?.let { it >= 0 } != true) return
        saveLyricOffset(LyricsSynchronizer.add(current.lyricOffsetMs, deltaMs))
    }
    fun syncLyricToNow(songKey: String, line: LyricLine) {
        val current = mutableState.value
        if (current.track?.key != songKey || line !in current.lyrics) return
        LyricsSynchronizer.offsetToNow(line, engine.time)?.let(::saveLyricOffset)
    }
    fun seekLyric(songKey: String, line: LyricLine) {
        val current = mutableState.value
        if (current.track?.key == songKey && line in current.lyrics)
            LyricsSynchronizer.seekTime(line, current.lyricOffsetMs)?.let(::seek)
    }
    private fun saveLyricOffset(offsetMs: Long) {
        val key = queue.current?.key ?: return
        offsets[key] = offsetMs
        mutableState.update { it.copy(lyricOffsetMs = offsetMs) }
        scope.launch {
            offsetWrites.withLock {
                val latest = offsets[key] ?: offsetMs
                withContext(Dispatchers.IO) {
                    if (!lyricsStorage.setOffset(key, latest)) AppLog.w("Lyrics", "싱크 보정 저장 실패")
                }
            }
        }
    }
    private fun onEngineEvent(type: Int) {
        when (type) {
            MediaPlayer.Event.EndReached -> if (queue.next(automatic = true) != null) { retryCount = 0; playCurrent() } else pause()
            MediaPlayer.Event.EncounteredError -> if (retryCount++ < 1) {
                val time = engine.time; val expected = generation; val key = queue.current?.key
                retry.schedule { if (generation == expected && queue.current?.key == key) playCurrent(time) }
            } else {
                AppLog.playbackError("오디오 스트림 또는 디코딩 오류")
                fail("재생 실패: 상단 '오류·로그'에서 최근 재생 오류를 확인해 주세요.")
            }
            MediaPlayer.Event.Playing -> {
                mutableState.update { it.copy(loading = false, artist = engine.metadata(IMedia.Meta.Artist).orEmpty(), album = engine.metadata(IMedia.Meta.Album).orEmpty(), artwork = null, audioInfo = engine.audioInfo()) }
                prepareUpcoming()
                loadArtwork()
                locks(true); publish(); showNotification()
                if (mutableState.value.lyrics.isEmpty() && lyricsJob?.isCancelled == true) {
                    val expected = generation
                    val track = queue.current
                    if (track != null) scope.launch {
                        val source = withContext(Dispatchers.IO) { runCatching { server(track.serverId) }.getOrNull() }
                        if (source != null && expected == generation) startLyrics(track, source, expected)
                    }
                }
            }
            MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> { if (loadedKey == queue.current?.key) readAhead.cancel(); locks(false); publish() }
            MediaPlayer.Event.TimeChanged, MediaPlayer.Event.LengthChanged -> {
                publish()
                if (SystemClock.elapsedRealtime() - lastSave > 5000) { lastSave = SystemClock.elapsedRealtime(); savePosition() }
            }
        }
    }
    private fun publish() {
        val loaded = loadedKey != null && loadedKey == queue.current?.key
        mutableState.update { it.copy(track = queue.current, playing = loaded && engine.playing,
            time = if (loaded) engine.time else it.time, duration = if (loaded) engine.duration else it.duration, queue = queue.tracks) }
        if (SystemClock.elapsedRealtime() - lastSessionUpdate > 750) { lastSessionUpdate = SystemClock.elapsedRealtime(); updateSession() }
    }
    private fun fail(message: String) { readAhead.cancel(); locks(false); abandonFocus(); mutableState.update { it.copy(playing = false, loading = false, lyricsLoading = false, error = message) }; engine.pause(); updateSession(); if (foreground) showNotification() }
    private fun persistQueue() { savePosition() }
    private fun snapshot(): PlaybackSnapshot {
        val loaded = loadedKey != null && loadedKey == queue.current?.key && engine.duration > 0
        val position = if (loaded) engine.time else mutableState.value.time
        val tracks = queue.tracks.mapIndexed { i, t -> if (loaded && i == queue.index) t.copy(durationMs = engine.duration) else t }
        return PlaybackSnapshot(tracks, queue.index, position).normalized()
    }
    private fun savePosition() {
        if (!::snapshots.isInitialized || (!restored && generation == 0L)) return
        val value = snapshot(); val sequence = ++saveSequence
        snapshotScope.launch { runCatching { snapshots.save(value, sequence) }.onFailure { AppLog.w("Playback", "이어듣기 저장 실패", it) } }
    }
    private fun playbackUrl(track: AudioTrack) = offline.local(track)?.toURI()?.toString() ?: proxy.url(track.serverId, track.path)
    private fun prepareUpcoming() {
        if (loadedKey != queue.current?.key) { readAhead.select(null); return }
        val next = queue.peekNextIndex()?.let { queue.tracks.getOrNull(it) }
        engine.upcoming(next?.let(::playbackUrl), next?.key)
        // 2026-11-03: one bounded prefix, after current playback is ready; queue/shuffle changes replace it.
        val remoteNext = next?.takeIf { it.serverId != LOCAL_ID && offline.local(it) == null && !mutableState.value.loading && engine.playing }
        readAhead.select(remoteNext?.key) { runBlocking { resolver.readAheadSource(server(remoteNext!!.serverId), remoteNext.path) } }
    }
    private fun onGaplessTransition(key: String) {
        val next = queue.peekNextIndex()?.let { queue.tracks.getOrNull(it) } ?: return
        if (next.key != key) return
        queue.next(automatic = true)
        readAhead.current(key)
        retry.cancel(); loadJob?.cancel(); lyricsJob?.cancel(); artworkJob?.cancel(); generation++; retryCount = 0
        loadedKey = key; artworkToken = ""
        mutableState.value = State(track = queue.current, queue = queue.tracks, playing = engine.playing,
            duration = engine.duration, eq = eqProfile, eqRememberTracks = eqPrefs.rememberTracks, eqStatus = eqStatus)
        restoreEq(); prepareUpcoming(); savePosition(); updateSession(); showNotification()
        val expected = generation; val track = queue.current ?: return
        scope.launch {
            val source = withContext(Dispatchers.IO) { runCatching { if (offline.local(track) != null) server(LOCAL_ID) else server(track.serverId) }.getOrNull() }
            if (expected == generation && source != null) {
                val local = offline.local(track)
                startLyrics(if (local == null) track else track.copy(path = local.absolutePath, serverId = LOCAL_ID), source, expected, track.key)
            }
        }
        loadArtwork()
    }
    private fun loadArtwork() {
        val track = queue.current ?: return
        val embedded = engine.artworkData()
        val embeddedUri = engine.metadata(IMedia.Meta.ArtworkURL)?.takeIf { it.startsWith("file:") }
        val artist = engine.metadata(IMedia.Meta.Artist).orEmpty().ifBlank { track.artist }
        val album = engine.metadata(IMedia.Meta.Album).orEmpty()
        val token = "$generation|${track.key}|$artist|$album|${embedded?.contentHashCode()}"
        if (token == artworkToken) return
        artworkToken = token; artworkJob?.cancel()
        val expected = generation
        artworkJob = scope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val localEmbedded = embedded ?: embeddedUri?.let { uri ->
                        runCatching { File(java.net.URI(uri)).takeIf { it.isFile && it.length() in 1..8 * 1024 * 1024 }?.readBytes() }.getOrNull()
                    }
                    artworkRepository.load(track.key, "$artist|$album", localEmbedded,
                        folder = {
                            // Cached downloaded art is usable without reaching the NAS.
                            resolver.folderArtwork(server(track.serverId), track.path)
                        }, online = { coverArtClient.fetch(artist, album) })
                }
                if (expected == generation) mutableState.update { it.copy(artworkData = data) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Transient errors are not negative-cache entries. */ }
        }
    }
    private fun updateSession() {
        val state = mutableState.value
        session.setPlaybackState(PlaybackStateCompat.Builder().setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO or PlaybackStateCompat.ACTION_STOP or PlaybackStateCompat.ACTION_FAST_FORWARD or PlaybackStateCompat.ACTION_REWIND)
            .setState(if (state.error != null) PlaybackStateCompat.STATE_ERROR else if (state.loading) PlaybackStateCompat.STATE_BUFFERING else if (state.playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED, state.time, if (state.playing) 1f else 0f).build())
        session.setMetadata(MediaMetadataCompat.Builder().putString(MediaMetadataCompat.METADATA_KEY_TITLE, state.track?.title ?: "SLmusic").putString(MediaMetadataCompat.METADATA_KEY_ARTIST, state.artist).putString(MediaMetadataCompat.METADATA_KEY_ALBUM, state.album).putLong(MediaMetadataCompat.METADATA_KEY_DURATION, state.duration).build())
    }
    private fun playerIntent() = PendingIntent.getActivity(this, 0, Intent(this, PlayerActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun action(action: String) = PendingIntent.getService(this, action.hashCode(), Intent(this, MusicPlaybackService::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun showNotification() {
        val state = mutableState.value
        val notification = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_music).setContentTitle(state.track?.title ?: queue.current?.title ?: "SLmusic").setContentText(state.error ?: if (state.loading) "불러오는 중…" else state.artist)
            .setContentIntent(playerIntent()).setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setOngoing(state.playing || state.loading)
            .addAction(android.R.drawable.ic_media_previous, "이전", action(PREVIOUS)).addAction(if (state.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, if (state.playing) "일시정지" else "재생", action(if (state.playing) PAUSE else PLAY)).addAction(android.R.drawable.ic_media_next, "다음", action(NEXT)).addAction(android.R.drawable.ic_menu_close_clear_cancel, "종료", action(STOP))
            .setStyle(MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2)).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(NOTIFICATION_ID, notification)
        foreground = true
    }
    private fun requestFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= 26) {
            if (focus == null) focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).setOnAudioFocusChangeListener(focusListener).build()
            audio.requestAudioFocus(focus!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    private fun abandonFocus() { if (Build.VERSION.SDK_INT >= 26) focus?.let { audio.abandonAudioFocusRequest(it) } else audio.abandonAudioFocus(focusListener) }
    private fun locks(active: Boolean) { if (active) { if (!wake.isHeld) wake.acquire(); if (!wifi.isHeld) wifi.acquire() } else { if (wake.isHeld) wake.release(); if (wifi.isHeld) wifi.release() } }
    fun stopPlayback() { readAhead.cancel(); savePosition(); retry.cancel(); loadJob?.cancel(); lyricsJob?.cancel(); generation++; engine.pause(); locks(false); abandonFocus(); mutableState.update { it.copy(playing = false, loading = false, lyricsCancelled = it.lyricsLoading, lyricsLoading = false) }; updateSession(); stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; stopSelf() }
    override fun onTaskRemoved(rootIntent: Intent?) { savePosition(); super.onTaskRemoved(rootIntent) }
    override fun onDestroy() {
        if (::snapshots.isInitialized && (restored || generation > 0L)) runCatching { snapshots.save(snapshot(), ++saveSequence) }
        snapshotScope.cancel()
        readAhead.close()
        unregisterReceiver(noisy); scope.cancel(); equalizer.close(); engine.close(); proxy.close(); session.release(); locks(false); abandonFocus(); super.onDestroy()
    }
    companion object {
        const val LOCAL_ID = -1L
        const val PLAY = "com.siroloki.slmusic.PLAY"
        const val PAUSE = "com.siroloki.slmusic.PAUSE"
        const val NEXT = "com.siroloki.slmusic.NEXT"
        const val PREVIOUS = "com.siroloki.slmusic.PREVIOUS"
        const val STOP = "com.siroloki.slmusic.STOP"
        private const val CHANNEL = "playback"
        private const val NOTIFICATION_ID = 1
        private val mutableState = MutableStateFlow(State())
        val state: StateFlow<State> = mutableState.asStateFlow()
    }
}
