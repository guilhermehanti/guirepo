package com.brflix

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@CloudstreamPlugin
class BRFlixPlugin : Plugin() {
    private var browserStreams: BRFlixBrowserStream? = null
    override fun load(context: Context) {
        val streams = BRFlixBrowserStream()
        browserStreams = streams
        registerMainAPI(BRFlix(streams))
    }
    override fun beforeUnload() { browserStreams?.close(); browserStreams = null }
}

class BRFlix internal constructor(private val browserStreams: BRFlixBrowserStream) : TmdbProvider() {
    override var mainUrl = "https://brflix.lat"
    override var name = "BRFlix"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    private val backendSessionMutex = Mutex()
    private val backendVisitorId = UUID.randomUUID().toString()
    @Volatile private var backendSessionCookie: String? = null
    private var nextBackendSessionAttempt = 0L

    companion object {
        private const val EMBED_ORIGIN = "https://embed-api.clickhost.xyz"
        private const val TMDB_FALLBACK_ORIGIN = "https://api.themoviedb.org/3"
        private const val FENIXFLIX_ORIGIN = "https://fenixflix.fenixhub.online"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "trending/movie/week?language=pt-BR&page=%d|movie" to "Filmes em Alta",
        "trending/tv/week?language=pt-BR&page=%d|tv" to "Séries em Alta",
        "movie/popular?language=pt-BR&page=%d|movie" to "Filmes Populares",
        "tv/popular?language=pt-BR&page=%d|tv" to "Séries Populares",
        "discover/tv?with_genres=16&with_original_language=ja&sort_by=popularity.desc&language=pt-BR&page=%d|tv" to "Animes",
        "discover/tv?with_genres=16&without_original_language=ja&sort_by=popularity.desc&language=pt-BR&page=%d|tv" to "Desenhos"
    )

    private fun defaultHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json, text/html, */*",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to referer
    )

    /** Native resolvers require the same anonymous visitor session initialized by the website. */
    private suspend fun ensureBackendSession(rejectedCookie: String? = null): String? = backendSessionMutex.withLock {
        val current = backendSessionCookie
        if (current != null && (rejectedCookie == null || current != rejectedCookie)) return@withLock current
        val now = System.currentTimeMillis()
        if (now < nextBackendSessionAttempt) return@withLock current
        nextBackendSessionAttempt = now + 60_000L
        try {
            val response = app.post(
                "$mainUrl/api/presence/heartbeat-anon",
                json = mapOf("visitorId" to backendVisitorId, "isWatching" to false),
                headers = defaultHeaders() + ("Origin" to mainUrl),
                timeout = 10L
            )
            if (response.code in 200..299) {
                BRFlixVodParser.parseBackendSessionCookie(response.headers["Set-Cookie"])?.let {
                    backendSessionCookie = it
                    nextBackendSessionAttempt = 0L
                }
            }
        } catch (_: Exception) {
            // Older backends may not require a visitor session; let the resolver answer.
        }
        backendSessionCookie
    }

