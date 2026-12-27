package com.bludvplay2

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

class BluDVPlay2 internal constructor(
    abyssProxy: AbyssProxy,
    private val browserStreams: BluDVBrowserStream
) : TmdbProvider() {
    override var mainUrl = "https://bludvplay2.com"
    override var name = "BluDVPlay2"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val abyssResolver = AbyssResolver(abyssProxy)
    private val vidSrcResolver = VidSrcDirectResolver()

    override val mainPage = mainPageOf(
        "$mainUrl/filmes/" to "Filmes Recentes",
        "$mainUrl/series/" to "Séries",
        "$mainUrl/genero/acao/" to "Ação",
        "$mainUrl/genero/terror/" to "Terror",
        "$mainUrl/genero/animacao/" to "Animação",
        "$mainUrl/genero/ficcao-cientifica/" to "Ficção Científica"
    )

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    private fun cleanPoster(raw: String?): String? {
        val u = raw?.trim()?.takeIf { it.startsWith("http") && !it.startsWith("data:") } ?: return null
        return u.replace("/t/p/w92/", "/t/p/w500/")
            .replace("/t/p/w154/", "/t/p/w500/")
            .replace("/t/p/w185/", "/t/p/w500/")
    }

    private fun extractImage(el: Element?): String? {
        if (el == null) return null
        return cleanPoster(el.attr("data-src"))
            ?: cleanPoster(el.attr("data-lazy-src"))
            ?: cleanPoster(el.attr("src"))
    }

    private fun parseCard(el: Element): SearchResponse? {
        val link = el.selectFirst("a[href]")?.attr("href")?.trim().orEmpty()
        if (link.isBlank() || !link.startsWith("http")) return null
        val rawTitle = el.selectFirst(".data h3, .title a, h3, img")?.let {
            if (it.tagName() == "img") it.attr("alt") else it.text()
        }?.trim().orEmpty()
        if (rawTitle.isBlank()) return null

        val poster = extractImage(el.selectFirst("img"))
        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(el.selectFirst(".data span, .year")?.text().orEmpty() + " " + rawTitle)
            ?.groupValues?.get(1)?.toIntOrNull()
        val isSeries = link.contains("/series/") || el.selectFirst(".tvshows") != null

        return if (isSeries) {
            newTvSeriesSearchResponse(rawTitle, link, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(rawTitle, link, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
        val doc = app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 12L).document
        val rawItems = doc.select("article.item, .items article").mapNotNull(::parseCard).distinctBy { it.url }
        val items = enrichVerticalPosters(rawItems)
        val hasNext = doc.selectFirst(".pagination a.next, a.arrow_pag, link[rel=next]") != null && items.isNotEmpty()
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val url = "$mainUrl/?s=${URLEncoder.encode(q, "UTF-8")}"
        val doc = app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 12L).document
        val results = doc.select(".result-item article, article.item").mapNotNull(::parseCard).distinctBy { it.url }
        return enrichVerticalPosters(results)
    }

    private suspend fun enrichVerticalPosters(items: List<SearchResponse>): List<SearchResponse> {
        return items.amap { item ->
            val currentPoster = item.posterUrl
            if (currentPoster != null && TmdbBridge.looksLikeTmdbBackdrop(currentPoster)) {
                val isSeries = item is TvSeriesSearchResponse || item.url.contains("/series/")
                val year = when (item) {
                    is MovieSearchResponse -> item.year
                    is TvSeriesSearchResponse -> item.year
                    else -> null
                }
                val better = TmdbBridge.resolveVerticalPoster(item.name, year, isSeries, currentPoster)
                if (!better.isNullOrBlank() && better != currentPoster) {
                    when (item) {
                        is MovieSearchResponse -> item.posterUrl = better
                        is TvSeriesSearchResponse -> item.posterUrl = better
                    }
                }
            }
            item
        }
    }

    override suspend fun load(url: String): LoadResponse {
        if (TmdbBridge.isTmdbInput(url)) {
            val identity = TmdbBridge.resolveIdentity(url)
                ?: throw ErrorLoadingException("Não foi possível resolver TMDB no BluDVPlay2")
            val siteUrl = TmdbBridge.matchFromSearch(identity, ::search)
            if (siteUrl != null) {
                val resp = loadSitePage(siteUrl, fallbackIdentity = identity)
                if (resp != null) return resp
            }
            return loadDirectFallback(identity)
                ?: throw ErrorLoadingException("Título não encontrado no BluDVPlay2")
        }
        return loadSitePage(url, fallbackIdentity = null)
            ?: throw ErrorLoadingException("Página inválida no BluDVPlay2")
    }

    private suspend fun loadDirectFallback(identity: TmdbBridge.TmdbIdentity): LoadResponse? {
        if (identity.isMovie) {
            val keys = listOfNotNull(identity.imdbId?.takeIf { it.isNotBlank() }, identity.tmdbId.toString()).distinct()
            var workingMgeb: String? = null
            for (key in keys) {
                val cand = "https://mgeb.lat/embed/$key"
                val ok = runCatching {
                    app.get(cand, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 8L)
                        .text.contains("master.m3u8")
                }.getOrDefault(false)
                if (ok) {
                    workingMgeb = cand
                    break
                }
            }
            var workingEp: String? = null
            for (key in keys) {
                val cand = "https://embedplayapi.one/embed/$key"
                val ok = runCatching {
                    val t = app.get(cand, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 8L).text
                    !t.contains("movie-not-found", ignoreCase = true) && t.contains("data-movie-id")
                }.getOrDefault(false)
                if (ok) {
                    workingEp = cand
                    break
                }
            }
            if (workingMgeb == null && workingEp == null) return null

            val payload = listOfNotNull(workingMgeb, workingEp).joinToString("|")
            val canonicalUrl = workingMgeb ?: workingEp!!
            val safeData = "https://bludvplay2.local/direct?urls=${URLEncoder.encode(payload, "UTF-8")}"
            return newMovieLoadResponse(identity.title, canonicalUrl, TvType.Movie, safeData) {
                this.posterUrl = identity.posterUrl
                this.backgroundPosterUrl = identity.backdropUrl
                this.plot = identity.plot
                this.year = identity.year
            }
        } else {
            val key = identity.tmdbId.toString()
            val probeUrl = "https://mgeb.lat/embed/$key/1/1"
            val mgebOk = runCatching {
                app.get(probeUrl, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 8L).text.contains("master.m3u8")
            }.getOrDefault(false)
            if (!mgebOk) return null

            val seasons = identity.seasons.ifEmpty { listOf(1 to 12) }
            val episodes = mutableListOf<Episode>()
            for ((sNum, epCount) in seasons) {
                for (eNum in 1..epCount) {
                    val payload = "https://mgeb.lat/embed/$key/$sNum/$eNum|https://embedplayapi.one/embed/$key/$sNum/$eNum"
                    val safeData = "https://bludvplay2.local/direct?urls=${URLEncoder.encode(payload, "UTF-8")}"
                    episodes.add(
                        newEpisode(safeData) {
                            this.name = "Episódio $eNum"
                            this.season = sNum
                            this.episode = eNum
                            this.posterUrl = identity.posterUrl
                        }
                    )
                }
            }
            return newTvSeriesLoadResponse(identity.title, probeUrl, TvType.TvSeries, episodes) {
                this.posterUrl = identity.posterUrl
                this.backgroundPosterUrl = identity.backdropUrl
                this.plot = identity.plot
                this.year = identity.year
            }
        }
    }

    private suspend fun loadSitePage(siteUrl: String, fallbackIdentity: TmdbBridge.TmdbIdentity?): LoadResponse? {
        val doc = runCatching {
            app.get(siteUrl, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 12L).document
        }.getOrNull() ?: return null

        val title = doc.selectFirst(".sheader .data h1, h1")?.text()?.trim()?.ifBlank { null }
            ?: fallbackIdentity?.title ?: return null
        val poster = extractImage(doc.selectFirst(".sheader .poster img")) ?: fallbackIdentity?.posterUrl
        val backdrop = extractImage(doc.selectFirst(".galeria img, .backdrop img")) ?: fallbackIdentity?.backdropUrl
        val plot = doc.selectFirst("#info .wp-content p, .wp-content p")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: fallbackIdentity?.plot
        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(doc.selectFirst(".sheader .extra .date, .date")?.text().orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull() ?: fallbackIdentity?.year
        val tags = doc.select(".sgeneros a").map { it.text().trim() }.filter { it.isNotBlank() }

        val isSeries = siteUrl.contains("/series/") || doc.select("ul.episodios li").isNotEmpty()
        if (!isSeries) {
            return newMovieLoadResponse(title, siteUrl, TvType.Movie, siteUrl) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }

        val episodes = mutableListOf<Episode>()
        val epLis = doc.select("ul.episodios li")
        for (li in epLis) {
            val epUrl = li.selectFirst(".episodiotitle a[href]")?.attr("href")?.trim().orEmpty()
            if (epUrl.isBlank()) continue
            val epTitle = li.selectFirst(".episodiotitle a")?.text()?.trim().orEmpty()
            val numText = li.selectFirst(".numerando")?.text()?.trim().orEmpty()
            val numMatch = Regex("""(\d+)\s*[-xX]\s*(\d+)""").find(numText)
                ?: Regex("""-(\d+)x(\d+)/?$""").find(epUrl)
            val seasonNum = numMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val epNum = numMatch?.groupValues?.get(2)?.toIntOrNull() ?: (episodes.size + 1)
            val epThumb = extractImage(li.selectFirst(".imagen img")) ?: poster
            episodes.add(
                newEpisode(epUrl) {
                    this.name = epTitle.ifBlank { "Episódio $epNum" }
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = epThumb
                }
            )
        }
        if (episodes.isEmpty() && fallbackIdentity != null) {
            return loadDirectFallback(fallbackIdentity)
        }
        return newTvSeriesLoadResponse(title, siteUrl, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.tags = tags
        }
    }

    private fun isSkippedOrBlockedUrl(url: String): Boolean {
        val low = url.lowercase()
        return low.contains("supercine-tv.net") ||
            low.contains("play.google.com") ||
            low.contains("youtube.com") ||
            low.contains("youtu.be") ||
            low.contains("warezcdn.link")   // Dead domain (NXDOMAIN)
    }

    private fun isInteractiveBrowserUrl(url: String): Boolean {
        val low = url.lowercase()
        return (low.contains("warezcdn.") && !low.contains("warezcdn.link")) ||
            low.contains("superflixapi.")
    }

    private suspend fun resolveSingleEmbed(
        lbl: String,
        embedUrl: String,
        referer: String,
        isCasting: Boolean,
        deferredBrowserLinks: MutableList<ExtractorLink>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (isSkippedOrBlockedUrl(embedUrl)) return false
        if (isInteractiveBrowserUrl(embedUrl)) {
            if (isCasting) return false
            val low = embedUrl.lowercase()
            val providerName = if (low.contains("warezcdn.")) "WarezCDN" else "SuperFlix"
            val subbed = lbl.contains("leg", ignoreCase = true) && !lbl.contains("pt", ignoreCase = true) && !lbl.contains("dub", ignoreCase = true)
            val displayName = if (lbl.isNotBlank()) "$providerName • $lbl" else providerName
            val nativeCount = browserStreams.probeNativeServerCount(embedUrl, subbed, "$mainUrl/")
            val links = if (nativeCount >= 2) {
                listOf(
                    newExtractorLink(name, "$displayName (Principal)", browserStreams.register(providerName, embedUrl, subbed, "$mainUrl/", 0), ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                    },
                    newExtractorLink(name, "$displayName (Alternativo)", browserStreams.register(providerName, embedUrl, subbed, "$mainUrl/", 1), ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                    }
                )
            } else {
                listOf(
                    newExtractorLink(name, displayName, browserStreams.register(providerName, embedUrl, subbed, "$mainUrl/", 0), ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
            synchronized(deferredBrowserLinks) {
                deferredBrowserLinks.addAll(links)
            }
            return true
        }
        return try {
            when {
                BluDVResolvers.isMgebUrl(embedUrl) ->
                    BluDVResolvers.resolveMgeb(embedUrl, referer, lbl, name, callback)
                BluDVResolvers.isBrStreamUrl(embedUrl) ->
                    BluDVResolvers.resolveBrStream(embedUrl, referer, lbl, name, subtitleCallback, callback)
                AbyssResolver.isAbyssUrl(embedUrl) ->
                    abyssResolver.resolve(embedUrl, referer, lbl, callback)
                BluDVResolvers.isUpnsUrl(embedUrl) ->
                    BluDVResolvers.resolveUpns(embedUrl, referer, lbl, name, callback)
                BluDVResolvers.isEmbedPlayApiUrl(embedUrl) ->
                    BluDVResolvers.resolveEmbedPlayApi(
                        embedUrl, referer, name, abyssResolver, vidSrcResolver, subtitleCallback, callback
                    )
                VidSrcDirectResolver.isDirectVidSrcUrl(embedUrl) ->
                    vidSrcResolver.resolve(embedUrl, lbl, callback)
                VidFastResolver.isVidFastUrl(embedUrl) ->
                    VidFastResolver.resolve(embedUrl, referer, lbl, name, subtitleCallback, callback)
                else -> {
                    var extHit = false
                    loadExtractor(embedUrl, referer, subtitleCallback) { link ->
                        extHit = true
                        callback(link)
                    }
                    extHit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val deferredBrowserLinks = mutableListOf<ExtractorLink>()
        if (data.startsWith("https://bludvplay2.local/direct?urls=")) {
            val decoded = java.net.URLDecoder.decode(data.substringAfter("?urls="), "UTF-8")
            val urls = decoded.split('|').map { it.trim() }.filter { it.startsWith("http") }
            val hit = urls.amap { u ->
                resolveSingleEmbed("PT-BR", u, "$mainUrl/", isCasting, deferredBrowserLinks, subtitleCallback, callback)
            }.any { it }
            deferredBrowserLinks.forEach(callback)
            return hit || deferredBrowserLinks.isNotEmpty()
        }
        if (data.startsWith("direct:")) {
            val urls = data.removePrefix("direct:").split('|').map { it.trim() }.filter { it.startsWith("http") }
            val hit = urls.amap { u ->
                resolveSingleEmbed("PT-BR", u, "$mainUrl/", isCasting, deferredBrowserLinks, subtitleCallback, callback)
            }.any { it }
            deferredBrowserLinks.forEach(callback)
            return hit || deferredBrowserLinks.isNotEmpty()
        }
        if (data.startsWith("mgeb:")) {
            val embedUrl = data.removePrefix("mgeb:").trim()
            return BluDVResolvers.resolveMgeb(embedUrl, "$mainUrl/", "PT-BR", name, callback)
        }

        val doc = runCatching {
            app.get(data, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 12L).document
        }.getOrNull() ?: return false

        data class PlayerOpt(val post: String, val type: String, val nume: String, val label: String)

        val opts = mutableListOf<PlayerOpt>()
        for (li in doc.select("li.dooplay_player_option, [data-post][data-nume]")) {
            val post = li.attr("data-post").trim()
            val type = li.attr("data-type").trim().ifBlank { if (data.contains("/episodios/")) "tv" else "movie" }
            val nume = li.attr("data-nume").trim()
            if (post.isEmpty() || nume.isEmpty() || nume.equals("trailer", true)) continue
            val lbl = li.selectFirst(".title")?.text()?.trim()
                ?: li.text().replace(Regex("""\s+"""), " ").trim()
            if (lbl.contains("trailer", ignoreCase = true)) continue
            val cleanLbl = lbl.ifBlank { "Servidor #$nume" }
            if (opts.none { it.post == post && it.nume == nume }) {
                opts.add(PlayerOpt(post, type, nume, cleanLbl))
            }
        }
        if (opts.isEmpty()) return false

        val embedTargets = opts.amap { opt ->
            val apiUrl = "$mainUrl/wp-json/dooplayer/v2/${opt.post}/${opt.type}/${opt.nume}"
            val raw = runCatching {
                app.get(apiUrl, headers = mapOf("User-Agent" to UA, "Accept" to "application/json", "Referer" to data), timeout = 8L).text
            }.getOrNull() ?: return@amap null
            val embed = runCatching { JSONObject(raw).optString("embed_url").trim() }.getOrNull().orEmpty()
            if (embed.startsWith("http")) opt.label to embed else null
        }.filterNotNull().distinctBy { it.second }

        val hit = embedTargets.amap { (lbl, embedUrl) ->
            resolveSingleEmbed(lbl, embedUrl, data, isCasting, deferredBrowserLinks, subtitleCallback, callback)
        }.any { it }

        // Emit interactive D-pad WebView links LAST so direct sources always play first with zero popup!
        deferredBrowserLinks.forEach(callback)
        return hit || deferredBrowserLinks.isNotEmpty()
    }
}
