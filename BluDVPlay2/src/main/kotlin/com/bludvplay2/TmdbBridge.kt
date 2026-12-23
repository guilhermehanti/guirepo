package com.bludvplay2

import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

internal object TmdbBridge {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val TMDB_API_BASE = "https://api.themoviedb.org/3"
    private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
    private val verticalPosterCache = ConcurrentHashMap<String, String>()

    fun looksLikeTmdbBackdrop(url: String): Boolean {
        val low = url.lowercase()
        return low.contains("image.tmdb.org/t/p/w780/") ||
            low.contains("image.tmdb.org/t/p/w1280/") ||
            low.contains("image.tmdb.org/t/p/original/")
    }

    suspend fun resolveVerticalPoster(
        title: String,
        year: Int?,
        isSeries: Boolean,
        rawImageUrl: String
    ): String? {
        val cleanTitle = title.trim()
        if (cleanTitle.length < 2) return null
        val bdFile = rawImageUrl.substringAfterLast('/').substringBefore('?').trim()
        val cacheKey = "${if (isSeries) "tv" else "movie"}|$cleanTitle|${year ?: 0}|$bdFile"
        verticalPosterCache[cacheKey]?.let { cached ->
            return cached.takeIf { it.isNotEmpty() }
        }
        val kind = if (isSeries) "tv" else "movie"
        val encoded = URLEncoder.encode(cleanTitle, "UTF-8")
        val url = "$TMDB_API_BASE/search/$kind?api_key=$TMDB_API_KEY&language=pt-BR&query=$encoded"
        val text = runCatching {
            app.get(url, headers = mapOf("User-Agent" to UA, "Accept" to "application/json"), timeout = 4L).text
        }.getOrNull()
        val results = text?.let { runCatching { JSONObject(it).optJSONArray("results") }.getOrNull() }
        if (results == null || results.length() == 0) {
            verticalPosterCache[cacheKey] = ""
            return null
        }

        val targetNorm = normalize(cleanTitle)
        var exactBackdropPoster: String? = null
        var bestFallbackPoster: String? = null
        var bestFallbackScore = 0.0

        for (i in 0 until minOf(results.length(), 10)) {
            val obj = results.optJSONObject(i) ?: continue
            val posterPath = obj.optString("poster_path").trim().takeIf { it.startsWith("/") } ?: continue
            val backdropPath = obj.optString("backdrop_path").trim()
            if (bdFile.isNotEmpty() && backdropPath.equals("/$bdFile", ignoreCase = true)) {
                exactBackdropPoster = "https://image.tmdb.org/t/p/w500$posterPath"
                break
            }
            val candTitle = (if (isSeries) obj.optString("name") else obj.optString("title")).trim()
            val candOrig = (if (isSeries) obj.optString("original_name") else obj.optString("original_title")).trim()
            val candYear = (if (isSeries) obj.optString("first_air_date") else obj.optString("release_date")).take(4).toIntOrNull()
            var score = maxOf(similarity(normalize(candTitle), targetNorm), similarity(normalize(candOrig), targetNorm))
            if (year != null && candYear != null) {
                val diff = abs(year - candYear)
                score += when {
                    diff == 0 -> 0.12
                    diff == 1 -> 0.05
                    else -> -0.30
                }
            }
            if (score > bestFallbackScore) {
                bestFallbackScore = score
                bestFallbackPoster = "https://image.tmdb.org/t/p/w500$posterPath"
            }
        }

        val resolved = exactBackdropPoster ?: bestFallbackPoster.takeIf { bestFallbackScore >= 0.72 }
        verticalPosterCache[cacheKey] = resolved.orEmpty()
        return resolved
    }

    data class TmdbIdentity(
        val tmdbId: Int,
        val imdbId: String?,
        val isMovie: Boolean,
        val title: String,
        val origTitle: String,
        val posterUrl: String?,
        val backdropUrl: String?,
        val plot: String?,
        val year: Int?,
        val altTitles: List<String>,
        val seasons: List<Pair<Int, Int>> // (seasonNumber, episodeCount)
    )

    fun isTmdbInput(rawUrl: String): Boolean {
        val t = rawUrl.trim()
        return t.startsWith("{") || t.contains("themoviedb.org/movie/", true) || t.contains("themoviedb.org/tv/", true)
    }

