package com.siroloki.slmusic.ui.server

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.siroloki.slmusic.SLMusicApplication
import com.siroloki.slmusic.data.db.AppDatabase
import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.*
import com.siroloki.slmusic.data.network.*
import com.siroloki.slmusic.data.security.*
import com.siroloki.slmusic.ui.common.*
import kotlinx.coroutines.*

object ServerEditDialog {
    fun show(activity: ServerListActivity, existing: ServerEntity?) {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(activity.dp(18), activity.dp(6), activity.dp(18), 0) }
        fun field(title: String, value: String = "", password: Boolean = false): EditText {
            // 2026-11-01: use the same dark Material input language as SLplayer's server editor.
            val wrapper = com.google.android.material.textfield.TextInputLayout(activity).apply {
                hint = title; boxBackgroundMode = com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_OUTLINE
                setBoxCornerRadii(activity.dp(12).toFloat(), activity.dp(12).toFloat(), activity.dp(12).toFloat(), activity.dp(12).toFloat())
                if (password) endIconMode = com.google.android.material.textfield.TextInputLayout.END_ICON_PASSWORD_TOGGLE
            }
            val input = com.google.android.material.textfield.TextInputEditText(wrapper.context).apply {
                setText(value); isSingleLine = true; minHeight = activity.dp(56); textSize = 15f
                inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
            }
            wrapper.addView(input, LinearLayout.LayoutParams(-1, -2)); body.addRow(wrapper)
            return input
        }
        val types = ServerType.entries.filter { it != ServerType.LOCAL }
        val type = Spinner(activity).apply { adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, types.map { it.name }); setSelection(types.indexOf(existing?.type).coerceAtLeast(0)) }
        body.addRow(type)
        val name = field("이름", existing?.name.orEmpty())
        val host = field("외부 도메인 / IP (주소만)", existing?.host.orEmpty())
        val internalHost = field("내부 IP (선택 · 2초 후 외부 전환)", existing?.internalHost.orEmpty())
        val port = field("포트 · SMB 445 / FTP 21 / WebDAV 443(https)·80(http)", existing?.port?.toString().orEmpty()).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        val share = field("SMB 공유 이름", existing?.shareName.orEmpty())
        val path = field("시작 폴더 · 예: /music", existing?.rootPath.orEmpty())
        val user = field("사용자 이름 (비우면 익명)", existing?.username.orEmpty())
        val password = field("비밀번호", existing?.let { CredentialManager.getInstance(activity).getPassword(it.id) }.orEmpty(), true)
        val ftps = CheckBox(activity).apply { text = "FTP: TLS 암호화(FTPS)"; isChecked = existing?.secure == true }; body.addRow(ftps)
        // 2026-11-01: per-source certificate options (WebDAV https / FTPS); never a global switch.
        val trustCert = CheckBox(activity).apply { text = "이 서버 인증서 믿기(자체 서명 허용) · 확인한 지문만 이 소스에 저장"; isChecked = existing?.trustPinnedCertificate == true }; body.addRow(trustCert)
        val allowMismatch = CheckBox(activity).apply { text = "인증서 이름 불일치 허용(이 소스만 · 믿은 인증서에 한함)"; isChecked = existing?.allowHostnameMismatch == true }; body.addRow(allowMismatch)
        val encoding = Spinner(activity).apply { adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, arrayOf("AUTO", "UTF-8", "EUC-KR")); setSelection(arrayOf("AUTO", "UTF-8", "EUC-KR").indexOf(existing?.encoding).coerceAtLeast(0)) }; body.addRow(activity.label("FTP 파일명 인코딩", 13f)); body.addRow(encoding)
        val status = activity.label("WebDAV: 443=https · 80=http · 그 밖의 포트는 주소 앞 http:// 또는 https://(기본 https) · 시작 폴더 예: /dav", 14f)
        var approvedCertificate: UntrustedCertificateException? = null
        fun read(): ServerEntity {
            val selected = if (existing?.type == ServerType.LOCAL) ServerType.LOCAL else types[type.selectedItemPosition]
            // 2026-11-01: match standard WebDAV defaults (http 80 / https 443) without rewriting saved NAS ports.
            val webDavHttp = listOf(host, internalHost).any { NetworkConnection.SCHEME_PREFIX.find(it.text.toString().trim())?.groupValues?.get(1).equals("http", true) }
            val selectedPort = port.text.toString().toIntOrNull() ?: when (selected) { ServerType.SMB -> 445; ServerType.FTP -> 21; ServerType.WEBDAV -> if (webDavHttp) 80 else 443; else -> 0 }
            require(name.text.isNotBlank()) { "이름을 입력해 주세요." }
            if (selected != ServerType.LOCAL) {
                require(host.text.isNotBlank() || internalHost.text.isNotBlank()) { "서버 주소를 입력해 주세요." }
                require(selectedPort in 1..65535) { "포트는 1~65535입니다." }
                // 2026-11-01: WebDAV may carry an http:// or https:// prefix; the rest must still be a bare host.
                require(listOf(host.text.toString(), internalHost.text.toString()).map { if (selected == ServerType.WEBDAV) NetworkConnection.bareHost(it) else it }.none { "://" in it || '/' in it || '@' in it }) { "주소 필드에는 도메인/IP만 입력해 주세요. 폴더는 시작 폴더에 입력합니다." }
            }
            if (selected == ServerType.SMB) require(share.text.isNotBlank()) { "SMB 공유 이름을 입력해 주세요." }
            return ServerEntity(id = existing?.id ?: 0, name = name.text.toString().trim(), type = selected, host = host.text.toString().trim(), internalHost = internalHost.text.toString().trim(), port = selectedPort, shareName = share.text.toString().trim(), rootPath = path.text.toString().trim(), username = user.text.toString(), secure = ftps.isChecked, encoding = encoding.selectedItem.toString(),
                trustPinnedCertificate = trustCert.isChecked, allowHostnameMismatch = trustCert.isChecked && allowMismatch.isChecked)
        }
        lateinit var test: Button
        fun testConnection() {
            val server = try { read() } catch (e: Exception) { status.text = e.message; return }
            AppLog.registerSecret(password.text.toString()); status.text = "접속 테스트 중…"; test.isEnabled = false
            activity.lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching {
                    val candidate = server.copy(id = existing?.id ?: Long.MIN_VALUE)
                    val location = server.rootPath.ifEmpty { if (server.type == ServerType.SMB) "" else "/" }
                    when (server.type) {
                        ServerType.SMB -> SmbClientHelper.listFiles(candidate, password.text.toString(), location)
                        ServerType.FTP -> FtpClientHelper.listFiles(candidate, password.text.toString(), location)
                        ServerType.WEBDAV -> WebDavClientHelper.listFiles(candidate, password.text.toString(), location)
                        ServerType.LOCAL -> (activity.application as SLMusicApplication).sources.list(candidate, location)
                    }
                } }
                // Test passwords are supplied explicitly, without changing the saved account.
                test.isEnabled = true
                result.onSuccess { status.text = "연결 성공 · ${it.size}개 항목"; AppLog.i("Test", "${server.type} 연결 성공") }.onFailure { e ->
                    AppLog.w("Test", "${server.type} 접속 테스트 실패", e)
                    val cert = generateSequence(e) { it.cause }.filterIsInstance<UntrustedCertificateException>().firstOrNull()
                    if (cert != null) activity.confirmCertificate(cert) { allow ->
                        trustCert.isChecked = true; if (allow) allowMismatch.isChecked = true
                        runCatching { ServerCertificateStore.get().trust(server.copy(id = existing?.id ?: Long.MIN_VALUE), cert.host, cert.certificate, cert.fingerprint) }
                            .onSuccess { approvedCertificate = cert; testConnection() }.onFailure { status.text = "실패: ${it.message}" }
                    }
                    status.text = "실패: ${e.message}"
                }
            }
        }
        test = activity.button("접속 테스트") { testConnection() }
        body.addRow(test); body.addRow(status)
        val dialog = AlertDialog.Builder(activity).setTitle(if (existing == null) "서버 추가" else "소스 편집").setView(ScrollView(activity).apply { addView(body) }).setNegativeButton("취소", null).setPositiveButton("저장", null)
            .apply { if (existing != null) setNeutralButton("삭제", null) }.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val server = try { read() } catch (e: Exception) { status.text = e.message; return@setOnClickListener }
                activity.lifecycleScope.launch {
                    try {
                        val id = withContext(Dispatchers.IO) { AppDatabase.get(activity).servers().save(server) }
                        val savedId = if (server.id == 0L) id else server.id
                        CredentialManager.getInstance(activity).savePassword(savedId, password.text.toString())
                        // 2026-11-01: turning the option off drops this source's pinned fingerprints.
                        if (server.trustPinnedCertificate) approvedCertificate?.let { ServerCertificateStore.get().trust(server.copy(id = savedId), it.host, it.certificate, it.fingerprint) }
                        else ServerCertificateStore.get().forget(server.copy(id = savedId))
                        dialog.dismiss()
                    } catch (e: Exception) { status.text = e.message }
                }
            }
            if (existing != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                // 2026-11-02: source deletion also removes its folder favorites in one DB transaction.
                AlertDialog.Builder(activity).setTitle("${existing.name} 삭제").setMessage("저장한 접속 정보와 이 소스의 즐겨찾기를 삭제합니다.").setNegativeButton("취소", null).setPositiveButton("삭제") { _, _ -> activity.lifecycleScope.launch { AppDatabase.get(activity).servers().delete(existing); CredentialManager.getInstance(activity).deletePassword(existing.id); ServerCertificateStore.get().forget(existing); dialog.dismiss() } }.show()
            }
        }
        dialog.setOnDismissListener {
            if (existing == null) approvedCertificate?.let { ServerCertificateStore.get().forget(ServerEntity(id = Long.MIN_VALUE, name = "", type = ServerType.WEBDAV, host = "", port = 0)) }
        }
        if (existing?.type == ServerType.LOCAL) {
            type.visibility = View.GONE
            listOf(host, internalHost, port, share, user, password).forEach { (it.parent as View).visibility = View.GONE }
            ftps.visibility = View.GONE; encoding.visibility = View.GONE; trustCert.visibility = View.GONE; allowMismatch.visibility = View.GONE
        }
        dialog.show()
    }
}
