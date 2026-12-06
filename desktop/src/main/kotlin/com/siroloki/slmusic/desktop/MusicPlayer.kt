package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.prefs.PlaybackSnapshot
import com.siroloki.slmusic.data.network.LocalStreamServer
import com.siroloki.slmusic.data.security.UntrustedCertificateException
import com.siroloki.slmusic.domain.lyrics.AlsongLyricsClient
import com.siroloki.slmusic.domain.lyrics.BugsLyricsClient
import com.siroloki.slmusic.domain.lyrics.LrclibClient
import com.siroloki.slmusic.domain.lyrics.LyricsLoader
import com.siroloki.slmusic.domain.lyrics.LyricsQuery
import com.siroloki.slmusic.domain.lyrics.LyricsResult
import com.siroloki.slmusic.domain.lyrics.LyricsSource
import com.siroloki.slmusic.domain.lyrics.LyricsSynchronizer
import com.siroloki.slmusic.domain.lyrics.OnlineLyricsRepository
import com.siroloki.slmusic.domain.player.PlaybackQueueManager
import com.siroloki.slmusic.domain.player.PlaybackRetry
import com.siroloki.slmusic.domain.player.EqPreset
import com.siroloki.slmusic.domain.player.EqProfile
import com.siroloki.slmusic.domain.player.formatAudioInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.media.Media
import uk.co.caprica.vlcj.media.MediaEventAdapter
import uk.co.caprica.vlcj.media.Meta
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.Equalizer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/**
 * 2026-11-15: 재생 목록·재생 제어(Android MusicPlaybackService의 데스크톱판 1단계).
 * - 원격·ZIP·내 PC 파일은 공용 LocalStreamServer(127.0.0.1)로 VLC에 넘긴다.
 * - 재생 전 소스를 먼저 열어 길이를 확인한다(코덱 오류 대신 접속 오류를 보여 주려고, Android와 같음).
 * - 끝나면 다음 곡, VLC 오류는 한 번 다시 시도 후 멈춤(Android와 같음).
 * 공개 함수는 모두 Swing 스레드에서 부른다. [onState]·[onCertificate]도 Swing 스레드에서 불린다.
 */
