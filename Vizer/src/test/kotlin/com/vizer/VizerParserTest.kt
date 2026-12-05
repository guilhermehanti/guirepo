package com.vizer

import org.junit.Assert.*
import org.junit.Test

class VizerParserTest {

    @Test
    fun parseNativeCards_parsesMoviesAndSeriesAndSkipsPlaceholderPosters() {
        val html = """
        <div class="listItems">
          <a title="Assistir Matrix online" class="gPoster" href="/movie/matrix-j3mz8">
            <img src="https://image.tmdb.org/t/p/w500/assets/img/poster-placeholder.jpg">
            <div class="infos"><span title="Matrix">Matrix</span><div class="b"><div class="y">1999</div></div></div>
          </a>
          <a title="Assistir Solo Leveling online" class="gPoster serie" href="/tv/solo-leveling-86vme">
            <img src="https://image.tmdb.org/t/p/w500/eCD7WS9h4lCT8N4Xavc9u8R1IGk.jpg">
            <div class="infos"><span title="Solo Leveling">Solo Leveling</span></div>
          </a>
        </div>
        """.trimIndent()

        val cards = VizerParser.parseNativeCards(html)
        assertEquals(2, cards.size)
        assertEquals("Matrix", cards[0].title)
        assertFalse(cards[0].isSeries)
        assertEquals(1999, cards[0].year)
        assertNull(cards[0].posterUrl)
        assertEquals("Solo Leveling", cards[1].title)
        assertTrue(cards[1].isSeries)
        assertEquals("https://image.tmdb.org/t/p/w500/eCD7WS9h4lCT8N4Xavc9u8R1IGk.jpg", cards[1].posterUrl)
    }

    @Test
    fun parseNativePage_extractsTmdbIdSeasonsAndEpisodes() {
        val html = """
        <h1>Assistir Breaking Bad Online</h1>
        <iframe id="mainPlayerIframe" src="player/index.php?id=1396&amp;p=https%3A%2F%2Fimage.tmdb.org%2Ft%2Fp%2Fw300%2Fposter.jpg&amp;s=1&amp;e=1&amp;audio=dub"></iframe>
        <div id="seasons"><a class="item" href="/tv/breaking-bad-3m68r?s=1#seasons">1</a><a class="item" href="/tv/breaking-bad-3m68r?s=2#seasons">2</a></div>
        <div id="episodes"><div class="item"><a href="/tv/breaking-bad-3m68r?s=1&amp;ep=1#vp"><div class="img" style="background-image:url('https://image.tmdb.org/t/p/w300/ep1.jpg');"></div><div class="title">1. Piloto</div></a></div></div>
        """.trimIndent()

        val page = VizerParser.parseNativePage(html, "https://vizer.courses/tv/breaking-bad-3m68r")
        assertEquals("Breaking Bad", page.title)
        assertEquals(1396, page.tmdbId)
        assertEquals(listOf(1, 2), page.seasonNumbers)
        assertEquals(1, page.episodes.size)
        assertEquals("Piloto", page.episodes.single().name)
        assertEquals(1, page.episodes.single().episode)
    }

    @Test
    fun extractSourcesToken_handlesObjectPropertyAndAssignmentSyntax() {
        val objectStyle = "<script>const CONFIG = {\nsourcesToken: \"f34148351dbf240adcf46a8cec5fd7d8\"};</script>"
        val assignStyle = """<script>var sourcesToken = 'abc123\/def';</script>"""
        assertEquals("f34148351dbf240adcf46a8cec5fd7d8", VizerParser.extractSourcesToken(objectStyle))
        assertEquals("abc123/def", VizerParser.extractSourcesToken(assignStyle))
        assertNull(VizerParser.extractSourcesToken("<html>const notsourcesToken = 'x';</html>"))
    }

    @Test
    fun parseSourcesResponse_filtersMp4AndMatchesAudioLabel() {
        val json = """
        {
          "sources": [
            {"file":"/player/vod-redirect.php?token=t1","label":"VOD DUB 1080p","subtitle":"https://subs.example/pt.vtt","type":"video/mp4"},
            {"file":"https://cdn.example/video.m3u8","label":"VOD DUB","type":"application/x-mpegURL"},
            {"file":"/player/vod-redirect.php?token=t2","label":"VOD LEG","subtitle":"","type":"video/mp4"}
          ]
        }
        """.trimIndent()

        val dubSources = VizerParser.parseSourcesResponse(json, "VOD DUB")
        assertEquals(1, dubSources.size)
        assertEquals("https://vizer.courses/player/vod-redirect.php?token=t1", dubSources.single().url)
        assertTrue(dubSources.single().needsRedirectFollow)
        assertEquals("https://subs.example/pt.vtt", dubSources.single().subtitleUrl)
        assertEquals(1080, dubSources.single().quality)

        val legSources = VizerParser.parseSourcesResponse(json, "VOD LEG")
        assertEquals(1, legSources.size)
        assertNull(legSources.single().subtitleUrl)
        assertEquals(0, legSources.single().quality)
        assertEquals(550 to true, VizerParser.parseTmdbTarget("""{"tmdbID":550,"season":null,"episode":0}"""))
        assertEquals(693134 to true, VizerParser.parseTmdbTarget("https://vizer.courses/movie/693134"))
        assertEquals(1396 to false, VizerParser.parseTmdbTarget("https://vizer.courses/tv/1396"))
        assertNull(VizerParser.parseTmdbTarget("https://vizer.courses/movie/duna-parte-dois-abc12"))
    }

    @Test
    fun parseSetCookiePairs_ignoresAttributesAndExpiresCommas() {
        val raw = "PHPSESSID=abc123xyz; expires=Sat, 05-Dec-2026 18:00:00 GMT; path=/; HttpOnly, cf_clearance=val99; Path=/; SameSite=Lax"
        val cookies = VizerParser.parseSetCookiePairs(raw)
        assertEquals("abc123xyz", cookies["PHPSESSID"])
        assertEquals("val99", cookies["cf_clearance"])
        assertFalse(cookies.containsKey("expires"))
        assertFalse(cookies.containsKey("path"))
    }
}
