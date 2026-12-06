package com.siroloki.slmusic.data.source

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.CancellationException
import java.io.InterruptedIOException

/** 2026-11-01: bound both archive count and retained entry metadata, including long filenames. */
internal class BoundedCache<K, V>(private val maxEntries: Int, private val maxWeight: Long = Long.MAX_VALUE,
                                 private val weight: (V) -> Long = { 1L }) {
    private val values = LinkedHashMap<K, V>(16, .75f, true)
    private val pending = HashMap<K, FutureTask<V>>()
    private var totalWeight = 0L
    private var generation = 0L

    fun getOrPut(key: K, create: () -> V): V = getOrPut(key, create, true)
    private fun getOrPut(key: K, create: () -> V, retryCancelledOwner: Boolean): V {
        var owner = false
        val task = synchronized(this) {
            values[key]?.let { return it }
            pending.getOrPut(key) {
                owner = true
                val started = generation
                FutureTask {
                    // 2026-11-03: remote ZIP parsing must never hold the shared cache monitor.
                    val value = create()
                    val cost = weight(value)
                    synchronized(this) {
                        if (generation == started && cost <= maxWeight) {
                            while (values.isNotEmpty() && (values.size >= maxEntries || cost > maxWeight - totalWeight)) {
                                val oldest = values.entries.iterator().next()
                                totalWeight -= weight(oldest.value)
                                values.remove(oldest.key)
                            }
                            values[key] = value
                            totalWeight += cost
                        }
                    }
                    value
                }
            }
        }
        try {
            if (owner) task.run()
            return task.get()
        } catch (e: ExecutionException) {
            val cause = e.cause
            // 2026-11-03: a cancelled speculative parser must not fail an independent current-track waiter.
            if (!owner && retryCancelledOwner && !Thread.currentThread().isInterrupted &&
                (cause is InterruptedIOException || cause is CancellationException)) {
                synchronized(this) { if (pending[key] === task) pending.remove(key) }
                return getOrPut(key, create, false)
            }
            throw (e.cause ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } finally {
            synchronized(this) { if (task.isDone && pending[key] === task) pending.remove(key) }
        }
    }

    @Synchronized fun clear() { generation++; values.clear(); pending.clear(); totalWeight = 0 }
}
