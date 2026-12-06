package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.FolderFavorite
import javax.swing.JOptionPane
import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.model.LyricLine
import com.siroloki.slmusic.data.model.MediaItem
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.security.ServerCertificateStore
import com.siroloki.slmusic.data.security.UntrustedCertificateException
import com.siroloki.slmusic.domain.lyrics.LyricsResult
import com.siroloki.slmusic.domain.lyrics.LyricsSynchronizer
import com.siroloki.slmusic.domain.lyrics.lyricsStatusText
import com.siroloki.slmusic.domain.player.PlaybackQueueManager
import com.siroloki.slmusic.domain.player.EqPreset
import com.siroloki.slmusic.ui.browser.BrowserNavigation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Image
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.JSplitPane
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.WindowConstants
import javax.swing.text.JTextComponent
import javax.swing.JCheckBox
import javax.swing.JTextField
import javax.swing.JPopupMenu
import javax.swing.JMenuItem
import java.awt.event.KeyAdapter

/**
 * 2026-11-15 1단계: 서버 접속(또는 내 PC 폴더) → 폴더·ZIP 탐색 → 곡 더블클릭 시 그 폴더의 곡들을 재생 목록으로 재생.
 * 왼쪽 저장 소스·폴더 즐겨찾기, 가운데 탐색, 오른쪽 재생·가사·재생 목록.
 * 키: Space 재생/일시정지, ←/→ 10초, Ctrl+←/→ 이전/다음 곡(글 입력 칸에 있을 때는 동작하지 않음).
 */
class MainWindow(private val vlc: VlcRuntime, private val offline: DesktopOfflineStorage? = null) : JFrame("SLmusic") {
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private val store = DesktopStore(AppPaths.dataDir)
    private var eqSettings = store.equalizer()
    private val resolver = DesktopSourceResolver(AppPaths.cacheDir, { id -> store.password(id).orEmpty() }, offline = offline)
    private val player = MusicPlayer(vlc.factory, resolver, ::render, ::askCertificate, store)
    private val downloads = offline?.let { DesktopDownloads(it, store::server, resolver::list,
        { s, path -> resolver.downloadSource(s, path) }, { message -> status.text = message }) }
    private var downloadsDialog: DownloadsDialog? = null
    private var closing = false
    private val serverModel = DefaultListModel<ServerEntity>()
    private val serverList = JList(serverModel)
    private val favoriteModel = DefaultListModel<FolderFavorite>()
    private val favoriteList = JList(favoriteModel)
    private val favoriteButton = JButton("★ 즐겨찾기 추가")

    // 탐색
    private val pathLabel = JLabel(" ")
    private val upButton = JButton("↑ 위로")
    private val refreshButton = JButton("새로고침")
    private val playAllButton = JButton("▶ 폴더 전체 재생")
    private val fileModel = DefaultListModel<MediaItem>()
    private val fileList = JList(fileModel)
    private var lyricStems = emptySet<String>()

    // 재생
    private val artLabel = JLabel("", SwingConstants.CENTER)
    private val titleLabel = JLabel("재생 중인 곡 없음")
    private val artistLabel = JLabel(" ")
    private val infoLabel = JLabel(" ")
    private val timeLabel = JLabel("0:00 / 0:00")
    private val seek = JSlider(0, 1000, 0)
    private val prevButton = JButton("◀◀")
    private val playButton = JButton("▶")
    private val nextButton = JButton("▶▶")
    private val shuffleButton = JButton("섞기: 끔")
    private val repeatButton = JButton("반복: 끔")
    private val volume = JSlider(0, 100, 80)
    private val eqPresets = EqPreset.oneTouch + EqPreset.CUSTOM
    private val eqCombo = JComboBox(eqPresets.map { it.label }.toTypedArray())
    private val eqNotice = JLabel(" ", SwingConstants.CENTER)
    private var updatingEq = false
    private val queueModel = DefaultListModel<AudioTrack>()
    private val queueList = JList(queueModel)
    private val lyricsModel = DefaultListModel<LyricLine>()
    private val lyricsList = JList(lyricsModel)
    private val lyricsStatus = JLabel(" ")
    private val lyricsFind = JButton("다시 찾기")
    private val lyricsSearch = JButton("수동 검색")
    private val lyricsEarlier = JButton("−0.5초")
    private val lyricsLater = JButton("+0.5초")
    private val lyricsOffset = JLabel("+0.0초")
    private val lyricsOnline = JCheckBox("온라인 가사", true)
    private val lyricsFollow = LyricsFollowState()
    private lateinit var lyricsScroll: JScrollPane
    private lateinit var lyricsSplit: JSplitPane
    private lateinit var browserSplit: JSplitPane
    private var lyricsFont = store.uiSettings().lyricsFontSize
    private var lyricIndex = -1
    private val status = JLabel("왼쪽에서 소스를 추가하거나 저장한 소스를 더블클릭하세요.")

    private var server: ServerEntity? = null
    private var navigation: BrowserNavigation? = null
    private var items = emptyList<MediaItem>()
    private var loadJob: Job? = null
    private var updatingSeek = false
    private var updatingVolume = false
    private var mediaKeys: GlobalMediaKeys? = null
    private var current = MusicPlayer.State()

