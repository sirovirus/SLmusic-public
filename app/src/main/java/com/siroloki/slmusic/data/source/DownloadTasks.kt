package com.siroloki.slmusic.data.source

import kotlinx.coroutines.Job

// 2026-11-02: Main-confined; keep cancellation/cleanup alive after the last transfer retires.
class DownloadTasks {
    private val jobs = mutableMapOf<String, Job>()
    private val children = mutableMapOf<String, MutableSet<String>>()
    private val operations = mutableMapOf<String, Int>()
    val idle get() = jobs.isEmpty() && operations.isEmpty()
    val keys get() = jobs.keys.toList()
    fun contains(key: String) = key in jobs || key in operations
    fun job(key: String) = jobs[key]
    fun register(key: String, job: Job, parent: String? = null) {
        jobs[key] = job
        if (parent != null) children.getOrPut(parent) { mutableSetOf() }.add(key)
    }
    fun finish(key: String) {
        jobs.remove(key); children.values.forEach { it.remove(key) }
        children.entries.removeAll { it.value.isEmpty() && it.key !in jobs }
    }
    fun beginOperation(key: String) { operations[key] = (operations[key] ?: 0) + 1 }
    fun endOperation(key: String) { val n = (operations[key] ?: 1) - 1; if (n <= 0) operations.remove(key) else operations[key] = n }
    fun cancel(key: String, close: (String) -> Unit) {
        (children[key].orEmpty().toList() + key).forEach { target -> jobs[target]?.cancel(); close(target) }
    }
}
