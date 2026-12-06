package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.ServerEntity
import com.siroloki.slmusic.data.model.ServerType
import com.siroloki.slmusic.data.network.*
import com.siroloki.slmusic.data.security.ServerCertificateStore
import com.siroloki.slmusic.data.security.UntrustedCertificateException
import javax.swing.JCheckBox
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/** 서버 추가·편집. 테스트 승인은 임시 ID에 두고 저장한 ID로 다시 등록한다. */
class ServerEditDialog(owner: JFrame, private val store: DesktopStore, private val existing: ServerEntity?) :
    JDialog(owner, if (existing == null) "서버 추가" else "서버 편집", true) {
    var saved: Long? = null
        private set

    private val draftId = -java.util.UUID.randomUUID().mostSignificantBits.and(Long.MAX_VALUE).coerceAtLeast(1)
    private val nameField = JTextField(existing?.name.orEmpty(), 22)
    private val typeBox = JComboBox(arrayOf("SMB", "FTP", "WebDAV"))
    private val hostField = JTextField(existing?.host.orEmpty(), 22)
    private val portField = JTextField(existing?.port?.toString() ?: ServerForm.defaultPort(ServerType.SMB), 6)
    private val shareField = JTextField(existing?.shareName.orEmpty(), 14)
    private val rootField = JTextField(existing?.rootPath.orEmpty(), 14)
    private val internalField = JTextField(existing?.internalHost.orEmpty(), 22)
    private val userField = JTextField(existing?.username.orEmpty(), 14)
    private val passField = JPasswordField(existing?.let { store.password(it.id) }.orEmpty(), 14)
    private val encodingBox = JComboBox(arrayOf("AUTO", "UTF-8", "EUC-KR"))
    private val ftpsBox = JCheckBox("FTP: TLS 암호화(FTPS)", existing?.secure == true)
    private val trustCert = JCheckBox("이 서버 인증서 믿기 (확인한 지문만)", existing?.trustPinnedCertificate == true)
    private val allowMismatch = JCheckBox("인증서 이름 불일치 허용 (이 소스만)", existing?.allowHostnameMismatch == true)
    private var approvedCertificate: UntrustedCertificateException? = null
    private val shareLabel = JLabel("공유 폴더")
    private val rootLabel = JLabel("시작 폴더")
    private val encodingLabel = JLabel("파일명 인코딩")
    private val result = JTextArea(7, 50).apply { isEditable = false; lineWrap = true }
    private val testButton = JButton("접속 테스트")
    private val saveButton = JButton("저장")
    private var testThread: Thread? = null
    private var persistedId: Long? = null

    init {
        defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
        typeBox.selectedIndex = when (existing?.type) { ServerType.FTP -> 1; ServerType.WEBDAV -> 2; else -> 0 }
        encodingBox.selectedIndex = when (existing?.encoding) { ServerEntity.ENCODING_UTF8 -> 1; ServerEntity.ENCODING_EUC_KR -> 2; else -> 0 }
        val form = JPanel(GridBagLayout())
        form.border = BorderFactory.createEmptyBorder(8, 8, 4, 8)
        var row = 0
        fun add(label: Component, field: Component, label2: Component? = null, field2: Component? = null) {
            val c = GridBagConstraints().apply { insets = Insets(3, 5, 3, 5); gridy = row; anchor = GridBagConstraints.WEST }
            c.gridx = 0; c.fill = GridBagConstraints.NONE; c.weightx = 0.0; form.add(label, c)
            c.gridx = 1; c.fill = GridBagConstraints.HORIZONTAL; c.weightx = 1.0; form.add(field, c)
            if (label2 != null && field2 != null) {
                c.gridx = 2; c.fill = GridBagConstraints.NONE; c.weightx = 0.0; form.add(label2, c)
                c.gridx = 3; c.fill = GridBagConstraints.HORIZONTAL; c.weightx = 0.6; form.add(field2, c)
            }
            row++
        }
        add(JLabel("이름"), nameField, JLabel("종류"), typeBox)
        add(JLabel("주소"), hostField, JLabel("포트"), portField)
        add(JLabel("내부 주소 (선택)"), internalField, shareLabel, shareField)
        add(JLabel("아이디"), userField, rootLabel, rootField)
        add(JLabel("비밀번호"), passField, encodingLabel, encodingBox)
        add(JLabel("암호화"), ftpsBox)
        add(JLabel("인증서"), trustCert)
        add(JLabel(""), allowMismatch)
        if (existing?.type == ServerType.LOCAL) {
            listOf(typeBox, hostField, portField, internalField, shareField, userField, passField,
                ftpsBox, trustCert, allowMismatch, encodingBox).forEach { it.isEnabled = false }
            rootField.toolTipText = "내 PC 폴더의 절대 경로"
        }
        hostField.toolTipText = "예: 192.168.0.10 또는 https://nas.example.com (포트는 포트 칸에 입력)"
        internalField.toolTipText = "집 안에서 먼저 시도할 주소. 실패하면 위 주소로 연결합니다."
        val buttons = JPanel().apply { add(testButton); add(saveButton); add(JButton("취소").apply { addActionListener { dispose() } }) }
        contentPane.add(form, BorderLayout.NORTH)
        contentPane.add(JScrollPane(result).apply { border = BorderFactory.createTitledBorder("접속 테스트 결과") }, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        typeBox.addActionListener { onTypeChanged() }  // 사용자가 종류를 바꿀 때만 기본 포트 조정
        testButton.addActionListener { runTest() }
        saveButton.addActionListener { save() }
        rootPane.defaultButton = saveButton
        applyVisibility()  // 처음 열 때는 저장된 포트(예: WebDAV 5006)를 바꾸지 않는다(Android와 같음)
        addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent) { testThread?.interrupt(); runCatching { ServerCertificateStore.get().forget(draftServer()) }
                    .onFailure { AppLog.w("Security", "임시 인증서 정리 실패", it) } }
        })
        pack()
        minimumSize = Dimension(720, size.height)
        setLocationRelativeTo(owner)
    }

    private fun draftServer() = ServerEntity(id = draftId, name = "", type = ServerType.WEBDAV, host = "", port = 0)

    private fun selectedType() = if (existing?.type == ServerType.LOCAL) ServerType.LOCAL else when (typeBox.selectedIndex) { 1 -> ServerType.FTP; 2 -> ServerType.WEBDAV; else -> ServerType.SMB }

    private fun onTypeChanged() {
        if (portField.text.trim() in listOf("", "21", "445", "443", "5006")) portField.text = ServerForm.defaultPort(selectedType())
        applyVisibility()
    }

    private fun applyVisibility() {
        val type = selectedType()
        listOf(shareLabel, shareField).forEach { it.isVisible = type == ServerType.SMB }
        listOf(rootLabel, rootField).forEach { it.isVisible = true }
        ftpsBox.isVisible = type == ServerType.FTP
        trustCert.isVisible = type != ServerType.LOCAL
        allowMismatch.isVisible = type != ServerType.LOCAL
        listOf(encodingLabel, encodingBox).forEach { it.isVisible = type == ServerType.FTP }
    }

    /** 입력값 → 서버. 잘못되면 알리고 null. */
    private fun formServer(id: Long): ServerEntity? {
        val encoding = when (encodingBox.selectedIndex) { 1 -> ServerEntity.ENCODING_UTF8; 2 -> ServerEntity.ENCODING_EUC_KR; else -> ServerEntity.ENCODING_AUTO }
        if (nameField.text.isBlank()) { Dialogs.error(this, "입력 확인", "이름을 입력해 주세요."); return null }
        if (selectedType() == ServerType.LOCAL) {
            val folder = java.io.File(rootField.text)
            if (!folder.isAbsolute || !folder.isDirectory) { Dialogs.error(this, "입력 확인", "내 PC 폴더의 절대 경로를 입력해 주세요."); return null }
            return ServerForm.local(id, folder).copy(name = nameField.text.trim(), createdAt = existing!!.createdAt)
        }
        val input = ServerForm.Input(type = selectedType(), host = hostField.text, port = portField.text,
            shareName = shareField.text, rootPath = rootField.text, username = userField.text,
            internalHost = internalField.text, encoding = encoding, secure = ftpsBox.isSelected)
        return when (val r = ServerForm.build(input, id)) {
            is ServerForm.Result.Error -> { Dialogs.error(this, "입력 확인", r.message); null }
            is ServerForm.Result.Ok -> r.server.copy(name = nameField.text.trim(),
                createdAt = existing?.createdAt ?: r.server.createdAt,
                trustPinnedCertificate = trustCert.isSelected,
                allowHostnameMismatch = trustCert.isSelected && allowMismatch.isSelected)
        }
    }

    private fun runTest() {
        val server = formServer(draftId) ?: return
        val password = String(passField.password)
        AppLog.registerSecret(password)
        result.text = "접속 테스트 중…\n"
        testButton.isEnabled = false
        saveButton.isEnabled = false
        testThread = Thread({
            val outcome = runCatching {
                val path = server.rootPath.ifEmpty { if (server.type == ServerType.SMB) "" else "/" }
                when (server.type) {
                    ServerType.SMB -> SmbClientHelper.listFiles(server, password, path).size
                    ServerType.FTP -> FtpClientHelper.listFiles(server, password, path).size
                    ServerType.WEBDAV -> WebDavClientHelper.listFiles(server, password, path).size
                    ServerType.LOCAL -> java.io.File(path).listFiles()?.size ?: error("폴더를 읽을 수 없습니다.")
                }
            }
            SwingUtilities.invokeLater {
                if (!isDisplayable) return@invokeLater
                testButton.isEnabled = true
                saveButton.isEnabled = true
                outcome.onSuccess { result.append("연결 성공 · ${it}개 항목\n") }
                outcome.onFailure { e ->
                    result.append("실패: ${AppLog.redact(e.message ?: e.javaClass.simpleName)}\n")
                    val cert = Dialogs.untrusted(e)
                    if (cert != null) {
                        val allow = Dialogs.confirmCertificate(this, cert) ?: return@onFailure
                        runCatching { ServerCertificateStore.get().trust(server, cert.host, cert.certificate, cert.fingerprint) }
                            .onSuccess {
                                approvedCertificate = cert
                                trustCert.isSelected = true
                                if (allow) allowMismatch.isSelected = true
                                runTest()
                            }.onFailure { Dialogs.error(this, "인증서 저장 실패", it.message.orEmpty()) }
                    }
                }
            }
        }, "slmusic-connection-test").apply { isDaemon = true; start() }
    }

    private fun save() {
        val server = formServer(persistedId ?: existing?.id ?: 0) ?: return
        val password = String(passField.password)
        val id = try { store.saveServer(server, password) } catch (e: Exception) {
            AppLog.e("Store", "서버 저장 실패", e)
            Dialogs.error(this, "저장 실패", e.message ?: e.javaClass.simpleName); return
        }
        persistedId = id
        saved = id  // JSON 저장 후 인증서 저장이 실패해도 창을 닫을 때 소스 등록을 갱신한다.
        try {
            val savedServer = server.copy(id = id)
            if (server.trustPinnedCertificate) approvedCertificate?.let {
                ServerCertificateStore.get().trust(savedServer, it.host, it.certificate, it.fingerprint)
            } else ServerCertificateStore.get().forget(savedServer)
        } catch (e: Exception) {
            Dialogs.error(this, "인증서 저장 실패", e.message.orEmpty()); return
        }
        AppLog.i("Store", "${if (existing == null) "서버 추가" else "서버 수정"} · id=$id · ${server.type}")
        saved = id
        dispose()
    }
}
