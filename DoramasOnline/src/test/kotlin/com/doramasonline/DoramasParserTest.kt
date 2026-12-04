package com.doramasonline

import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class DoramasParserTest {
    @Test fun catalogExcludesFeaturedAndSearchUsesOnlySearchArticles() {
        val doc = Jsoup.parse("""<article class="item"><a href="/br/series/featured/">Featured</a></article><div id="archive-content"><article class="item"><div class="data"><h3><a href="/br/series/a/">A</a></h3><span>2024</span></div><img data-src="/poster.jpg"></article></div>""", "https://doramasonline.net/")
        val item = DoramasParser.cards(doc, false).single()
        assertEquals("A", item.title)
        assertTrue(item.series)
        assertEquals("https://doramasonline.net/br/series/a/", item.url)
        assertEquals("https://doramasonline.net/poster.jpg", item.poster)
        assertTrue(DoramasParser.cards(doc, true).isEmpty())
    }
    @Test fun episodesKeepPublishedFinalUrlAndExactCoordinates() {
        val doc = Jsoup.parse("""<div class="se-c"><span class="se-t">2</span><ul class="episodios"><li><div class="numerando">2 - 16</div><div class="episodiotitle"><a href="/br/episodio/title-final/">Final</a></div></li></ul></div>""", "https://doramasonline.net/")
        val ep = DoramasParser.episodes(doc).single()
        assertEquals(2, ep.season); assertEquals(16, ep.number)
        assertTrue(ep.url.endsWith("title-final/"))
    }
    @Test fun optionsKeepAjaxFallbackAndExcludeTrailer() {
        val doc = Jsoup.parse("""<li class="dooplay_player_option" data-nume="trailer"><span class="title">Trailer</span></li><li class="dooplay_player_option" data-nume="1" data-post="974" data-type="tv"><span class="title">DUBLADO</span></li><li class="dooplay_player_option" data-nume="2" data-post="974" data-type="tv"><span class="title">LEGENDADO</span></li><div id="source-player-2"><iframe data-src="https://player.example/?id=leg"></iframe></div>""", "https://doramasonline.net/")
        val options = DoramasParser.options(doc)
        assertEquals(2, options.size); assertNull(options[0].url)
        assertEquals("974", options[0].post)
        assertEquals("https://player.example/?id=leg", options[1].url)
    }
    @Test fun qualityRequiresPublishedResolutionNeverSdOrLdMapping() {
        assertNull(DoramasParser.quality("SD")); assertNull(DoramasParser.quality("LD"))
        assertNull(DoramasParser.quality("FD"))
        assertEquals(720, DoramasParser.quality("720p"))
        assertEquals(800, DoramasParser.hlsVariants("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x800\nhd/index.m3u8", "https://cdn.example/master.m3u8").single().second)
    }
    @Test fun incVideoSourcesUnescapeAndKeepExplicitLabels() {
        val file = DoramasParser.playerFile("""new Playerjs({file:'[360p]https://host/get_file/a.mp4/,[720p]https://host/get_file/b.mp4/'});""")!!
        val sources = DoramasParser.fileSources(file)
        assertEquals(listOf(360,720), sources.map { it.second })
    }
    @Test fun identityRejectsWrongYearAndMatchesParentheticalAlternative() {
        assertTrue(DoramasParser.matches("Round 6 (Squid Game)", 2021, listOf("Squid Game"), 2021))
        assertFalse(DoramasParser.matches("Round 6", 2020, listOf("Round 6"), 2021))
        assertFalse(DoramasParser.matches("Round 6: O Desafio", 2021, listOf("Round 6"), 2021))
    }
}