    init {
        defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
        ServerCertificateStore.initialize(AppPaths.certificateFile)
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, browserPanel(), playerPanel()).apply { resizeWeight = 1.0 }
        browserSplit = split
        val main = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sourcesPanel(), split).apply { resizeWeight = 0.0; dividerLocation = 245 }
        // 2026-11-16 사용자 요청: 기존 칸 폭은 그대로 두고 오른쪽에 가사 칸을 새로 붙인다(창이 그만큼 넓어짐).
        lyricsSplit = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, main, lyricsColumn()).apply { resizeWeight = 1.0 }
        contentPane.add(lyricsSplit, BorderLayout.CENTER)
        status.border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
        contentPane.add(status, BorderLayout.SOUTH)
        upButton.addActionListener { navigation?.let { if (it.back()) load() } }
        refreshButton.addActionListener { load() }
        playAllButton.addActionListener { play(BrowserNavigation.audio(items).firstOrNull()) }
        favoriteButton.addActionListener { addFavorite() }
        reloadSources()
        player.setEqualizer(eqSettings.profile)
        renderEqualizer()
        installKeys()
        store.servers().forEach(player::register)
        player.restore()
        if (System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)) {
            mediaKeys = GlobalMediaKeys(WindowsMediaKeyBackend(), { command ->
                when (command) {
                    MediaCommand.TOGGLE -> player.toggle()
                    MediaCommand.NEXT -> player.next()
                    MediaCommand.PREVIOUS -> player.previous()
                    MediaCommand.STOP -> player.pause()
                }
            }, { failed ->
                AppLog.w("MediaKeys", "다른 앱 사용 등으로 미디어 키 ${failed.size}개 등록 실패")
                status.text = "외부 미디어 키 일부를 등록하지 못했습니다. 다른 재생 앱을 닫고 SLmusic을 다시 켜 주세요."
            })
        }
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) {
                if (closing) return
                closing = true
                mediaKeys?.close()
                downloadsDialog?.dispose()
                loadJob?.cancel()
                isVisible = false
                runCatching { player.close() }  // Swing 스레드에서 닫아야 예약된 VLC 이벤트가 해제된 player를 건드리지 않는다
                ui.launch {
                    downloads?.shutdown()
                    player.awaitClosed()
                    withContext(Dispatchers.IO) {
                        runCatching { resolver.close() }
                        runCatching { offline?.close() }
                    }
                    System.exit(0)
                }
            }
        })
        if (!vlc.available) status.text = "VLC를 찾지 못해 재생할 수 없습니다. (도움말 → 로그 폴더 열기)"
        render(current)
        // 작업 표시줄을 뺀 사용 가능 영역 안에 창을 둔다(작은 노트북에서 화면 밖으로 나가지 않게, 덱스 검증 지적 2 보완).
        val usable = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        setSize(minOf(BASE_WIDTH + LYRICS_WIDTH, usable.width), minOf(760, usable.height))
        minimumSize = Dimension(minOf(SOURCES_WIDTH + FILES_MIN_WIDTH + PLAYER_MIN_WIDTH + LYRICS_MIN_WIDTH + 40, usable.width),
            minOf(600, usable.height))
        // 처음 열 때 기존 영역은 원래 폭(BASE_WIDTH), 남는 폭은 가사 칸. 창을 키우거나 줄이면 기존 영역이 따라간다.
        addWindowListener(object : WindowAdapter() {
            override fun windowOpened(e: WindowEvent) {
                // 2026-11-16: 네 칸이 들어가지 않는 좁은 화면(파일 칸 300px 미만, 예 1024·1152)은 가사 칸을 숨긴 채 연다(덱스 재검증 지적).
                val total = lyricsSplit.width - lyricsSplit.dividerSize
                val filesIfShown = total - LYRICS_MIN_WIDTH - SOURCES_WIDTH - PLAYER_MIN_WIDTH - 2 * lyricsSplit.dividerSize
                if (filesIfShown < FILES_COLLAPSE_WIDTH) {
                    setLyricsColumnVisible(false)
                    status.text = "화면이 좁아 가사 칸을 숨겼습니다. 보기 → 가사 칸으로 열 수 있습니다."
                } else layoutColumns()
            }
        })
        setLocationRelativeTo(null)
    }

    // ---------------------------------------------------------------- 화면 구성

    private fun sourcesPanel(): JPanel {
        fun action(text: String, run: () -> Unit) = JButton(text).apply { addActionListener { storeAction(run) } }
        fun doubleClick(list: JList<*>, run: () -> Unit) {
            list.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) storeAction(run) }
            })
            list.addKeyListener(object : java.awt.event.KeyAdapter() {
                override fun keyPressed(e: KeyEvent) { if (e.keyCode == KeyEvent.VK_ENTER) storeAction(run) }
            })
        }
        serverList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        favoriteList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        serverList.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                val s = value as ServerEntity
                return super.getListCellRendererComponent(list, "${s.name} (${if (s.type == ServerType.LOCAL) "내 PC" else s.type.name})", index, selected, focus)
            }
        }
        favoriteList.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component =
                super.getListCellRendererComponent(list, (value as FolderFavorite).name, index, selected, focus)
        }
        doubleClick(serverList) { serverList.selectedValue?.let { openSource(it) } }
        doubleClick(favoriteList) { favoriteList.selectedValue?.let { openFavorite(it) } }
        val sources = JPanel(BorderLayout()).apply {
            border = BorderFactory.createTitledBorder("저장한 소스")
            add(JScrollPane(serverList), BorderLayout.CENTER)
            add(JPanel(java.awt.GridLayout(0, 1, 2, 2)).apply {
                add(action("서버 추가") { editSource(null) })
                add(action("내 PC 폴더 추가") { openLocal() })
                add(JPanel().apply {
                    add(action("편집") { serverList.selectedValue?.let { editSource(it) } })
                    add(action("삭제") { deleteSource() })
                })
            }, BorderLayout.SOUTH)
        }
        val favorites = JPanel(BorderLayout()).apply {
            border = BorderFactory.createTitledBorder("폴더 즐겨찾기")
            add(JScrollPane(favoriteList), BorderLayout.CENTER)
            add(JPanel().apply {
                add(action("이름 바꾸기") {
                    val f = favoriteList.selectedValue ?: return@action
                    val name = JOptionPane.showInputDialog(this@MainWindow, "즐겨찾기 이름", f.name) ?: return@action
                    store.renameFavorite(f.id, name); reloadSources()
                })
                add(action("삭제") { favoriteList.selectedValue?.let { store.deleteFavorite(it.id); reloadSources() } })
            }, BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout()).apply {
            preferredSize = Dimension(245, 600)
            add(JSplitPane(JSplitPane.VERTICAL_SPLIT, sources, favorites).apply { resizeWeight = 0.55 }, BorderLayout.CENTER)
        }
    }

    private fun storeAction(run: () -> Unit) {
        try { run() } catch (e: Exception) { Dialogs.error(this, "저장 작업 실패", AppLog.redact(e.message ?: e.javaClass.simpleName)) }
    }

    private fun reloadSources() {
        val selected = serverList.selectedValue?.id
        serverModel.clear(); store.servers().forEach { serverModel.addElement(it) }
        (0 until serverModel.size()).firstOrNull { serverModel[it].id == selected }?.let { serverList.selectedIndex = it }
        favoriteModel.clear(); store.favorites().forEach { favoriteModel.addElement(it) }
    }

    private fun editSource(existing: ServerEntity?) {
        val dialog = ServerEditDialog(this, store, existing)
        dialog.isVisible = true
        val saved = dialog.saved?.let { store.server(it) } ?: return
        player.unregister(saved.id)
        player.register(saved)
        reloadSources()
        if (existing == null || server?.id == saved.id) openSource(saved)
    }

    private fun deleteSource() {
        val s = serverList.selectedValue ?: return
        if (JOptionPane.showConfirmDialog(this, "${s.name}의 접속 정보와 즐겨찾기를 삭제합니다.", "소스 삭제", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        store.deleteServer(s.id)
        val certificateCleanup = runCatching { ServerCertificateStore.get().forget(s) }
        player.unregister(s.id)
        if (server?.id == s.id) {
            loadJob?.cancel(); server = null; navigation = null
            items = emptyList(); lyricStems = emptySet(); fileModel.clear(); pathLabel.text = " "
            title = "SLmusic"; status.text = "소스를 삭제했습니다."
        }
        reloadSources()
        certificateCleanup.onFailure { Dialogs.error(this, "인증서 정리 실패", it.message.orEmpty()) }
    }

    private fun addFavorite() = storeAction {
        val s = server ?: return@storeAction
        val nav = navigation ?: return@storeAction
        val name = JOptionPane.showInputDialog(this, "즐겨찾기 이름", nav.crumbs.last().second) ?: return@storeAction
        val id = store.addFavorite(FolderFavorite(serverId = s.id, path = nav.path, name = name))
        status.text = when { id > 0 -> "즐겨찾기에 추가했습니다."; id == -1L -> "이미 즐겨찾기에 있는 폴더입니다."; else -> "소스를 찾을 수 없습니다." }
        reloadSources()
    }

    private fun openFavorite(favorite: FolderFavorite) {
        val s = store.server(favorite.serverId) ?: return
        openSource(s, favorite.path, favorite.name)
    }

    /** 넓은 화면: 가사 400·재생 390. 좁으면 파일 목록 최소 폭을 지키도록 가사→재생 순으로 줄인다(덱스 검증 지적 2). */
    private fun layoutColumns() {
        val total = lyricsSplit.width - lyricsSplit.dividerSize
        if (lyricsSplit.rightComponent.isVisible) {
            val lyricsW = (total - (SOURCES_WIDTH + FILES_MIN_WIDTH + PLAYER_MIN_WIDTH + 2 * lyricsSplit.dividerSize))
                .coerceIn(LYRICS_MIN_WIDTH, LYRICS_WIDTH)
            lyricsSplit.dividerLocation = total - lyricsW
        }
        SwingUtilities.invokeLater {
            val inner = browserSplit.width - browserSplit.dividerSize
            val playerW = (inner - FILES_MIN_WIDTH).coerceIn(PLAYER_MIN_WIDTH, PLAYER_WIDTH)
            browserSplit.dividerLocation = inner - playerW
        }
    }

    /** 가사 칸 보이기/숨기기(보기 메뉴). 숨기면 JSplitPane이 기존 세 칸에 폭을 모두 준다. */
    val lyricsColumnVisible: Boolean get() = lyricsSplit.rightComponent.isVisible
    fun setLyricsColumnVisible(visible: Boolean) {
        lyricsSplit.rightComponent.isVisible = visible
        lyricsSplit.revalidate()
        SwingUtilities.invokeLater { layoutColumns() }
    }

    private fun browserPanel(): JPanel {
        val p = JPanel(BorderLayout(4, 4))
        p.border = BorderFactory.createEmptyBorder(4, 8, 0, 4)
        p.minimumSize = Dimension(FILES_MIN_WIDTH, 300)
        // 2026-11-16: 버튼을 두 줄(탐색 / 오프라인 저장)로 나눠 칸이 좁아도 잘리지 않게 한다.
        val top = JPanel(BorderLayout())
        // 2026-11-16: 좁은 화면에서 넘친 버튼이 숨지 않도록 줄바꿈 배치(WrapLayout).
        top.add(JPanel(WrapLayout()).apply { add(upButton); add(refreshButton); add(playAllButton); add(favoriteButton) }, BorderLayout.NORTH)
        top.add(pathLabel, BorderLayout.SOUTH)
        top.add(JPanel(WrapLayout()).apply {
            add(JButton("선택 항목 저장").apply { addActionListener {
                val s = server ?: return@addActionListener
                val item = fileList.selectedValue ?: return@addActionListener
                if (item.isAudio || item.isDirectory) saveOffline(s, item.path, item.name, item.isDirectory)
                else status.text = "ZIP을 연 뒤 안의 곡이나 폴더를 선택해 주세요."
            } })
            add(JButton("현재 폴더 저장 (하위 포함)").apply { addActionListener {
                val s = server ?: return@addActionListener
                val nav = navigation ?: return@addActionListener
                saveOffline(s, nav.path, nav.crumbs.last().second, true)
            } })
            add(JButton("오프라인 저장 목록").apply { addActionListener { openDownloads() } })
        }, BorderLayout.CENTER)
        p.add(top, BorderLayout.NORTH)
        fileList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        fileList.cellRenderer = FileRenderer()
        fileList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) fileList.selectedValue?.let { open(it) } }
        })
        fileList.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> fileList.selectedValue?.let { open(it) }
                    KeyEvent.VK_BACK_SPACE -> navigation?.let { if (it.back()) load() }
                }
            }
        })
        p.add(JScrollPane(fileList), BorderLayout.CENTER)
        return p
    }

    private fun saveOffline(s: ServerEntity, path: String, name: String, folder: Boolean) {
        val service = downloads ?: run { openDownloads(); return }
        service.enqueue(AudioTrack("${s.id}|$path", s.id, path, name), folder)
        openDownloads()
    }

    private fun openDownloads() {
        val service = downloads ?: run {
            Dialogs.error(this, "오프라인 저장소를 열지 못했습니다", "다른 SLmusic이 저장소를 사용 중이거나 저장 폴더를 읽을 수 없습니다.\n원본 데이터는 덮어쓰지 않았습니다. 다른 실행과 폴더 권한을 확인한 뒤 다시 시작해 주세요.")
            return
        }
        val dialog = downloadsDialog?.takeIf { it.isDisplayable }
            ?: DownloadsDialog(this, service, player::playTracks).also { downloadsDialog = it }
        dialog.isVisible = true
        dialog.toFront()
    }

    private fun playerPanel(): JPanel {
        val p = JPanel(BorderLayout(6, 6))
        p.border = BorderFactory.createEmptyBorder(4, 4, 0, 8)
        val now = JPanel()
        now.layout = BoxLayout(now, BoxLayout.Y_AXIS)
        artLabel.preferredSize = Dimension(ART, ART); artLabel.maximumSize = Dimension(ART, ART)
        artLabel.border = BorderFactory.createLineBorder(UIManager.getColor("Separator.foreground") ?: java.awt.Color.GRAY)
        artLabel.alignmentX = Component.CENTER_ALIGNMENT
        titleLabel.font = titleLabel.font.deriveFont(Font.BOLD, titleLabel.font.size2D + 5f)
        listOf(titleLabel, artistLabel, infoLabel, timeLabel).forEach { it.alignmentX = Component.CENTER_ALIGNMENT }
        listOf(prevButton, playButton, nextButton, shuffleButton, repeatButton).forEach { it.isFocusable = false }
        seek.isFocusable = false; volume.isFocusable = false
        prevButton.addActionListener { player.previous() }
        playButton.addActionListener { player.toggle() }
        nextButton.addActionListener { player.next() }
        shuffleButton.addActionListener { player.toggleShuffle() }
        repeatButton.addActionListener { player.cycleRepeat() }
        volume.addChangeListener { if (!updatingVolume) player.setVolume(volume.value) }
        seek.addChangeListener {
            if (updatingSeek || current.duration <= 0) return@addChangeListener
            val target = seek.value * current.duration / 1000
            timeLabel.text = "${formatTime(target)} / ${formatTime(current.duration)}"
            if (!seek.valueIsAdjusting) player.seek(target)
        }
        now.add(artLabel); now.add(Box.createVerticalStrut(8))
        now.add(titleLabel); now.add(artistLabel); now.add(infoLabel)
        now.add(Box.createVerticalStrut(6)); now.add(seek); now.add(timeLabel)
        now.add(JPanel().apply { add(prevButton); add(playButton); add(nextButton) })
        now.add(JPanel().apply { add(shuffleButton); add(repeatButton); add(JLabel("볼륨")); add(volume.apply { preferredSize = Dimension(100, preferredSize.height) }) })
        eqCombo.accessibleContext.accessibleName = "EQ 프리셋"
        eqCombo.selectedIndex = eqPresets.indexOf(eqSettings.preset)
        eqCombo.addActionListener {
            if (!updatingEq) {
                val preset = eqPresets[eqCombo.selectedIndex]
                if (changeEqualizer(eqSettings.copy(preset = preset)) && preset == EqPreset.CUSTOM) openEqualizer()
            }
        }
        now.add(JPanel().apply {
            add(JLabel("EQ")); add(eqCombo)
            add(JButton("직접 조절…").apply { addActionListener { openEqualizer() } })
        })
        eqNotice.alignmentX = Component.CENTER_ALIGNMENT
        eqNotice.font = eqNotice.font.deriveFont(eqNotice.font.size2D - 1f)
        now.add(eqNotice)
        p.add(now, BorderLayout.NORTH)
        queueList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        queueList.cellRenderer = QueueRenderer()
        queueList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) queueList.selectedIndex.takeIf { it >= 0 }?.let { player.select(it) } }
        })
        // 가사: 지금 줄을 굵게 표시하고 따라 내려간다. 줄을 더블클릭하면 그 시각으로 이동(시간 정보가 있을 때).
        lyricsList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        val queuePanel = JPanel(BorderLayout(2, 2)).apply {
            add(JScrollPane(queueList), BorderLayout.CENTER)
            add(JPanel().apply {
                add(JButton("선택 재생").apply { addActionListener { player.select(queueList.selectedIndex) } })
                add(JButton("위로").apply { addActionListener {
                    val i = queueList.selectedIndex
                    if (i > 0) { player.move(i, i - 1); queueList.selectedIndex = i - 1 }
                } })
                add(JButton("아래로").apply { addActionListener {
                    val i = queueList.selectedIndex
                    if (i >= 0 && i < queueModel.size - 1) { player.move(i, i + 1); queueList.selectedIndex = i + 1 }
                } })
                add(JButton("제거").apply { addActionListener {
                    val i = queueList.selectedIndex
                    if (i >= 0) {
                        player.remove(i)
                        if (!queueModel.isEmpty) queueList.selectedIndex = i.coerceAtMost(queueModel.size - 1)
                    }
                } })
            }, BorderLayout.SOUTH)
        }
        queuePanel.border = BorderFactory.createTitledBorder("재생 목록")
        p.add(queuePanel, BorderLayout.CENTER)
        // 가사 탭을 빼도 재생 칸이 예전 폭(약 390px)을 유지하게 한다(큐 버튼 4개가 한 줄에 보이는 폭).
        p.preferredSize = Dimension(PLAYER_WIDTH, 600)
        p.minimumSize = Dimension(PLAYER_MIN_WIDTH, 300)
        return p
    }

    /** 2026-11-16: 가사 전용 칸(창 높이 전체). 원래 '가사' 탭 내용을 옮기고 글자 크기 선택을 더함. */
    private fun lyricsColumn(): JPanel {
        lyricsList.cellRenderer = LyricsRenderer()
        lyricsList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val line = lyricsList.selectedValue ?: return
                current.track?.key?.let { player.seekLyric(it, line) }
            }
            override fun mousePressed(e: MouseEvent) { lyricsFollow.userInteraction(); lyricPopup(e) }
            override fun mouseReleased(e: MouseEvent) { lyricPopup(e) }
        })
        lyricsList.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) { lyricsFollow.userInteraction() }
        })
        lyricsScroll = JScrollPane(lyricsList).apply {
            addMouseWheelListener { lyricsFollow.userInteraction() }
            verticalScrollBar.addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) { lyricsFollow.userInteraction() }
                override fun mouseReleased(e: MouseEvent) { lyricsFollow.userInteraction() }
            })
            verticalScrollBar.addAdjustmentListener { if (it.valueIsAdjusting) lyricsFollow.userInteraction() }
        }
        lyricsFind.addActionListener { player.findLyrics() }
        lyricsSearch.addActionListener { showLyricsSearch() }
        lyricsEarlier.addActionListener { player.adjustLyricOffset(-500) }
        lyricsLater.addActionListener { player.adjustLyricOffset(500) }
        lyricsEarlier.toolTipText = "가사를 0.5초 빠르게"
        lyricsLater.toolTipText = "가사를 0.5초 늦게"
        lyricsOffset.toolTipText = "가사 보정: 음수는 빠르게, 양수는 늦게"
        lyricsOnline.addActionListener { player.setOnlineLyrics(lyricsOnline.isSelected) }
        val lyricsPanel = JPanel(BorderLayout(2, 2)).apply {
            border = BorderFactory.createTitledBorder("가사")
            lyricsStatus.border = BorderFactory.createEmptyBorder(2, 6, 2, 6)
            add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(lyricsStatus)
                // 2026-11-16: 좁은 가사 칸(1366 화면 275px)에서 한 줄에 넘치면 '온라인 가사'가 숨겨져 줄바꿈 배치로 바꾼다.
                add(JPanel(WrapLayout(java.awt.FlowLayout.CENTER)).apply { add(lyricsFind); add(lyricsSearch); add(lyricsOnline) })
                add(JPanel().apply { add(lyricsEarlier); add(lyricsOffset); add(lyricsLater) })
            }, BorderLayout.NORTH)
            add(lyricsScroll, BorderLayout.CENTER)
            add(JButton("현재 가사 따라가기").apply { addActionListener {
                lyricsFollow.reset()
                requestFocusInWindow()
                if (lyricIndex >= 0) lyricsList.ensureIndexIsVisible(lyricIndex)
            } }, BorderLayout.SOUTH)
        }
        val sizeBox = JComboBox(LyricsFontSize.entries.map { it.label }.toTypedArray()).apply {
            selectedIndex = lyricsFont.ordinal
            toolTipText = "가사 글자 크기"
            addActionListener {
                val next = LyricsFontSize.entries[selectedIndex]
                if (next == lyricsFont) return@addActionListener
                try { store.saveUiSettings(store.uiSettings().copy(lyricsFontSize = next)) }
                catch (e: Exception) { AppLog.w("UI", "가사 글자 크기 저장 실패", e) }
                lyricsFont = next
                // JList 는 줄 높이를 캐시한다. 고정 높이를 잠깐 바꿨다 되돌려 다시 계산하게 한다(덱스 검증 지적 1).
                lyricsList.fixedCellHeight = 1
                lyricsList.fixedCellHeight = -1
                lyricsList.revalidate()
                lyricsList.repaint()
                if (lyricIndex >= 0) lyricsList.ensureIndexIsVisible(lyricIndex)
            }
        }
        lyricsPanel.add(JPanel(BorderLayout()).apply {
            add(lyricsPanel.getComponent(0), BorderLayout.CENTER)
            add(JPanel().apply { add(JLabel("글자 크기")); add(sizeBox) }, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        lyricsPanel.preferredSize = Dimension(LYRICS_WIDTH, 600)
        lyricsPanel.minimumSize = Dimension(LYRICS_MIN_WIDTH, 200)
        return lyricsPanel
    }

    private fun changeEqualizer(next: DesktopEqSettings): Boolean {
        return try {
            store.saveEqualizer(next)
            eqSettings = next
            player.setEqualizer(next.profile)
            renderEqualizer()
            true
        } catch (e: Exception) {
            renderEqualizer()
            Dialogs.error(this, "EQ 변경 실패", AppLog.redact(e.message ?: e.javaClass.simpleName))
            false
        }
    }

    private fun renderEqualizer() {
        updatingEq = true
        try { eqCombo.selectedIndex = eqPresets.indexOf(eqSettings.preset) }
        finally { updatingEq = false }
        eqNotice.text = when (eqSettings.preset) {
            EqPreset.NIGHT -> "EQ 곡선만 적용 · 압축기 없음"
            EqPreset.VOCAL -> "EQ 곡선만 적용 · 보컬 포커스 없음"
            EqPreset.OFF -> "원음 · EQ 해제"
            else -> "소리 깨짐을 줄이기 위해 EQ 음량을 낮춥니다."
        }
    }

    private fun openEqualizer() {
        if (eqSettings.preset != EqPreset.CUSTOM && !changeEqualizer(eqSettings.copy(preset = EqPreset.CUSTOM))) return
        EqualizerDialog(this, eqSettings.customGains) { gains ->
            changeEqualizer(eqSettings.copy(preset = EqPreset.CUSTOM, customGains = gains))
        }.isVisible = true
    }

    private fun installKeys() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { e ->
            if (e.id != KeyEvent.KEY_PRESSED || !isActive || e.component is JTextComponent ||
                e.component is JComboBox<*> || SwingUtilities.getAncestorOfClass(JComboBox::class.java, e.component) != null) return@addKeyEventDispatcher false
            val ctrl = e.isControlDown
            when {
                e.keyCode == KeyEvent.VK_SPACE -> { player.toggle(); true }
                ctrl && e.keyCode == KeyEvent.VK_RIGHT -> { player.next(); true }
                ctrl && e.keyCode == KeyEvent.VK_LEFT -> { player.previous(); true }
                e.keyCode == KeyEvent.VK_RIGHT -> { player.seek(current.time + 10_000); true }
                e.keyCode == KeyEvent.VK_LEFT -> { player.seek(current.time - 10_000); true }
                else -> false
            }
        }
    }

    // ---------------------------------------------------------------- 소스 열기·탐색

    private fun openLocal() {
        val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "음악 폴더 선택" }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val id = store.saveServer(ServerForm.local(0, chooser.selectedFile), "")
        reloadSources()
        openSource(store.server(id)!!)
    }

    private fun openSource(s: ServerEntity, path: String = s.rootPath, label: String = s.name) {
        server = s
        player.register(s)
        navigation = BrowserNavigation(path, label)
        title = "SLmusic · ${if (s.type == ServerType.LOCAL) "내 PC" else s.type.name} · ${s.name}"
        load()
    }

    private fun open(item: MediaItem) {
        val nav = navigation ?: return
        when {
            item.isDirectory -> { nav.enter(item.path, item.name); load() }
            item.isZip -> { nav.enter(item.path + "!/", item.name); load() }
            item.isAudio -> play(item)
            else -> status.text = "재생할 수 있는 음악 파일이 아닙니다: ${item.name}"
        }
    }

    /** 이 폴더의 곡 전체를 재생 목록으로, 고른 곡부터(Android FileBrowserActivity.play와 같음). */
    private fun play(item: MediaItem?) {
        val s = server ?: return
        if (item == null) return
        if (!vlc.available) { Dialogs.error(this, "재생 불가", "VLC를 찾지 못했습니다.\n${vlc.problem}"); return }
        val audio = BrowserNavigation.audio(items)
        player.playTracks(audio.map { AudioTrack("${s.id}|${it.path}", s.id, it.path, it.name) }, audio.indexOf(item).coerceAtLeast(0))
    }

    private fun load() {
        val s = server ?: return
        val nav = navigation ?: return
        loadJob?.cancel()
        val path = nav.path
        pathLabel.text = nav.crumbs.joinToString("  /  ") { it.second }
        upButton.isEnabled = nav.crumbs.size > 1
        // 불러오는 동안·실패했을 때 '폴더 전체 재생'이 이전 목록(다른 서버일 수도)을 쓰지 않게 비운다.
        items = emptyList(); lyricStems = emptySet()
        fileModel.clear()
        status.text = "불러오는 중…"
        loadJob = ui.launch {
            try {
                val started = System.nanoTime()
                val result = withContext(Dispatchers.IO) { resolver.list(s, path) }
                if (server != s || navigation !== nav || nav.path != path) return@launch
                items = BrowserNavigation.sorted(result, BrowserNavigation.Sort.NAME)
                lyricStems = BrowserNavigation.lyricStems(items)
                items.forEach { fileModel.addElement(it) }
                AppLog.i("Browser", "${s.type} 목록 ${items.size}개 · ${(System.nanoTime() - started) / 1_000_000}ms")
                status.text = if (items.isEmpty()) "비어 있는 폴더입니다." else "${items.size}개 항목 · 음악 ${BrowserNavigation.audio(items).size}곡 · 곡을 더블클릭하면 이 폴더 전체를 재생합니다"
                if (items.isNotEmpty()) { fileList.selectedIndex = 0; fileList.requestFocusInWindow() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (server != s || navigation !== nav || nav.path != path) return@launch
                AppLog.w("Browser", "목록 읽기 실패", e)
                status.text = "접속 실패 · 새로고침으로 다시 시도"
                val cert = Dialogs.untrusted(e)
                if (cert != null) askCertificate(s, cert) { load() }
                else Dialogs.error(this@MainWindow, "작업 실패", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** 인증서를 믿으면 이 소스에만 지문을 저장하고 '이 서버 인증서 믿기'를 켠 뒤 다시 시도(Android와 같음). */
    private fun askCertificate(s: ServerEntity, cert: UntrustedCertificateException, retry: () -> Unit) {
        val latest = store.server(s.id) ?: return
        if (latest != s) return
        val allowMismatch = Dialogs.confirmCertificate(this, cert) ?: return
        if (store.server(s.id) != latest) return
        val updated = latest.copy(trustPinnedCertificate = true, allowHostnameMismatch = s.allowHostnameMismatch || allowMismatch)
        runCatching {
            val password = store.password(updated.id) ?: if (updated.type == ServerType.LOCAL) "" else error("저장한 비밀번호를 읽을 수 없습니다.")
            ServerCertificateStore.get().trust(updated, cert.host, cert.certificate, cert.fingerprint)
            store.saveServer(updated, password)
        }
            .onFailure { Dialogs.error(this, "인증서 저장 실패", it.message ?: ""); return }
        AppLog.i("Security", "사용자 인증서 승인 · ${cert.host} · ${cert.fingerprint}")
        if (server?.id == s.id) server = updated
        player.register(updated)
        reloadSources()
        retry()
    }

    // ---------------------------------------------------------------- 재생 상태 표시

    private fun render(s: MusicPlayer.State) {
        val previous = current
        current = s
        titleLabel.text = s.title.ifEmpty { "재생 중인 곡 없음" }
        artistLabel.text = listOf(s.artist, s.album).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { " " }
        infoLabel.text = when {
            s.error != null -> s.error
            s.loading -> "여는 중…"
            else -> s.audioInfo.ifEmpty { " " }
        }
        infoLabel.foreground = if (s.error != null) java.awt.Color(0xC0, 0x30, 0x30) else UIManager.getColor("Label.foreground")
        if (volume.value != s.volume) {
            updatingVolume = true
            try { volume.value = s.volume } finally { updatingVolume = false }
        }
        playButton.text = if (s.playing) "Ⅱ" else "▶"
        shuffleButton.text = if (s.shuffle) "섞기: 켬" else "섞기: 끔"
        repeatButton.text = "반복: " + when (s.repeat) { PlaybackQueueManager.Repeat.OFF -> "끔"; PlaybackQueueManager.Repeat.ALL -> "전체"; PlaybackQueueManager.Repeat.ONE -> "한 곡" }
        timeLabel.text = "${formatTime(s.time)} / ${formatTime(s.duration)}"
        if (!seek.valueIsAdjusting) {
            updatingSeek = true
            seek.value = if (s.duration > 0) (s.time * 1000 / s.duration).toInt().coerceIn(0, 1000) else 0
            updatingSeek = false
        }
        if (s.artwork !== previous.artwork || previous.track == null) {
            artLabel.icon = s.artwork?.let { ImageIcon(it.getScaledInstance(ART, ART, Image.SCALE_SMOOTH)) }
            artLabel.text = if (s.artwork == null) "표지 없음" else ""
        }
        if (s.queue !== previous.queue && s.queue != previous.queue) {
            val selectedTrack = previous.queue.getOrNull(queueList.selectedIndex)
            queueModel.clear(); s.queue.forEach { queueModel.addElement(it) }
            val retained = s.queue.indexOfFirst { it.key == selectedTrack?.key }
            queueList.selectedIndex = if (retained >= 0) retained else s.index
        }
        if (s.index != previous.index || s.queue != previous.queue) {
            queueList.repaint()
            if (s.index >= 0) queueList.ensureIndexIsVisible(s.index)
        }
        renderLyrics(s, previous)
        val track = s.track
        if (track != null && track.key != previous.track?.key) status.text = "재생: ${track.title}"
    }

    private fun renderLyrics(s: MusicPlayer.State, previous: MusicPlayer.State) {
        if (s.track?.key != previous.track?.key) lyricsFollow.reset()
        if (s.lyrics !== previous.lyrics) {
            lyricsModel.clear(); s.lyrics.forEach { lyricsModel.addElement(it) }
            lyricIndex = -1
            if (s.lyrics.isNotEmpty() && lyricsFollow.canFollow(lyricsList.hasFocus(), lyricsScroll.verticalScrollBar.valueIsAdjusting))
                lyricsList.ensureIndexIsVisible(0)
        }
        lyricsStatus.text = s.lyricsMessage ?: if (s.lyricsCancelled && s.lyrics.isEmpty()) "가사 검색 중단 · 다시 찾기" else
            lyricsStatusText(s.lyricsLoading, LyricsResult(s.lyrics, s.lyricsSource), s.track != null, s.time, s.lyricOffsetMs)
        lyricsFind.isEnabled = s.track != null
        lyricsSearch.isEnabled = s.track != null
        lyricsOnline.isSelected = s.onlineLyrics
        val timed = s.lyricOffsetReady && s.lyrics.firstOrNull()?.timeMs?.let { it >= 0 } == true
        lyricsEarlier.isEnabled = timed
        lyricsLater.isEnabled = timed
        lyricsOffset.text = String.format(Locale.getDefault(), "%+.1f초", s.lyricOffsetMs / 1000.0)
        val index = LyricsSynchronizer.indexAt(s.lyrics, s.time, s.lyricOffsetMs)
        if (index != lyricIndex) {
            lyricIndex = index
            lyricsList.repaint()
            // 지금 줄 아래로 몇 줄 더 보이게 해서 다음 가사를 미리 볼 수 있게 한다.
            if (index >= 0 && lyricsFollow.canFollow(lyricsList.hasFocus(), lyricsScroll.verticalScrollBar.valueIsAdjusting))
                lyricsList.ensureIndexIsVisible((index + 4).coerceAtMost(lyricsModel.size - 1)).also { lyricsList.ensureIndexIsVisible(index) }
        }
    }

    private fun lyricPopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val index = lyricsList.locationToIndex(e.point)
        if (index < 0 || lyricsList.getCellBounds(index, index)?.contains(e.point) != true) return
        lyricsList.selectedIndex = index
        val key = current.track?.key ?: return
        val line = lyricsModel.getElementAt(index)
        JPopupMenu().apply {
            add(JMenuItem("이 줄을 지금 재생 시각에 맞춤").apply {
                isEnabled = current.lyricOffsetReady && line.timeMs >= 0
                addActionListener { player.syncLyricToNow(key, line) }
            })
        }.show(lyricsList, e.x, e.y)
    }

    private fun showLyricsSearch() {
        val key = current.track?.key ?: return
        val query = player.currentLyricsQuery()
        val artist = JTextField(query.artist, 26)
        val title = JTextField(query.title, 26)
        val fields = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(JLabel("아티스트")); add(artist)
            add(JLabel("제목 · 파일명도 붙여넣을 수 있습니다")); add(title)
        }
        while (JOptionPane.showConfirmDialog(this, fields, "가사 수동 검색", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            if (title.text.isBlank()) { JOptionPane.showMessageDialog(this, "제목을 입력해 주세요."); continue }
            if (current.track?.key == key) player.findLyrics(artist.text, title.text)
            break
        }
    }

    private inner class LyricsRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
            val line = value as LyricLine
            val label = super.getListCellRendererComponent(list, line.text.ifBlank { " " }, index, selected, focus) as JLabel
            label.horizontalAlignment = SwingConstants.CENTER
            label.border = BorderFactory.createEmptyBorder(3, 6, 3, 6)
            label.font = label.font.deriveFont(label.font.size2D + lyricsFont.deltaPt)
            if (index == lyricIndex) {
                label.font = label.font.deriveFont(Font.BOLD, label.font.size2D + 3f)
                if (!selected) label.foreground = java.awt.Color(0x1E, 0x6F, 0xD9)
            } else if (lyricIndex >= 0 && !selected) label.foreground = java.awt.Color.GRAY
            return label
        }
    }

    private inner class FileRenderer : DefaultListCellRenderer() {
        private val folderIcon = UIManager.getIcon("FileView.directoryIcon")
        private val fileIcon = UIManager.getIcon("FileView.fileIcon")
        override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
            val item = value as MediaItem
            val label = super.getListCellRendererComponent(list, item.name, index, selected, focus) as JLabel
            label.icon = if (item.isDirectory || item.isZip) folderIcon else fileIcon
            label.text = "${item.name}    ${badge(item)}"
            if (!item.isDirectory && !item.isZip && !item.isAudio && !selected) label.foreground = java.awt.Color.GRAY
            label.border = BorderFactory.createEmptyBorder(3, 6, 3, 6)
            return label
        }
        private fun badge(item: MediaItem): String {
            val kind = when { item.isDirectory -> return ""; item.isZip -> "ZIP"; item.isAudio -> MediaItem.extension(item.name).uppercase(Locale.ROOT); item.isLyric -> "가사 LRC"; else -> "파일" }
            val lrc = if (item.isAudio && item.name.substringBeforeLast('.').lowercase(Locale.ROOT) in lyricStems) " · 가사" else ""
            return "($kind · ${sizeText(item.size)}$lrc)"
        }
    }

    private inner class QueueRenderer : DefaultListCellRenderer() {
        override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
            val track = value as AudioTrack
            val label = super.getListCellRendererComponent(list, "${index + 1}. ${MusicPlayer.stem(track.title)}", index, selected, focus) as JLabel
            if (index == current.index) { label.font = label.font.deriveFont(Font.BOLD); label.text = "▶ " + label.text }
            return label
        }
    }

    companion object {
        private const val ART = 220
        /** 2026-11-16: 가사 칸을 붙이기 전 창 폭(기존 칸 폭 유지 기준)과 새 가사 칸 폭. */
        private const val BASE_WIDTH = 1180
        private const val LYRICS_WIDTH = 400
        private const val PLAYER_WIDTH = 390
        private const val PLAYER_MIN_WIDTH = 345
        private const val LYRICS_MIN_WIDTH = 260
        private const val SOURCES_WIDTH = 245
        /** 가사 칸을 보이면 파일 칸이 이보다 좁아지는 화면에서는 처음에 가사 칸을 숨긴다. */
        private const val FILES_COLLAPSE_WIDTH = 300
        private const val FILES_MIN_WIDTH = 470  // 탐색·오프라인 버튼 두 줄이 잘리지 않는 폭
        fun formatTime(ms: Long): String {
            val total = (ms / 1000).coerceAtLeast(0)
            return if (total >= 3600) String.format(Locale.US, "%d:%02d:%02d", total / 3600, total % 3600 / 60, total % 60)
            else String.format(Locale.US, "%d:%02d", total / 60, total % 60)
        }

        fun sizeText(bytes: Long): String = when {
            bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
            bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / (1L shl 20).toDouble())
            else -> String.format(Locale.US, "%d KB", (bytes + 1023) / 1024)
        }
    }
}