    fun parseTmdbTarget(rawUrl: String): Pair<Int, Boolean>? {
        val trimmed = rawUrl.trim()
        if (trimmed.startsWith("{")) {
            val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            val id = json.optInt("id", 0)
            if (id <= 0) return null
            val type = json.optString("type").lowercase()
            return id to (type != "tv" && type != "series")
        }
        val m = Regex("""themoviedb\.org/(movie|tv)/(\d+)""", RegexOption.IGNORE_CASE).find(trimmed) ?: return null
        val id = m.groupValues[2].toIntOrNull() ?: return null
        return id to m.groupValues[1].equals("movie", ignoreCase = true)
    }

    suspend fun resolveIdentity(rawUrl: String): TmdbIdentity? {
        val (tmdbId, isMovie) = parseTmdbTarget(rawUrl) ?: return null
        val kind = if (isMovie) "movie" else "tv"
        val urls = listOf(
            "$TMDB_API_BASE/$kind/$tmdbId?api_key=$TMDB_API_KEY&language=pt-BR&append_to_response=external_ids,alternative_titles" to null,
            "https://brflix.lat/tmdb-cached/$kind/$tmdbId?language=pt-BR&append_to_response=external_ids,alternative_titles" to "https://brflix.lat/"
        )
        for ((u, ref) in urls) {
            val hdrs = buildMap {
                put("User-Agent", UA)
                put("Accept", "application/json, */*")
                if (ref != null) put("Referer", ref)
            }
            val text = runCatching {
                app.get(u, headers = hdrs, timeout = 10L).text
            }.getOrNull() ?: continue
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val ptTitle = if (isMovie) obj.optString("title").ifBlank { obj.optString("original_title") }.trim()
            else obj.optString("name").ifBlank { obj.optString("original_name") }.trim()
            if (ptTitle.isBlank()) continue
            val origTitle = if (isMovie) obj.optString("original_title").ifBlank { ptTitle }.trim()
            else obj.optString("original_name").ifBlank { ptTitle }.trim()

            val imdbId = obj.optString("imdb_id").ifBlank {
                obj.optJSONObject("external_ids")?.optString("imdb_id").orEmpty()
            }.trim().takeIf { it.startsWith("tt") }

            val poster = obj.optString("poster_path").trim().takeIf { it.isNotEmpty() }?.let { "https://image.tmdb.org/t/p/w500$it" }
            val backdrop = obj.optString("backdrop_path").trim().takeIf { it.isNotEmpty() }?.let { "https://image.tmdb.org/t/p/w1280$it" }
            val plot = obj.optString("overview").trim().takeIf { it.isNotEmpty() }
            val year = (if (isMovie) obj.optString("release_date") else obj.optString("first_air_date")).take(4).toIntOrNull()

            val altTitles = mutableListOf<String>()
            val altObj = obj.optJSONObject("alternative_titles")
            val altArr = altObj?.optJSONArray(if (isMovie) "titles" else "results")
            if (altArr != null) {
                for (i in 0 until altArr.length()) {
                    val item = altArr.optJSONObject(i) ?: continue
                    val iso = item.optString("iso_3166_1").uppercase()
                    if (iso !in setOf("BR", "PT", "US")) continue
                    val t = item.optString("title").trim()
                    if (t.length >= 2 && !t.equals(ptTitle, true) && !t.equals(origTitle, true) &&
                        altTitles.none { it.equals(t, true) }
                    ) {
                        altTitles.add(t)
                    }
                }
            }

            val seasons = mutableListOf<Pair<Int, Int>>()
            val sArr = obj.optJSONArray("seasons")
            if (sArr != null) {
                for (i in 0 until sArr.length()) {
                    val s = sArr.optJSONObject(i) ?: continue
                    val sNum = s.optInt("season_number", 0)
                    val epCnt = s.optInt("episode_count", 0)
                    if (sNum > 0 && epCnt > 0) seasons.add(sNum to epCnt)
                }
            }

            return TmdbIdentity(
                tmdbId = tmdbId,
                imdbId = imdbId,
                isMovie = isMovie,
                title = ptTitle,
                origTitle = origTitle,
                posterUrl = poster,
                backdropUrl = backdrop,
                plot = plot,
                year = year,
                altTitles = altTitles.take(5),
                seasons = seasons
            )
        }
        return null
    }

