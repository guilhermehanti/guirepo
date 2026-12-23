package com.seekee

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

class Seekee : TmdbProvider() {
    override var name = "Seekee"
    override var mainUrl = "https://es.cuevana4br.com"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf("movie" to "Descobrir Filmes", "tv" to "Descobrir Séries")
    private val ua = "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val mirrors = listOf("es.cuevana4br.com", "play.cuevana19.com", "flixlat.com", "latino.solo-latino.com", "video.playspelis.com", "www3.dramasfree.com", "ww20.321moviesfree.com")
    private fun headers() = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/", "Accept-Language" to "pt-BR,pt;q=0.9")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // Discovery metadata is shared with the existing TMDB bridge. Availability is resolved on opening a title.
        val kind = if (request.data == "movie") "movie" else "tv"
        for (base in listOf("https://api.themoviedb.org/3", "https://brflix.lat/tmdb-cached")) {
            try {
                val response = app.get((if (base.contains("themoviedb")) "$base/$kind/popular?api_key=e6333b32409e02a4a6eba6fb7ff866bb&language=pt-BR&page=$page" else "$base/$kind/popular?language=pt-BR&page=$page"), headers = headers(), timeout = 12L)
                if (response.code !in 200..299) continue
                val json = response.text
                val items = SeekeeParser.discovery(json, kind == "movie").map { item ->
                    if (kind == "movie") newMovieSearchResponse(item.title, item.url, TvType.Movie) { posterUrl = item.poster; year = item.year }
                    else newTvSeriesSearchResponse(item.title, item.url, TvType.TvSeries) { posterUrl = item.poster; year = item.year }
                }
                if (items.isNotEmpty()) return newHomePageResponse(request.name, items, page < JSONObject(json).optInt("total_pages", page))
            } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
        throw ErrorLoadingException("Não foi possível carregar a descoberta do Seekee; tente a busca")
    }
    private fun detailPath(url: String): String? = runCatching { URI(url).rawPath }.getOrNull()?.takeIf { Regex("^/pt/detail/(movie|drama)/[^/]+(?:/\\d+)?/?$").matches(it) }
    private fun path(type: String, slug: String, episode: Int? = null): String {
        require(slug.isNotBlank() && !slug.contains('/') && !slug.contains(".."))
        return URI(null, null, "/pt/detail/$type/$slug" + (episode?.let { "/$it" } ?: ""), null).rawPath
    }
    private suspend fun page(path: String): JSONObject {
        for (host in (listOf(URI(mainUrl).host) + mirrors).distinct()) {
            try {
                val response = app.get("https://$host$path", headers = headers(), timeout = 12L)
                if (response.code !in 200..299) continue
                val data = SeekeeParser.page(response.text)
                mainUrl = "https://$host"
                return data
            } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
        throw ErrorLoadingException("Nenhum espelho do Seekee entregou a ficha")
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.trim().length < 2) return emptyList()
        val params = linkedMapOf("enterType" to "user", "keyWord" to query.trim())
        val queryString = params.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val response = app.get("https://h5-api.otv.cc/quan/h5/search/search?$queryString", headers = headers() + SeekeeProtocol.headers(params), timeout = 15L)
        if (response.code !in 200..299) throw ErrorLoadingException("Busca do Seekee indisponível (${response.code})")
        val body = JSONObject(response.text)
        if (body.optString("code") != "00000") throw ErrorLoadingException("Busca do Seekee recusou a consulta")
        return SeekeeParser.objects(body.optJSONArray("data")).mapNotNull { item ->
            val raw = item.optString("resourceUrl")
            val target = detailPath(raw) ?: return@mapNotNull null
            val title = item.optString("resourceTitle").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = listOf("resourceCover", "coverVerticalUrl", "cover", "resourcePic").firstNotNullOfOrNull { item.optString(it).takeIf { value -> value.startsWith("http") } }
            val year = item.optInt("endYear").takeIf { it > 1800 }
            when (item.optString("typeCode")) {
                "movie" -> newMovieSearchResponse(title, "$mainUrl$target", TvType.Movie) { posterUrl = poster; this.year = year }
                "drama" -> newTvSeriesSearchResponse(title, "$mainUrl$target", TvType.TvSeries) { posterUrl = poster; this.year = year }
                else -> null
            }
        }.distinctBy { it.url }
    }

    private fun normalized(value: String) = SeekeeParser.normalizedTitle(value)

