package com.rivo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.net.URLEncoder

class Rivo : TmdbProvider() {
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
        private const val TMDB_PRIMARY = "https://kairou.space/api/tmdb"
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
        val bases = listOf(
            TMDB_PRIMARY to "https://kairou.space/",
            TMDB_FALLBACK to "https://brflix.lat/"
        )
        for ((base, ref) in bases) {
            try {
                val resp = app.get(
                    "$base/$path",
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "application/json",
                        "Referer" to ref
                    ),
                    timeout = 8L
                )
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

        val servers = try {
            val resp = app.get("$mainUrl/api/servers?v=7", headers = apiHeaders(), timeout = 10L)
            if (resp.code in 200..299) RivoParser.parseServers(resp.text) else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }.ifEmpty {
            listOf(
                RivoParser.Server("1", "Oracle"),
                RivoParser.Server("2", "Phoenix"),
                RivoParser.Server("3", "Kraken"),
                RivoParser.Server("5", "Zenith")
            )
        }

        val payloads = servers.amap { server ->
            val endpoint = if (kind == "tv" && coords != null) {
                "$mainUrl/api/source/tv/$tmdbId?s=${coords.first}&e=${coords.second}&server=${URLEncoder.encode(server.id, "UTF-8")}"
            } else {
                "$mainUrl/api/source/movie/$tmdbId?server=${URLEncoder.encode(server.id, "UTF-8")}"
            }
            try {
                val resp = app.get(endpoint, headers = apiHeaders(), timeout = 12L)
                if (resp.code in 200..299) {
                    RivoParser.parseSourceResponse(resp.text, server.label, mainUrl)
                } else {
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }.filterNotNull()

        val allSubtitles = payloads.flatMap { it.subtitles }
            .distinctBy { it.url }
            .sortedWith(
                compareBy<RivoParser.SubtitleEntry> { it.priority }
                    .thenBy { it.formatPriority }
                    .thenBy { it.label }
            )
        for (sub in allSubtitles) {
            subtitleCallback(newSubtitleFile(sub.label, sub.url))
        }

        val uniqueSources = payloads.flatMap { it.sources }.distinctBy { it.url }
        if (uniqueSources.isEmpty()) return false

        val mHeaders = mediaHeaders()
        val prepared = uniqueSources.amap { src ->
            if (src.kind == "hls") {
                val probeResult = try {
                    val resp = app.get(src.url, headers = mHeaders, timeout = 10L)
                    if (resp.code !in 200..299) {
                        return@amap null
                    }
                    RivoParser.inspectHlsManifest(resp.text, src.url) ?: return@amap null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }

                val height = probeResult?.maxHeight?.takeIf { it > 0 }
                    ?: RivoParser.inferHeightFromText(src.rawQuality)
                    ?: RivoParser.inferHeightFromProxyParam(src.url)
                    ?: Qualities.Unknown.value
                val audioTag = src.languageHint ?: probeResult?.audioTag
                PreparedLink(
                    label = RivoParser.formatStreamName(src.serverLabel, audioTag, height),
                    serverLabel = src.serverLabel,
                    url = src.url,
                    isM3u8 = true,
                    quality = height
                )
            } else {
                val height = RivoParser.inferHeightFromText(src.rawQuality) ?: Qualities.Unknown.value
                PreparedLink(
                    label = RivoParser.formatStreamName(src.serverLabel, src.languageHint, height),
                    serverLabel = src.serverLabel,
                    url = src.url,
                    isM3u8 = false,
                    quality = height
                )
            }
        }.filterNotNull().sortedWith(
            compareByDescending<PreparedLink> { it.quality }
                .thenBy { RivoParser.serverPriority(it.serverLabel) }
                .thenBy { it.label }
        )

        for (link in prepared) {
            callback(
                newExtractorLink(
                    source = name,
                    name = link.label,
                    url = link.url,
                    type = if (link.isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = API_REFERER
                    this.headers = mHeaders
                    this.quality = link.quality
                }
            )
        }

        return prepared.isNotEmpty()
    }
}