    suspend fun matchFromSearch(
        meta: TmdbIdentity,
        searchFn: suspend (String) -> List<SearchResponse>
    ): String? {
        val queries = buildList {
            if (meta.title.length >= 2) add(meta.title)
            val base = meta.title.substringBefore(":").substringBefore(" - ").trim()
            if (base.length >= 2 && base !in this) add(base)
            if (meta.origTitle.length >= 2 && this.none { it.equals(meta.origTitle, true) }) add(meta.origTitle)
            for (alt in meta.altTitles) {
                if (this.none { it.equals(alt, true) }) add(alt)
            }
        }
        val targetNorms = buildList {
            normalize(meta.title).takeIf { it.isNotBlank() }?.let { add(it) }
            normalize(meta.origTitle).takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
            meta.altTitles.forEach { normalize(it).takeIf { n -> n.isNotBlank() && n !in this }?.let { add(it) } }
        }
        if (targetNorms.isEmpty()) return null

        var bestUrl: String? = null
        var bestScore = 0.0
        for (q in queries.take(4)) {
            val hits = runCatching { searchFn(q) }.getOrDefault(emptyList())
            for (hit in hits) {
                if (!matchesType(hit.type, hit.url, meta.isMovie)) continue
                val score = scoreCandidate(hit, targetNorms, meta.year)
                if (score > bestScore) {
                    bestScore = score
                    bestUrl = hit.url
                }
            }
            if (bestScore >= 0.92) break
        }
        return if (bestScore >= 0.62) bestUrl else null
    }

    private fun matchesType(type: TvType?, url: String, isMovie: Boolean): Boolean {
        val low = url.lowercase()
        val looksSeries = low.contains("/series/") || low.contains("/serie/") || low.contains("/tvshows/")
        if (type == null) return if (isMovie) !looksSeries else true
        return if (isMovie) {
            (type == TvType.Movie || type == TvType.AnimeMovie || type == TvType.Documentary) && !looksSeries
        } else {
            type == TvType.TvSeries || type == TvType.Anime || type == TvType.Cartoon || type == TvType.OVA
        }
    }

    private fun scoreCandidate(res: SearchResponse, targetNorms: List<String>, targetYear: Int?): Double {
        val candNorm = normalize(res.name)
        if (candNorm.isBlank()) return 0.0
        var best = 0.0
        for (t in targetNorms) {
            val s = similarity(candNorm, t)
            if (s > best) best = s
        }
        val respYear = when (res) {
            is MovieSearchResponse -> res.year
            is TvSeriesSearchResponse -> res.year
            is AnimeSearchResponse -> res.year
            else -> null
        }
        val candYear = extractYear(res.name) ?: respYear ?: extractYear(res.url)
        if (targetYear != null && candYear != null) {
            val diff = abs(targetYear - candYear)
            when {
                diff == 0 -> best += 0.08
                diff == 1 -> best += 0.04
                diff >= 2 -> best -= 0.35
            }
        }
        return best
    }

    private fun extractYear(s: String): Int? = Regex("""\b(19\d{2}|20\d{2})\b""").find(s)?.groupValues?.get(1)?.toIntOrNull()

    private fun normalize(raw: String): String {
        val cleaned = raw
            .replace(Regex("""(?i)\b(dublado|legendado|dual\s*[áa]udio|nacional|assistir|online|hd|4k|completo|filme|s[ée]rie)\b"""), " ")
            .replace(Regex("""\b(19\d{2}|20\d{2})\b"""), " ")
        val decomposed = Normalizer.normalize(cleaned, Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
            .lowercase()
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isBlank() || b.isBlank()) return 0.0
        val ta = a.split(' ').filter { it.isNotBlank() }.toSet()
        val tb = b.split(' ').filter { it.isNotBlank() }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val inter = ta.intersect(tb).size.toDouble()
        val union = ta.union(tb).size.toDouble()
        val jaccard = inter / union
        val containsBoost = if (a.contains(b) || b.contains(a)) 0.15 else 0.0
        return (jaccard + containsBoost).coerceAtMost(0.99)
    }
}
