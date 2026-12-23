package com.vizer

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class Vizer : TmdbProvider() {
    override var mainUrl = "https://vizer.courses"
    override var name = "Vizer"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private const val TMDB_PRIMARY = "https://api.themoviedb.org/3"
        private const val TMDB_FALLBACK = "https://brflix.lat/tmdb-cached"
        private val AUDIO_OPTIONS = listOf(
            Triple("dub", "VOD DUB", "Dublado"),
            Triple("leg", "VOD LEG", "Legendado")
        )
        // Stateless OkHttpClient avoids shared CookieJar interference and NiceResponse shim differences in NuvioTV.
        private val playerClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    override val mainPage = mainPageOf(
        "$mainUrl/filmes|native" to "Destaques Filmes (Vizer)",
        "$mainUrl/series|native" to "Destaques Séries (Vizer)",
        "$mainUrl/animes|native-anime" to "Animes (Vizer)",
        "trending/movie/week?language=pt-BR&page=%d|tmdb-movie" to "Filmes em Alta",
        "trending/tv/week?language=pt-BR&page=%d|tmdb-tv" to "Séries em Alta",
        "movie/popular?language=pt-BR&page=%d|tmdb-movie" to "Filmes Populares",
        "tv/popular?language=pt-BR&page=%d|tmdb-tv" to "Séries Populares"
    )

    private fun pageHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to referer
    )

    private suspend fun fetchTmdbJson(path: String): String {
        val bases = listOf(
            TMDB_PRIMARY to "https://www.themoviedb.org/",
            TMDB_FALLBACK to "https://brflix.lat/"
        )
        for ((base, ref) in bases) {
            try {
                val resp = app.get(
                    (if (base.contains("themoviedb")) "$base/$path${if ('?' in path) "&" else "?"}api_key=e6333b32409e02a4a6eba6fb7ff866bb" else "$base/$path"),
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
        throw ErrorLoadingException("Catálogo TMDB indisponível no Vizer")
    }

    private fun VizerParser.NativeCard.toSearchResponse(): SearchResponse {
        return if (isSeries) {
            newTvSeriesSearchResponse(title, url, if (isAnime) TvType.Anime else TvType.TvSeries) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        }
    }

    private fun VizerParser.TmdbItem.toSearchResponse(): SearchResponse {
        val canonicalUrl = "https://www.themoviedb.org/$mediaType/$id"
        return if (mediaType == "movie") {
            newMovieSearchResponse(title, canonicalUrl, TvType.Movie) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        } else {
            newTvSeriesSearchResponse(title, canonicalUrl, if (isAnime) TvType.Anime else TvType.TvSeries) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        val target = parts[0]
        val kind = parts.getOrNull(1).orEmpty()

        if (kind == "native" || kind == "native-anime") {
            if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
            val html = app.get(target, headers = pageHeaders(), timeout = 15L).text
            val items = VizerParser.parseNativeCards(html, mainUrl, forceAnime = (kind == "native-anime"))
                .map { it.toSearchResponse() }
            return newHomePageResponse(request.name, items, false)
        }

        val forcedType = if (kind == "tmdb-movie") "movie" else "tv"
        val jsonText = fetchTmdbJson(target.format(page))
        val (items, hasNext) = VizerParser.parseTmdbList(jsonText, forcedType)
        return newHomePageResponse(request.name, items.map { it.toSearchResponse() }, hasNext)
    }

    private fun searchDedupKey(res: SearchResponse): String {
        val kind = if (res is MovieSearchResponse) "movie" else "tv"
        val normTitle = java.text.Normalizer.normalize(res.name, java.text.Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
            .lowercase()
            .replace(Regex("""[^a-z0-9]+"""), "")
        return "$kind:$normTitle"
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")

        val tmdbHits = try {
            val tmdbJson = fetchTmdbJson("search/multi?query=$encoded&language=pt-BR&page=1")
            val (tmdbItems, _) = VizerParser.parseTmdbList(tmdbJson, null)
            tmdbItems.map { it.toSearchResponse() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val nativeHits = try {
            val resp = app.get("$mainUrl/pesquisar?q=$encoded", headers = pageHeaders(), timeout = 12L)
            if (resp.code in 200..299) {
                VizerParser.parseNativeCards(resp.text, mainUrl).map { it.toSearchResponse() }
            } else {
                emptyList()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val merged = LinkedHashMap<String, SearchResponse>()
        for (hit in tmdbHits) merged.putIfAbsent(searchDedupKey(hit), hit)
        for (hit in nativeHits) merged.putIfAbsent(searchDedupKey(hit), hit)
        return merged.values.toList()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val clean = query.trim()
        if (clean.length < 2) return newSearchResponseList(emptyList(), false)
        val encoded = URLEncoder.encode(clean, "UTF-8")
        val (tmdbHits, hasNext) = try {
            val tmdbJson = fetchTmdbJson("search/multi?query=$encoded&language=pt-BR&page=$page")
            val (items, more) = VizerParser.parseTmdbList(tmdbJson, null)
            items.map { it.toSearchResponse() } to more
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList<SearchResponse>() to false
        }
        if (page > 1) return newSearchResponseList(tmdbHits, hasNext)

        val nativeHits = try {
            val resp = app.get("$mainUrl/pesquisar?q=$encoded", headers = pageHeaders(), timeout = 12L)
            if (resp.code in 200..299) {
                VizerParser.parseNativeCards(resp.text, mainUrl).map { it.toSearchResponse() }
            } else {
                emptyList()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val merged = LinkedHashMap<String, SearchResponse>()
        for (hit in tmdbHits) merged.putIfAbsent(searchDedupKey(hit), hit)
        for (hit in nativeHits) merged.putIfAbsent(searchDedupKey(hit), hit)
        return newSearchResponseList(merged.values.toList(), hasNext)
    }

    override suspend fun load(url: String): LoadResponse {
        val tmdbTarget = VizerParser.parseTmdbTarget(url)
        if (tmdbTarget != null) {
            val (id, isMovie) = tmdbTarget
            return buildTmdbLoadResponse(id, isMovie, "https://www.themoviedb.org/${if (isMovie) "movie" else "tv"}/$id", null)
        }

        val resp = app.get(url, headers = pageHeaders(), timeout = 15L)
        if (resp.code !in 200..299) throw ErrorLoadingException("Ficha indisponível no Vizer (${resp.code})")
        val pageUrl = resp.url.ifBlank { url }
        val isSeries = pageUrl.contains("/tv/")
        val nativeInfo = VizerParser.parseNativePage(resp.text, pageUrl, 1)
        val tmdbId = nativeInfo.tmdbId
            ?: resolveTmdbIdByTitle(nativeInfo.title, !isSeries)
            ?: throw ErrorLoadingException("ID TMDB não encontrado no Vizer para ${nativeInfo.title}")

        return runCatching {
            buildTmdbLoadResponse(tmdbId, !isSeries, pageUrl, nativeInfo)
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            buildNativeFallbackLoadResponse(tmdbId, isSeries, pageUrl, nativeInfo)
        }
    }

    private suspend fun resolveTmdbIdByTitle(title: String, isMovie: Boolean): Int? {
        if (title.isBlank()) return null
        return runCatching {
            val kind = if (isMovie) "movie" else "tv"
            val encoded = URLEncoder.encode(title, "UTF-8")
            val json = fetchTmdbJson("search/$kind?query=$encoded&language=pt-BR&page=1")
            val (items, _) = VizerParser.parseTmdbList(json, kind)
            items.firstOrNull()?.id
        }.getOrNull()
    }

    private suspend fun buildTmdbLoadResponse(
        tmdbId: Int,
        isMovie: Boolean,
        canonicalUrl: String,
        nativeFallback: VizerParser.NativePageInfo?
    ): LoadResponse {
        val kind = if (isMovie) "movie" else "tv"
        val obj = JSONObject(fetchTmdbJson("$kind/$tmdbId?language=pt-BR"))

        if (isMovie) {
            val title = obj.optString("title").ifBlank { obj.optString("original_title") }.trim()
                .ifBlank { nativeFallback?.title.orEmpty() }
            val poster = VizerParser.tmdbImage(obj.optString("poster_path"), "w500") ?: nativeFallback?.posterUrl
            val backdrop = VizerParser.tmdbImage(obj.optString("backdrop_path"), "w1280") ?: poster
            val year = obj.optString("release_date").take(4).toIntOrNull()
            val runtime = obj.optInt("runtime", 0).takeIf { it > 0 }
            val plot = obj.optString("overview").trim().takeIf { it.isNotBlank() && it != "null" }
            val tags = parseGenres(obj)

            return newMovieLoadResponse(title, canonicalUrl, TvType.Movie, "$mainUrl/play|movie|$tmdbId") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.duration = runtime
                this.plot = plot
                this.tags = tags
            }
        }

        val title = obj.optString("name").ifBlank { obj.optString("original_name") }.trim()
            .ifBlank { nativeFallback?.title.orEmpty() }
        val poster = VizerParser.tmdbImage(obj.optString("poster_path"), "w500") ?: nativeFallback?.posterUrl
        val backdrop = VizerParser.tmdbImage(obj.optString("backdrop_path"), "w1280") ?: poster
        val year = obj.optString("first_air_date").take(4).toIntOrNull()
        val plot = obj.optString("overview").trim().takeIf { it.isNotBlank() && it != "null" }
        val tags = parseGenres(obj)
        val origLang = obj.optString("original_language").lowercase()
        val hasAnimation = (obj.optJSONArray("genres")?.let { gArr ->
            (0 until gArr.length()).any { gArr.optJSONObject(it)?.optInt("id") == 16 }
        } == true)
        val isAnime = hasAnimation && origLang == "ja"

        val seasonNumbers = mutableListOf<Int>()
        val seasonsArr = obj.optJSONArray("seasons")
        if (seasonsArr != null) {
            for (i in 0 until seasonsArr.length()) {
                val num = seasonsArr.optJSONObject(i)?.optInt("season_number", 0) ?: 0
                if (num > 0) seasonNumbers.add(num)
            }
        }
        if (seasonNumbers.isEmpty()) seasonNumbers.add(1)

        val allEpisodes = mutableListOf<Episode>()
        for (chunk in seasonNumbers.take(25).chunked(5)) {
            val fetched = chunk.amap { sNum ->
                try {
                    VizerParser.parseSeasonEpisodes(fetchTmdbJson("tv/$tmdbId/season/$sNum?language=pt-BR"), sNum)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            for (epList in fetched) {
                for (ep in epList) {
                    allEpisodes.add(
                        newEpisode("$mainUrl/play|tv|$tmdbId|${ep.season}|${ep.episode}") {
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

        return newTvSeriesLoadResponse(title, canonicalUrl, if (isAnime) TvType.Anime else TvType.TvSeries, allEpisodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            this.tags = tags
        }
    }

    private suspend fun buildNativeFallbackLoadResponse(
        tmdbId: Int,
        isSeries: Boolean,
        pageUrl: String,
        nativeInfo: VizerParser.NativePageInfo
    ): LoadResponse {
        val title = nativeInfo.title.ifBlank { "Vizer #$tmdbId" }
        if (!isSeries) {
            return newMovieLoadResponse(title, pageUrl, TvType.Movie, "$mainUrl/play|movie|$tmdbId") {
                this.posterUrl = nativeInfo.posterUrl
            }
        }
        val baseUrl = pageUrl.substringBefore("?").substringBefore("#")
        val allEpisodes = mutableListOf<Episode>()
        allEpisodes += nativeInfo.episodes.map { ep ->
            newEpisode("$mainUrl/play|tv|$tmdbId|${ep.season}|${ep.episode}") {
                this.name = ep.name
                this.season = ep.season
                this.episode = ep.episode
                this.posterUrl = ep.posterUrl ?: nativeInfo.posterUrl
            }
        }
        for (sNum in nativeInfo.seasonNumbers.filter { it > 1 }) {
            try {
                val html = app.get("$baseUrl?s=$sNum", headers = pageHeaders(pageUrl), timeout = 10L).text
                val seasonInfo = VizerParser.parseNativePage(html, "$baseUrl?s=$sNum", sNum)
                allEpisodes += seasonInfo.episodes.map { ep ->
                    newEpisode("$mainUrl/play|tv|$tmdbId|${ep.season}|${ep.episode}") {
                        this.name = ep.name
                        this.season = ep.season
                        this.episode = ep.episode
                        this.posterUrl = ep.posterUrl ?: nativeInfo.posterUrl
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Skip unreachable season.
            }
        }
        return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, allEpisodes) {
            this.posterUrl = nativeInfo.posterUrl
        }
    }

    private fun parseGenres(obj: JSONObject): List<String> {
        val arr = obj.optJSONArray("genres") ?: return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
            if (g.isNotBlank()) list.add(g)
        }
        return list
    }

    private data class ResolvedMedia(
        val audioDisplay: String,
        val url: String,
        val subtitleUrl: String?,
        val quality: Int
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (kind, tmdbId, coords) = VizerParser.parseLoadData(data) ?: return false

        val emittedUrls = ConcurrentHashMap.newKeySet<String>()
        val emittedSubs = ConcurrentHashMap.newKeySet<String>()

        val results = AUDIO_OPTIONS.amap { (audioCode, expectedLabel, audioDisplay) ->
            resolveAudioOption(kind, tmdbId, coords, audioCode, expectedLabel, audioDisplay)
        }.flatten()

        for (item in results) {
            if (item.subtitleUrl != null && emittedSubs.add(item.subtitleUrl)) {
                subtitleCallback(newSubtitleFile("Português (Brasil)", item.subtitleUrl))
            }
            if (!emittedUrls.add(item.url)) continue
            callback(
                newExtractorLink(
                    source = name,
                    name = buildString {
                        append("Vizer • ${item.audioDisplay}")
                        if (item.quality >= 2160) append(" • 4K")
                        else if (item.quality > 0) append(" • ${item.quality}p")
                    },
                    url = item.url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = item.quality.takeIf { it > 0 } ?: Qualities.Unknown.value
                    this.headers = mapOf("User-Agent" to USER_AGENT)
                }
            )
        }

        return emittedUrls.isNotEmpty()
    }

    private suspend fun resolveAudioOption(
        kind: String,
        tmdbId: Int,
        coords: Pair<Int, Int>?,
        audioCode: String,
        expectedLabel: String,
        audioDisplay: String
    ): List<ResolvedMedia> = withContext(Dispatchers.IO) {
        val playerUrl = if (kind == "tv" && coords != null) {
            "$mainUrl/player/index.php?id=$tmdbId&audio=$audioCode&s=${coords.first}&e=${coords.second}"
        } else {
            "$mainUrl/player/index.php?id=$tmdbId&audio=$audioCode"
        }

        val playerReq = Request.Builder()
            .url(playerUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")
            .header("Referer", "$mainUrl/")
            .build()

        var playerCode = 0
        val playerHtml: String
        val sessionCookies: Map<String, String>
        try {
            playerClient.newCall(playerReq).execute().use { resp ->
                playerCode = resp.code
                if (resp.code !in 200..299) {
                    Log.d("Vizer", "resolve $audioCode ($kind/$tmdbId): player HTTP $playerCode")
                    return@withContext emptyList()
                }
                val rawSetCookies = resp.headers("Set-Cookie").joinToString(", ")
                sessionCookies = VizerParser.parseSetCookiePairs(rawSetCookies)
                playerHtml = resp.body?.string().orEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("Vizer", "resolve $audioCode ($kind/$tmdbId): player err=${e.javaClass.simpleName}")
            return@withContext emptyList()
        }

        val token = VizerParser.extractSourcesToken(playerHtml)
        if (token.isNullOrBlank() || sessionCookies.isEmpty()) {
            Log.d("Vizer", "resolve $audioCode ($kind/$tmdbId): player=$playerCode tok=${!token.isNullOrBlank()} cookies=${sessionCookies.size}")
            return@withContext emptyList()
        }

        val cookieHeader = sessionCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val sourcesUrl = "$mainUrl/player/sources.php?token=${URLEncoder.encode(token, "UTF-8")}"
        val sourcesReq = Request.Builder()
            .url(sourcesUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7")
            .header("Referer", playerUrl)
            .header("Cookie", cookieHeader)
            .build()

        var sourcesCode = 0
        val sourcesBody: String
        try {
            playerClient.newCall(sourcesReq).execute().use { resp ->
                sourcesCode = resp.code
                if (resp.code !in 200..299) {
                    Log.d("Vizer", "resolve $audioCode ($kind/$tmdbId): sources HTTP $sourcesCode")
                    return@withContext emptyList()
                }
                sourcesBody = resp.body?.string().orEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("Vizer", "resolve $audioCode ($kind/$tmdbId): sources err=${e.javaClass.simpleName}")
            return@withContext emptyList()
        }

        val sources = VizerParser.parseSourcesResponse(sourcesBody, expectedLabel, mainUrl)
        val out = mutableListOf<ResolvedMedia>()
        for (src in sources) {
            val finalUrl = if (src.needsRedirectFollow) {
                followRedirect(src.url, playerUrl) ?: continue
            } else {
                src.url
            }
            out.add(ResolvedMedia(audioDisplay = audioDisplay, url = finalUrl, subtitleUrl = src.subtitleUrl, quality = src.quality))
        }
        Log.d("Vizer", "resolve $audioCode ($kind/$tmdbId): player=$playerCode sources=$sourcesCode parsed=${sources.size} resolved=${out.size}")
        out
    }

    private fun followRedirect(fileUrl: String, referer: String): String? {
        return try {
            val req = Request.Builder()
                .url(fileUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "*/*")
                .header("Referer", referer)
                .header("Range", "bytes=0-0")
                .build()
            playerClient.newCall(req).execute().use { resp ->
                if (resp.code != 200 && resp.code != 206) {
                    Log.d("Vizer", "followRedirect: HTTP ${resp.code}")
                    return@use null
                }
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("text/plain") || ct.contains("application/json")) {
                    Log.d("Vizer", "followRedirect: rejected ct=$ct")
                    return@use null
                }
                VizerParser.resolveUrl(resp.request.url.toString(), mainUrl)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("Vizer", "followRedirect: err=${e.javaClass.simpleName}")
            null
        }
    }
}
