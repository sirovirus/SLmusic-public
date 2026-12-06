package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.text.TextDecoding

/**
 * 2026-11-15: 곡 태그 글자 복구. 옛 MP3 태그(ID3v1·ID3v2 Latin-1)에 EUC-KR(CP949) 바이트가 들어 있으면
 * VLC는 Latin-1로 읽어 "»ç¶û"처럼 준다. 모든 글자가 0~255 범위이고 0x80 이상이 섞여 있으면
 * 원래 바이트로 되돌려 공용 TextDecoding(UTF-8 → CP949)으로 다시 읽는다.
 * 정상 라틴 문자(Café, ÀÁ, ÖÖ 등)를 훼손하지 않도록 엄격하게: 한글 음절이 2개 이상 나오고,
 * 깨짐 표시(U+FFFD·새로 생긴 '?')·한자·남은 라틴 확장 문자가 없을 때만 바꾼다(시덱 검증 지적 반영).
 * (Java 쪽 2차 깨짐 "쨩챌쨋청"은 Main에서 jna.encoding=UTF-8로 막는다.)
 */
object TagText {
    fun repair(text: String?): String {
        val s = text?.trim().orEmpty()
        if (s.isEmpty() || s.none { it.code in 0x80..0xFF } || s.any { it.code > 0xFF }) return s
        val fixed = TextDecoding.decode(s.toByteArray(Charsets.ISO_8859_1)).trim()
        val hangul = fixed.count { it.code in 0xAC00..0xD7A3 }
        val ok = hangul >= 2 && fixed.none { it.code == 0xFFFD } && fixed.count { it == '?' } <= s.count { it == '?' } &&
            fixed.none { it.code in 0x80..0xFF || it.code in 0x4E00..0x9FFF || it.code in 0xF900..0xFAFF }
        return if (ok) fixed else s
    }
}
