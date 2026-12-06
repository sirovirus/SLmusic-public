package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.log.AppLog
import java.awt.Desktop
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import javax.swing.UIManager

/** 2026-11-15: SLmusic Windows판 시작점. */
fun main() {
    // libvlc는 글자를 항상 UTF-8로 주고받는다. 한국어 Windows 기본(MS949)으로 읽으면 곡 정보가 "쨩챌쨋청"처럼 깨진다.
    // JNA가 처음 쓰이기(VLC 준비) 전에 정해야 한다.
    System.setProperty("jna.encoding", "UTF-8")
    AppLog.init(AppPaths.logDir)
    val version = MainWindow::class.java.`package`?.implementationVersion ?: "dev"
    Thread.setDefaultUncaughtExceptionHandler { t, e -> AppLog.e("App", "처리되지 않은 오류 · ${t.name}", e) }
    AppLog.i("App", "시작 · SLmusic $version · Java ${System.getProperty("java.version")} · ${System.getProperty("os.name")} ${System.getProperty("os.arch")} · home=${AppPaths.home}")
    val offline = runCatching { DesktopOfflineStorage.open(AppPaths.dataDir) }
    val vlc = VlcRuntime.create()  // 네이티브 라이브러리 읽기는 화면 스레드 밖에서
    SwingUtilities.invokeLater {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
        val window = MainWindow(vlc, offline.getOrNull())
        window.jMenuBar = JMenuBar().apply {
            // 2026-11-16: 좁은 화면에서 숨긴 가사 칸을 켜고 끈다.
            add(JMenu("보기").apply {
                val item = javax.swing.JCheckBoxMenuItem("가사 칸")
                item.addActionListener { window.setLyricsColumnVisible(item.isSelected) }
                addMenuListener(object : javax.swing.event.MenuListener {
                    override fun menuSelected(e: javax.swing.event.MenuEvent) { item.isSelected = window.lyricsColumnVisible }
                    override fun menuDeselected(e: javax.swing.event.MenuEvent) {}
                    override fun menuCanceled(e: javax.swing.event.MenuEvent) {}
                })
                add(item)
            })
            add(JMenu("도움말").apply {
                add(JMenuItem("로그 폴더 열기").apply {
                    addActionListener { runCatching { Desktop.getDesktop().open(AppPaths.logDir) } }
                })
                add(JMenuItem("SLmusic 정보").apply {
                    addActionListener {
                        JOptionPane.showMessageDialog(window,
                            "SLmusic for Windows $version\nVLC: ${if (vlc.available) "사용 가능" else "없음 (${vlc.problem})"}\n로그: ${AppPaths.logDir}",
                            "SLmusic 정보", JOptionPane.INFORMATION_MESSAGE)
                    }
                })
            })
        }
        window.isVisible = true
    }
}
