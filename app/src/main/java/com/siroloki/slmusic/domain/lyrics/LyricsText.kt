package com.siroloki.slmusic.domain.lyrics

import java.text.Normalizer
import java.util.Locale

internal object LyricsText {
    private val entity = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos|nbsp);")
    fun decode(text: String): String = entity.replace(text) { match ->
        val name = match.groupValues[1]
        when (name) {
            "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
            else -> {
                val code = if (name.startsWith("#x")) name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
                if (code != null && Character.isValidCodePoint(code) && code !in 0xD800..0xDFFF)
                    String(Character.toChars(code)) else match.value
            }
        }
    }
    fun lines(text: String): String = decode(text).replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        .replace("＃", "\n").replace("\r\n", "\n").replace('\r', '\n')
    private fun key(text: String) = Normalizer.normalize(decode(text), Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    private fun aliases(text: String): Set<String> = (listOf(text) + text.split('(', ')', '（', '）'))
        .map(::key).filter { it.isNotEmpty() }.toSet()
    // 2026-11-02: Bugs credits unit releases to the parent; never split +(KR)ystal Eyes into a KR alias.
    private fun tripleSIdentity(text: String): String? {
        val name = key(text)
        val unit = name.replace("triples", "").replace("트리플에스", "")
        return when (unit) {
            "" -> "tripleS".takeIf { name.isNotEmpty() }
            "aaa", "acidangelfromasia", "aaaacidangelfromasia" -> "aaa"
            "kre", "krystaleyes" -> "kre"
            "lovelution", "evolution", "aria", "nxt", "visionaryvision", "glow" -> unit
            else -> null
        }
    }
    fun artistVariants(artist: String): List<String> =
        (if (tripleSIdentity(artist) == null) listOf(artist) else listOf(artist, "tripleS", "트리플에스"))
            .distinctBy { it.lowercase(Locale.ROOT) }

    private fun artistMatches(query: String, artist: String): Boolean {
        if (query.isBlank()) return true
        val requested = tripleSIdentity(query)
        val candidate = tripleSIdentity(artist)
        if (requested != null || candidate != null)
            return requested != null && candidate != null &&
                (requested == "tripleS" || candidate == "tripleS" || requested == candidate)
        return aliases(query).intersect(aliases(artist)).isNotEmpty()
    }
    private val bilingualTitle = Regex("^([가-힣][가-힣\\d\\s]*)\\s*[（(]([A-Za-z][A-Za-z0-9 '’!?&.\\-]*)[)）]$")
    private val versionLabel = Regex("\\b(?:version|ver|inst|instrumental|live|remix|remaster|edit|acoustic)\\b", RegexOption.IGNORE_CASE)
    private fun titleAliases(text: String): Set<String> {
        val normalized = LyricsQuery.normalizeTitle(text)
        val bilingual = bilingualTitle.matchEntire(normalized)?.takeUnless { versionLabel.containsMatchIn(it.groupValues[2]) }
        return (listOf(normalized) + (bilingual?.groupValues?.drop(1) ?: emptyList())).map(::key).filter { it.isNotEmpty() }.toSet()
    }
    // 2026-11-02: Korean releases can carry an English subtitle, e.g. 내적 댄스 (Inner Dance).
    fun matches(query: LyricsQuery, title: String, artist: String): Boolean =
        titleAliases(query.title).intersect(titleAliases(title)).isNotEmpty() && artistMatches(query.matchArtist ?: query.artist, artist)
}
