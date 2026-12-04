package com.overflix

import org.junit.Assert.*
import org.junit.Test

class OverflixParserTest {
    @Test fun cardsKeepSeriesAndRelativePosters() {
        val cards = OverflixParser.cards("""<a class="block" href="/series/online/test-9/"><img data-src="/poster.jpg"><h3>Série</h3><div class="info"><p>2024</p></div></a>""", "https://example.org/")
        assertEquals("https://example.org/series/online/test-9/", cards.single().url)
        assertTrue(cards.single().series)
        assertEquals("https://example.org/poster.jpg", cards.single().poster)
        assertEquals(2024, cards.single().year)
    }

    @Test fun publishedPlayerBasesOverrideDefaultsAndKeepLanguages() {
        val options = OverflixParser.options("""{"players":[{"label":"MixDrop","url":"https://mxdrop.click/e/"}],"servers_dub":"mixdrop=abc&amp;streamtape=hide&byse=xyz","servers_leg":"mixdrop=def"}""")
        assertEquals(3, options.size)
        assertEquals("https://mxdrop.click/e/abc", options[0].url)
        assertEquals("Dublado", options[0].language)
        assertEquals("Legendado", options.last().language)
    }

    @Test fun episodesStripVideoBoxPrefixAndPreserveNumbers() {
        val episodes = OverflixParser.episodes("""{"episodes":[{"number":"2","title":"Segundo","url":"serie3=/episodios/online/test-31/","image":"/still.jpg"}]}""", "https://example.org", 3)
        assertEquals("https://example.org/episodios/online/test-31/", episodes.single().url)
        assertEquals(2, episodes.single().number)
        assertEquals(3, episodes.single().season)
    }

    @Test fun mixdropUnpacksWithoutExecutingScripts() {
        val html = """eval(function(p,a,c,k,e,d){return p}('0.1="//2/3.4";',5,5,'MDCore|wurl|cdn.example|movie|mp4'.split('|')))"""
        assertEquals("https://cdn.example/movie.mp4", OverflixParser.mixdrop(html))
        assertNull(OverflixParser.mixdrop("MDCore.wurl='javascript:alert(1)'"))
    }
}
