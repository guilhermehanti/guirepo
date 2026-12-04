package com.overflix

import android.content.Context
import org.json.JSONObject
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import okio.ByteString.Companion.decodeBase64

@CloudstreamPlugin
class OverflixPlugin : Plugin() {
    override fun load(context: Context) { registerMainAPI(Overflix()) }
}

class Overflix : TmdbProvider() {
    override var name = "Overflix"
    override var mainUrl = "https://www.overflix.cafe"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf("filmes" to "Filmes", "series" to "Séries")
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private var discovered = false
    private fun headers(referer: String = "$mainUrl/") = mapOf("User-Agent" to ua, "Referer" to referer, "Accept-Language" to "pt-BR,pt;q=0.9")
    private fun origin(url: String) = URI(url).let { "${it.scheme}://${it.authority}" }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private suspend fun discover() {
        if (discovered) return
        for (seed in listOf("https://www.overflix.win", mainUrl, "https://www.overflix.download")) {
            try {
                val response = app.get(seed, headers = headers(), timeout = 10L)
                if (response.code !in 200..299) continue
                var target = origin(response.url)
                val payload = Regex("""domainAlertPayload\s*=\s*["']([^"']+)""").find(response.text)?.groupValues?.get(1)
                if (payload != null) {
                    val json = JSONObject(payload.decodeBase64()?.utf8() ?: error("Payload inválido"))
                    val raw = json.getString("baseUrl")
                    val decoded = if (raw.startsWith("https://")) raw else (raw.decodeBase64()?.utf8() ?: error("Domínio inválido"))
                    if (decoded.startsWith("https://")) target = origin(decoded)
                }
                mainUrl = target
                discovered = true
                return
            } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    private suspend fun ajax(controller: String, action: String, values: Map<String, String>, referer: String = "$mainUrl/"): String {
        val params = linkedMapOf("app" to "videobox", "module" to "video", "controller" to controller, "do" to action) + values
        var url = "$mainUrl/index.php?" + params.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
        repeat(2) { attempt ->
            val response = app.get(url, headers = headers(referer) + mapOf("X-Requested-With" to "XMLHttpRequest", "Accept" to "application/json"), timeout = 12L)
            if (response.code !in 200..299) throw ErrorLoadingException("Overflix indisponível (${response.code})")
            val json = JSONObject(response.text)
            val redirect = json.optString("redirect").takeIf { it.isNotBlank() && it != "null" }
            if (redirect == null) { mainUrl = origin(response.url); return response.text }
            if (attempt == 1 || !redirect.startsWith("https://")) throw ErrorLoadingException("Redirecionamento inválido no Overflix")
            url = redirect
        }
        throw ErrorLoadingException("Resposta inválida no Overflix")
    }

    private fun responses(html: String): List<SearchResponse> = OverflixParser.cards(html, "$mainUrl/").map { item ->
        if (item.series) newTvSeriesSearchResponse(item.title, item.url, TvType.TvSeries) { posterUrl = item.poster; year = item.year }
        else newMovieSearchResponse(item.title, item.url, TvType.Movie) { posterUrl = item.poster; year = item.year }
    }

    private suspend fun catalog(query: String, type: String, page: Int): List<SearchResponse> {
        val json = JSONObject(ajax("index", "buscarContent", mapOf("q" to query, "type" to type, "genre" to "", "year" to "", "page" to "$page")))
        return responses(json.optString("html"))
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        discover()
        val path = if (page <= 1) "${request.data}/" else "${request.data}/page/$page/"
        val response = app.get("$mainUrl/$path", headers = headers(), timeout = 12L)
        val items = responses(response.text)
        val doc = Jsoup.parse(response.text)
        val next = doc.select("a[href]").any { it.attr("href").contains("/page/${page + 1}/") }
        return newHomePageResponse(request.name, items, hasNext = next && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        discover()
        return (catalog(query.trim(), "filmes", 1) + catalog(query.trim(), "series", 1)).distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        discover()
        if (TmdbBridge.isTmdbInput(url)) {
            val identity = TmdbBridge.resolveIdentity(url) ?: throw ErrorLoadingException("Não foi possível consultar o TMDB")
            for (candidate in TmdbBridge.rankCandidates(identity, ::search)) {
                val response = app.get(candidate.url, headers = headers(), timeout = 12L)
                val doc = Jsoup.parse(response.text)
                val id = doc.selectFirst("[data-tmdb-id]")?.attr("data-tmdb-id")?.toIntOrNull()
                if (id == identity.tmdbId && candidate.url.contains(if (identity.isMovie) "/filmes/" else "/series/")) return titlePage(response.url, response.text)
            }
            throw ErrorLoadingException("Título não encontrado no Overflix")
        }
        val response = app.get(url, headers = headers(), timeout = 12L)
        if (response.code !in 200..299) throw ErrorLoadingException("Ficha indisponível no Overflix")
        return titlePage(response.url, response.text)
    }

    private suspend fun titlePage(url: String, html: String): LoadResponse {
        mainUrl = origin(url)
        val doc = Jsoup.parse(html, url)
        val title = doc.selectFirst("h2.one")?.text() ?: doc.selectFirst("h1")?.text()?.removePrefix("Assistir ")?.removeSuffix(" Online") ?: throw ErrorLoadingException("Ficha sem título")
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst(".sinopse")?.text()
        val tmdb = doc.selectFirst("[data-tmdb-id]")?.attr("data-tmdb-id")?.toIntOrNull()
        val section = doc.selectFirst("section.vbEpisodes")
        if (section != null) {
            val id = section.attr("data-video-id")
            val audio = section.attr("data-current-audio").ifBlank { "Dublado" }
            val seasons = section.select("[data-season]").mapNotNull { it.attr("data-season").toIntOrNull() }.distinct().sorted()
            val episodes = mutableListOf<com.lagradost.cloudstream3.Episode>()
            for (season in seasons) {
                val raw = ajax("view", "episodesList", mapOf("id" to id, "season" to "$season", "audio" to audio), url)
                OverflixParser.episodes(raw, "$mainUrl/", season).forEach { ep ->
                    episodes += newEpisode(ep.url) { this.season = ep.season; episode = ep.number; name = ep.title; posterUrl = ep.poster }
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) { posterUrl = poster; this.plot = plot }
        }
        return newMovieLoadResponse(title, url, TvType.Movie, url) { posterUrl = poster; this.plot = plot }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val page = app.get(data, headers = headers(), timeout = 12L)
        mainUrl = origin(page.url)
        val id = Jsoup.parse(page.text).selectFirst("[data-video-id]")?.attr("data-video-id")?.takeIf { it.isNotBlank() }
            ?: Regex("""-(\d+)/?(?:\?.*)?$""").find(data)?.groupValues?.get(1) ?: return false
        val options = OverflixParser.options(ajax("view", "playerData", mapOf("id" to id), page.url))
        var found = false
        for (option in options.sortedBy { if (it.host.equals("MixDrop", true)) 0 else 1 }) {
            try {
                var resolved = false
                try {
                    if (option.host.equals("MixDrop", true)) {
                        val embed = app.get(option.url, headers = headers(page.url), timeout = 12L)
                        val media = OverflixParser.mixdrop(embed.text)
                        if (media != null) {
                            val referer = embed.url
                            callback(newExtractorLink(name, "${option.host} • ${option.language}", media, ExtractorLinkType.VIDEO) {
                                this.referer = referer
                                this.headers = this@Overflix.headers(referer)
                                quality = Qualities.Unknown.value
                            })
                            found = true
                            resolved = true
                        }
                    } else if (option.host.equals("DoodStream", true)) {
                        // The Nuvio host does not necessarily register CloudStream's Dood aliases.
                        val embed = app.get(option.url.replace("/d/", "/e/"), timeout = 12L)
                        val pass = OverflixParser.doodPass(embed.text, embed.url)
                        if (pass != null) {
                            val response = app.get(pass, referer = embed.url, timeout = 12L)
                            val suffix = (1..10).map { "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
                            val media = OverflixParser.doodMedia(response.text, pass, suffix, System.currentTimeMillis())
                            if (media != null) {
                                callback(newExtractorLink(name, "${option.host} • ${option.language}", media, ExtractorLinkType.VIDEO) {
                                    referer = origin(embed.url) + "/"
                                    quality = getQualityFromName(Jsoup.parse(embed.text).title())
                                })
                                found = true
                                resolved = true
                            }
                        }
                    } else if (option.host.equals("Byse", true)) {
                        resolved = ByseResolver().resolve(option.url, page.url, option.language, subtitleCallback, callback)
                        if (resolved) found = true
                    }
                } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Try the host application's extractor next. */ }
                if (!resolved) {
                    val links = mutableListOf<ExtractorLink>()
                    loadExtractor(option.url, page.url, subtitleCallback) { links.add(it) }
                    for (link in links) {
                        found = true
                        callback(newExtractorLink(name, "${link.name} • ${option.language}", link.url, link.type) {
                            referer = link.referer; headers = link.headers; quality = link.quality
                        })
                    }
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Independent host failure. */ }
        }
        return found
    }
}
