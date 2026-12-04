package com.superanimes
import org.junit.Assert.*
import org.junit.Test

class SuperCatalogTest {
    @Test fun historyEpisodesWithoutVariantsStillResolveBothAudios() {
        val items = SuperCatalog.catalog("""[{"id":4618,"titulo":"Nodame Cantabile","audio":"Legendado","ano":2007},{"id":741,"titulo":"Nodame Cantabile (Dublado)","audio":"Dublado","ano":2007},{"id":999,"titulo":"Nodame Cantabile: Finale","audio":"Legendado","ano":2010}]""")
        val oldData = "https://animestvs.org/anime/dub:741#episode=Epis%C3%B3dio+001"
        assertEquals(listOf("dub:741", "sub:4618"), SuperCatalog.playbackVariants(items[1], items, oldData).map { it.key })
        val explicit = SuperCatalog.playbackData("https://animestvs.org/anime/dub:741", listOf("dub:741"), "Episódio 001")
        assertEquals(listOf("dub:741"), SuperCatalog.playbackVariants(items[1], items, explicit).map { it.key })
    }
    @Test fun largeBodiesReadUtf8AndRejectDecompressedOverflow() {
        assertEquals("ação", SuperCatalog.readLimited("ação".byteInputStream(), 6))
        try {
            SuperCatalog.readLimited("123456".byteInputStream(), 5)
            fail("Oversized body accepted")
        } catch (_: java.io.IOException) { }
    }
    @Test fun readsAudioWithoutTreatingTipoAsMediaType() {
        val item = SuperCatalog.catalog("""[{"id":4,"titulo":"Akira (Dublado)","audio":"Dublado","tipo":"dublado","episodios":"1","ano":1988,"imagem":"https://cdn.animestvs.org/a.jpg","generos":"Ação, Sci-Fi"}]""").single()
        assertTrue(item.dubbed)
        assertEquals(1988, item.year)
        assertEquals("dub:4", item.key)
    }
    @Test fun preservesAbsoluteNumberAndFiltersOtherAudioAndUnsafeLinks() {
        val rows = SuperCatalog.episodes("""[{"anime":"Naruto (Dublado)","episodio":"Episódio 108","link_video":"https://cdn.animestvs.org/dublados/hd3/108.mp4"},{"anime":"Naruto","episodio":"Episódio 001","link_video":"javascript:bad"}]""")
        val selected = SuperCatalog.forTitle(rows, "Naruto (Dublado)")
        assertEquals(108, selected.single().number)
        assertEquals(720, SuperCatalog.quality(selected.single().url))
    }
    @Test fun identifiesMovieOnlyByPublishedLabelAndKeepsUnknownQuality() {
        assertTrue(SuperCatalog.episodes("""[{"anime":"Akira","episodio":"Filme","link_video":"https://cdn.animestvs.org/legendados/like/a.mp4"}]""").single().movie)
        assertEquals(null, SuperCatalog.quality("https://cdn.animestvs.org/legendados/like/a.mp4"))
        assertEquals(null, SuperCatalog.quality("https://cdn.animestvs.org/legendados/iphoneb/a.mp4"))
        assertEquals(null, SuperCatalog.quality("https://cdn.animestvs.org/legendados/DemonSlayerleg1080dub720/a.mp4"))
    }
    @Test fun groupsOnlyConfirmedSameTitleAndYearAcrossAudio() {
        val items = SuperCatalog.catalog("""[{"id":1,"titulo":"Akira (Dublado)","audio":"Dublado","ano":1988},{"id":2,"titulo":"Akira","audio":"Legendado","ano":1988},{"id":3,"titulo":"Akira 2","audio":"Legendado","ano":1988},{"id":4,"titulo":"Akira","audio":"Legendado","ano":2001}]""")
        assertEquals(listOf("dub:1", "sub:2"), SuperCatalog.counterparts(items.first(), items).map { it.key })
    }
    @Test fun matchingRejectsSequelsAndWrongYear() {
        assertTrue(SuperCatalog.matches("Akira (Dublado)",1988,listOf("Akira"),1988))
        assertFalse(SuperCatalog.matches("Akira 2",1988,listOf("Akira"),1988))
        assertFalse(SuperCatalog.matches("Akira",2001,listOf("Akira"),1988))
    }
    @Test fun nativeNodameKeepsSelectedAudioAndOnlyPairsOriginalSeries() {
        val items = SuperCatalog.catalog("""[{"id":4618,"titulo":"Nodame Cantabile","audio":"Legendado","ano":2007},{"id":741,"titulo":"Nodame Cantabile (Dublado)","audio":"Dublado","ano":2007},{"id":4624,"titulo":"Nodame Cantabile: Paris-Hen","audio":"Legendado","ano":2010},{"id":4620,"titulo":"Nodame Cantabile: Finale","audio":"Legendado","ano":2010},{"id":4619,"titulo":"Nodame Cantabile OVA","audio":"Legendado","ano":2009},{"id":999,"titulo":"Nodame Cantabile","audio":"Legendado","ano":2008}]""")
        assertEquals(listOf("dub:741", "sub:4618"), SuperCatalog.counterparts(items[1], items).map { it.key })
        assertEquals(listOf("sub:4618", "dub:741"), SuperCatalog.counterparts(items[0], items).map { it.key })
        assertEquals(listOf("sub:4624"), SuperCatalog.counterparts(items[2], items).map { it.key })
    }
    @Test fun oneHostEpisodeCarriesBothAudioKeysAndMatchesEquivalentNumberLabels() {
        val data = SuperCatalog.playbackData("https://animestvs.org/anime/dub:741", listOf("dub:741", "sub:4618"), "Episódio 001")
        assertEquals("dub:741,sub:4618", SuperCatalog.fragmentParameter(data, "variants"))
        assertEquals("Episódio 001", SuperCatalog.fragmentParameter(data, "episode"))
        assertEquals("Episódio 001", SuperCatalog.fragmentParameter("https://animestvs.org/anime/dub:741#episode=Epis%C3%B3dio+001", "episode"))
        assertNull(SuperCatalog.fragmentParameter("https://animestvs.org/anime/dub:741#episode=Epis%C3%B3dio+001", "variants"))
        val rows = SuperCatalog.episodes("""[{"anime":"Nodame Cantabile","episodio":"Episode 01","link_video":"https://cdn.animestvs.org/legendados/hd2/23764.mp4"},{"anime":"Nodame Cantabile","episodio":"Episódio 002","link_video":"https://cdn.animestvs.org/legendados/hd2/23765.mp4"}]""")
        assertEquals(listOf("https://cdn.animestvs.org/legendados/hd2/23764.mp4"), SuperCatalog.forEpisode(rows, SuperCatalog.fragmentParameter(data, "episode")).map { it.url })
        assertTrue(SuperCatalog.forEpisode(rows, "Especial").isEmpty())
    }
    @Test fun eitherNodameHostEpisodeResolvesBothPublishedAudios() {
        val items = SuperCatalog.catalog("""[{"id":4618,"titulo":"Nodame Cantabile","audio":"Legendado","ano":2007},{"id":741,"titulo":"Nodame Cantabile (Dublado)","audio":"Dublado","ano":2007}]""")
        val rows = SuperCatalog.episodes("""[{"anime":"Nodame Cantabile","episodio":"Episódio 01","link_video":"https://cdn.animestvs.org/legendados/hd2/23764.mp4"},{"anime":"Nodame Cantabile (Dublado)","episodio":"Episódio 001","link_video":"https://cdn.animestvs.org/dublados/hd3/186186.mp4"}]""")
        for (selected in items) {
            val variants = SuperCatalog.counterparts(selected, items)
            val data = SuperCatalog.playbackData("https://animestvs.org/anime/${selected.key}", variants.map { it.key }, "Episódio 001")
            val keys = SuperCatalog.fragmentParameter(data, "variants")!!.split(',')
            val urls = SuperCatalog.counterparts(selected, items.filter { it.key in keys }).flatMap {
                SuperCatalog.forEpisode(SuperCatalog.forTitle(rows, it.title), SuperCatalog.fragmentParameter(data, "episode"))
            }.map { it.url }.toSet()
            assertEquals(setOf("https://cdn.animestvs.org/legendados/hd2/23764.mp4", "https://cdn.animestvs.org/dublados/hd3/186186.mp4"), urls)
        }
    }
}
