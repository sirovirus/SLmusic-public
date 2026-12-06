package com.siroloki.slmusic.data.log

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Connection/playback debug log kept in app storage (no external permission).
 * 2026-11-01: Passwords are never passed in, and known secrets are scrubbed again before writing.
 */
object AppLog {
    private const val MAX_BYTES = 512 * 1024L
    private const val KEEP_FILES = 3
    private val lock = Any()
    private val secrets = ConcurrentHashMap.newKeySet<String>()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var dir: File? = null

    fun init(directory: File) {
        directory.mkdirs()
        dir = directory
    }

    val currentFile: File? get() = dir?.let { File(it, "app.log") }

    /** Registers a credential so that it can never appear in the log, even inside a server reply. */
    fun registerSecret(secret: String?) {
        if (!secret.isNullOrEmpty()) secrets.add(secret)
    }

    fun i(tag: String, message: String) = write("I", tag, message, null)

    fun w(tag: String, message: String, error: Throwable? = null) = write("W", tag, message, error)

    fun e(tag: String, message: String, error: Throwable? = null) = write("E", tag, message, error)

    // 2026-11-02: keep recent playback failures visible after a restart and separate from noisy listings.
    fun playbackError(message: String, error: Throwable? = null) {
        // 2026-11-02: a service retry failure is not evidence that VLC ran; retain the actual cause/stack.
        val diagnostic = if (error == null) "예외=정보 없음 · HTTP=없음 · 최종 호스트=알 수 없음"
            else com.siroloki.slmusic.data.network.WebDavTransport.diagnostic(error)
        val causes = error?.let { com.siroloki.slmusic.data.network.NetworkConnection.details(it).replace('\n', ' ') }.orEmpty()
        val summary = "$message · $diagnostic${if (causes.isEmpty()) "" else " · $causes"}"
        val line = redact("${synchronized(timeFormat) { timeFormat.format(Date()) }} $summary")
        w("Playback", summary, error)
        synchronized(lock) {
            val base = dir ?: return
            runCatching {
                val file = File(base, "playback-errors.log")
                val lines = if (file.exists()) file.readLines().takeLast(19) else emptyList()
                file.writeText((lines + line).joinToString("\n", postfix = "\n"))
            }
        }
    }

    fun recentPlaybackErrors(): String = synchronized(lock) {
        dir?.let { runCatching { File(it, "playback-errors.log").readLines().reversed().joinToString("\n") }.getOrDefault("") }
            ?.let(::redact).orEmpty()
    }

    internal fun redact(text: String): String {
        // 2026-11-01: shared diagnostics may contain protocol replies or credential-bearing URLs.
        var out = text.replace(Regex("(?i)\\bPASS +\\S+"), "PASS ****")
            .replace(Regex("(?i)(password|passwd|pwd)(\\s*[=:]\\s*)\\S+"), "$1$2****")
            // 2026-11-01: Digest contains several fields, so mask the entire header line.
            .replace(Regex("(?i)((?:Proxy-)?Authorization\\s*[:=]\\s*)[^\\r\\n]*"), "$1****")
            .replace(Regex("(?i)([a-z][a-z0-9+.-]*://)[^\\s/@]+@"), "$1****@")
            // 2026-11-02: signed paths/queries can appear in IOException messages and stored old logs.
            .replace(Regex("(?i)(https?://[^\\s/?#]+)[^\\s]*"), "$1/[경로·쿼리 생략]")
        // 2026-11-01: an overlapping password must not break masking of the full authentication value.
        for (secret in secrets.sortedByDescending { it.length }) out = out.replace(secret, "****")
        return out
    }

    private fun write(level: String, tag: String, message: String, error: Throwable?) {
        val stack = error?.let { StringWriter().also { sw -> it.printStackTrace(PrintWriter(sw)) }.toString() }
        val line = redact(buildString {
            synchronized(timeFormat) { append(timeFormat.format(Date())) }
            append(' ').append(level).append('/').append(tag).append(": ").append(message)
            if (stack != null) append('\n').append(stack.trimEnd())
            append('\n')
        })
        runCatching { android.util.Log.println(if (level == "E") android.util.Log.ERROR else if (level == "W") android.util.Log.WARN else android.util.Log.INFO, "SLmusic/$tag", line) }
        val file = currentFile ?: return
        synchronized(lock) {
            runCatching {
                if (file.length() > MAX_BYTES) rotate(file)
                file.appendText(line)
            }
        }
    }

    private fun rotate(file: File) {
        for (i in KEEP_FILES - 1 downTo 1) {
            val from = if (i == 1) file else File(file.parentFile, "app.log.${i - 1}")
            val to = File(file.parentFile, "app.log.$i")
            if (from.exists()) { to.delete(); from.renameTo(to) }
        }
    }

    /** Oldest → newest, at most [maxChars] from the end. */
    fun readAll(maxChars: Int = 256 * 1024): String = synchronized(lock) {
        val base = dir ?: return ""
        val files = (KEEP_FILES - 1 downTo 1).map { File(base, "app.log.$it") } + File(base, "app.log")
        val text = files.filter { it.exists() }.joinToString("") { runCatching { it.readText() }.getOrDefault("") }
        redact(if (text.length > maxChars) text.substring(text.length - maxChars) else text)
    }

    fun clear() = synchronized(lock) {
        val base = dir ?: return
        File(base, "app.log").delete()
        File(base, "playback-errors.log").delete()
        for (i in 1 until KEEP_FILES) File(base, "app.log.$i").delete()
    }
}