    override suspend fun load(url: String): LoadResponse {
        if (TmdbBridge.isTmdbInput(url)) {
            val identity = TmdbBridge.resolveIdentity(url) ?: throw ErrorLoadingException("Não foi possível consultar o TMDB")
            val names = (listOf(identity.title, identity.origTitle) + identity.altTitles).map(::normalized).filter { it.isNotBlank() }
            val queries = (listOf(identity.title, identity.origTitle) + identity.altTitles).filter { it.length >= 2 }.distinct().take(4)
            val candidates = mutableListOf<SearchResponse>()
            for (query in queries) {
                candidates += search(query).filter { normalized(it.name) in names }
                if (candidates.isNotEmpty()) break
            }
            for (candidate in candidates.distinctBy { it.url }) {
                val target = detailPath(candidate.url) ?: continue
                if (target.contains("/movie/") != identity.isMovie) continue
                val data = page(target)
                val sourceName = normalized(data.optString("name"))
                if (sourceName !in names) continue
                val sourceYear = data.optInt("year")
                if (identity.year != null && sourceYear > 1800 && (if (identity.isMovie) kotlin.math.abs(sourceYear - identity.year) > 1 else sourceYear < identity.year - 1)) continue
                return titlePage(target, data, identity.tmdbId)
            }
            throw ErrorLoadingException("Título não encontrado no Seekee")
        }
        val target = detailPath(url) ?: throw ErrorLoadingException("Endereço inválido do Seekee")
        return titlePage(target, page(target), null)
    }

    private suspend fun titlePage(target: String, data: JSONObject, tmdbId: Int?): LoadResponse {
        val title = data.optString("name").takeIf { it.isNotBlank() } ?: throw ErrorLoadingException("Ficha sem título")
        val series = target.contains("/drama/")
        val url = "$mainUrl$target"
        val poster = data.optString("coverVerticalUrl").takeIf { it.startsWith("http") }
        val plotText = data.optString("introduction").takeUnless { it == "null" }
        val yearValue = data.optInt("year").takeIf { it > 1800 }
        val tagValues = data.optJSONArray("tagNameList")?.let { array -> (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() } }
        if (!series) return newMovieLoadResponse(title, url, TvType.Movie, url) {
            posterUrl = poster; plot = plotText; year = yearValue; tags = tagValues
        }
        val episodes = mutableListOf<Episode>()
        val seasonList = SeekeeParser.objects(data.optJSONArray("seasons")).ifEmpty { listOf(data) }
        for (season in seasonList) {
            val number = season.optInt("seriesNo").takeIf { it > 0 } ?: continue
            val slug = season.optString("websiteParam").takeIf { it.isNotBlank() } ?: continue
            val seasonPage = try { if (slug == data.optString("websiteParam")) data else page(path("drama", slug, 1)) }
                catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
            if (SeekeeParser.season(seasonPage) != number) continue
            val episodeNodes = SeekeeParser.objects(seasonPage.optJSONArray("episodeVo"))
            val listed = SeekeeParser.objects(seasonPage.optJSONObject("currentSeason")?.optJSONArray("episodes"))
            for (ep in (episodeNodes + listed).distinctBy { it.optInt("seriesNo") }) {
                val epNumber = ep.optInt("seriesNo").takeIf { it > 0 } ?: continue
                episodes += newEpisode("$mainUrl${path("drama", slug, epNumber)}") {
                    this.season = number; episode = epNumber
                    name = ep.optString("name").takeIf { it.isNotBlank() && it != "$epNumber" } ?: "Episódio $epNumber"
                    posterUrl = ep.optString("imageUrl").takeIf { it.startsWith("http") }
                    description = ep.optString("description").takeUnless { it == "null" }
                }
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.sortedWith(compareBy<Episode> { it.season }.thenBy { it.episode })) {
            posterUrl = poster; plot = plotText; year = yearValue; tags = tagValues
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val target = detailPath(data) ?: return false
        val series = target.contains("/drama/")
        val number = if (series) Regex("/(\\d+)/?$").find(target)?.groupValues?.get(1)?.toIntOrNull() ?: return false else null
        val initial = page(target)
        val season = if (series) SeekeeParser.season(initial) else null
        if (series && SeekeeParser.episode(initial, number!!) == null) return false
        val emitted = hashSetOf<String>()
        val subtitles = hashSetOf<String>()
        for (variant in SeekeeParser.variants(initial)) {
            try {
                val variantPage = if (variant.optString("websiteParam") == initial.optString("websiteParam")) initial else page(path(if (series) "drama" else "movie", variant.optString("websiteParam"), number))
                if (series && SeekeeParser.season(variantPage) != season) continue
                val episode = if (series) SeekeeParser.episode(variantPage, number!!) else SeekeeParser.movieEpisode(variantPage)
                if (episode == null) continue
                SeekeeParser.subtitles(episode).forEach { if (subtitles.add(it.url)) subtitleCallback(newSubtitleFile(it.language, it.url)) }
                val language = SeekeeParser.language(variantPage, episode)
                for (source in SeekeeParser.sources(variantPage)) {
                    if (!emitted.add(source.url)) continue
                    callback(newExtractorLink(name, "$name • $language${source.quality.takeIf { it > 0 }?.let { " • ${it}p" }.orEmpty()}", source.url, ExtractorLinkType.M3U8) {
                        referer = "$mainUrl/"
                        headers = this@Seekee.headers()
                        quality = source.quality
                    })
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* A broken audio variant does not discard others. */ }
        }
        return emitted.isNotEmpty()
    }
}
