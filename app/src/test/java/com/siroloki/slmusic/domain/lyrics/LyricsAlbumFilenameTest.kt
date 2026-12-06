package com.siroloki.slmusic.domain.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-11-16: "번호 [가수 앨범표시] - 트랙번호 제목" 파일 이름(사용자 재생 목록 실제 예)에서 가수·제목만 뽑는다. */
class LyricsAlbumFilenameTest {
    private fun q(name: String) = LyricsQuery.from(name).let { it.artist to it.title }

    @Test fun bracketedAlbumArtistAndTrackNumberAreRemoved() {
        assertEquals("소녀시대" to "Gee", q("001 [소녀시대 EP] - 01 Gee.mp3"))
        assertEquals("2NE1" to "I Don't Care", q("002 [2NE1 EP] - 01 I Don't Care.mp3"))
        assertEquals("브라운 아이드 걸스" to "Abracadabra", q("003 [브라운 아이드 걸스 3집] - 02 Abracadabra.mp3"))
        assertEquals("지드래곤" to "Heartbreaker", q("004 [지드래곤 1집] - 02 Heartbreaker.mp3"))
        assertEquals("2PM" to "Again & Again", q("005 [2PM Single] - 02 Again & Again.mp3"))
        assertEquals("에이트" to "심장이 없어", q("006 [에이트 3집] - 04 심장이 없어.mp3"))
        assertEquals("김태우" to "사랑비", q("007 [김태우 EP] - 03 사랑비.mp3"))
        assertEquals("2NE1" to "Fire", q("008 [2NE1 Single] - 01 Fire.mp3"))
        assertEquals("아이유" to "좋은 날", q("010 [아이유 미니앨범] - 03. 좋은 날.flac"))
        assertEquals("빅뱅" to "거짓말", q("011 [빅뱅 Mini Album] - 01 거짓말.mp3"))
    }

    @Test fun ordinaryNamesKeepNumbersAndBrackets() {
        // 대괄호 형식이 아니면 제목 앞 숫자는 제목의 일부일 수 있다.
        assertEquals("이효리" to "10 Minutes", q("023 이효리 - 10 Minutes.mp3"))
        assertEquals("아이유" to "밤편지", q("03. 아이유 - 밤편지.FLAC"))
        assertNull(LyricsQuery.bracketedArtist("(여자)아이들"))
        assertEquals("소녀시대", LyricsQuery.bracketedArtist("[소녀시대 EP]"))
        assertEquals("EP", LyricsQuery.bracketedArtist("[EP]"))  // 다 지우면 비니까 원래 안쪽 글자 유지
    }

    // 시덱 검증 지적: 앨범 표시 없는 괄호 가수는 제목 숫자 보존, 정리로 잃은 값은 마지막에 원래 값으로 다시 시도.
    @Test fun bracketWithoutAlbumKeepsTitleAndRawValuesAreRetried() {
        assertEquals("가수" to "10 Minutes", q("(가수) - 10 Minutes.mp3"))
        val ep = LyricsQuery.from("[이효리 EP] - 10 Minutes.mp3")
        assertEquals("이효리" to "Minutes", ep.artist to ep.title)
        assertEquals("Minutes", ep.variants().first().title)
        assertTrue(ep.variants().toString(), ep.variants().any { it.title == "10 Minutes" })
        val band = LyricsQuery.from("[Band Single] - 01 Song.mp3")
        assertEquals("Band", band.artist)
        assertTrue(band.variants().toString(), band.variants().any { it.artist == "Band Single" })
        // 정리할 것이 없던 일반 이름은 예전과 같은 질의(추가 재시도 없음)
        assertEquals(LyricsQuery("아이유", "밤편지", "", 0), LyricsQuery.from("03. 아이유 - 밤편지.mp3"))
    }

    @Test fun manualSearchCleansPastedBracketArtist() {
        assertEquals("소녀시대", LyricsQuery.manual("[소녀시대 EP]", "Gee").artist)
        assertEquals("소녀시대" to "Gee", LyricsQuery.manual("", "001 [소녀시대 EP] - 01 Gee.mp3").let { it.artist to it.title })
        // 가수를 직접 넣으면 파일 이름의 원래 가수로 되돌려 검색하지 않는다
        val manual = LyricsQuery.manual("다른가수", "[Band Single] - 01 Song.mp3")
        assertEquals("다른가수", manual.artist)
        assertTrue(manual.variants().toString(), manual.variants().none { it.artist == "Band Single" || it.artist == "Band" })
    }
}
