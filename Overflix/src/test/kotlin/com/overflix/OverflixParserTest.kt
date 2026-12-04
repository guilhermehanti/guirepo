package com.overflix

import org.junit.Assert.*
import org.junit.Test

class OverflixParserTest {
    @Test fun doodUsesFinalHostAndRejectsNonMediaResponses() {
        assertEquals("https://player.example/pass_md5/abc/token123", OverflixParser.doodPass("$.get('/pass_md5/abc/token123', function(data) {})", "https://player.example/e/video"))
        assertEquals("https://cdn.example/video/abcdefghij?token=token123&expiry=1000", OverflixParser.doodMedia("https://cdn.example/video/", "https://player.example/pass_md5/abc/token123", "abcdefghij", 1000))
        assertNull(OverflixParser.doodMedia("<html>Just a moment...</html>", "https://player.example/pass_md5/a/b", "abcdefghij", 1000))
        assertNull(OverflixParser.doodPass("<html>verification</html>", "https://player.example/e/video"))
    }
    @Test fun reportedMovieHasThreeDubbedHostsAndNoSubtitledSource() {
        val options = OverflixParser.options("""{"players":[{"label":"Byse","url":"https://bysebuho.com/e/"},{"label":"DoodStream","url":"https://playmogo.com/e/"},{"label":"MixDrop","url":"https://mxdrop.click/e/"}],"servers_dub":"mixdrop=wll879kzi0po48d&amp;streamtape=hide&amp;byse=ytf6zbjm03kc&amp;doodstream=k5fnsv0b810v","servers_leg":""}""")
        assertEquals(listOf("MixDrop", "Byse", "DoodStream"), options.map { it.host })
        assertTrue(options.all { it.language == "Dublado" })
        assertEquals("https://bysebuho.com/e/ytf6zbjm03kc", options[1].url)
    }

    @Test fun byseProtocolKeepsVersionedKeysAndManifestQuality() {
        assertEquals("ytf6zbjm03kc", ByseProtocol.code("https://bysebuho.com/e/ytf6zbjm03kc"))
        assertEquals(listOf(2, 27), ByseProtocol.keyIndexes(3, 30))
        assertEquals(listOf(0, 1), ByseProtocol.keyIndexes(null, 2))
        assertEquals(720, ByseProtocol.masterQuality("#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1728x720,BANDWIDTH=2074005"))
        assertEquals(0, ByseProtocol.masterQuality("#EXTM3U\n#EXTINF:10,\nsegment.ts"))
        assertTrue(ByseProtocol.verify("overflix-fixture", 7560, 12))
        assertFalse(ByseProtocol.verify("overflix-fixture", 7559, 12))
    }

    @Test fun dualAudioMovieKeepsEveryHostInBothLanguages() {
        val options = OverflixParser.options("""{"servers_dub":"mixdrop=1n6jodlnfr60je&amp;streamtape=hide&amp;byse=wtylvl6v78kp&amp;doodstream=sayawt6qhe5q","servers_leg":"mixdrop=wlmwkkx6upm8lx&streamtape=hide&byse=twww8q58ys8d&doodstream=zb1txseo3eko"}""")
        assertEquals(3, options.count { it.language == "Dublado" })
        assertEquals(3, options.count { it.language == "Legendado" })
        assertNull(OverflixParser.mixdrop("<p>We can't find the video you are looking for.</p>"))
    }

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
