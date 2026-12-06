package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.MediaItem

data class LyricsQuery(val artist: String, val title: String, val album: String, val durationMs: Long,
                       val matchArtist: String? = null,
                       /** 2026-11-16: 파일 이름에서 [가수 앨범표시]·트랙 번호를 떼기 전 값. 정리한 값으로 못 찾을 때 마지막에 다시 시도. */
                       val rawArtist: String? = null, val rawTitle: String? = null) {
    // 2026-11-02: retain manual input first, then retry known parent names across provider credits.
    fun variants(): List<LyricsQuery> {
        val base = LyricsText.artistVariants(artist).flatMap { name ->
            val variant = if (name == artist) this else copy(artist = name, matchArtist = matchArtist ?: artist)
            listOf(variant.copy(title = normalizeTitle(title)), variant)
        }
        // 실제 이름이 "… Single"·"… OST"인 가수, "10 Minutes"처럼 숫자로 시작하는 제목을 위해 원래 값으로도 시도한다.
        val raw = if (rawArtist == null && rawTitle == null) emptyList()
            else copy(artist = rawArtist ?: artist, title = rawTitle ?: title, rawArtist = null, rawTitle = null).variants()
        return (base + raw).distinct()
    }
    companion object {
        private val number = Regex("^(?:\\d{1,3}\\s+-\\s+|\\d{1,4}[\\s._]+(?=[^\\s-]))")
        private val decoration = Regex("[（(\\[][^)）\\]]*(?:prod\\.?|feat\\.?|ft\\.?|remix|remaster|flac|mp3|wav|aac|음질)[^)）\\]]*[)）\\]]", RegexOption.IGNORE_CASE)
        private val remix = Regex("\\s+(?:[-–]\\s*)?(?:(?:(?:club|radio|extended|original)\\s+)?remix|remastered(?:\\s+\\d{4})?)$", RegexOption.IGNORE_CASE)
        fun normalizeTitle(value: String): String {
            val name = value.trim().replaceFirst(number, "")
            val stem = if (MediaItem.extension(name) in MediaItem.AUDIO_EXTENSIONS) name.substringBeforeLast('.') else name
            return stem.replace(decoration, " ").replace(remix, "").replace(Regex("\\s+"), " ").trim().ifEmpty { stem }
        }
        // 2026-11-16: "001 [소녀시대 EP] - 01 Gee.mp3"처럼 가수 자리에 [가수 앨범표시], 제목 앞에 트랙 번호가 붙은
        // 파일 이름은 그대로 검색하면 가사를 못 찾는다(사용자 보고). 대괄호와 앨범 표시, 그때의 트랙 번호를 뗀다.
        private val bracketed = Regex("^[\\[［(（](.+)[\\]］)）]$")
        private val albumSuffix = Regex("\\s+(?:EP|Single|싱글|미니\\s*앨범|Mini(?:\\s*Album)?|정규(?:\\s*\\d+집)?|\\d+(?:\\.\\d+)?집|리패키지|Repackage|Album|앨범|OST|Vol\\.?\\s*\\d+|Part\\.?\\s*\\d+|\\d+(?:st|nd|rd|th)\\s*(?:Mini\\s*)?Album)$", RegexOption.IGNORE_CASE)
        private val trackNumber = Regex("^\\d{1,2}(?:\\s*[.\\-_]\\s*|\\s+)(?=\\S)")
        /** "[소녀시대 EP]" → "소녀시대". 대괄호로 감싼 가수 칸일 때만(일반 가수 이름은 그대로). null = 대괄호 형식 아님. */
        internal fun bracketedArtist(value: String): String? = albumArtist(value)?.name

        /** name=정리한 가수, hadAlbum=앨범 표시가 있었는지, inner=대괄호 안 원문(되돌려 검색할 때 사용). */
        private class AlbumArtist(val name: String, val hadAlbum: Boolean, val inner: String)
        /** 앨범 표시가 있을 때만 제목 앞 숫자를 트랙 번호로 본다(시덱 검증 지적). */
        private fun albumArtist(value: String): AlbumArtist? {
            val inner = bracketed.matchEntire(value.trim())?.groupValues?.get(1)?.trim() ?: return null
            var name = inner
            while (true) { val next = name.replace(albumSuffix, "").trim(); if (next == name) break; name = next }
            return if (name.isEmpty()) AlbumArtist(inner, false, inner) else AlbumArtist(name, name != inner, inner)
        }

        private fun tag(value: String) = value.trim().takeUnless {
            it.equals("<unknown>", true) || it.equals("unknown artist", true) || it.equals("unknown album", true) || it.equals("unknown", true) || it.equals("알 수 없음", true)
        }.orEmpty()

        fun manual(artist: String, title: String): LyricsQuery {
            // A pasted filename is common when metadata is missing. Explicit fields still win.
            val explicitArtist = tag(artist).let { bracketedArtist(it) ?: it }
            val isFilename = MediaItem.extension(title) in MediaItem.AUDIO_EXTENSIONS
            if (!isFilename && !title.contains(" - ")) return LyricsQuery(explicitArtist, title.trim(), "", 0)
            val parsed = from(title)
            if (explicitArtist.isNotEmpty() && parsed.artist != explicitArtist &&
                !isFilename)
                return LyricsQuery(explicitArtist, title.trim(), "", 0)
            // 2026-11-16: 사용자가 가수를 직접 정했으면 파일 이름의 원래 가수로 되돌려 검색하지 않는다(시덱 검증 지적).
            return if (explicitArtist.isEmpty()) parsed else parsed.copy(artist = explicitArtist, rawArtist = null)
        }

        fun from(filename: String, titleTag: String = "", artistTag: String = "", album: String = "", durationMs: Long = 0): LyricsQuery {
            val name = filename.substringAfterLast('/').substringAfterLast('\\')
            val stem = if (MediaItem.extension(name) in MediaItem.AUDIO_EXTENSIONS) name.substringBeforeLast('.') else name
            val clean = stem.replaceFirst(number, "").trim()
            val parts = clean.split(" - ", limit = 2)
            val rawArtist = if (parts.size == 2) parts[0].trim() else ""
            val albumInfo = albumArtist(rawArtist)
            val parsedArtist = albumInfo?.name ?: rawArtist
            val rawTitle = if (parts.size == 2) parts[1].trim() else clean
            // [가수 앨범표시] 형식이면 제목 앞 숫자는 트랙 번호("01 Gee"). 그 밖에는 "10 Minutes" 같은 제목을 보존한다.
            val parsedTitle = if (albumInfo?.hadAlbum == true) rawTitle.replaceFirst(trackNumber, "").trim().ifEmpty { rawTitle } else rawTitle
            // 2026-11-02: VLC may synthesize the internal proxy basename when no TITLE tag exists.
            val title = tag(titleTag).takeUnless { it == name || it == stem || it == clean || it == "stream" || it.startsWith("stream?") || it.matches(Regex("stream\\.(?:mp3|flac|m4a|aac|wav|ogg)", RegexOption.IGNORE_CASE)) || it.contains("://") }.orEmpty()
            val artist = tag(artistTag).ifEmpty { parsedArtist }
            val finalTitle = title.ifEmpty { parsedTitle }
            return LyricsQuery(artist, finalTitle, tag(album), durationMs.coerceAtLeast(0),
                rawArtist = (albumInfo?.inner ?: rawArtist).takeIf { tag(artistTag).isEmpty() && it != artist },
                rawTitle = rawTitle.takeIf { title.isEmpty() && it != finalTitle })
        }
    }
}
