package com.doramasonline

import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.app
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import java.text.Normalizer
import kotlin.math.abs

internal object TmdbBridge {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    data class TmdbIdentity(
        val tmdbId: Int,
        val imdbId: String?,
        val isMovie: Boolean,
        val title: String,
        val origTitle: String,
        val posterUrl: String?,
        val plot: String?,
        val year: Int?,
        val altTitles: List<String>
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
            "https://api.themoviedb.org/3/$kind/$tmdbId?api_key=e6333b32409e02a4a6eba6fb7ff866bb&language=pt-BR&append_to_response=external_ids,alternative_titles" to "https://www.themoviedb.org/",
            "https://brflix.lat/tmdb-cached/$kind/$tmdbId?language=pt-BR&append_to_response=external_ids,alternative_titles" to "https://brflix.lat/"
        )
        for ((u, ref) in urls) {
            val text = try {
                app.get(u, headers = mapOf("User-Agent" to UA, "Accept" to "application/json", "Referer" to ref), timeout = 8L).text
            } catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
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
            val plot = obj.optString("overview").trim().takeIf { it.isNotEmpty() }
            val year = (if (isMovie) obj.optString("release_date") else obj.optString("first_air_date")).take(4).toIntOrNull()

            val altTitles = mutableListOf<String>()
            val altArr = obj.optJSONObject("alternative_titles")?.optJSONArray(if (isMovie) "titles" else "results")
            if (altArr != null) {
                for (i in 0 until altArr.length()) {
                    val item = altArr.optJSONObject(i) ?: continue
                    if (item.optString("iso_3166_1").uppercase() !in setOf("BR", "PT", "US")) continue
                    val t = item.optString("title").trim()
                    if (t.length >= 2 && !t.equals(ptTitle, true) && !t.equals(origTitle, true) &&
                        altTitles.none { it.equals(t, true) }
                    ) {
                        altTitles.add(t)
                    }
                }
            }
            return TmdbIdentity(tmdbId, imdbId, isMovie, ptTitle, origTitle, poster, plot, year, altTitles.take(4))
        }
        return null
    }

    suspend fun rankCandidates(
        meta: TmdbIdentity,
        searchFn: suspend (String) -> List<SearchResponse>
    ): List<SearchResponse> {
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
        val scored = LinkedHashMap<String, Pair<Double, SearchResponse>>()
        // WordPress treats punctuation in TMDB aliases literally (e.g. Picturelogue's ~...~).
        for (q in DoramasParser.searchQueries(queries)) {
            val hits = try { searchFn(q) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            for (hit in hits) {
                val s = scoreCandidate(hit, targetNorms, meta.year)
                val prev = scored[hit.url]
                if (prev == null || s > prev.first) scored[hit.url] = s to hit
            }
            if (scored.values.any { it.first >= 0.92 }) break
        }
        return scored.values
            .filter { it.first >= 0.55 }
            .sortedByDescending { it.first }
            .map { it.second }
            .take(4)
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
            else -> null
        }
        val candYear = Regex("""\b(19\d{2}|20\d{2})\b""").find(res.name)?.groupValues?.get(1)?.toIntOrNull() ?: respYear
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

    private fun normalize(raw: String): String {
        val cleaned = raw
            .replace(Regex("""(?i)\b(dublado|legendado|dual\s*[áa]udio|nacional|assistir|online|hd|4k|completo)\b"""), " ")
            .replace(Regex("""\b(19\d{2}|20\d{2})\b"""), " ")
        return Normalizer.normalize(cleaned, Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
            .lowercase()
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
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
        val boost = if (a.contains(b) || b.contains(a)) 0.15 else 0.0
        return (inter / union + boost).coerceAtMost(0.99)
    }
}
