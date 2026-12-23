package com.plutotv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs

class PlutoTV : MainAPI() {
    override var mainUrl = "https://pluto.tv"
    override var name = "PlutoTV"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val client = PlutoClient()
    private val localServer by lazy { PlutoLocalServer() }

    private val curatedIds = listOf(
        "68f637310966c2fd46eecad5", "5f80b0bf7f692c001a4d9d72", "5f86fe7e3bd42e001ac658ea",
        "62fbe7e120b977001eed08b6", "63aef1c186acfd001364dd21", "6a907ab1b60195e27e0ac2db",
        "60c7b89128f1d30013ec62b6", "6aa2d83fe92f473633039740", "640a20095d300f0013001613",
        "5fbe7747c8c57d00131b7c17", "6a0db238114ca7fcbe4f9158", "5fbe774bc8c57d00131b7c80",
        "6ad11bb373415cc4aee9fedd", "62703b12e6e53d001360c187", "5fd8c9e2ed4edc001b00003d",
        "60fb1e9ca038550014c171e8", "64a467fad264b00013850a25", "6a03731325383e44786bb807",
        "689101c8df1220b535749667", "64c29cf074cd18001a830416", "66311588e3c69d00135e8f13",
        "64cbb178445a8a0013c34d6f", "69dd4f068642675fcc3d899c", "698369732d86f8753532720b",
        "6a3e984393f90aef1a02e4c3", "64c7b8ccd0d03200134f8080", "62f295609bd9c6001b622557",
        "61fbd8eb635aeb001ace5e12", "63f7976fd3b02d001347a384", "63e3af261fdb9b001376c600",
        "5ff3682028abd1001a63d779", "648b5e4858bf8200138a1257", "60d9dca9fad1f80013b3eaaa",
        "60e3482302e103001360598e", "60ba35ca1f07220014c06fa5", "60eed555cd9d6f0013a3d9c7",
        "5f58e4fea2b24e0013860c63", "643fea2f1a5081001ad8a2de", "5fa5ba18758097001a04dd48",
        "5f998068184e2e001a74bf19", "5f998055184e2e001a74bcb7", "615227c5c59fad0013564c8b",
        "61000beed0991b0014463711", "64259b82a659cb001a24fac1", "681b64a1afe56ba72efe2402",
        "5f63d25375c45d001bc1f9d2", "6748c080c814a90013159a5c", "626a9f1e55812e0013e83ef9",
        "5fb26d6c9a01a3001b72d209", "646cc140e05e97001a6f8d08", "62716e4481ecb700133b2aae",
        "6745e549a7fde50013c6ced2", "648b5e4b58bf8200138a135d", "61b7a828303dc200146ac4fc",
        "6197c97550fedf0014aedfd5", "62b3197e3434e300134d5cc2", "614b325fd393900013064097",
        "5fa401e46492fa001d026946", "63d15908380e20001352307c", "5fa401ed6492fa001d026a82",
        "69cd3e30a71dee2e83e69f84", "620f9eb9de15be0013448967", "65df90c6ea323e0013698f2f",
        "5f494c40b9a18c001a4bedaf", "5faaad02f158a3001aa55e4d", "5faaad0df158a3001aa55ffb",
        "623dcacccb3fb60013448d72", "6671945592217f0013f688a9", "60c8f203e301960013db434a",
        "69dd533a5f61cd8b17356412", "5fabf6ea9d991c001a9d3e20", "5f8d8bb7397eee001ab9f912",
        "6411fafc8a5b2f0013a00133", "60466b52b2b870001a056b13", "5f6ccc956a580600137843ed",
        "61081ba50cca7e00135614ae", "5f6a4765be752300145344da", "62702150725d090014951756",
        "64a81358aab4dc00131b9ac1", "5f6ba74107ce43001305f83e"
    )

    private fun itemUrl(item: PlutoClient.VodItem): String {
        val kind = if (item.isMovie) "movies" else "series"
        return "$mainUrl/on-demand/$kind/${item.id}"
    }

