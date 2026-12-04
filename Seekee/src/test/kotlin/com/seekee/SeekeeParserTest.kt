package com.seekee
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
class SeekeeParserTest {
    @Test fun discoveryUsesTmdbIdentityRatherThanInventingSourceUrls() {
        val items=SeekeeParser.discovery("""{"page":1,"total_pages":2,"results":[{"id":603,"title":"Matrix","poster_path":"/matrix.jpg","release_date":"1999-03-31"}]}""", true)
        assertEquals("https://www.themoviedb.org/movie/603",items.single().url)
        assertEquals(1999,items.single().year)
    }
    @Test fun doesNotDiscardAnAvailable1080Source() {
        val page=JSONObject("""{"mediaInfoList":[{"currentDefinition":"GROOT_HD","mediaUrl":"https://cdn.example/full.m3u8"},{"currentDefinition":"GROOT_SD","mediaUrl":"https://cdn.example/hd.m3u8"}]}""")
        assertEquals(listOf(1080,720),SeekeeParser.sources(page).map { it.quality })
    }
    @Test fun signatureMatchesPublicClientVector() {
        assertEquals("63aae75b1e2cf4864475edd313d68411", SeekeeProtocol.sign(mapOf("enterType" to "user", "keyWord" to "Matrix"), "1796328000000", "0123456789abcdef"))
    }
    @Test fun matchingStripsLanguageAndSeasonWithoutAcceptingSpinoffs() {
        val expected = SeekeeParser.normalizedTitle("Stranger Things")
        assertEquals(expected, SeekeeParser.normalizedTitle("[Português Dublado]Stranger Things Temporada 5"))
        assertNotEquals(expected, SeekeeParser.normalizedTitle("[Português Dublado]Stranger Things: Histórias de 85"))
    }
    @Test fun validatesRequestedEpisodeRatherThanFallback() {
        val page = JSONObject("""{"websiteParam":"abc","currentEpisodeNumber":1,"episodeVo":[{"seriesNo":1}]}""")
        assertNotNull(SeekeeParser.episode(page, 1))
        assertNull(SeekeeParser.episode(page, 7))
    }
    @Test fun distinguishesPortuguesePortugalAndSubtitles() {
        assertEquals("Português (Portugal)", SeekeeParser.language(JSONObject("""{"audioLanguageCode":"pt","languageName":"Áudio Português-PT"}"""), JSONObject()))
        assertEquals("Legendado", SeekeeParser.language(JSONObject("""{"audioLanguageCode":"en"}"""), JSONObject("""{"subtitlingList":[{"languageAbbr":"pt_BR"}]}""")))
        assertEquals("Original (en)", SeekeeParser.language(JSONObject("""{"audioLanguageCode":"en"}"""), JSONObject()))
    }
    @Test fun extractsNextDataAndUsesSourceDefinitions() {
        val page=SeekeeParser.page("""<script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"websiteParam":"abc"}}}</script>""")
        assertEquals("abc", page.getString("websiteParam"))
        assertEquals(540, SeekeeParser.quality("GROOT_LD"))
        assertEquals(0, SeekeeParser.quality("unknown"))
    }
    @Test fun preservesFreshPlaylistDefinitionsAndSubtitleUrls() {
        val p = JSONObject("""{"audioLanguageCode":"en","mediaInfoList":[{"currentDefinition":"GROOT_SD","mediaUrl":"https://cdn.example/live.m3u8?token=fresh"}],"episodeVo":[{"seriesNo":0,"subtitlingList":[{"languageAbbr":"pt_BR","subtitlingUrl":"https://cdn.example/pt.srt"}]}]}""")
        val episode = SeekeeParser.movieEpisode(p)!!
        assertEquals(720, SeekeeParser.sources(p).single().quality)
        assertEquals("https://cdn.example/live.m3u8?token=fresh", SeekeeParser.sources(p).single().url)
        assertEquals("https://cdn.example/pt.srt", SeekeeParser.subtitles(episode).single().url)
    }
}
