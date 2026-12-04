package com.donghuanosekai
import org.junit.Assert.*
import org.junit.Test
class DonghuaParserTest {
    @Test(expected = IllegalArgumentException::class) fun errorPageCannotBecomeFeaturedTitle() {
        DonghuaParser.detail("""<body class="error404"><h1>404</h1><p>Página não encontrada</p></body>""", "https://donghuanosekai.com/removed")
    }
    @Test fun episodesIncludeTheSeasonRequiredByNuvioRequests() {
        val item=DonghuaParser.detail("""<h1>A Moment but Forever</h1><div class="episode_list"><a href="/ep-1"><span class="episode">Episódio 01</span></a></div>""", "https://donghuanosekai.com/show")
        assertEquals(1, item.episodes.single().season)
    }
    @Test fun unicodeAliasesDoNotMatchDifferentChineseTitles() {
        val item=DonghuaParser.detail("""<h1>Other</h1><li><b>Titulo Alternativo:</b> 炼气十万年</li>""", "https://donghuanosekai.com/show")
        assertFalse(DonghuaParser.matches(item,listOf("念无双"),null))
        assertTrue(DonghuaParser.matches(item,listOf("炼气十万年"),null))
    }
    @Test fun preservesGroupedEpisodesAndOrdersNumerically() {
        val html="""<h1>Teste</h1><div class="episode_list"><a href="/ep-100"><span class="episode">Episódio 100</span></a><a href="/ep-38-39"><span class="episode">Episódios 38-39</span></a><a href="/ep-2"><span class="episode">Episódio 02</span></a></div>"""
        val episodes=DonghuaParser.detail(html,"https://donghuanosekai.com/teste").episodes
        assertEquals(listOf(2,38,100), episodes.map { it.number })
        assertEquals("Episódios 38-39", episodes[1].label)
        assertEquals(3, episodes.size)
    }
    @Test fun tmdbMatchingRejectsAnotherTitleOrYear() {
        val item=DonghuaParser.detail("""<h1>The Storm – O Filme</h1><li><b>Tipo:</b> Movie</li><li><b>Ano:</b> 2024</li><li><b>Titulo Alternativo:</b> Dayu, A Tempestade</li>""", "https://donghuanosekai.com/movie")
        assertTrue(DonghuaParser.matches(item,listOf("Dayu"),2024))
        assertFalse(DonghuaParser.matches(item,listOf("The Storm"),2010))
        assertFalse(DonghuaParser.matches(item,listOf("The Storm 2"),2024))
    }
    @Test fun movieWrapperUsesActualPlayableEpisode() {
        val item=DonghuaParser.detail("""<h1>Filme</h1><li><b>Tipo:</b> Movie</li><div class="episode_list"><a href="/real-player"><span class="episode">Episódio Filme</span></a></div>""","https://donghuanosekai.com/filme")
        assertTrue(item.movie);assertEquals("https://donghuanosekai.com/real-player",item.episodes.single().url)
    }
    @Test fun extractsHlsFromNativeAndAlternativePlayersWithoutDuplicate() {
        val native="https://player.donghuanosekai.com/player-nativov2.php?v=https%3A%2F%2Fcdn.example%2Findex.m3u8%3Ftoken%3Da%252Bb"
        assertEquals("https://cdn.example/index.m3u8?token=a%2Bb",DonghuaParser.media(native).single().url)
        assertTrue(DonghuaParser.media("https://dnsk.streamsb.to/r/abc").isEmpty())
    }
    @Test fun ajaxCatalogParsesSourceTypesAndPoster() {
        val cards=DonghuaParser.cards("""<div class="itemE capa"><a href="/one"><div class="selos" data-ona="Movie"></div><img src="/poster.jpg"><h3>Filme</h3></a></div>""","https://donghuanosekai.com")
        assertTrue(cards.single().movie);assertEquals("https://donghuanosekai.com/poster.jpg",cards.single().poster)
    }
}
