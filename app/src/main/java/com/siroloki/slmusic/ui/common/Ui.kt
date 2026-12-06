package com.siroloki.slmusic.ui.common

import android.content.*
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.siroloki.slmusic.SLMusicApplication
import com.siroloki.slmusic.R
import com.siroloki.slmusic.data.db.AppDatabase
import com.siroloki.slmusic.data.security.*
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.service.MusicPlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val BG = Color.rgb(14, 16, 20)
val SURFACE = Color.rgb(21, 24, 29)
val BLUE = Color.rgb(138, 180, 248)
val MUTED = Color.rgb(180, 186, 196)
fun Context.dp(value: Int) = (resources.displayMetrics.density * value).toInt()
fun timeText(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return "%d:%02d".format(s / 60, s % 60) }
fun sizeText(bytes: Long): String = if (bytes >= 1_073_741_824) "%.1f GB".format(bytes / 1073741824.0) else if (bytes >= 1_048_576) "%.1f MB".format(bytes / 1048576.0) else "${bytes / 1024} KB"
fun Context.label(text: String, size: Float = 17f) = TextView(this).apply { this.text = text; textSize = size; setTextColor(Color.WHITE); setPadding(dp(12), dp(9), dp(12), dp(9)) }
// 2026-11-01: share SLplayer's borderless controls; a fixed circle keeps TV rows from becoming boxes.
private class FocusHalo(private val context: Context, private val centered: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40ffffff }
    override fun draw(canvas: Canvas) {
        val radius = context.dp(24).toFloat().coerceAtMost(bounds.height() / 2f)
        canvas.drawCircle(if (centered) bounds.exactCenterX() else bounds.left + context.dp(32).toFloat(), bounds.exactCenterY(), radius, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Drawable compatibility") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
fun focus(view: View, centered: Boolean = false) {
    if (view.id == View.NO_ID) view.id = View.generateViewId()
    view.isFocusable = true
    view.background = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), FocusHalo(view.context, centered))
        addState(intArrayOf(android.R.attr.state_pressed), FocusHalo(view.context, centered))
        addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }
}
fun Context.button(text: String, action: () -> Unit) = androidx.appcompat.widget.AppCompatButton(this).apply {
    this.text = text; isAllCaps = false; textSize = 14f; setTextColor(Color.WHITE)
    minHeight = dp(48); minimumHeight = dp(48); minWidth = 0; minimumWidth = 0
    backgroundTintList = null; stateListAnimator = null; setPadding(dp(12), 0, dp(12), 0)
    focus(this, true); setOnClickListener { action() }
}
fun Context.iconButton(icon: Int, description: String, action: () -> Unit) = androidx.appcompat.widget.AppCompatImageButton(this).apply {
    setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
    contentDescription = description; tooltipTextCompat(description); scaleType = ImageView.ScaleType.FIT_CENTER
    setPadding(dp(13), dp(13), dp(13), dp(13)); backgroundTintList = null
    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)); focus(this, true); setOnClickListener { action() }
}
private fun View.tooltipTextCompat(text: String) { androidx.appcompat.widget.TooltipCompat.setTooltipText(this, text) }
fun Context.section(text: String) = label(text, 12f).apply { setTextColor(MUTED); letterSpacing = .12f; setPadding(dp(12), dp(20), dp(12), dp(10)) }
fun Context.panel() = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(SURFACE) }

class LibraryRow(context: Context) : LinearLayout(context) {
    val icon = ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE) }
    val title = context.label("", 16f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, 0) }
    val subtitle = context.label("", 12f).apply { setTextColor(MUTED); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, context.dp(5), 0, 0) }
    init {
        gravity = Gravity.CENTER_VERTICAL; minimumHeight = context.dp(76); setPadding(context.dp(20), context.dp(12), context.dp(16), context.dp(12))
        addView(icon, LayoutParams(context.dp(24), context.dp(24)).apply { rightMargin = context.dp(20) })
        addView(LinearLayout(context).apply { orientation = VERTICAL; addView(title); addView(subtitle) }, LayoutParams(0, -2, 1f))
        focus(this)
    }
    fun bind(name: String, detail: String, drawable: Int, action: () -> Unit) {
        title.text = name; subtitle.text = detail; icon.setImageResource(drawable)
        contentDescription = "$name · $detail"; setOnClickListener { action() }
    }
}
fun LinearLayout.addRow(view: View, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) { addView(view, LinearLayout.LayoutParams(-1, height).apply { setMargins(context.dp(4), context.dp(3), context.dp(4), context.dp(3)) }) }

