package com.superanimes
import org.junit.Assert.*
import org.junit.Test

class SuperCatalogTest {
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
}
