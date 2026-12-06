package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.model.AudioTrack
import com.siroloki.slmusic.data.source.DownloadEntry
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing
import java.io.File
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.*

/** Modeless: closing this window leaves user-initiated transfers running. */
class DownloadsDialog(owner: JFrame, private val downloads: DesktopDownloads,
    private val play: (List<AudioTrack>, Int) -> Unit) : JDialog(owner, "오프라인 저장", false) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private val model = DefaultListModel<DownloadEntry>()
    private val list = JList(model)
    private val usage = JLabel("사용 용량 확인 중…")
    private val detail = JTextArea(3, 40).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val notice = JLabel(" ")
    private val playButton = JButton("재생")
    private val cancelButton = JButton("취소")
    private val retryButton = JButton("재시도")
    private val deleteButton = JButton("삭제")
    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(l: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): Component {
                val entry = value as DownloadEntry
                return super.getListCellRendererComponent(l,
                    "${entry.track.title} · ${entry.status} · ${downloadProgress(entry)}", index, selected, focus)
            }
        }
        list.addListSelectionListener { renderSelection() }
        contentPane.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(usage)
            add(JLabel("현재 위치: ${downloads.storage.directory}"))
            add(JPanel().apply {
                add(JButton("모두 취소").apply { addActionListener { downloads.cancelAll() } })
                add(JButton("저장 위치 선택").apply { addActionListener { selectLocation() } })
                add(JButton("기본 위치 사용").apply { addActionListener { saveLocation(null) } })
            })
            add(notice)
        }, BorderLayout.NORTH)
        contentPane.add(JScrollPane(list), BorderLayout.CENTER)
        contentPane.add(JPanel(BorderLayout()).apply {
            add(JScrollPane(detail), BorderLayout.CENTER)
            add(JPanel().apply { add(playButton); add(cancelButton); add(retryButton); add(deleteButton) }, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        cancelButton.addActionListener { list.selectedValue?.let { downloads.change(it.track, false) } }
        deleteButton.addActionListener { list.selectedValue?.let { downloads.change(it.track, true) } }
        retryButton.addActionListener { list.selectedValue?.let { downloads.enqueue(it.track, it.folder) } }
        playButton.addActionListener {
            val key = list.selectedValue?.track?.key ?: return@addActionListener
            scope.launch {
                try {
                    val tracks = withContext(Dispatchers.IO) {
                        downloads.storage.entries.value.filter { !it.folder && downloads.storage.local(it.track) != null }.map { it.track }
                    }
                    val index = tracks.indexOfFirst { it.key == key }
                    if (index >= 0) play(tracks, index) else notice.text = "완료 파일이 없거나 길이가 달라 재생에서 제외했습니다. 다시 저장해 주세요."
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    notice.text = "완료 파일을 읽지 못했습니다. 저장 폴더 권한을 확인해 주세요."
                }
            }
        }
        scope.launch {
            while (isActive) {
                val entries = downloads.storage.entries.value
                val used = try { withContext(Dispatchers.IO) { downloads.storage.usedBytes() } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { notice.text = "사용 용량을 읽지 못했습니다. 저장 폴더 권한을 확인해 주세요."; null }
                val key = list.selectedValue?.track?.key
                // Preserve selection/focus during progress updates.
                val sameKeys = model.size() == entries.size && entries.indices.all { model[it].track.key == entries[it].track.key }
                if (sameKeys) entries.forEachIndexed { index, entry -> if (model[index] != entry) model.set(index, entry) }
                else {
                    model.clear(); entries.forEach(model::addElement)
                    list.selectedIndex = entries.indexOfFirst { it.track.key == key }
                }
                usage.text = "사용 용량 ${used?.let(MainWindow::sizeText) ?: "확인 실패"} · 완료 ${entries.count { it.status == "완료" }}곡"
                renderSelection()
                delay(500)
            }
        }
        renderSelection()
        addWindowListener(object : WindowAdapter() { override fun windowClosed(e: WindowEvent) { scope.cancel() } })
        size = Dimension(720, 480)
        setLocationRelativeTo(owner)
    }
    private fun renderSelection() {
        val entry = list.selectedValue
        playButton.isEnabled = entry?.status == "완료" && !entry.folder
        cancelButton.isEnabled = entry?.status in setOf("대기", "다운로드 중", "폴더 탐색 중")
        retryButton.isEnabled = entry != null && entry.status !in setOf("완료", "대기", "다운로드 중", "폴더 탐색 중")
        deleteButton.isEnabled = entry != null
        detail.text = entry?.let { "${it.track.title}\n${it.status} · ${downloadProgress(it)}${if (it.error.isBlank()) "" else "\n${it.error}"}" }
            ?: "NAS의 곡·폴더를 선택해 저장할 수 있습니다. 재시도는 처음부터 다시 받습니다."
    }
    private fun selectLocation() {
        val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; dialogTitle = "저장할 상위 폴더 선택" }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        saveLocation(chooser.selectedFile)
    }
    private fun saveLocation(parent: File?) {
        val request = downloads.storage.reserveLocationChange()
        scope.launch {
            try {
                val selected = withContext(Dispatchers.IO) {
                    if (parent == null) downloads.storage.useDefaultDirectoryForNextStart(request)
                    else downloads.storage.selectDirectoryForNextStart(parent, request)
                }
                if (downloads.storage.isCurrentLocationChange(request))
                    notice.text = "다음 실행부터 $selected 사용 · 기존 저장 파일은 원래 위치에 유지됩니다."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (downloads.storage.isCurrentLocationChange(request))
                    notice.text = "저장 위치를 바꾸지 못했습니다. 폴더 권한과 다른 실행을 확인해 주세요."
            }
        }
    }
}

internal fun downloadProgress(entry: DownloadEntry): String = if (entry.total > 0)
    "${(entry.bytes.toDouble() * 100 / entry.total).toInt().coerceIn(0, 100)}% (${MainWindow.sizeText(entry.bytes)} / ${MainWindow.sizeText(entry.total)})"
else MainWindow.sizeText(entry.bytes)
