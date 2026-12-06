package com.siroloki.slmusic.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

class TagTextTest {
    private fun latin1(s: String, cs: String) = String(s.toByteArray(charset(cs)), Charsets.ISO_8859_1)

    @Test fun repairsCp949ReadAsLatin1() {
        assertEquals("사랑 안해", TagText.repair(latin1("사랑 안해", "MS949")))
        assertEquals("백지영 5집 : Smile Again", TagText.repair(latin1("백지영 5집 : Smile Again", "MS949")))
    }

    @Test fun repairsUtf8ReadAsLatin1() = assertEquals("내 사람", TagText.repair(latin1("내 사람", "UTF-8")))

    @Test fun keepsNormalText() {
        assertEquals("사랑 안해", TagText.repair("사랑 안해"))
        assertEquals("Café del Mar", TagText.repair("Café del Mar"))  // 복구해도 한글이 안 나오면 원문 유지
        assertEquals("Smile Again", TagText.repair(" Smile Again "))
        assertEquals("", TagText.repair(null))
        // 시덱 지적 회귀: 정상 라틴 확장 문자는 그대로
        for (t in listOf("ÀÁ", "ÖÖ", "Beyoncé", "Mötley Crüe", "Ångström", "Señorita", "Sigur Rós", "Ça va"))
            assertEquals(t, TagText.repair(t))
    }
}
