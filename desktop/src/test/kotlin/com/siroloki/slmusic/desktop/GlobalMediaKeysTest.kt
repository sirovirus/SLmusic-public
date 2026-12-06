package com.siroloki.slmusic.desktop

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

class GlobalMediaKeysTest {
    private class Backend : MediaKeyBackend {
        val ready = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        lateinit var emit: (MediaCommand) -> Unit
        lateinit var fail: (List<MediaCommand>) -> Unit
        override fun run(onKey: (MediaCommand) -> Unit, unavailable: (List<MediaCommand>) -> Unit) {
            emit = onKey; fail = unavailable; ready.countDown()
            stopped.await(5, TimeUnit.SECONDS)
        }
        override fun stop() { stopped.countDown() }
    }

    private class HotKeys : HotKeyApi {
        val ready = CountDownLatch(1)
        val registered = mutableListOf<Int>()
        val unregistered = mutableListOf<Int>()
        val messages = LinkedBlockingQueue<Int>()
        var prepared = false
        var failKey = MediaCommand.NEXT.virtualKey
        override fun prepare() { prepared = true }
        override fun register(key: Int): Boolean {
            check(prepared)
            registered += key
            if (registered.size == 4) ready.countDown()
            return key != failKey
        }
        override fun nextKey(): Int? = messages.poll(5, TimeUnit.SECONDS)?.takeUnless { it == 0 }
        override fun unregister(key: Int) { unregistered += key }
        override fun quit() { messages.add(0) }
    }

    @Test fun nativeLoopReportsConflictsIgnoresUnregisteredKeysAndUnregistersOnStop() {
        val api = HotKeys()
        val backend = WindowsMediaKeyBackend { api }
        val commands = LinkedBlockingQueue<MediaCommand>()
        val failures = LinkedBlockingQueue<List<MediaCommand>>()
        val thread = Thread { backend.run({ commands.add(it) }, { failures.add(it) }) }.apply { start() }
        try {
            assertTrue(api.ready.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(MediaCommand.NEXT), failures.poll(5, TimeUnit.SECONDS))
            api.messages.add(123) // 미디어 키 이외의 메시지
            api.messages.add(MediaCommand.NEXT.virtualKey) // 등록 실패한 키
            api.messages.add(MediaCommand.TOGGLE.virtualKey)
            assertEquals(MediaCommand.TOGGLE, commands.poll(5, TimeUnit.SECONDS))
        } finally { backend.stop(); thread.join(5000) }
        assertFalse(thread.isAlive)
        assertTrue(commands.isEmpty())
        assertEquals(MediaCommand.entries.map { it.virtualKey }, api.registered)
        assertEquals(MediaCommand.entries.filter { it != MediaCommand.NEXT }.map { it.virtualKey }, api.unregistered)
    }

    @Test fun stopBeforeMessageLoopStartsNeverRegistersKeys() {
        val api = HotKeys()
        val backend = WindowsMediaKeyBackend { api }
        backend.stop()
        backend.run({ fail() }, { fail() })
        assertFalse(api.prepared); assertTrue(api.registered.isEmpty()); assertTrue(api.unregistered.isEmpty())
    }

    @Test fun loopFailureStillReleasesEveryRegisteredKey() {
        val api = HotKeys()
        val backend = WindowsMediaKeyBackend { object : HotKeyApi by api {
            override fun nextKey(): Int? = throw IllegalStateException("테스트 메시지 실패")
        } }
        assertThrows(IllegalStateException::class.java) { backend.run({ fail() }, {}) }
        assertEquals(MediaCommand.entries.filter { it != MediaCommand.NEXT }.map { it.virtualKey }, api.unregistered)
    }

    @Test fun mediaKeysDispatchOnSwingWithoutAnyActiveWindow() {
        val backend = Backend()
        val commands = LinkedBlockingQueue<MediaCommand>()
        val failures = LinkedBlockingQueue<List<MediaCommand>>()
        val keys = GlobalMediaKeys(backend, { assertTrue(SwingUtilities.isEventDispatchThread()); commands.add(it) }, { failures.add(it) })
        try {
            assertTrue(backend.ready.await(5, TimeUnit.SECONDS))
            MediaCommand.entries.forEach(backend.emit)
            assertEquals(MediaCommand.entries, List(4) { commands.poll(5, TimeUnit.SECONDS) })
            backend.fail(listOf(MediaCommand.NEXT))
            assertEquals(listOf(MediaCommand.NEXT), failures.poll(5, TimeUnit.SECONDS))
            assertEquals(listOf(0xB0, 0xB1, 0xB2, 0xB3), MediaCommand.entries.map { it.virtualKey })
        } finally { keys.close() }
        assertTrue(backend.stopped.await(5, TimeUnit.SECONDS))
    }

    @Test fun closeDropsAlreadyQueuedAndNewCommandsAndErrors() {
        val backend = Backend()
        val pending = LinkedBlockingQueue<() -> Unit>()
        val received = mutableListOf<MediaCommand>()
        val failures = mutableListOf<List<MediaCommand>>()
        val keys = GlobalMediaKeys(backend, received::add, failures::add, { pending.add(it) })
        assertTrue(backend.ready.await(5, TimeUnit.SECONDS))
        backend.emit(MediaCommand.TOGGLE)
        keys.close()
        backend.emit(MediaCommand.NEXT)
        backend.fail(MediaCommand.entries)
        while (pending.isNotEmpty()) pending.poll().invoke()
        assertTrue(received.isEmpty()); assertTrue(failures.isEmpty())
        keys.close()
    }
}
