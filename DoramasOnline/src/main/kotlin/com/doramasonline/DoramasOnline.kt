package com.doramasonline

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import java.net.URLEncoder

class DoramasOnline : TmdbProvider() {
    override var mainUrl = "https://doramasonline.net"
    override var name = "DoramasOnline"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf("$mainUrl/br/series/" to "Doramas", "$mainUrl/br/filmes/" to "Filmes")

    private fun DoramasParser.Card.response(): SearchResponse = if (series) {
        newTvSeriesSearchResponse(title, url, TvType.TvSeries) { posterUrl = poster; this.year = this@response.year }
    } else {
        newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster; this.year = this@response.year }
    }
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
        val doc = Jsoup.parse(app.get(url, timeout = 15L).text, url)
        val cards = DoramasParser.cards(doc, false).map { it.response() }
        return newHomePageResponse(request.name, cards, cards.isNotEmpty() && doc.select("a[href*=/page/${page + 1}/]").isNotEmpty())
    }
    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=${URLEncoder.encode(query, "UTF-8")}"
        return DoramasParser.cards(Jsoup.parse(app.get(url, timeout = 15L).text, url), true).map { it.response() }
    }
    override suspend fun load(url: String): LoadResponse {
        if (TmdbBridge.isTmdbInput(url)) {
            val meta = TmdbBridge.resolveIdentity(url) ?: throw ErrorLoadingException("Não foi possível obter a identidade TMDB")
            for (card in TmdbBridge.rankCandidates(meta, ::search)) {
                if (meta.isMovie != card.url.contains("/br/filmes/")) continue
                val doc = runCatching { Jsoup.parse(app.get(card.url, timeout = 15L).text, card.url) }.getOrNull() ?: continue
                val title = doc.selectFirst(".sheader .data h1")?.text() ?: continue
                val year = DoramasParser.year(doc.selectFirst(".sheader .extra .date")?.text())
                if (DoramasParser.matches(title, year, listOf(meta.title, meta.origTitle) + meta.altTitles, meta.year)) return parsePage(card.url, doc)
            }
            throw ErrorLoadingException("Título não encontrado no DoramasOnline")
        }
        return parsePage(url, Jsoup.parse(app.get(url, timeout = 15L).text, url))
    }
    private suspend fun parsePage(url: String, doc: org.jsoup.nodes.Document): LoadResponse {
        val title = doc.selectFirst(".sheader .data h1")?.text()?.takeIf { it.isNotBlank() } ?: throw ErrorLoadingException("Ficha sem título")
        val poster = DoramasParser.image(doc.selectFirst(".sheader .poster img"))
        val year = DoramasParser.year(doc.selectFirst(".sheader .extra .date")?.text())
        val plot = doc.selectFirst("#info .wp-content, .wp-content")?.text()
        val genres = doc.select(".sgeneros a").map { it.text() }
        return if (url.contains("/br/series/")) {
            val eps = DoramasParser.episodes(doc).map { ep -> newEpisode(ep.url) { name = ep.title; season = ep.season; episode = ep.number; posterUrl = ep.poster } }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) { this.posterUrl = poster; this.year = year; this.plot = plot; tags = genres }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) { this.posterUrl = poster; this.year = year; this.plot = plot; tags = genres }
        }
    }
    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean =
        DoramasResolver.resolve(data, subtitleCallback, callback)
}
