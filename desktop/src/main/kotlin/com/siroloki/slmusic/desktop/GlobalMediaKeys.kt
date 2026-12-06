package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.log.AppLog
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinUser.MSG
import javax.swing.SwingUtilities

internal enum class MediaCommand(val virtualKey: Int) {
    NEXT(0xB0), PREVIOUS(0xB1), STOP(0xB2), TOGGLE(0xB3);
}

internal interface MediaKeyBackend {
    fun run(onKey: (MediaCommand) -> Unit, unavailable: (List<MediaCommand>) -> Unit)
    fun stop()
}

/** Windows 메시지 스레드와 Swing 명령 전달을 분리한다. 닫은 뒤 대기 중인 명령도 버린다. */
internal class GlobalMediaKeys(
    private val backend: MediaKeyBackend,
    private val onCommand: (MediaCommand) -> Unit,
    private val unavailable: (List<MediaCommand>) -> Unit,
    private val dispatch: (() -> Unit) -> Unit = { SwingUtilities.invokeLater(it) },
) : AutoCloseable {
    @Volatile private var closed = false
    private val thread = Thread({
        try {
            backend.run({ command -> dispatch { if (!closed) onCommand(command) } },
                { keys -> dispatch { if (!closed) unavailable(keys) } })
        } catch (_: Exception) {
            AppLog.w("MediaKeys", "Windows 미디어 키 수신 실패")
            dispatch { if (!closed) unavailable(MediaCommand.entries) }
        } catch (_: LinkageError) {
            AppLog.w("MediaKeys", "Windows 미디어 키 라이브러리 로드 실패")
            dispatch { if (!closed) unavailable(MediaCommand.entries) }
        }
    }, "slmusic-media-keys").apply { isDaemon = true; start() }

    override fun close() {
        closed = true
        backend.stop()
    }
}

/** 네이티브 호출만 감싼다. 등록 충돌·종료 경쟁·해제 규칙은 실제 메시지 루프 테스트로 확인한다. */
internal interface HotKeyApi {
    fun prepare()
    fun register(key: Int): Boolean
    fun nextKey(): Int?
    fun unregister(key: Int)
    fun quit()
}

/** 실행 중에만 미디어 키 4개를 등록한다. Space/방향키는 전역 등록하지 않는다. */
internal class WindowsMediaKeyBackend(
    private val apiFactory: () -> HotKeyApi = { NativeHotKeyApi() },
) : MediaKeyBackend {
    private val lock = Any()
    private var stopped = false
    private var activeApi: HotKeyApi? = null

    override fun run(onKey: (MediaCommand) -> Unit, unavailable: (List<MediaCommand>) -> Unit) {
        val api = apiFactory()
        synchronized(lock) {
            if (stopped) return
            api.prepare()
            activeApi = api
        }
        val registered = mutableListOf<MediaCommand>()
        try {
            for (command in MediaCommand.entries) {
                if (api.register(command.virtualKey)) registered += command
            }
            val failed = MediaCommand.entries - registered.toSet()
            if (failed.isNotEmpty()) unavailable(failed)
            while (true) {
                val key = api.nextKey() ?: break
                registered.firstOrNull { it.virtualKey == key }?.let(onKey)
            }
        } finally {
            registered.forEach { api.unregister(it.virtualKey) }
            synchronized(lock) { activeApi = null }
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopped = true
            activeApi?.quit()
        }
    }
}

private class NativeHotKeyApi : HotKeyApi {
    private val api = User32.INSTANCE
    private val message = MSG()
    private var threadId = 0
    override fun prepare() {
        // PostThreadMessage가 시작 직후에도 유효하도록 메시지 큐를 먼저 만든다.
        api.PeekMessage(message, null, 0, 0, 0)
        threadId = Kernel32.INSTANCE.GetCurrentThreadId()
    }
    // MOD_NOREPEAT: 길게 눌러도 곡이 여러 개 넘어가지 않는다.
    override fun register(key: Int) = api.RegisterHotKey(null, key, 0x4000, key)
    override fun nextKey(): Int? = when (api.GetMessage(message, null, 0, 0)) {
        -1 -> throw IllegalStateException("Windows 미디어 메시지 읽기 실패")
        0 -> null
        else -> if (message.message == 0x0312) message.wParam.toInt() else -1 // WM_HOTKEY
    }
    override fun unregister(key: Int) { api.UnregisterHotKey(null, key) }
    override fun quit() { api.PostThreadMessage(threadId, 0x0012, WPARAM(0), LPARAM(0)) } // WM_QUIT
}
