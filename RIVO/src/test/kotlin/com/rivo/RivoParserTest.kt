package com.rivo

import org.junit.Assert.*
import org.junit.Test

class RivoParserTest {

    @Test
    fun parseServers_excludesTitanAndKeepsValidEntries() {
        val json = """{"servers":[{"id":"1","label":"Oracle"},{"id":"2","label":"Phoenix"},{"id":"4","label":"Titan"},{"id":"3","label":"Kraken"}]}"""
        val servers = RivoParser.parseServers(json)
        assertEquals(listOf("1" to "Oracle", "2" to "Phoenix", "3" to "Kraken"), servers.map { it.id to it.label })
    }

    @Test
    fun parseSourceResponse_prioritizesPortugueseSubtitlesAndWrapsProxiedOnes() {
        val json = """
        {
          "sources": [
            {"url":"https://67.rivo.st/m3u8-proxy.m3u8?p=abc","kind":"hls","quality":"auto","subProvider":"Phoenix","direct":true},
            {"url":"https://example.test/skip.torrent","kind":"torrent","quality":"1080p"}
          ],
          "subtitles": [
            {"lang":"es","label":"Spanish","url":"https://subs.example/es.srt","direct":true},
            {"lang":"en","label":"English","url":"https://subs.example/en.srt","direct":false},
            {"lang":"pt","label":"Portuguese","url":"https://subs.example/pt.srt","direct":true},
            {"lang":"pb","label":"Portuguese (BR)","url":"https://subs.example/pb.srt","direct":true}
          ]
        }
        """.trimIndent()

        val parsed = RivoParser.parseSourceResponse(json, "Fallback")
        assertEquals(1, parsed.sources.size)
        assertEquals("Phoenix", parsed.sources.single().serverLabel)
        assertEquals(
            listOf("Português (Brasil)", "Português", "Inglês", "Espanhol"),
            parsed.subtitles.map { it.label }
        )
        assertEquals("https://subs.example/pb.srt", parsed.subtitles[0].url)
        assertEquals("https://f.rivo.st/api/subtitle?url=https%3A%2F%2Fsubs.example%2Fen.srt", parsed.subtitles[2].url)
        assertTrue(RivoParser.serverPriority("Phoenix") < RivoParser.serverPriority("Kraken"))
        assertTrue(RivoParser.serverPriority("Kraken") < RivoParser.serverPriority("Oracle"))
        assertEquals(1080, RivoParser.inferHeightFromText("Full HD"))

        val subOrderJson = """
        {
          "sources": [],
          "subtitles": [
            {"lang":"pt","label":"Portuguese","url":"https://subs.example/a?format=sub","direct":true},
            {"lang":"pt","label":"Portuguese","url":"https://subs.example/b?format=srt","direct":true}
          ]
        }
        """.trimIndent()
        val orderedSubs = RivoParser.parseSourceResponse(subOrderJson, "Phoenix").subtitles
        assertEquals("https://subs.example/b?format=srt", orderedSubs[0].url)
        assertEquals("https://subs.example/a?format=sub", orderedSubs[1].url)
    }

    @Test
    fun inspectHlsManifest_detects4kAndDualAudioInPhoenix() {
        val master = """
        #EXTM3U
        #EXT-X-VERSION:7
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="ENGLISH 2.0",LANGUAGE="en",DEFAULT=YES
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="PORTUGUESE 2.0",LANGUAGE="pt",DEFAULT=NO
        #EXT-X-STREAM-INF:BANDWIDTH=8128000,RESOLUTION=1920x1080,AUDIO="audio"
        https://67.rivo.st/m3u8-proxy.m3u8?p=1080
        #EXT-X-STREAM-INF:BANDWIDTH=29128000,RESOLUTION=3840x2160,AUDIO="audio"
        https://67.rivo.st/m3u8-proxy.m3u8?p=2160
        """.trimIndent()

        val inspected = RivoParser.inspectHlsManifest(master, "https://67.rivo.st/m3u8-proxy.m3u8?p=master")
        assertNotNull(inspected)
        assertEquals(2160, inspected!!.maxHeight)
        assertEquals("Dual Áudio (PT/EN)", inspected.audioTag)
        assertEquals("RIVO • Phoenix • Dual Áudio (PT/EN) • 4K", RivoParser.formatStreamName("Phoenix", inspected.audioTag, inspected.maxHeight))
    }

