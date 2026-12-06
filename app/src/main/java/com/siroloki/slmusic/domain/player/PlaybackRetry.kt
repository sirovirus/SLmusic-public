package com.siroloki.slmusic.domain.player

import kotlinx.coroutines.*

class PlaybackRetry(private val scope: CoroutineScope) {
    private var pending: Job? = null
    fun schedule(delayMs: Long = 800, action: () -> Unit) {
        cancel()
        pending = scope.launch { delay(delayMs); action() }
    }
    fun cancel() { pending?.cancel(); pending = null }
}
