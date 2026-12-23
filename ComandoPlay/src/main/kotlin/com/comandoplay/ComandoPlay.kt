package com.comandoplay

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

class ComandoPlay : TmdbProvider() {
    override var mainUrl = "https://comandoplay.tv"
    override var name = "ComandoPlay"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/category/movies-2/" to "Filmes Recentes",
        "$mainUrl/category/tv-series/" to "Séries",
        "$mainUrl/category/acao/" to "Ação",
        "$mainUrl/category/terror/" to "Terror",
        "$mainUrl/category/comedia/" to "Comédia",
        "$mainUrl/category/thriller/" to "Thriller",
        "$mainUrl/category/drama/" to "Drama",
        "$mainUrl/category/animacao/" to "Animação"
    )

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val MOVIEWP_API_RE = Regex("""var\s+MoviewpAPI\s*=\s*(\{.*?\});""")
        private val STREAMING_VAR_RE = Regex("""var\s+streaming\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
        private val SEASON_EP_KEY_RE = Regex("""^s(\d+)_(\d+)$""", RegexOption.IGNORE_CASE)
        private val TMDB_SIZE_RE = Regex("""/t/p/[^/]+/""")
    }

    private fun cleanPoster(raw: String?): String? {
        val u = raw?.trim()?.takeIf { it.startsWith("http") && !it.startsWith("data:") } ?: return null
        return if (u.contains("image.tmdb.org/t/p/")) {
            u.replace(TMDB_SIZE_RE, "/t/p/w500/")
        } else {
            u
        }
    }

    private fun extractImg(el: Element?): String? {
        if (el == null) return null
        return cleanPoster(el.attr("data-src"))
            ?: cleanPoster(el.attr("data-lazy-src"))
            ?: cleanPoster(el.attr("data-original"))
            ?: cleanPoster(el.attr("src"))
    }

    private fun parseCard(card: Element, forceSeries: Boolean = false): SearchResponse? {
        val linkEl = card.selectFirst("a[href]") ?: return null
        val link = linkEl.attr("href").trim()
        if (!link.startsWith("http")) return null

        val title = card.selectFirst("h2.movie-title, .movie-title")?.text()?.trim()?.ifBlank { null }
            ?: card.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null

        val poster = extractImg(card.selectFirst("img"))
        val yearText = card.selectFirst("span.movie-date, .movie-date")?.text().orEmpty()
        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(yearText)?.groupValues?.get(1)?.toIntOrNull()
        val qualityText = card.selectFirst("span.item-quality")?.text()?.trim()

        val isSeries = forceSeries ||
            card.hasClass("category-tv-series") ||
            qualityText.equals("Série", ignoreCase = true)

        return if (isSeries) {
            newTvSeriesSearchResponse(title, link, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, link, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                if (!qualityText.isNullOrBlank()) {
                    this.quality = getQualityFromString(qualityText)
                }
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
        val resp = app.get(
            url,
            headers = mapOf("User-Agent" to UA, "Accept" to "text/html,*/*", "Referer" to "$mainUrl/"),
            timeout = 12L
        )
        if (resp.code !in 200..299) return newHomePageResponse(request.name, emptyList(), false)
        val doc = Jsoup.parse(resp.text, url)
        val isSeriesSection = request.data.contains("/tv-series/")
        val items = doc.select("div.item-container div.item, div.item.normal")
            .mapNotNull { parseCard(it, forceSeries = isSeriesSection) }
            .distinctBy { it.url }
        val hasNext = (doc.selectFirst("a.next, .pagination a.next, link[rel=next], .nav-next a") != null ||
            doc.select("a[href*=/page/${page + 1}/]").isNotEmpty()) && items.isNotEmpty()
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val url = "$mainUrl/?s=${URLEncoder.encode(q, "UTF-8")}"
        val resp = runCatching {
            app.get(url, headers = mapOf("User-Agent" to UA, "Accept" to "text/html,*/*", "Referer" to "$mainUrl/"), timeout = 12L)
        }.getOrNull() ?: return emptyList()
        if (resp.code !in 200..299) return emptyList()
        val doc = Jsoup.parse(resp.text, url)
        return doc.select("div.item-container div.item, div.item.normal")
            .mapNotNull { parseCard(it, forceSeries = false) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        if (TmdbBridge.isTmdbInput(url)) {
            val identity = TmdbBridge.resolveIdentity(url)
                ?: throw ErrorLoadingException("Não foi possível resolver TMDB no ComandoPlay")
            val candidates = TmdbBridge.rankCandidates(identity, ::search)
            for (cand in candidates) {
                val html = runCatching {
                    app.get(cand.url, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 10L).text
                }.getOrNull() ?: continue
                val apiObj = MOVIEWP_API_RE.find(html)?.groupValues?.get(1)?.let { runCatching { JSONObject(it) }.getOrNull() }
                val pageTmdb = (apiObj?.optString("movie")?.takeIf { it.isNotBlank() }
                    ?: apiObj?.optString("tvid")?.takeIf { it.isNotBlank() })?.toIntOrNull()
                val pageImdb = (apiObj?.optString("movieimdb")?.takeIf { it.isNotBlank() }
                    ?: apiObj?.optString("tvimdbid")?.takeIf { it.isNotBlank() })?.trim()
                val exactIdMatch = (pageTmdb != null && pageTmdb == identity.tmdbId) ||
                    (!identity.imdbId.isNullOrBlank() && identity.imdbId.equals(pageImdb, ignoreCase = true))
                val hasPlayer = html.contains("watch.brstream.cc") ||
                    html.contains("watch.brplayer.cc") ||
                    html.contains("embedplay.icu") ||
                    html.contains("embedplayer.site") ||
                    html.contains("var streaming")
                if (!hasPlayer) continue
                if (exactIdMatch || (pageTmdb == null && pageImdb.isNullOrBlank())) {
                    return parseTitlePage(cand.url, html, identity)
                }
            }
            throw ErrorLoadingException("Título não encontrado no ComandoPlay")
        }

        val html = app.get(url, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 12L).text
        return parseTitlePage(url, html, fallback = null)
    }

    private suspend fun parseTitlePage(pageUrl: String, html: String, fallback: TmdbBridge.TmdbIdentity?): LoadResponse {
        val doc = Jsoup.parse(html, pageUrl)
        val apiObj = MOVIEWP_API_RE.find(html)?.groupValues?.get(1)?.let { runCatching { JSONObject(it) }.getOrNull() }

        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: apiObj?.optString("tvtitle")?.trim()?.ifBlank { null }
            ?: fallback?.title
            ?: doc.title().substringBefore(" - ").trim()

        val poster = cleanPoster(apiObj?.optString("tvposter"))
            ?: cleanPoster(doc.selectFirst("meta[property=og:image]")?.attr("content"))
            ?: extractImg(doc.selectFirst(".movie-poster img, .poster img, img[data-src*=image.tmdb.org]"))
            ?: cleanPoster(Regex("""https://image\.tmdb\.org/t/p/[^"'\s<>]+\.jpg""").find(html)?.value)
            ?: fallback?.posterUrl

        val plot = doc.selectFirst(".movie-description, meta[property=og:description], meta[name=description]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }?.trim()?.takeIf { it.isNotBlank() } ?: fallback?.plot

        val year = fallback?.year
            ?: Regex("""\b(19\d{2}|20\d{2})\b""").find(doc.selectFirst(".movie-date, .year, .date, time")?.text().orEmpty())
                ?.groupValues?.get(1)?.toIntOrNull()

        // Check for TV series episodes in `var streaming = {"s1_1": "https://...", ...};`
        val streamingMatch = STREAMING_VAR_RE.find(html)
        if (streamingMatch != null) {
            val streamObj = runCatching { JSONObject(streamingMatch.groupValues[1]) }.getOrNull()
            if (streamObj != null && streamObj.length() > 0) {
                data class RawEp(val season: Int, val ep: Int, val url: String)
                val parsed = mutableListOf<RawEp>()
                val keys = streamObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val m = SEASON_EP_KEY_RE.matchEntire(k) ?: continue
                    val u = streamObj.optString(k).replace("\\/", "/").trim()
                    if (ComandoResolvers.isBlockedOrTrailer(u)) continue
                    val s = m.groupValues[1].toIntOrNull() ?: continue
                    val e = m.groupValues[2].toIntOrNull() ?: continue
                    parsed.add(RawEp(s, e, u))
                }
                if (parsed.isNotEmpty()) {
                    val episodes = parsed.sortedWith(compareBy<RawEp> { it.season }.thenBy { it.ep }).map { ep ->
                        // IMPORTANT: Always start Episode.data with `https://` so CloudStream's fixUrl()
                        // NEVER prepends `mainUrl` (custom prefixes like "direct:" get broken by fixUrl!).
                        val epData = if (ComandoResolvers.isEmbedPlayerSite(ep.url)) {
                            "${ep.url.substringBefore('#')}#gstream=${ep.season}x${ep.ep}"
                        } else {
                            ep.url
                        }
                        newEpisode(epData) {
                            this.name = "Episódio ${ep.ep}"
                            this.season = ep.season
                            this.episode = ep.ep
                            this.posterUrl = poster
                        }
                    }
                    return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                        this.posterUrl = poster
                        this.plot = plot
                        this.year = year
                    }
                }
            }
        }

        return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanData = data.trim()

        // 1. GStream series episode: https://embed.embedplayer.site/serie/97546/#gstream=1x1
        val gsIdx = cleanData.indexOf("#gstream=")
        if (gsIdx > 0) {
            val embedUrl = cleanData.substring(0, gsIdx).trim()
            val sePart = cleanData.substring(gsIdx + "#gstream=".length).trim()
            val m = Regex("""(\d+)x(\d+)""").find(sePart)
            val season = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val ep = m?.groupValues?.get(2)?.toIntOrNull() ?: 1
            return ComandoResolvers.resolveEmbedPlayerSite(embedUrl, season, ep, "$mainUrl/", name, subtitleCallback, callback)
        }

        // 2. Direct external player URL from TV series `var streaming` (watch.brstream.cc, embedplay.icu, etc.)
        val isExternalDirect = !cleanData.startsWith(mainUrl, ignoreCase = true) &&
            !cleanData.contains("comandoplay.tv", ignoreCase = true)
        if (isExternalDirect && cleanData.startsWith("http")) {
            return ComandoResolvers.resolveTargetUrl("Principal", cleanData, "$mainUrl/", name, subtitleCallback, callback)
        }

        val html = runCatching {
            app.get(data, headers = mapOf("User-Agent" to UA, "Referer" to "$mainUrl/"), timeout = 12L).text
        }.getOrNull() ?: return false
        val doc = Jsoup.parse(html, data)

        val targets = mutableListOf<Pair<String, String>>()
        val seen = HashSet<String>()

        // 1. Primary modal iframe links — STRICTLY excluding YouTube/Vimeo/Trailer links!
        for (a in doc.select("a[data-modal-type=iframe][href], a[rel=modal][href]")) {
            val href = a.attr("href").trim()
            val lbl = a.text().replace(Regex("""\s+"""), " ").trim()
            if (a.selectFirst("i.fa-youtube-play") != null) continue
            if (ComandoResolvers.isBlockedOrTrailer(href, lbl)) continue
            if (!seen.add(href)) continue
            targets.add(lbl.ifBlank { "Player ${targets.size + 1}" } to href)
        }

        // 2. Regex scan for direct brstream / embedplay.icu links anywhere in HTML
        for (m in Regex("""https?://(?:watch\.br(?:stream|player)\.cc|embedplay\.icu)[^\s"'<>]+""").findAll(html)) {
            val u = m.value.trim()
            if (!ComandoResolvers.isBlockedOrTrailer(u) && seen.add(u)) {
                targets.add("Servidor ${targets.size + 1}" to u)
            }
        }

        // 3. Direct external player links (mixdrop, voe, doodstream, morencius) normalized to embed URLs
        for (a in doc.select("a[target=_blank][href]")) {
            val rawHref = a.attr("href").trim()
            if (ComandoResolvers.isBlockedOrTrailer(rawHref)) continue
            val normalized = when {
                rawHref.contains("mixdrop.", true) && rawHref.contains("/f/") ->
                    rawHref.replaceFirst("/f/", "/e/")
                rawHref.contains("mxdrop.", true) && rawHref.contains("/f/") ->
                    rawHref.replaceFirst("/f/", "/e/")
                rawHref.contains("voe.sx/", true) && !rawHref.contains("/e/") ->
                    rawHref.replaceFirst("voe.sx/", "voe.sx/e/")
                ComandoResolvers.isDoodStreamUrl(rawHref) ->
                    rawHref.replaceFirst("/d/", "/e/")
                ComandoResolvers.isMorenciusLikeUrl(rawHref) ->
                    rawHref.replaceFirst("/file/", "/embed/").replaceFirst("/f/", "/embed/").replaceFirst("/e/", "/embed/")
                else -> continue
            }
            if (seen.add(normalized)) {
                val lbl = when {
                    normalized.contains("mixdrop", true) || normalized.contains("mxdrop", true) -> "MixDrop"
                    ComandoResolvers.isDoodStreamUrl(normalized) -> "DoodStream"
                    ComandoResolvers.isMorenciusLikeUrl(normalized) -> "Morencius"
                    else -> "Voe"
                }
                targets.add(lbl to normalized)
            }
        }

        if (targets.isEmpty()) return false

        val emittedUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        val dedupCallback: (ExtractorLink) -> Unit = { link ->
            val key = link.url.substringBefore('?')
            if (emittedUrls.add(key)) {
                callback(link)
            }
        }

        return targets.amap { (lbl, targetUrl) ->
            ComandoResolvers.resolveTargetUrl(lbl, targetUrl, data, name, subtitleCallback, dedupCallback)
        }.any { it }
    }
}
