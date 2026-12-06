package com.siroloki.slmusic.domain.lyrics

import com.siroloki.slmusic.data.model.LyricLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

class AlsongLyricsClient(
    client: OkHttpClient = LyricsHttp.client(),
    private val endpoint: HttpUrl = "http://lyrics.alsong.co.kr/alsongwebservice/service1.asmx".toHttpUrl()
) : LyricsSource {
    override val label = "알송"
    private val http = LyricsHttp(client)
    override suspend fun fetch(query: LyricsQuery): List<LyricLine> {
        if (query.title.isBlank()) return emptyList()
        return try {
            val xml = """<?xml version="1.0" encoding="UTF-8"?>
                <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:n="ALSongWebServer"><s:Body>
                <n:GetResembleLyric2><n:encData>$ENC_DATA</n:encData><n:stQuery>
                <n:strTitle>${escape(query.title)}</n:strTitle><n:strArtistName>${escape(query.artist)}</n:strArtistName>
                <n:nCurPage>0</n:nCurPage></n:stQuery></n:GetResembleLyric2></s:Body></s:Envelope>""".trimIndent()
            val request = Request.Builder().url(endpoint).header("SOAPAction", "ALSongWebServer/GetResembleLyric2")
                .post(xml.toRequestBody("application/soap+xml; charset=utf-8".toMediaType())).build()
            val response = http.text(request) ?: return emptyList()
            parse(response, query)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
    }
    private suspend fun parse(xml: String, query: LyricsQuery): List<LyricLine> {
        // 2026-11-02: reject declarations before parsing; never resolve external entities or retain contributor contacts.
        if (Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml)) return emptyList()
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; isExpandEntityReferences = false }
        val builder = factory.newDocumentBuilder().apply {
            setEntityResolver { _, _ -> InputSource(StringReader("")) }
            setErrorHandler(object : org.xml.sax.helpers.DefaultHandler() {
                override fun fatalError(e: org.xml.sax.SAXParseException) { throw e }
                override fun error(e: org.xml.sax.SAXParseException) { throw e }
            })
        }
        val document = builder.parse(InputSource(StringReader(xml)))
        if (document.getElementsByTagNameNS("*", "Fault").length > 0) return emptyList()
        val records = document.getElementsByTagNameNS("*", "ST_GET_RESEMBLELYRIC2_RETURN")
        var plain = emptyList<LyricLine>()
        for (i in 0 until minOf(records.length, 100)) {
            currentCoroutineContext().ensureActive()
            val element = records.item(i) as? Element ?: continue
            fun field(name: String) = element.getElementsByTagNameNS("*", name).item(0)?.textContent.orEmpty()
            if (!LyricsText.matches(query, field("strTitle"), field("strArtistName"))) continue
            val lines = LrcParser.parse(LyricsText.lines(field("strLyric")))
            if (lines.any { it.timeMs >= 0 && it.text.isNotBlank() }) return lines
            if (plain.isEmpty() && lines.any { it.text.isNotBlank() }) plain = lines
        }
        return plain
    }
    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
    companion object {
        // Public protocol constant from yhsphd/ESLyric-ALSong (MIT), not a user credential.
        private const val ENC_DATA = "8456ec35caba5c981e705b0c5d76e4593e020ae5e3d469c75d1c6714b6b1244c0732f1f19cc32ee5123ef7de574fc8bc6d3b6bd38dd3c097f5a4a1aa1b438fea0e413baf8136d2d7d02bfcdcb2da4990df2f28675a3bd621f8234afa84fb4ee9caa8f853a5b06f884ea086fd3ed3b4c6e14f1efac5a4edbf6f6cb475445390b0"
    }
}
