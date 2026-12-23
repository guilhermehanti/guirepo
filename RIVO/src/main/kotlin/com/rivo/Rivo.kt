package com.rivo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.net.URLEncoder

class Rivo internal constructor(
    private val browserStream: RivoBrowserStream
) : TmdbProvider() {
    constructor() : this(RivoBrowserStream())
    override var mainUrl = "https://f.rivo.st"
    override var name = "RIVO"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private const val API_REFERER = "https://f.rivo.st/"
        private const val API_ORIGIN = "https://f.rivo.st"
        private const val TMDB_API_BASE = "https://api.themoviedb.org/3"
        private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private const val TMDB_FALLBACK = "https://brflix.lat/tmdb-cached"
    }

    override val mainPage = mainPageOf(
        "trending/movie/week?language=pt-BR&page=%d|movie" to "Filmes em Alta",
        "trending/tv/week?language=pt-BR&page=%d|tv" to "Séries em Alta",
        "movie/popular?language=pt-BR&page=%d|movie" to "Filmes Populares",
        "tv/popular?language=pt-BR&page=%d|tv" to "Séries Populares",
        "discover/tv?with_genres=16&with_original_language=ja&sort_by=popularity.desc&language=pt-BR&page=%d|tv" to "Animes"
    )

    private fun apiHeaders(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7",
        "X-Requested-With" to "XMLHttpRequest",
        "Referer" to API_REFERER,
        "Origin" to API_ORIGIN
    )

    private fun mediaHeaders(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "*/*",
        "Referer" to API_REFERER,
        "Origin" to API_ORIGIN
    )

    private suspend fun fetchTmdbJson(path: String): String {
        val cleanPath = path.trimStart('/')
        val sep = if (cleanPath.contains('?')) '&' else '?'
        val candidates = listOf(
            "$TMDB_API_BASE/$cleanPath${sep}api_key=$TMDB_API_KEY" to null,
            "$TMDB_FALLBACK/$cleanPath" to "https://brflix.lat/"
        )
        for ((url, ref) in candidates) {
            try {
                val hdrs = buildMap {
                    put("User-Agent", USER_AGENT)
                    put("Accept", "application/json, */*")
                    if (ref != null) put("Referer", ref)
                }
                val resp = app.get(url, headers = hdrs, timeout = 12L)
                if (resp.code in 200..299 && resp.text.trimStart().startsWith("{")) {
                    return resp.text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fall back to next TMDB mirror.
            }
        }
        throw ErrorLoadingException("Catálogo TMDB indisponível no RIVO")
    }

    private fun RivoParser.CatalogItem.toSearchResponse(): SearchResponse {
        val canonicalUrl = "https://www.themoviedb.org/$mediaType/$id"
        return if (mediaType == "movie") {
            newMovieSearchResponse(title, canonicalUrl, TvType.Movie) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        } else {
            val type = if (isAnime) TvType.Anime else TvType.TvSeries
            newTvSeriesSearchResponse(title, canonicalUrl, type) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        val template = parts[0]
        val forcedType = parts.getOrNull(1)
        val jsonText = fetchTmdbJson(template.format(page))
        val (items, hasNext) = RivoParser.parseTmdbList(jsonText, forcedType)
        return newHomePageResponse(request.name, items.map { it.toSearchResponse() }, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val jsonText = fetchTmdbJson("search/multi?query=$encoded&language=pt-BR&page=1")
        val (items, _) = RivoParser.parseTmdbList(jsonText, null)
        return items.map { it.toSearchResponse() }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val clean = query.trim()
        if (clean.length < 2) return newSearchResponseList(emptyList(), false)
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val jsonText = fetchTmdbJson("search/multi?query=$encoded&language=pt-BR&page=$page")
        val (items, hasNext) = RivoParser.parseTmdbList(jsonText, null)
        return newSearchResponseList(items.map { it.toSearchResponse() }, hasNext)
    }

    override suspend fun load(url: String): LoadResponse {
        val (id, isMovie) = RivoParser.parseTmdbTarget(url)
            ?: throw ErrorLoadingException("ID TMDB inválido para o RIVO: $url")
        val canonical = "$mainUrl/${if (isMovie) "movie" else "tv"}/$id"

        val tmdbObj = runCatching {
            fetchTmdbJson("${if (isMovie) "movie" else "tv"}/$id?language=pt-BR")
        }.getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

        suspend fun fetchRivoMeta(): RivoParser.RivoMeta? = runCatching {
            val resp = app.get("$mainUrl/api/meta/${if (isMovie) "movie" else "tv"}/$id", headers = apiHeaders(), timeout = 8L)
            if (resp.code in 200..299) RivoParser.parseMetaResponse(resp.text) else null
        }.getOrNull()

        var rivoMeta: RivoParser.RivoMeta? = if (tmdbObj == null) fetchRivoMeta() else null

        if (isMovie) {
            val title = tmdbObj?.optString("title")?.ifBlank { tmdbObj.optString("original_title") }?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: rivoMeta?.title
                ?: throw ErrorLoadingException("Não foi possível carregar os metadados do filme $id")
            val poster = RivoParser.tmdbImage(tmdbObj?.optString("poster_path"), "w500") ?: rivoMeta?.posterUrl
            val backdrop = RivoParser.tmdbImage(tmdbObj?.optString("backdrop_path"), "w1280") ?: rivoMeta?.backdropUrl ?: poster
            val year = tmdbObj?.optString("release_date")?.take(4)?.toIntOrNull() ?: rivoMeta?.year
            val runtime = tmdbObj?.optInt("runtime", 0)?.takeIf { it > 0 }
            val plot = tmdbObj?.optString("overview")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
            val tags = parseGenres(tmdbObj)

            return newMovieLoadResponse(title, canonical, TvType.Movie, "$mainUrl/play|movie|$id") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.duration = runtime
                this.plot = plot
                this.tags = tags
            }
        }

        val title = tmdbObj?.optString("name")?.ifBlank { tmdbObj.optString("original_name") }?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: rivoMeta?.title
            ?: throw ErrorLoadingException("Não foi possível carregar os metadados da série $id")
        val poster = RivoParser.tmdbImage(tmdbObj?.optString("poster_path"), "w500") ?: rivoMeta?.posterUrl
        val backdrop = RivoParser.tmdbImage(tmdbObj?.optString("backdrop_path"), "w1280") ?: rivoMeta?.backdropUrl ?: poster
        val year = tmdbObj?.optString("first_air_date")?.take(4)?.toIntOrNull() ?: rivoMeta?.year
        val plot = tmdbObj?.optString("overview")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
        val tags = parseGenres(tmdbObj)

        val origLang = tmdbObj?.optString("original_language")?.lowercase().orEmpty()
        val hasAnimation = (tmdbObj?.optJSONArray("genres")?.let { gArr ->
            (0 until gArr.length()).any { gArr.optJSONObject(it)?.optInt("id") == 16 }
        } == true)
        val isAnime = hasAnimation && origLang == "ja"

        val seasonNumbers = mutableListOf<Int>()
        val seasonsArr = tmdbObj?.optJSONArray("seasons")
        if (seasonsArr != null) {
            for (i in 0 until seasonsArr.length()) {
                val num = seasonsArr.optJSONObject(i)?.optInt("season_number", 0) ?: 0
                if (num > 0) seasonNumbers.add(num)
            }
        }
        if (seasonNumbers.isEmpty() && rivoMeta != null && rivoMeta.seasons.isNotEmpty()) {
            seasonNumbers.addAll(rivoMeta.seasons.keys)
        }
        if (seasonNumbers.isEmpty()) seasonNumbers.add(1)

        val allEpisodes = mutableListOf<Episode>()
        if (tmdbObj != null) {
            for (chunk in seasonNumbers.take(25).chunked(5)) {
                val fetched = chunk.amap { sNum ->
                    try {
                        RivoParser.parseSeasonEpisodes(fetchTmdbJson("tv/$id/season/$sNum?language=pt-BR"), sNum)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                for (epList in fetched) {
                    for (ep in epList) {
                        allEpisodes.add(
                            newEpisode("$mainUrl/play|tv|$id|${ep.season}|${ep.episode}") {
                                this.name = ep.name
                                this.season = ep.season
                                this.episode = ep.episode
                                this.description = ep.overview
                                this.posterUrl = ep.posterUrl ?: backdrop ?: poster
                            }
                        )
                    }
                }
            }
        }

        if (allEpisodes.isEmpty()) {
            if (rivoMeta == null) rivoMeta = fetchRivoMeta()
            val fallbackSeasons = rivoMeta?.seasons.orEmpty()
            for ((sNum, count) in fallbackSeasons) {
                for (eNum in 1..count) {
                    allEpisodes.add(
                        newEpisode("$mainUrl/play|tv|$id|$sNum|$eNum") {
                            this.name = "Episódio $eNum"
                            this.season = sNum
                            this.episode = eNum
                            this.posterUrl = backdrop ?: poster
                        }
                    )
                }
            }
        }

        return newTvSeriesLoadResponse(title, canonical, if (isAnime) TvType.Anime else TvType.TvSeries, allEpisodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            this.tags = tags
        }
    }

    private fun parseGenres(obj: JSONObject?): List<String> {
        val arr = obj?.optJSONArray("genres") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
            if (g.isNotBlank()) result.add(g)
        }
        return result
    }

    private data class PreparedLink(
        val label: String,
        val serverLabel: String,
        val url: String,
        val isM3u8: Boolean,
        val quality: Int
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (kind, tmdbId, coords) = RivoParser.parseLoadData(data) ?: return false
        if (isCasting) return false

        // Do NOT hammer `f.rivo.st/api/source/...` with direct HTTP calls from OkHttp/NiceHttp:
        // direct calls without browser fetch context always return HTTP 403 and trigger a
        // temporary IP ban on `f.rivo.st` that also blocks the WebView session immediately after.
        val allRivoServers = listOf(
            RivoParser.Server("4", "Phoenix"),
            RivoParser.Server("2", "Mirage"),
            RivoParser.Server("1", "Elsa"),
            RivoParser.Server("3", "Splaturn"),
            RivoParser.Server("5", "Vesper"),
            RivoParser.Server("6", "Truffule"),
            RivoParser.Server("7", "Titan"),
            RivoParser.Server("8", "Zenith")
        )
        emitBrowserFallbackLinks(kind, tmdbId, coords, allRivoServers, subtitleCallback, callback)
        return true
    }

    private fun parseAllRivoServers(jsonText: String?): List<RivoParser.Server> {
        if (jsonText.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("servers") ?: return emptyList()
        val list = mutableListOf<RivoParser.Server>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val label = obj.optString("label").trim()
            if (id.isNotBlank() && label.isNotBlank()) {
                list.add(RivoParser.Server(id = id, label = label))
            }
        }
        return list
    }

    private suspend fun emitBrowserFallbackLinks(
        kind: String,
        tmdbId: Int,
        coords: Pair<Int, Int>?,
        rivoServers: List<RivoParser.Server>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        // 1. Provider RIVO (f.rivo.st) — individual selectable servers + Auto
        val rivoEmbedUrl = if (kind == "tv" && coords != null) {
            "$mainUrl/embed/tv/$tmdbId/${coords.first}/${coords.second}"
        } else {
            "$mainUrl/embed/movie/$tmdbId"
        }
        val orderedRivo = rivoServers
        val rivoFallbackPairs = orderedRivo.map { it.id to it.label }
        for (srv in orderedRivo) {
            val linkLabel = "RIVO • ${srv.label}"
            val proxyUrl = browserStream.register(
                embedUrl = rivoEmbedUrl,
                label = linkLabel,
                provider = RivoBrowserStream.Provider.RIVO,
                serverId = srv.id,
                serverLabel = srv.label,
                fallbackServers = rivoFallbackPairs
            )
            callback(
                newExtractorLink(
                    source = name,
                    name = linkLabel,
                    url = proxyUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = Qualities.P1080.value
                }
            )
        }
        val rivoAutoUrl = browserStream.register(
            embedUrl = rivoEmbedUrl,
            label = "RIVO • Auto",
            provider = RivoBrowserStream.Provider.RIVO
        )
        callback(
            newExtractorLink(
                source = name,
                name = "RIVO • Auto (WebView)",
                url = rivoAutoUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.quality = Qualities.P1080.value
            }
        )

        // 2. Provider CineSrc (cinesrc.st) — selectable servers + Auto
        val cineSrcEmbedUrl = if (kind == "tv" && coords != null) {
            "https://cinesrc.st/embed/tv/$tmdbId?s=${coords.first}&e=${coords.second}"
        } else {
            "https://cinesrc.st/embed/movie/$tmdbId"
        }
        val cineSrcServers = listOf(
            "nebula" to "Nebula",
            "light" to "Light",
            "flux" to "Flux",
            "lisbon" to "Lisbon",
            "thunder" to "Thunder",
            "erebus" to "Erebus",
            "ember" to "Ember",
            "comet" to "Comet",
            "frost" to "Frost",
            "wave" to "Wave",
            "orbit" to "Orbit"
        )
        for ((srvId, srvLabel) in cineSrcServers) {
            val linkLabel = "CineSrc • $srvLabel"
            val proxyUrl = browserStream.register(
                embedUrl = cineSrcEmbedUrl,
                label = linkLabel,
                provider = RivoBrowserStream.Provider.CINESRC,
                serverId = srvId,
                serverLabel = srvLabel
            )
            callback(
                newExtractorLink(
                    source = name,
                    name = linkLabel,
                    url = proxyUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = Qualities.P1080.value
                }
            )
        }
        val cineAutoUrl = browserStream.register(
            embedUrl = cineSrcEmbedUrl,
            label = "CineSrc • Auto",
            provider = RivoBrowserStream.Provider.CINESRC
        )
        callback(
            newExtractorLink(
                source = name,
                name = "CineSrc • Auto (WebView)",
                url = cineAutoUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.quality = Qualities.P1080.value
            }
        )

        emitOpenSubtitlesFallback(kind, tmdbId, coords, subtitleCallback)
    }

    private suspend fun emitOpenSubtitlesFallback(
        kind: String,
        tmdbId: Int,
        coords: Pair<Int, Int>?,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        try {
            val tmdbJson = fetchTmdbJson("$kind/$tmdbId?append_to_response=external_ids")
            val obj = JSONObject(tmdbJson)
            val imdbId = obj.optString("imdb_id").ifBlank {
                obj.optJSONObject("external_ids")?.optString("imdb_id").orEmpty()
            }.trim().takeIf { it.startsWith("tt") } ?: return
            val subUrl = if (kind == "tv" && coords != null) {
                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:${coords.first}:${coords.second}.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            }
            val resp = app.get(subUrl, headers = mapOf("User-Agent" to USER_AGENT), timeout = 5L)
            if (resp.code !in 200..299) return
            val arr = JSONObject(resp.text).optJSONArray("subtitles") ?: return
            val seen = HashSet<String>()
            var added = 0
            for (i in 0 until arr.length()) {
                if (added >= 6) break
                val s = arr.optJSONObject(i) ?: continue
                val lang = s.optString("lang").trim().lowercase()
                val label = when (lang) {
                    "pob", "pt-br", "pt_br", "pb" -> "Português (Brasil)"
                    "por", "pt" -> "Português"
                    "eng", "en" -> "Inglês"
                    else -> continue
                }
                val u = s.optString("url").trim()
                if (u.startsWith("http") && seen.add(u)) {
                    subtitleCallback(newSubtitleFile(label, u))
                    added++
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort subtitles
        }
    }
}
