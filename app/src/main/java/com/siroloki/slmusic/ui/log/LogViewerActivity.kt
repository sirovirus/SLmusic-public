package com.siroloki.slmusic.ui.log

import android.content.*
import android.os.Bundle
import android.widget.*
import androidx.core.content.FileProvider
import androidx.lifecycle.*
import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.ui.common.*
import kotlinx.coroutines.*
import java.io.File

class LogViewerActivity : MusicActivity() {
    private var recent = true
    private fun contents() = if (recent) AppLog.recentPlaybackErrors().ifBlank { "최근 재생 오류가 없습니다." } else AppLog.readAll()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); header("재생 오류 · 접속 로그")
        root.addRow(label("SLmusic ${packageManager.getPackageInfo(packageName, 0).versionName}", 12f))
        val text = label("", 12f).apply { typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        val scroll = ScrollView(this).apply { addView(text) }
        val tabs = LinearLayout(this)
        tabs.addView(button("최근 재생 오류") { recent = true; text.text = contents() }, LinearLayout.LayoutParams(0, -2, 1f))
        tabs.addView(button("전체 접속 로그") { recent = false; text.text = contents() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addRow(tabs)
        val actions = LinearLayout(this)
        actions.addView(button("복사") { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("SLmusic 로그", contents())); Toast.makeText(this, "로그를 복사했습니다.", Toast.LENGTH_SHORT).show() }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("공유") {
            val directory = File(cacheDir, "shared_logs").apply { mkdirs() }
            val log = File(directory, "SLmusic-log.txt").apply { writeText(contents()) }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", log)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "접속 로그 공유"))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("초기화") { AppLog.clear(); text.text = "" }, LinearLayout.LayoutParams(0, -2, 1f)); root.addRow(actions)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) {
            var previous = ""
            while (isActive) {
                val value = withContext(Dispatchers.IO) { contents() }
                if (value != previous) { val bottom = scroll.getChildAt(0).bottom <= scroll.height + scroll.scrollY + dp(60); text.text = value; previous = value; if (bottom && !recent) scroll.post { scroll.fullScroll(android.view.View.FOCUS_DOWN) } }
                delay(1000)
            }
        } }
    }
}