    @Test
    fun inspectHlsManifest_rejectsForbiddenHtmlAndReadsOracleBase64Resolution() {
        assertNull(RivoParser.inspectHlsManifest("Forbidden", "https://67.rivo.st/m3u8-proxy.m3u8"))
        val mediaPlaylist = "#EXTM3U\n#EXT-X-TARGETDURATION:8\n#EXTINF:8.0,\nhttps://cdn.example/seg1.ts"
        // aHR0cHM6Ly9lcmVidXMuY3Vyc2VkLnN0L3BsYXlsaXN0cy9tb3ZpZS81MzM1MzUvMTA4MHAubTN1OA==
        val oracleUrl = "https://b.rivo.st/proxy?u=aHR0cHM6Ly9lcmVidXMuY3Vyc2VkLnN0L3BsYXlsaXN0cy9tb3ZpZS81MzM1MzUvMTA4MHAubTN1OA"
        val inspected = RivoParser.inspectHlsManifest(mediaPlaylist, oracleUrl)
        assertNotNull(inspected)
        assertEquals(1080, inspected!!.maxHeight)
        assertNull(inspected.audioTag)
        assertEquals("RIVO • Oracle • 1080p", RivoParser.formatStreamName("Oracle", inspected.audioTag, inspected.maxHeight))
    }

    @Test
    fun parseTmdbTargetAndLoadData_supportNuvioAndCanonicalInputs() {
        assertEquals(603 to true, RivoParser.parseTmdbTarget("""{"id":603,"type":"movie"}"""))
        assertEquals(550 to true, RivoParser.parseTmdbTarget("""{"tmdbID":550,"season":null,"episode":null}"""))
        assertEquals(1396 to false, RivoParser.parseTmdbTarget("""{"tmdbID":1396,"season":1,"episode":2}"""))
        assertEquals(1396 to false, RivoParser.parseTmdbTarget("https://www.themoviedb.org/tv/1396"))
        assertEquals(Triple("tv", 1396, 2 to 5), RivoParser.parseLoadData("https://f.rivo.st/play|tv|1396|2|5"))
        assertEquals(Triple("movie", 603, null), RivoParser.parseLoadData("https://f.rivo.st/play|movie|603"))
        assertNull(RivoParser.inferHeightFromText("auto"))
        assertEquals(2160, RivoParser.inferHeightFromText("4K UHD"))
    }

    @Test
    fun parseMetaResponse_extractsFallbackSeasonsWhenTmdbMirrorFails() {
        val json = """{"title":"Breaking Bad","year":"2008","poster":"https://img.test/p.jpg","backdrop":"https://img.test/b.jpg","seasons":{"1":7,"2":13}}"""
        val meta = RivoParser.parseMetaResponse(json)
        assertNotNull(meta)
        assertEquals("Breaking Bad", meta!!.title)
        assertEquals(2008, meta.year)
        assertEquals(mapOf(1 to 7, 2 to 13), meta.seasons)
    }

    @Test
    fun languageFromQuality_matchesUpstreamSemantics() {
        assertEquals("Dublado", RivoParser.languageFromQuality("1080p (Portuguese BR)"))
        assertEquals("Legendado", RivoParser.languageFromQuality("1080p (Portuguese Sub Brazil)"))
        assertEquals("Dublado (PT-PT)", RivoParser.languageFromQuality("720p (Portuguese)"))
        assertEquals("Original / Estrangeiro", RivoParser.languageFromQuality("4K (English)"))
        assertEquals("Dual Áudio", RivoParser.languageFromQuality("1080p (Dual Audio)"))
        assertNull(RivoParser.languageFromQuality("auto"))
    }
}