    /**
     * Fetches TMDB JSON from brflix.lat/tmdb-cached, transparently falling back to
     * TMDB v3 direto when brflix.lat returns HTTP 451 (DMCA HTML) or non-JSON.
     */
    private suspend fun fetchTmdbJson(pathWithQuery: String): String {
        val cleanPath = pathWithQuery.trimStart('/')
        try {
            val primary = app.get("$mainUrl/tmdb-cached/$cleanPath", headers = defaultHeaders())
            if (primary.code in 200..299 && BRFlixVodParser.looksLikeJsonObject(primary.text)) {
                return primary.text
            }
        } catch (_: Exception) {
            // Fall through to mirror
        }

        val fallback = app.get(
            "$TMDB_FALLBACK_ORIGIN/$cleanPath${if ('?' in cleanPath) "&" else "?"}api_key=e6333b32409e02a4a6eba6fb7ff866bb",
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json, */*",
                "Referer" to "https://www.themoviedb.org/"
            )
        )
        if (fallback.code in 200..299 && BRFlixVodParser.looksLikeJsonObject(fallback.text)) {
            return fallback.text
        }
        throw ErrorLoadingException("Falha ao carregar metadados TMDB ($cleanPath)")
    }

    private fun BrFlixVodItem.toSearchResponse(): SearchResponse {
        val path = if (mediaType == "movie") "filme" else "serie"
        val itemUrl = "$mainUrl/$path/$id"
        return if (mediaType == "movie") {
            newMovieSearchResponse(title, itemUrl, TvType.Movie) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        } else {
            val type = if (isAnime) TvType.Anime else TvType.TvSeries
            newTvSeriesSearchResponse(title, itemUrl, type) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val parts = request.data.split("|")
        val template = parts[0]
        val forcedType = parts.getOrNull(1)
        val path = template.format(page)

        val jsonText = fetchTmdbJson(path)
        val (items, hasNext) = BRFlixVodParser.parseTmdbList(jsonText, forcedType)
        return newHomePageResponse(request.name, items.map { it.toSearchResponse() }, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val jsonText = fetchTmdbJson("search/multi?query=$encoded&language=pt-BR&page=1")
        val (items, _) = BRFlixVodParser.parseTmdbList(jsonText, null)
        return items.map { it.toSearchResponse() }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val jsonText = fetchTmdbJson("search/multi?query=$encoded&language=pt-BR&page=$page")
        val (items, hasNext) = BRFlixVodParser.parseTmdbList(jsonText, null)
        return newSearchResponseList(items.map { it.toSearchResponse() }, hasNext)
    }

    override suspend fun load(url: String): LoadResponse {
        val trimmed = url.trim()
        val parsedTarget: Triple<Int, Boolean, String> = if (trimmed.startsWith("{")) {
            val json = try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                throw ErrorLoadingException("Payload TMDB inválido: $url")
            }
            val tmdbId = json.optInt("id", 0).takeIf { it > 0 }
                ?: json.optInt("tmdbID", 0).takeIf { it > 0 }
                ?: throw ErrorLoadingException("ID TMDB inválido: $url")
            val rawType = json.optString("type").lowercase()
            val movie = rawType == "movie" || json.optBoolean("isMovie", false)
            val canonical = "$mainUrl/${if (movie) "filme" else "serie"}/$tmdbId"
            Triple(tmdbId, movie, canonical)
        } else {
            val clean = trimmed.substringBefore("?").trimEnd('/')
            val segment = clean.substringAfterLast("/")
            val tmdbId = segment.substringBefore("-").toIntOrNull()
                ?: throw ErrorLoadingException("ID TMDB inválido: $url")
            val movie = clean.contains("/filme/") || clean.contains("/movie/")
            Triple(tmdbId, movie, clean)
        }
        val (id, isMovie, clean) = parsedTarget

        if (isMovie) {
            val detailJson = fetchTmdbJson("movie/$id?language=pt-BR")
            val obj = JSONObject(detailJson)
            val title = obj.optString("title").ifBlank { obj.optString("original_title") }.trim()
            val imdbId = obj.optString("imdb_id").trim()
            val poster = BRFlixVodParser.tmdbImage(obj.optString("poster_path"), "w500")
            val backdrop = BRFlixVodParser.tmdbImage(obj.optString("backdrop_path"), "w1280")
            val year = obj.optString("release_date").take(4).toIntOrNull()
            val runtime = obj.optInt("runtime", 0).takeIf { it > 0 }
            val plot = obj.optString("overview").trim().ifBlank { null }
            val tags = parseGenres(obj)

            return newMovieLoadResponse(title, clean, TvType.Movie, "movie|$id|$imdbId") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop ?: poster
                this.year = year
                this.duration = runtime
                this.plot = plot
                this.tags = tags
            }
        }

        val detailJson = fetchTmdbJson("tv/$id?language=pt-BR&append_to_response=external_ids")
        val obj = JSONObject(detailJson)
        val title = obj.optString("name").ifBlank { obj.optString("original_name") }.trim()
        val imdbId = obj.optJSONObject("external_ids")?.optString("imdb_id")?.trim().orEmpty()
        val poster = BRFlixVodParser.tmdbImage(obj.optString("poster_path"), "w500")
        val backdrop = BRFlixVodParser.tmdbImage(obj.optString("backdrop_path"), "w1280")
        val year = obj.optString("first_air_date").take(4).toIntOrNull()
        val plot = obj.optString("overview").trim().ifBlank { null }
        val tags = parseGenres(obj)

        val seasonNumbers = mutableListOf<Int>()
        val seasonsArr = obj.optJSONArray("seasons")
        if (seasonsArr != null) {
            for (i in 0 until seasonsArr.length()) {
                val s = seasonsArr.optJSONObject(i) ?: continue
                val num = s.optInt("season_number", 0)
                if (num > 0) seasonNumbers.add(num)
            }
        }
        if (seasonNumbers.isEmpty()) seasonNumbers.add(1)

        val allEpisodes = mutableListOf<Episode>()
        val seasonChunks = seasonNumbers.take(25).chunked(5)
        for (chunk in seasonChunks) {
            val fetched = chunk.amap { sNum ->
                try {
                    val sJson = fetchTmdbJson("tv/$id/season/$sNum?language=pt-BR")
                    BRFlixVodParser.parseSeasonEpisodes(sJson, sNum)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            for (epList in fetched) {
                for (ep in epList) {
                    allEpisodes.add(
                        newEpisode("tv|$id|${ep.season}|${ep.episode}|$imdbId") {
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

        return newTvSeriesLoadResponse(title, clean, TvType.TvSeries, allEpisodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop ?: poster
            this.year = year
            this.plot = plot
            this.tags = tags
        }
    }

    private fun parseGenres(obj: JSONObject): List<String> {
        val arr = obj.optJSONArray("genres") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
            if (g.isNotBlank()) result.add(g)
        }
        return result
    }

    private suspend fun resolveImdbId(type: String, tmdbId: String, existing: String): String {
        if (existing.startsWith("tt")) return existing
        return try {
            val path = if (type == "movie") "movie/$tmdbId?language=pt-BR" else "tv/$tmdbId/external_ids"
            val obj = JSONObject(fetchTmdbJson(path))
            obj.optString("imdb_id").trim()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Header-only reachability probe using Range: bytes=0-1 without downloading body bytes.
     * For HLS playlists (.m3u8), also probes the first media segment/variant URI so streams whose
     * playlist returns 200 but whose segments return 403 (e.g. direct 9ljp/e5n7) are rejected.
     */
    private suspend fun isExternalStreamReachable(url: String, headers: Map<String, String>): Boolean {
        return try {
            val baseHeaders = headers.toMutableMap()
            baseHeaders.putIfAbsent("User-Agent", USER_AGENT)
            val looksHls = url.contains(".m3u8", ignoreCase = true)

            if (looksHls) {
                val manifestResp = app.get(url, headers = baseHeaders, timeout = 8L)
                if (manifestResp.code !in 200..299) return false
                val text = manifestResp.text
                if (!BRFlixVodParser.isPlayableHlsManifest(text)) return false
                val firstSeg = BRFlixVodParser.extractFirstHlsMediaUri(text, url) ?: return false
                val segHeaders = baseHeaders.toMutableMap().apply { put("Range", "bytes=0-1") }
                val segResp = app.get(firstSeg, headers = segHeaders, timeout = 8L)
                return segResp.okhttpResponse.use { ok ->
                    if (ok.code !in 200..299) return false
                    val ct = ok.header("Content-Type").orEmpty().lowercase()
                    !ct.contains("text/html") && !ct.contains("application/json")
                }
            }

            val probeHeaders = baseHeaders.toMutableMap()
            probeHeaders["Range"] = "bytes=0-1"
            val resp = app.get(url, headers = probeHeaders, timeout = 8L)
            resp.okhttpResponse.use { ok ->
                if (ok.code !in 200..299) return false
                val ct = ok.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("text/plain") || ct.contains("application/json")) {
                    return false
                }
                if (ct.contains("matroska") || ct.contains("x-mkv")) {
                    return false
                }
                val cl = ok.header("Content-Length")?.trim()?.toLongOrNull()
                if (ct.contains("mpegurl") && cl != null && cl < 64L) {
                    return false
                }
                true
            }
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
        val parts = data.split("|")
        // Episodes cached by older versions store the full /tv URL as the first field.
        val type = parts.getOrNull(0)?.trimEnd('/')?.substringAfterLast('/') ?: return false
        if (type != "movie" && type != "tv") return false
        val idStr = parts.getOrNull(1) ?: return false
        val tmdbId = idStr.toIntOrNull() ?: return false
        val season = if (type == "tv") parts.getOrNull(2)?.toIntOrNull() ?: 1 else 0
        val episode = if (type == "tv") parts.getOrNull(3)?.toIntOrNull() ?: 1 else 0
        val rawImdb = if (type == "movie") parts.getOrNull(2).orEmpty() else parts.getOrNull(4).orEmpty()
        val imdbId = resolveImdbId(type, idStr, rawImdb)

        val emittedKeys = ConcurrentHashMap.newKeySet<String>()
        val emittedSubs = ConcurrentHashMap.newKeySet<String>()
        val collectedStreams = java.util.Collections.synchronizedList(mutableListOf<BrFlixResolvedStream>())

        suspend fun emitSubtitle(sub: BrFlixSubtitle) {
            if (sub.url.isNotBlank() && emittedSubs.add(sub.url)) {
                subtitleCallback(newSubtitleFile(sub.label, sub.url))
            }
        }

        fun collectStream(stream: BrFlixResolvedStream, server: String = "") {
            val key = BRFlixVodParser.canonicalStreamKey(stream.url)
            if (key.isBlank() || !emittedKeys.add("$server|$key")) return
            collectedStreams.add(stream)
        }

        suspend fun emitStreamNow(stream: BrFlixResolvedStream) {
            val finalHeaders = stream.headers.toMutableMap()
            finalHeaders.putIfAbsent("User-Agent", USER_AGENT)
            val useRangeProxy = !isCasting && !stream.isHls && BRFlixVodParser.needsRangeProxy(stream.url)
            val playbackUrl = if (useRangeProxy) {
                browserStreams.registerDirect(stream.url, finalHeaders)
            } else {
                stream.url
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = stream.label,
                    url = playbackUrl,
                    type = if (stream.isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = if (useRangeProxy) "" else stream.referer
                    this.quality = stream.quality
                    this.headers = if (useRangeProxy) emptyMap() else finalHeaders
                }
            )
        }

        val queryBase = if (type == "movie") {
            "mediaType=movie&tmdbId=$tmdbId" + if (imdbId.startsWith("tt")) "&imdbId=$imdbId" else ""
        } else {
            "mediaType=tv&tmdbId=$tmdbId&season=$season&episode=$episode" +
                if (imdbId.startsWith("tt")) "&imdbId=$imdbId" else ""
        }

        suspend fun fetchAndEmitBackendResolve(endpointPath: String, server: String) {
            try {
                suspend fun request(cookie: String?) = app.get(
                    "$mainUrl$endpointPath&_t=${System.currentTimeMillis()}",
                    headers = defaultHeaders() + ("X-Brflix-Enc" to "1"),
                    cookies = cookie?.let { mapOf("brflix_pv" to it.substringAfter("=")) } ?: emptyMap(),
                    timeout = 10L
                )
                val cookie = ensureBackendSession()
                var resp = request(cookie)
                if (BRFlixVodParser.isBackendSessionRejected(resp.code, resp.text)) {
                    resp = request(ensureBackendSession(rejectedCookie = cookie))
                }
                if (resp.code in 200..299 && BRFlixVodParser.looksLikeJsonObject(resp.text)) {
                    val parsed = BRFlixVodParser.parseZeusResponse(resp.text, mainUrl, server)
                    parsed.subtitles.forEach { emitSubtitle(it) }
                    parsed.streams.forEach { collectStream(it, server) }
                }
            } catch (_: Exception) {
                // Ignore failing backend resolver
            }
        }

        // Run all BRFlix sources + subtitles in parallel (both Dublado and Legendado!)
        listOf("subtitles", "fenix", "zeus", "best_dub", "best_sub", "clickhost").amap { provider ->
            when (provider) {
                "subtitles" -> {
                    try {
                        val subResp = app.get(
                            "$mainUrl/api/subtitles/list?$queryBase",
                            headers = defaultHeaders(),
                            timeout = 8L
                        )
                        if (subResp.code in 200..299 && BRFlixVodParser.looksLikeJsonObject(subResp.text)) {
                            BRFlixVodParser.parseSubtitlesList(subResp.text, mainUrl).forEach { emitSubtitle(it) }
                        }
                    } catch (_: Exception) {
                        // Ignore subtitle lookup failure
                    }
                }

                "fenix" -> {
                    if (imdbId.startsWith("tt")) {
                        try {
                            val fenixUrl = if (type == "movie") {
                                "$FENIXFLIX_ORIGIN/stream/movie/$imdbId.json"
                            } else {
                                "$FENIXFLIX_ORIGIN/stream/series/$imdbId:$season:$episode.json"
                            }
                            val jsonText = app.get(
                                fenixUrl,
                                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json"),
                                timeout = 10L
                            ).text
                            val candidates = BRFlixVodParser.parseFenixFlixStreams(jsonText)
                            candidates.amap { st ->
                                // Probe with clean OkHttp (no NiceHttp default Referer/Origin) so FenixHub/HypeX
                                // never gets 403 "Origem bloqueada". For hub.fenixhub.online redirects (HypeX),
                                // emit the resolved direct CDN URL; for megafonte.site (Most Wanted), keep the
                                // original URL so registerDirect() mints a fresh token on playback.
                                val resolvedUrl = browserStreams.probeExternalStream(st.url, emptyMap())
                                if (resolvedUrl != null) {
                                    val finalUrl = if (BRFlixVodParser.needsRangeProxy(st.url)) st.url else resolvedUrl
                                    collectStream(st.copy(url = finalUrl))
                                }
                            }
                        } catch (_: Exception) {
                            // Ignore FenixFlix errors
                        }
                    }
                }

                "zeus" -> fetchAndEmitBackendResolve("/zeus-resolve?$queryBase", "Servidor 1")
                "best_dub" -> fetchAndEmitBackendResolve("/best-stream-resolve?$queryBase&hq=0&dubbed=1", "Servidor Principal")
                "best_sub" -> fetchAndEmitBackendResolve("/best-stream-resolve?$queryBase&hq=0&dubbed=0", "Servidor Principal")

                "clickhost" -> {
                    try {
                        val embedUrl = if (type == "movie") {
                            "$EMBED_ORIGIN/embed/filme/$tmdbId"
                        } else {
                            val (mappedS, mappedE) = BRFlixVodParser.mapClickhostTvEpisode(tmdbId, season, episode)
                            "$EMBED_ORIGIN/embed/serie/$tmdbId/$mappedS/$mappedE"
                        }

                        val embedHtml = app.get(
                            embedUrl,
                            headers = defaultHeaders(referer = "$mainUrl/"),
                            timeout = 10L
                        ).text
                        val servers = BRFlixVodParser.parseClickhostServers(embedHtml)

                        servers.amap { server ->
                            try {
                                if (!server.directUrl.isNullOrBlank()) {
                                    val directResolved = BRFlixVodParser.resolveUrl(server.directUrl, EMBED_ORIGIN)
                                    val isExternalHost = !directResolved.startsWith(EMBED_ORIGIN)
                                    val probeHeaders = if (isExternalHost) emptyMap() else mapOf("Referer" to embedUrl)
                                    if (isExternalStreamReachable(directResolved, probeHeaders)) {
                                        collectStream(
                                            BrFlixResolvedStream(
                                                label = "BRFlix • ${server.label}",
                                                url = directResolved,
                                                isHls = server.isHls || directResolved.contains(".m3u8", ignoreCase = true),
                                                quality = Qualities.P1080.value,
                                                referer = if (isExternalHost) "" else embedUrl,
                                                headers = if (isExternalHost) emptyMap() else mapOf(
                                                    "Referer" to embedUrl,
                                                    "Origin" to EMBED_ORIGIN
                                                )
                                            )
                                        )
                                    }
                                    return@amap
                                }

                                val initJson = app.post(
                                    "$EMBED_ORIGIN/embed/stream/${server.id}/init",
                                    headers = mapOf(
                                        "User-Agent" to USER_AGENT,
                                        "Accept" to "application/json, */*",
                                        "Referer" to embedUrl,
                                        "Origin" to EMBED_ORIGIN
                                    ),
                                    timeout = 10L
                                ).text
                                val initResult = BRFlixVodParser.parseClickhostInit(initJson, EMBED_ORIGIN)
                                    ?: return@amap

                                // Use HEAD (0 bytes downloaded) so multi-GB MP4 streams (UniTV) never time out or OOM
                                val head = app.head(
                                    initResult.url,
                                    headers = mapOf(
                                        "User-Agent" to USER_AGENT,
                                        "Referer" to embedUrl,
                                        "Origin" to EMBED_ORIGIN
                                    ),
                                    timeout = 10L
                                )
                                val verdict = BRFlixVodParser.classifyStreamHead(
                                    statusCode = head.code,
                                    contentType = head.headers["Content-Type"].orEmpty(),
                                    contentLength = head.headers["Content-Length"]?.trim()?.toLongOrNull(),
                                    initIsHls = initResult.isHls,
                                    url = initResult.url
                                )
                                if (verdict == BRFlixVodParser.ProbeVerdict.REJECT) return@amap

                                collectStream(
                                    BrFlixResolvedStream(
                                        label = "BRFlix • ${server.label}",
                                        url = initResult.url,
                                        isHls = verdict == BRFlixVodParser.ProbeVerdict.HLS,
                                        quality = Qualities.P1080.value,
                                        referer = embedUrl,
                                        headers = mapOf(
                                            "User-Agent" to USER_AGENT,
                                            "Referer" to embedUrl,
                                            "Origin" to EMBED_ORIGIN
                                        )
                                    )
                                )
                            } catch (_: Exception) {
                                // Skip failing mirror
                            }
                        }
                    } catch (_: Exception) {
                        // Ignore clickhost errors
                    }
                }
            }
        }

        // Emit direct streams in deterministic priority order:
        // 1. Dublado before Legendado
        // 2. Clean AAC/MP4 hosts before MP3-in-HLS hosts (niftyvaughanhighball.com has 45ms dropouts per segment on Fire TV)
        // 3. Higher resolution first
        val orderedStreams = collectedStreams.toList().sortedWith(
            compareBy<BrFlixResolvedStream>(
                { if (it.label.contains("Legendado", ignoreCase = true)) 1 else 0 },
                { if (BRFlixVodParser.isMp3GlitchyHlsHost(it.url)) 1 else 0 },
                { -it.quality }
            )
        )
        for (st in orderedStreams) {
            emitStreamNow(st)
        }

        // Emit interactive WebView / direct-native sources LAST so CloudStream always prefers direct servers first.
        if (!isCasting) {
            val contentId = imdbId.takeIf { it.startsWith("tt") } ?: idStr
            val providerEmbeds = listOf("SuperFlix" to "https://superflixapi.my", "WarezCDN" to "https://warezcdn.click").map { (provider, origin) ->
                val path = if (type == "movie") "/filme/$contentId" else {
                    val seriesId = if (provider == "SuperFlix") idStr else contentId
                    "/serie/$seriesId/$season/$episode"
                }
                provider to "$origin$path"
            }
            listOf(false, true).forEach { subbed ->
                val langLabel = if (subbed) "Legendado" else "Dublado"
                providerEmbeds.forEach { (provider, embedUrl) ->
                    val nativeCount = browserStreams.probeNativeServerCount(embedUrl, subbed)
                    if (nativeCount >= 2) {
                        callback(newExtractorLink(name, "$provider • $langLabel (Principal)",
                            browserStreams.register(provider, embedUrl, subbed, serverIndex = 0), ExtractorLinkType.M3U8) {
                            quality = Qualities.Unknown.value
                        })
                        callback(newExtractorLink(name, "$provider • $langLabel (Alternativo)",
                            browserStreams.register(provider, embedUrl, subbed, serverIndex = 1), ExtractorLinkType.M3U8) {
                            quality = Qualities.Unknown.value
                        })
                    } else {
                        callback(newExtractorLink(name, "$provider • $langLabel",
                            browserStreams.register(provider, embedUrl, subbed, serverIndex = 0), ExtractorLinkType.M3U8) {
                            quality = Qualities.Unknown.value
                        })
                    }
                }
            }
        }

        return orderedStreams.isNotEmpty() || !isCasting
    }
}
