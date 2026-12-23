package com.superanimes

import com.lagradost.cloudstream3.app
import org.json.JSONObject
import kotlinx.coroutines.CancellationException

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

}
