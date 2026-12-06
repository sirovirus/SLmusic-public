package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.security.ServerCertificateStore
import com.siroloki.slmusic.data.security.UntrustedCertificateException
import java.awt.Component
import java.awt.Dimension
import javax.swing.JOptionPane
import javax.swing.JScrollPane
import javax.swing.JTextArea

/** 2026-11-15: 공용 대화상자. 인증서 확인 문구·버튼은 Android SLmusic confirmCertificate와 같다. */
object Dialogs {
    fun error(parent: Component?, title: String, message: String) {
        val text = JTextArea(message).apply { isEditable = false; lineWrap = true; wrapStyleWord = true; caretPosition = 0 }
        val scroll = JScrollPane(text).apply { preferredSize = Dimension(520, if (message.length > 300) 300 else 140) }
        JOptionPane.showMessageDialog(parent, scroll, title, JOptionPane.ERROR_MESSAGE)
    }

    fun untrusted(error: Throwable): UntrustedCertificateException? =
        generateSequence(error) { it.cause }.take(20).filterIsInstance<UntrustedCertificateException>().firstOrNull()

    /** 사용자가 믿으면 이름 불일치 허용 여부(true/false), 취소하면 null. */
    fun confirmCertificate(parent: Component?, cert: UntrustedCertificateException): Boolean? {
        val certificate = cert.certificate
        val names = runCatching { certificate.subjectAlternativeNames?.filter { it[0] == 2 }?.mapNotNull { it[1] as? String } }.getOrNull().orEmpty()
            .ifEmpty { listOf(certificate.subjectX500Principal.name) }
        val kind = if (ServerCertificateStore.isSelfSigned(certificate)) "자체 서명 인증서"
            else "시스템이 믿지 않는 발급자의 인증서\n발급자: ${certificate.issuerX500Principal.name}"
        val message = buildString {
            if (cert.previousFingerprint != null) append("주의: 이 소스에 저장한 인증서와 다릅니다. 서버 인증서를 바꾼 적이 없다면 믿지 마세요.\n\n이전 SHA-256\n${cert.previousFingerprint}\n\n")
            append("${cert.host}\n$kind\n인증서 이름: ${names.joinToString(", ")}\n\nSHA-256\n${cert.fingerprint}\n\n")
            if (!cert.hostnameMatches) append("인증서 이름이 접속 주소(${cert.host})와 다릅니다. 이 소스에 한해 이름 불일치도 허용해야 연결됩니다.\n\n")
            append("NAS 관리 화면 등에서 지문이 같은지 확인한 경우에만 믿어 주세요. 이 지문은 이 소스에만 저장됩니다.")
        }
        val text = JTextArea(message).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
        val scroll = JScrollPane(text).apply { preferredSize = Dimension(560, 300) }
        val title = if (cert.previousFingerprint != null) "서버 인증서가 바뀌었습니다" else "서버 인증서 확인"
        val options = if (cert.hostnameMatches) arrayOf("이 인증서 믿기", "취소") else arrayOf("믿기 + 이름 불일치 허용", "믿기만", "취소")
        val choice = JOptionPane.showOptionDialog(parent, scroll, title, JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
            null, options, options.last())
        return when {
            cert.hostnameMatches && choice == 0 -> false
            !cert.hostnameMatches && choice == 0 -> true
            !cert.hostnameMatches && choice == 1 -> false
            else -> null
        }
    }
}