/** 2026-11-01: one certificate approval dialog for the edit-screen test and browsing; applies to one source only. */
fun Context.confirmCertificate(cert: UntrustedCertificateException, onApprove: (allowHostnameMismatch: Boolean) -> Unit) {
    val certificate = cert.certificate
    val names = runCatching { certificate.subjectAlternativeNames?.filter { it[0] == 2 }?.mapNotNull { it[1] as? String } }.getOrNull().orEmpty()
        .ifEmpty { listOf(certificate.subjectX500Principal.name) }
    val kind = if (ServerCertificateStore.isSelfSigned(certificate)) "자체 서명 인증서" else "시스템이 믿지 않는 발급자의 인증서\n발급자: ${certificate.issuerX500Principal.name}"
    val message = buildString {
        if (cert.previousFingerprint != null) append("주의: 이 소스에 저장한 인증서와 다릅니다. 서버 인증서를 바꾼 적이 없다면 믿지 마세요.\n\n이전 SHA-256\n${cert.previousFingerprint}\n\n")
        append("${cert.host}\n$kind\n인증서 이름: ${names.joinToString(", ")}\n\nSHA-256\n${cert.fingerprint}\n\n")
        if (!cert.hostnameMatches) append("인증서 이름이 접속 주소(${cert.host})와 다릅니다. 이 소스에 한해 이름 불일치도 허용해야 연결됩니다.\n\n")
        append("NAS 관리 화면 등에서 지문이 같은지 확인한 경우에만 믿어 주세요. 이 지문은 이 소스에만 저장됩니다.")
    }
    AlertDialog.Builder(this).setTitle(if (cert.previousFingerprint != null) "서버 인증서가 바뀌었습니다" else "서버 인증서 확인").setMessage(message)
        .setNegativeButton("취소", null).apply {
            if (cert.hostnameMatches) setPositiveButton("이 인증서 믿기") { _, _ -> onApprove(false) }
            else { setPositiveButton("믿기 + 이름 불일치 허용") { _, _ -> onApprove(true) }; setNeutralButton("믿기만") { _, _ -> onApprove(false) } }
        }.show()
}

abstract class MusicActivity : AppCompatActivity() {
    protected var music: MusicPlaybackService? = null
    protected lateinit var root: LinearLayout
    protected val sources get() = (application as SLMusicApplication).sources
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: android.os.IBinder) { music = (binder as MusicPlaybackService.LocalBinder).service; connected() }
        override fun onServiceDisconnected(name: ComponentName) { music = null }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = false
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG); setPadding(dp(12), dp(8), dp(12), dp(8)) }
        val margin = if (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) dp(36) else dp(12)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets -> val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()); v.setPadding(margin + bars.left, dp(8) + bars.top, margin + bars.right, dp(8) + bars.bottom); insets }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }
    override fun onStart() { super.onStart(); bound = bindService(Intent(this, MusicPlaybackService::class.java), connection, BIND_AUTO_CREATE) }
    override fun onStop() { if (bound) { unbindService(connection); bound = false }; music = null; super.onStop() }
    protected open fun connected() {}
    protected fun header(title: String, back: Boolean = true, onBack: () -> Unit = { onBackPressedDispatcher.onBackPressed() }): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (back) row.addView(iconButton(R.drawable.ic_arrow_back, "뒤로", onBack))
        row.addView(label(title, 23f).apply { setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f)); root.addRow(row)
        return row
    }
    protected fun error(error: Throwable, server: ServerEntity? = null, retry: ((ServerEntity) -> Unit)? = null) {
        val untrusted = generateSequence(error) { it.cause }.filterIsInstance<UntrustedCertificateException>().firstOrNull()
        if (untrusted != null && server != null) {
            // 2026-11-01: approving turns on this source's own "trust this certificate" option and pins the fingerprint.
            confirmCertificate(untrusted) { allowMismatch ->
                val updated = server.copy(trustPinnedCertificate = true, allowHostnameMismatch = server.allowHostnameMismatch || allowMismatch)
                lifecycleScope.launch {
                    runCatching { withContext(Dispatchers.IO) {
                        ServerCertificateStore.get().trust(updated, untrusted.host, untrusted.certificate, untrusted.fingerprint)
                        AppDatabase.get(this@MusicActivity).servers().save(updated)
                    } }.onSuccess { retry?.invoke(updated) }.onFailure { error(it) }
                }
            }
        } else AlertDialog.Builder(this).setTitle("작업 실패").setMessage(error.message ?: error.javaClass.simpleName).setPositiveButton("확인", null).show()
    }
}