class MusicPlayer(
    factory: MediaPlayerFactory?,
    private val resolver: DesktopSourceResolver,
    private val onState: (State) -> Unit,
    private val onCertificate: (ServerEntity, UntrustedCertificateException, retry: () -> Unit) -> Unit,
    private val store: DesktopStore? = null,
    dataDir: File = AppPaths.dataDir,
    private val readSnapshot: suspend () -> PlaybackSnapshot? = { store?.playbackSnapshot() },
    private val lyricsFiles: DesktopLyricsFiles = DesktopLyricsFiles(dataDir),
    lyricsSources: List<LyricsSource> = listOf(BugsLyricsClient(), AlsongLyricsClient(), LrclibClient()),
    private val loadLocalLyrics: (suspend (ServerEntity, AudioTrack) -> LyricsResult)? = null,
    private val lyricsMetadataWaitMs: Long = 8_000,
) : AutoCloseable {
    data class State(
        val track: AudioTrack? = null,
        val playing: Boolean = false,
        val loading: Boolean = false,
        val time: Long = 0,
        val duration: Long = 0,
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val audioInfo: String = "",
        val artwork: BufferedImage? = null,
        val queue: List<AudioTrack> = emptyList(),
        val index: Int = -1,
        val shuffle: Boolean = false,
        val repeat: PlaybackQueueManager.Repeat = PlaybackQueueManager.Repeat.OFF,
        val volume: Int = 80,
        val error: String? = null,
        val lyrics: List<LyricLine> = emptyList(),
        val lyricsSource: String = "",
        val lyricsLoading: Boolean = false,
        val lyricsCancelled: Boolean = false,
        val lyricOffsetMs: Long = 0,
        val lyricOffsetReady: Boolean = false,
        val onlineLyrics: Boolean = true,
        val lyricsMessage: String? = null,
    )

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private val servers = ConcurrentHashMap<Long, ServerEntity>()
    @Volatile private var streamSession: PlaybackStreamSession? = null
    private var playbackPin: AutoCloseable? = null
    private val proxy = LocalStreamServer { id, path ->
        streamSession?.takeIf { it.serverId == id && it.token == path }
            ?: throw FileNotFoundException("지난 재생 요청입니다.")
    }
    private val queue = PlaybackQueueManager()
    private val retry = PlaybackRetry(ui)
    private val player: MediaPlayer? = factory?.mediaPlayers()?.newMediaPlayer()
    // 재생 State를 새로 만드는 곡 전환·소스 삭제와 별개로 유지한다.
    private var eqProfile = EqProfile(EqPreset.OFF)
    /** 가사: 파일(.lrc·내장 태그) 먼저, 시간 정보가 없으면 온라인(벅스→알송→LRCLIB, 결과는 캐시). Android와 같은 순서. */
    private val lyricsStorage = lyricsFiles.storage
    private val onlineLyrics = OnlineLyricsRepository(lyricsStorage, lyricsSources)
    private var lyricsJob: Job? = null
    private var lyricsRequest = 0L
    private var offsetRequest = 0L
    private var offsetJob: Job? = null
    private val offsets = mutableMapOf<String, Pair<Long, Long>>()
    private var lyricsWriteSequence = 0L
    private var onlineEnabled = try { lyricsFiles.onlineEnabled() } catch (_: Exception) {
        AppLog.w("Lyrics", "온라인 가사 설정 읽기 실패 · 원본 보존"); true
    }
    private var onlineEdited = false
    private var onlineWriteSequence = 0L
    private val settings = store?.playbackSettings() ?: DesktopPlaybackSettings()
    private var state = State(shuffle = settings.shuffle, repeat = settings.repeat, volume = settings.volume, onlineLyrics = onlineEnabled)
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saveSequence = 0L
    // 읽기 실패 뒤에는 새 큐를 명시적으로 고르기 전까지 원본을 덮어쓰지 않는다.
    private var snapshotWritable = false
    private var queueSelected = false
    private var restoreStarted = false
    private var lastSavedTime = 0L
    private var generation = 0L
    private var loadJob: Job? = null
    private var artJob: Job? = null
    private var loadedKey: String? = null
    private var retryCount = 0
    private var embeddedArt = false
    /** VLC에 지금 올라간 곡의 세대. 곡을 바꾸기 시작하면 -1로 두어, 이전 곡에서 늦게 온 이벤트를 버린다. */
    @Volatile private var activeGeneration = -1L
    /** 같은 곡을 정지·재개해도 정지 전에 예약된 이벤트는 다시 유효해지지 않는다. */
    @Volatile private var playbackIntent = 0L
    /** 닫은 뒤에는 Swing에 이미 예약된 VLC 이벤트도 player를 건드리지 않는다. */
    @Volatile private var closed = false

    init {
        queue.shuffle = settings.shuffle
        queue.repeat = settings.repeat
        player?.events()?.addMediaPlayerEventListener(PlayerEvents())
        player?.events()?.addMediaEventListener(object : MediaEventAdapter() {
            override fun mediaMetaChanged(media: Media, metaType: Meta) = fromVlc { refreshMeta() }
        })
        player?.audio()?.setVolume(state.volume)
    }

    /** 서버를 모두 등록하고 화면 구성을 마친 뒤 호출한다. 원격 파일을 열거나 자동 재생하지 않는다. */
    fun restore(): Job? {
        if (restoreStarted || closed) return null
        restoreStarted = true
        publish(state)
        return ui.launch {
            val saved = try { withContext(Dispatchers.IO) { readSnapshot() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppLog.w("Playback", "이어듣기 읽기 실패"); return@launch }
            if (!queueSelected && queue.tracks.isEmpty() && saved != null) {
                val normalized = saved.normalized()
                // 삭제한 서버는 제거한다. 선택 곡이 남으면 인덱스와 위치를 함께 보존한다.
                val retained = withContext(Dispatchers.IO) {
                    normalized.tracks.withIndex().filter { servers.containsKey(it.value.serverId) || resolver.hasOffline(it.value) }
                }
                if (queueSelected || queue.tracks.isNotEmpty()) return@launch
                val selected = retained.indexOfFirst { it.index == normalized.index }
                val index = if (selected >= 0) selected else retained.indexOfFirst { it.index > normalized.index }
                    .takeIf { it >= 0 } ?: retained.lastIndex
                queue.replace(retained.map { it.value }, index)
                val track = queue.current
                publish(State(track = track, time = if (selected >= 0) normalized.positionMs else 0,
                    duration = track?.durationMs ?: 0, title = track?.let { stem(it.title) }.orEmpty(),
                    artist = track?.artist.orEmpty(), queue = queue.tracks, index = queue.index,
                    shuffle = queue.shuffle, repeat = queue.repeat, volume = state.volume))
            }
            snapshotWritable = true
            restoreLyricOffset()
            savePosition()
        }
    }

    private fun snapshot(): PlaybackSnapshot = PlaybackSnapshot(queue.tracks.mapIndexed { i, track ->
        if (i == queue.index && state.duration > 0) track.copy(durationMs = state.duration) else track
    }, queue.index, state.time).normalized()

    private fun savePosition() {
        if (store == null || !snapshotWritable || closed) return
        val value = snapshot()
        val sequence = ++saveSequence
        lastSavedTime = state.time
        saveScope.launch {
            try { store.savePlaybackSnapshot(value, sequence) }
            catch (_: Exception) { AppLog.w("Playback", "이어듣기 저장 실패") }
        }
    }

    private fun saveSettings() {
        try { store?.savePlaybackSettings(DesktopPlaybackSettings(queue.shuffle, queue.repeat, state.volume)) }
        catch (_: Exception) { AppLog.w("Playback", "재생 설정 저장 실패") }
    }

    /** 이 소스의 서버 정보(인증서 승인 등으로 바뀌면 다시 등록). */
    fun register(server: ServerEntity) { servers[server.id] = server }

    /** 편집·삭제한 소스의 대기 작업과 큐를 지워 이전 연결로 늦게 재생되지 않게 한다. */
    fun unregister(id: Long) {
        servers.remove(id)
        if (queue.current?.serverId == id) {
            generation++
            activeGeneration = -1
            retry.cancel(); loadJob?.cancel(); artJob?.cancel(); lyricsJob?.cancel()
            loadedKey = null
            clearPlaybackSource()
            player?.controls()?.stop()
            queue.replace(queue.tracks.filter { it.serverId != id })
            val track = queue.current
            publish(State(track = track, title = track?.let { stem(it.title) }.orEmpty(),
                artist = track?.artist.orEmpty(), duration = track?.durationMs ?: 0,
                queue = queue.tracks, index = queue.index, shuffle = queue.shuffle,
                repeat = queue.repeat, volume = state.volume))
            restoreLyricOffset()
        } else {
            queue.tracks.indices.reversed().filter { queue.tracks[it].serverId == id }.forEach { queue.remove(it) }
            publishQueue()
        }
        savePosition()
    }

    fun playTracks(tracks: List<AudioTrack>, start: Int) {
        if (tracks.isEmpty()) return
        queueSelected = true
        snapshotWritable = true
        queue.replace(tracks, start)
        retryCount = 0
        playCurrent()
    }

    fun select(index: Int) { if (queue.select(index) != null) { retryCount = 0; playCurrent() } }

    fun remove(index: Int) {
        if (index !in queue.tracks.indices) return
        val wasCurrent = index == queue.index
        queue.remove(index)
        when {
            queue.current == null -> {
                generation++; activeGeneration = -1
                retry.cancel(); loadJob?.cancel(); artJob?.cancel(); lyricsJob?.cancel()
                loadedKey = null
                clearPlaybackSource()
                player?.controls()?.stop()
                publish(State(shuffle = queue.shuffle, repeat = queue.repeat, volume = state.volume))
            }
            wasCurrent -> { retryCount = 0; playCurrent() }
            else -> publishQueue()
        }
        savePosition()
    }

    fun move(from: Int, to: Int) {
        if (from !in queue.tracks.indices || to !in queue.tracks.indices || from == to) return
        queue.move(from, to)
        publishQueue()
        savePosition()
    }

    fun pause() {
        cancelLyrics(markCancelled = true)
        activeGeneration = -1
        playbackIntent++
        retry.cancel(); loadJob?.cancel()
        // 재생 준비 중의 일시정지도 늦은 자동 재생을 막는다.
        if (state.loading || loadedKey != queue.current?.key) { generation++; activeGeneration = -1; loadedKey = null; clearPlaybackSource() }
        player?.controls()?.setPause(true)
        publish(state.copy(playing = false, loading = false))
        savePosition()
    }

    fun toggle() {
        val p = player ?: return
        when {
            queue.current == null -> Unit
            state.loading -> pause()
            loadedKey != queue.current?.key -> playCurrent(state.time)
            p.status().isPlaying -> pause()
            else -> resumeLoadedPlayback()
        }
    }

    private fun resumeLoadedPlayback() {
        activeGeneration = generation
        player?.controls()?.play()
        if (state.lyrics.isEmpty() && state.lyricsCancelled) restartLyrics()
    }

    /** 마지막 곡에서 누르면 일시정지(Android와 같음). */
    fun next() { if (queue.next() != null) { retryCount = 0; playCurrent() } else pause() }

    /** 3초 넘게 들었으면 처음으로, 아니면 이전 곡(Android와 같음). */
    fun previous() { if (state.time > 3_000) seek(0) else if (queue.previous() != null) { retryCount = 0; playCurrent() } }

    fun seek(ms: Long) {
        if (queue.current == null) return
        val target = ms.coerceAtLeast(0).let { if (state.duration > 0) it.coerceAtMost(state.duration) else it }
        if (loadedKey == queue.current?.key) player?.controls()?.setTime(target)
        publish(state.copy(time = target))
        savePosition()
    }

    fun setVolume(value: Int) {
        val v = value.coerceIn(0, 100)
        if (v == state.volume) return
        player?.audio()?.setVolume(v)
        publish(state.copy(volume = v))
        saveSettings()
    }
    /** Swing 스레드에서 즉시 반영한다. 정지 중 선택도 다음 곡/재시도에서 유지한다. */
    fun setEqualizer(profile: EqProfile) {
        if (closed) return
        eqProfile = profile.copy(gains = profile.gains.toList())
        applyEqualizer()
    }

    private fun applyEqualizer() {
        if (closed) return
        val p = player ?: return
        val values = vlcEqValues(eqProfile)
        // 값을 모두 채운 뒤 붙여서 조절 중 프리앰프 없이 부스트만 걸리는 순간을 피한다.
        // vlcj 4.8.3 AudioApi가 교체/해제/플레이어 종료 때 네이티브 EQ를 해제한다.
        val equalizer = values?.let { value ->
            Equalizer(value.gains.size).apply {
                setPreamp(value.preampDb)
                setAmps(value.gains.toFloatArray())
            }
        }
        p.audio().setEqualizer(equalizer)
    }
    fun toggleShuffle() { queue.shuffle = !queue.shuffle; publishQueue(); saveSettings(); savePosition() }
    fun cycleRepeat() { queue.repeat = PlaybackQueueManager.Repeat.entries[(queue.repeat.ordinal + 1) % 3]; publishQueue(); saveSettings(); savePosition() }

    private fun playCurrent(position: Long = 0) {
        val track = queue.current ?: return
        val p = player
        retry.cancel(); loadJob?.cancel(); artJob?.cancel(); lyricsJob?.cancel()
        val expected = ++generation
        activeGeneration = -1
        loadedKey = null
        clearPlaybackSource()
        embeddedArt = false
        p?.controls()?.stop()
        publish(State(track = track, loading = p != null, time = position, title = stem(track.title), queue = queue.tracks,
            index = queue.index, shuffle = queue.shuffle, repeat = queue.repeat, volume = state.volume, duration = track.durationMs, lyricsLoading = p != null,
            error = if (p == null) "VLC를 찾지 못해 재생할 수 없습니다." else null))
        restoreLyricOffset()
        savePosition()
        if (p == null) return
        val server = servers[track.serverId]
        playbackPin = resolver.retainPlayback(track)
        loadJob = ui.launch {
            try {
                // 재생 전에 소스를 열어 보면 VLC의 막연한 오류 대신 접속·인증서 오류를 보여 줄 수 있다.
                val (source, offline) = withContext(Dispatchers.IO) {
                    val offline = resolver.hasOffline(track)
                    resolver.playbackSource(track, server).also { it.length } to offline
                }
                if (expected != generation) return@launch
                val session = PlaybackStreamSession(track.serverId, expected.toString(), source)
                streamSession = session
                val options = buildList { add(":no-video"); if (position > 0) add(":start-time=${position / 1000.0}") }
                AppLog.i("Player", "재생 시작 · ${track.title} · ${if (offline) "오프라인" else server?.type}")
                activeGeneration = expected
                applyEqualizer()
                p.media().play(proxy.url(track.serverId, session.token), *options.toTypedArray())
                loadedKey = track.key
                if (!offline && server != null) loadFolderArtwork(server, track, expected)
                startLyrics(server, track, expected, offlineOnly = offline)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (expected != generation) return@launch
                activeGeneration = -1
                playbackIntent++
                loadedKey = null
                clearPlaybackSource()
                AppLog.playbackError("재생 준비 실패", e)
                val cert = Dialogs.untrusted(e)
                if (cert != null && server != null) { publish(state.copy(loading = false, lyricsLoading = false)); onCertificate(server, cert) { if (expected == generation && queue.current?.key == track.key) playCurrent(position) }; return@launch }
                publish(state.copy(loading = false, lyricsLoading = false, playing = false, error = AppLog.redact(e.message ?: "재생 실패")))
            }
        }
    }

    private fun clearPlaybackSource() {
        streamSession?.invalidate()
        streamSession = null
        playbackPin?.close()
        playbackPin = null
    }

    private fun loadFolderArtwork(server: ServerEntity, track: AudioTrack, expected: Long) {
        artJob = ui.launch {
            val image = withContext(Dispatchers.IO) {
                runCatching { resolver.folderArtwork(server, track.path)?.let { ImageIO.read(ByteArrayInputStream(it)) } }.getOrNull()
            }
            // 곡 안에 들어 있는 표지가 있으면 그것을 우선한다.
            if (expected == generation && !embeddedArt && image != null) publish(state.copy(artwork = image))
        }
    }

    private fun cancelLyrics(markCancelled: Boolean = false) {
        lyricsRequest++
        lyricsJob?.cancel()
        if (markCancelled) publish(state.copy(lyricsCancelled = state.lyricsLoading || state.lyricsCancelled, lyricsLoading = false))
    }

    fun currentLyricsQuery(): LyricsQuery {
        val track = queue.current ?: return LyricsQuery("", "", "", 0)
        return LyricsQuery.from(track.title, state.title.takeIf { it != stem(track.title) }.orEmpty(),
            state.artist.ifEmpty { track.artist }, state.album, state.duration)
    }

    fun findLyrics(artist: String? = null, title: String? = null) {
        if (closed) return
        val manual = title?.trim()?.takeIf { it.isNotEmpty() }?.let { LyricsQuery.manual(artist.orEmpty(), it) }
        restartLyrics(force = true, manual = manual)
    }

    private fun restartLyrics(force: Boolean = false, manual: LyricsQuery? = null) {
        val track = queue.current ?: return
        val server = servers[track.serverId]
        startLyrics(server, track, generation, force, manual)
    }

    fun setOnlineLyrics(enabled: Boolean) {
        if (closed || enabled == onlineEnabled) return
        onlineEnabled = enabled
        onlineEdited = true
        val sequence = ++lyricsWriteSequence
        onlineWriteSequence = sequence
        publish(state.copy(onlineLyrics = enabled))
        saveScope.launch {
            try { lyricsFiles.saveOnlineEnabled(enabled, sequence) }
            catch (_: Exception) { ui.launch { if (!closed) publish(state.copy(lyricsMessage = "온라인 가사 설정 저장 실패")) } }
        }
        cancelLyrics()
        restartLyrics()
    }

    fun adjustLyricOffset(deltaMs: Long) {
        if (closed || !state.lyricOffsetReady || state.lyrics.firstOrNull()?.timeMs?.let { it >= 0 } != true) return
        saveLyricOffset(LyricsSynchronizer.add(state.lyricOffsetMs, deltaMs))
    }

    fun syncLyricToNow(songKey: String, line: LyricLine) {
        if (closed || !state.lyricOffsetReady || state.track?.key != songKey || line !in state.lyrics) return
        val now = if (loadedKey == songKey) player?.status()?.time()?.takeIf { it >= 0 } ?: state.time else state.time
        LyricsSynchronizer.offsetToNow(line, now)?.let(::saveLyricOffset)
    }

    fun seekLyric(songKey: String, line: LyricLine) {
        if (!closed && state.lyricOffsetReady && state.track?.key == songKey && line in state.lyrics)
            LyricsSynchronizer.seekTime(line, state.lyricOffsetMs)?.let(::seek)
    }

    private fun saveLyricOffset(value: Long) {
        val key = queue.current?.key ?: return
        val sequence = ++lyricsWriteSequence
        offsets[key] = value to sequence
        publish(state.copy(lyricOffsetMs = value, lyricsMessage = null))
        saveScope.launch {
            val saved = lyricsFiles.saveOffset(key, value, sequence)
            if (!saved) ui.launch {
                if (!closed && state.track?.key == key && offsets[key]?.second == sequence)
                    publish(state.copy(lyricsMessage = "가사 보정 저장 실패 · 원본 보존"))
            }
        }
    }

    private fun restoreLyricOffset() {
        offsetJob?.cancel()
        val request = ++offsetRequest
        val key = queue.current?.key ?: return
        offsets[key]?.let { publish(state.copy(lyricOffsetMs = it.first, lyricOffsetReady = true)); return }
        offsetJob = ui.launch {
            try {
                val value = withContext(Dispatchers.IO) { lyricsFiles.offset(key) }
                if (!closed && offsetRequest == request && queue.current?.key == key)
                    publish(state.copy(lyricOffsetMs = value, lyricOffsetReady = true))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (!closed && offsetRequest == request && queue.current?.key == key)
                    publish(state.copy(lyricOffsetReady = false, lyricsMessage = "가사 보정 읽기 실패 · 원본 보존"))
            }
        }
    }

    /** Android와 같이 명시 검색은 일시정지 중에도 온라인 설정·캐시를 무시한다. */
    private fun startLyrics(server: ServerEntity?, track: AudioTrack, expected: Long,
                            force: Boolean = false, manual: LyricsQuery? = null, offlineOnly: Boolean = false) {
        cancelLyrics()
        val request = lyricsRequest
        fun current() = !closed && expected == generation && request == lyricsRequest && queue.current?.key == track.key
        publish(state.copy(lyricsLoading = true, lyricsCancelled = false, lyricsMessage = null))
        lyricsJob = ui.launch {
            try {
                val useOffline = offlineOnly || withContext(Dispatchers.IO) { resolver.hasOffline(track) }
                var localSource = "파일 내장"
                val local = if (manual != null) emptyList() else try {
                    server?.let { loadLocalLyrics?.invoke(it, track) }?.let { localSource = it.source; it.lines }
                        ?: LyricsLoader.loadForTrack({ if (useOffline || server == null) null else resolver.sidecar(server, track.path) }, { resolver.playbackSource(track, server) },
                            onSource = { localSource = it })
                } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                currentCoroutineContext().ensureActive()
                if (!current()) return@launch
                if (local.isNotEmpty()) publish(state.copy(lyrics = local, lyricsSource = localSource))
                val result = LyricsLoader.preferTimed(LyricsResult(local, localSource), forceOnline = force) {
                    // 곡 길이·태그가 나올 때까지 잠깐 기다린다(검색어 정확도).
                    var waited = 0
                    while (current() && !(state.duration > 0 && !state.loading) && state.error == null && waited < lyricsMetadataWaitMs) { delay(200); waited += 200 }
                    if (!current()) return@preferTimed LyricsResult()
                    val query = currentLyricsQuery()
                    val enabled = onlineEnabled || force
                    val remote = withContext(Dispatchers.IO) { onlineLyrics.loadResult(manual ?: query, enabled, force) }
                    currentCoroutineContext().ensureActive()
                    if (manual != null && remote.lines.isNotEmpty() && current()) {
                        withContext(Dispatchers.IO) { lyricsStorage.write(query, remote.lines, remote.source) }
                    }
                    remote
                }
                currentCoroutineContext().ensureActive()
                if (current()) publish(state.copy(lyrics = result.lines, lyricsSource = result.source, lyricsLoading = false))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                AppLog.w("Lyrics", "가사 불러오기 실패")
                if (current()) publish(state.copy(lyricsLoading = false, lyricsMessage = "가사 불러오기 실패 · 다시 찾기"))
            }
        }
    }

    private fun refreshMeta() {
        if (closed) return
        val p = player ?: return
        val track = queue.current ?: return
        if (loadedKey != track.key) return
        val meta = p.media().meta()
        val title = meta.get(Meta.TITLE)
        val art = meta.get(Meta.ARTWORK_URL)?.takeIf { it.startsWith("file:") }?.let { url ->
            runCatching { ImageIO.read(File(URI(url))) }.getOrNull()
        }
        if (art != null) embeddedArt = true
        val info = runCatching {
            p.media().info().audioTracks().firstOrNull()?.let { formatAudioInfo(it.codecName() ?: it.codecDescription() ?: "", it.rate(), it.channels(), it.bitRate()) }
        }.getOrNull().orEmpty()
        publish(state.copy(
            title = displayTitle(TagText.repair(title), track.title),
            artist = TagText.repair(meta.get(Meta.ARTIST)),
            album = TagText.repair(meta.get(Meta.ALBUM)),
            audioInfo = info.ifEmpty { state.audioInfo },
            artwork = art ?: state.artwork,
        ))
    }

    private fun publishQueue() = publish(state.copy(queue = queue.tracks, index = queue.index, shuffle = queue.shuffle, repeat = queue.repeat))

    private fun publish(next: State) {
        check(SwingUtilities.isEventDispatchThread())
        state = next.copy(onlineLyrics = onlineEnabled)
        onState(state)
    }

    /**
     * VLC 스레드의 이벤트를 Swing 스레드로 넘긴다. 이벤트가 온 순간의 세대를 함께 넘겨,
     * 그사이 곡이 바뀌었거나(이전 곡의 끝·오류·시간) 닫혔으면 버린다.
     */
    private fun fromVlc(block: () -> Unit) {
        val intent = playbackIntent
        val gen = activeGeneration
        SwingUtilities.invokeLater { if (!closed && gen >= 0 && gen == generation && intent == playbackIntent) block() }
    }

    private inner class PlayerEvents : MediaPlayerEventAdapter() {
        override fun playing(mediaPlayer: MediaPlayer?) = fromVlc {
            applyEqualizer()
            publish(state.copy(playing = true, loading = false, error = null)); refreshMeta()
        }
        override fun paused(mediaPlayer: MediaPlayer?) = fromVlc { cancelLyrics(markCancelled = true); publish(state.copy(playing = false)); savePosition() }
        override fun stopped(mediaPlayer: MediaPlayer?) = fromVlc { publish(state.copy(playing = false)) }
        override fun timeChanged(mediaPlayer: MediaPlayer?, newTime: Long) = fromVlc {
            publish(state.copy(time = newTime))
            if (kotlin.math.abs(newTime - lastSavedTime) >= 5_000) savePosition()
        }
        override fun lengthChanged(mediaPlayer: MediaPlayer?, newLength: Long) = fromVlc { publish(state.copy(duration = newLength)) }
        override fun finished(mediaPlayer: MediaPlayer?) = fromVlc {
            if (queue.next(automatic = true) != null) { retryCount = 0; playCurrent() } else { publish(state.copy(playing = false)); savePosition() }
        }
        override fun error(mediaPlayer: MediaPlayer?) = fromVlc {
            if (retryCount++ < 1) {
                val time = state.time; val expected = generation; val intent = playbackIntent; val key = queue.current?.key
                retry.schedule { if (generation == expected && playbackIntent == intent && queue.current?.key == key) playCurrent(time) }
            } else {
                AppLog.playbackError("오디오 스트림 또는 디코딩 오류")
                publish(state.copy(playing = false, loading = false, lyricsLoading = false, error = "재생 실패: 도움말 → 로그 폴더에서 최근 재생 오류를 확인해 주세요."))
            }
        }
    }

    /** Swing 스레드에서 부른다(예약된 이벤트가 해제된 player를 건드리지 않도록 먼저 closed를 세운다). */
    override fun close() {
        if (closed) return
        offsets.forEach { (key, value) ->
            if (!lyricsFiles.saveOffset(key, value.first, value.second)) AppLog.w("Lyrics", "종료 시 가사 보정 저장 실패")
        }
        if (onlineEdited) try { lyricsFiles.saveOnlineEnabled(onlineEnabled, onlineWriteSequence) }
        catch (_: Exception) { AppLog.w("Lyrics", "종료 시 온라인 가사 설정 저장 실패") }
        // 오래된 비동기 저장은 sequence로 거절한다. 정지로 시각이 0이 되기 전에 마지막 상태를 저장한다.
        if (store != null && snapshotWritable) {
            try { store.savePlaybackSnapshot(snapshot(), ++saveSequence) }
            catch (_: Exception) { AppLog.w("Playback", "종료 시 이어듣기 저장 실패") }
        }
        saveScope.cancel()
        closed = true
        generation++
        activeGeneration = -1
        clearPlaybackSource()
        retry.cancel()
        ui.cancel()
        runCatching { player?.controls()?.stop() }
        runCatching { player?.release() }
        runCatching { proxy.close() }
    }

    /** Suspend after close so cancelled file readers cannot recreate data after shutdown/cleanup. */
    suspend fun awaitClosed() {
        check(closed)
        ui.coroutineContext.job.join()
        saveScope.coroutineContext.job.join()
    }

    companion object {
        fun stem(name: String) = name.substringBeforeLast('.', name)

        /** VLC는 HTTP 주소로 열면 제목이 비거나 'stream'이 되므로 그때는 파일 이름을 쓴다. */
        fun displayTitle(meta: String?, fileName: String): String {
            val t = meta?.trim().orEmpty()
            return if (t.isEmpty() || t == "stream" || t.startsWith("stream?") || t.startsWith("http://127.0.0.1")) stem(fileName) else t
        }
    }
}