    private fun toSearchResponse(item: PlutoClient.VodItem): SearchResponse {
        val url = itemUrl(item)
        return if (item.isMovie) {
            newMovieSearchResponse(item.name, url, TvType.Movie) {
                posterUrl = item.posterUrl
                year = item.year
            }
        } else {
            newTvSeriesSearchResponse(item.name, url, TvType.TvSeries) {
                posterUrl = item.posterUrl
                year = item.year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val curatedMap = withContext(Dispatchers.IO) {
            runCatching { client.fetchItemsByIds(curatedIds) }.getOrDefault(emptyMap())
        }
        val curatedItems = curatedIds.mapNotNull { curatedMap[it] }.map(::toSearchResponse)

        val categories = withContext(Dispatchers.IO) {
            runCatching { client.fetchCategories(offset = 40) }.getOrDefault(emptyList())
        }
        val lists = buildList {
            if (curatedItems.isNotEmpty()) {
                add(HomePageList(name = "Selecionados", list = curatedItems, isHorizontalImages = false))
            }
            categories.take(18).forEach { cat ->
                add(
                    HomePageList(
                        name = cat.name,
                        list = cat.items.take(25).map(::toSearchResponse),
                        isHorizontalImages = false
                    )
                )
            }
        }
        return newHomePageResponse(lists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val hits = withContext(Dispatchers.IO) {
            runCatching { client.search(query) }.getOrDefault(emptyList())
        }
        return hits.map(::toSearchResponse)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList =
        newSearchResponseList(if (page == 1) search(query) else emptyList(), false)

    override suspend fun load(url: String): LoadResponse {
        if (isTmdbInput(url)) {
            val resolved = resolveTmdbToPlutoUrl(url)
                ?: throw ErrorLoadingException("Título não disponível na Pluto TV Brasil")
            return load(resolved)
        }
        val m = Regex("""/on-demand/(movies|series)/([0-9a-f]{24})""").find(url)
            ?: throw ErrorLoadingException("URL inválida da Pluto TV")
        val isMovie = m.groupValues[1] == "movies"
        val id = m.groupValues[2]

        val item = withContext(Dispatchers.IO) {
            runCatching { client.fetchItemsByIds(listOf(id))[id] }.getOrNull()
        }

        if (isMovie) {
            val title = item?.name ?: "Pluto TV"
            val langTag = item?.language.orEmpty()
            return newMovieLoadResponse(title, url, TvType.Movie, "pluto:movie:$id|$langTag") {
                posterUrl = item?.posterUrl
                backgroundPosterUrl = item?.backdropUrl
                plot = item?.summary
                year = item?.year
            }
        }

        val show = withContext(Dispatchers.IO) { client.fetchShow(id) }
        val title = show.name.ifBlank { item?.name ?: "Pluto TV" }
        val langTag = item?.language.orEmpty()
        val episodes = show.episodes.map { ep ->
            newEpisode("pluto:ep:${ep.id}|$langTag") {
                name = ep.name
                season = ep.season
                episode = ep.number
                description = ep.description
                posterUrl = ep.posterUrl
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = item?.posterUrl
            backgroundPosterUrl = item?.backdropUrl
            plot = item?.summary
            year = item?.year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        val raw = parts[0].trim()
        val langTag = parts.getOrNull(1)?.trim().orEmpty()
        val playId = when {
            raw.startsWith("pluto:movie:") -> raw.removePrefix("pluto:movie:")
            raw.startsWith("pluto:ep:") -> raw.removePrefix("pluto:ep:")
            else -> Regex("""([0-9a-f]{24})""").find(raw)?.groupValues?.get(1)
        } ?: return false

        val resolved = withContext(Dispatchers.IO) {
            runCatching { client.resolveStream(playId) }.getOrNull()
        } ?: return false

        val playbackUrl = when {
            resolved.rebasePlan != null && !isCasting -> localServer.publishPlan(resolved.rebasePlan)
            !resolved.playlistText.isNullOrBlank() && !isCasting -> localServer.publishPlaylist(resolved.playlistText)
            else -> resolved.url
        }

        val audioSuffix = when (langTag.uppercase()) {
            "PT" -> " • PT-BR"
            "EN" -> " • EN"
            else -> ""
        }
        val adTag = if (resolved.adFree) "Sem Anúncios" else "Original"
        val resTag = if (resolved.height > 0) "${resolved.height}p" else "HD"

        callback(
            newExtractorLink(
                source = name,
                name = "Pluto TV • $adTag • $resTag$audioSuffix",
                url = playbackUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "https://pluto.tv/"
                this.quality = when {
                    resolved.height >= 1080 -> Qualities.P1080.value
                    resolved.height >= 720 -> Qualities.P720.value
                    resolved.height >= 480 -> Qualities.P480.value
                    else -> Qualities.P360.value
                }
            }
        )
        return true
    }

    // --- NuvioTV / TMDB Bridge ---

    private fun isTmdbInput(rawUrl: String): Boolean {
        val t = rawUrl.trim()
        return t.startsWith("{") || t.contains("themoviedb.org/movie/", true) || t.contains("themoviedb.org/tv/", true)
    }

    private data class TmdbInfo(
        val ptTitle: String,
        val origTitle: String,
        val year: Int?,
        val altTitles: List<String>
    )

    private fun parseTmdbTarget(rawUrl: String): Pair<Int, Boolean>? {
        val t = rawUrl.trim()
        if (t.startsWith("{")) {
            val obj = runCatching { JSONObject(t) }.getOrNull() ?: return null
            val id = obj.optInt("id", 0).takeIf { it > 0 }
                ?: obj.optInt("tmdbID", 0).takeIf { it > 0 }
                ?: return null
            val type = obj.optString("type").lowercase()
            val isMovie = type == "movie" || obj.optBoolean("isMovie", false)
            return id to isMovie
        }
        if (t.contains("themoviedb.org/movie/", true) || t.contains("themoviedb.org/tv/", true)) {
            val isMovie = t.contains("/movie/", true)
            val id = t.substringBefore("?").trimEnd('/').substringAfterLast('/').substringBefore('-').toIntOrNull()
                ?: return null
            return id to isMovie
        }
        return null
    }

    private suspend fun fetchTmdbInfo(tmdbId: Int, isMovie: Boolean): TmdbInfo? {
        val kind = if (isMovie) "movie" else "tv"
        val urls = listOf(
            "https://api.themoviedb.org/3/$kind/$tmdbId?api_key=e6333b32409e02a4a6eba6fb7ff866bb&language=pt-BR&append_to_response=alternative_titles" to "https://www.themoviedb.org/",
            "https://brflix.lat/tmdb-cached/$kind/$tmdbId?language=pt-BR&append_to_response=alternative_titles" to "https://brflix.lat/"
        )
        for ((u, ref) in urls) {
            val text = try {
                app.get(
                    u,
                    headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36",
                        "Accept" to "application/json, */*",
                        "Referer" to ref
                    ),
                    timeout = 8L
                ).text
            } catch (_: Exception) {
                continue
            }
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val ptTitle = if (isMovie) obj.optString("title").ifBlank { obj.optString("original_title") }.trim()
            else obj.optString("name").ifBlank { obj.optString("original_name") }.trim()
            val origTitle = if (isMovie) obj.optString("original_title").trim() else obj.optString("original_name").trim()
            val dateStr = if (isMovie) obj.optString("release_date") else obj.optString("first_air_date")
            val year = Regex("""(19|20)\d{2}""").find(dateStr)?.value?.toIntOrNull()
            val alts = mutableListOf<String>()
            val altObj = obj.optJSONObject("alternative_titles")
            val altArr = altObj?.optJSONArray("titles") ?: altObj?.optJSONArray("results")
            if (altArr != null) {
                for (i in 0 until altArr.length()) {
                    val it = altArr.optJSONObject(i) ?: continue
                    val iso = it.optString("iso_3166_1").uppercase()
                    val t = it.optString("title").trim()
                    if (t.length >= 2 && (iso == "BR" || iso == "US" || iso == "PT") && t !in alts) {
                        alts.add(t)
                    }
                }
            }
            if (ptTitle.isNotBlank() || origTitle.isNotBlank()) {
                return TmdbInfo(ptTitle, origTitle, year, alts)
            }
        }
        return null
    }

    private suspend fun resolveTmdbToPlutoUrl(rawUrl: String): String? {
        val (tmdbId, isMovie) = parseTmdbTarget(rawUrl) ?: return null
        val info = fetchTmdbInfo(tmdbId, isMovie) ?: return null

        val queries = buildList {
            if (info.ptTitle.length >= 2) add(info.ptTitle)
            val basePt = info.ptTitle.substringBefore(":").substringBefore(" - ").trim()
            if (basePt.length >= 2 && basePt !in this) add(basePt)
            if (info.origTitle.length >= 2 && this.none { it.equals(info.origTitle, true) }) add(info.origTitle)
            for (a in info.altTitles.take(2)) {
                if (a.length >= 2 && this.none { it.equals(a, true) }) add(a)
            }
        }
        val targets = buildList {
            normalize(info.ptTitle).takeIf { it.isNotBlank() }?.let { add(it) }
            normalize(info.origTitle).takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
            for (a in info.altTitles) normalize(a).takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
        }
        if (targets.isEmpty()) return null

        var bestItem: PlutoClient.VodItem? = null
        var bestScore = 0.0

        for (q in queries) {
            val hits = withContext(Dispatchers.IO) {
                runCatching { client.search(q) }.getOrDefault(emptyList())
            }
            for (hit in hits) {
                if (hit.isMovie != isMovie) continue
                val score = scoreMatch(hit, targets, info.year)
                if (score > bestScore) {
                    bestScore = score
                    bestItem = hit
                }
            }
            if (bestScore >= 0.92) break
        }
        return if (bestScore >= 0.78 && bestItem != null) itemUrl(bestItem) else null
    }

    private fun scoreMatch(item: PlutoClient.VodItem, targets: List<String>, targetYear: Int?): Double {
        val cand = normalize(item.name)
        if (cand.isBlank()) return 0.0
        var best = 0.0
        for (t in targets) {
            val s = when {
                cand == t -> 1.0
                cand.startsWith("$t ") && !item.isMovie -> 0.88
                else -> {
                    val ct = cand.split(" ").filter { it.isNotBlank() }.toSet()
                    val tt = t.split(" ").filter { it.isNotBlank() }.toSet()
                    if (ct.isEmpty() || tt.isEmpty()) 0.0
                    else {
                        val inter = ct.intersect(tt).size.toDouble()
                        (2.0 * inter) / (ct.size + tt.size)
                    }
                }
            }
            if (s > best) best = s
        }
        if (targetYear != null && item.year != null) {
            val diff = abs(targetYear - item.year)
            best += when {
                diff == 0 -> 0.08
                diff == 1 -> 0.02
                diff >= 3 -> -0.35
                else -> -0.10
            }
        }
        if (item.language == "PT") best += 0.02
        return best.coerceIn(0.0, 1.0)
    }

    private fun normalize(s: String): String {
        val cleaned = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .lowercase()
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
        return cleaned
    }
}
