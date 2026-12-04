package com.seekee

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.text.Normalizer

// Page/episode/variant contract ported from nathanael540/brunosoares9 src/seekee/extractor.js (GPL-3.0).
internal object SeekeeParser {
    data class Discovery(val title: String, val url: String, val poster: String?, val year: Int?)
    fun discovery(json: String, movie: Boolean): List<Discovery> = objects(JSONObject(json).optJSONArray("results")).mapNotNull { item ->
        val id = item.optInt("id").takeIf { it > 0 } ?: return@mapNotNull null
        val title = item.optString(if (movie) "title" else "name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        Discovery(title, "https://www.themoviedb.org/${if (movie) "movie" else "tv"}/$id",
            item.optString("poster_path").takeIf { it.startsWith('/') }?.let { "https://image.tmdb.org/t/p/w500$it" },
            item.optString(if (movie) "release_date" else "first_air_date").take(4).toIntOrNull())
    }
    data class Source(val url: String, val quality: Int)
    data class Subtitle(val language: String, val url: String)
    fun normalizedTitle(value: String): String = Normalizer.normalize(value.replace(Regex("^\\s*\\[[^]]*]\\s*"), "").replace(Regex("\\s*(Temporada|Season)\\s*\\d+\\s*$", RegexOption.IGNORE_CASE), ""), Normalizer.Form.NFD)
        .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").lowercase().replace(Regex("[^a-z0-9]"), "")
    fun objects(array: JSONArray?): List<JSONObject> = if (array == null) emptyList() else (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    fun page(html: String): JSONObject {
        val script = Jsoup.parse(html).selectFirst("script#__NEXT_DATA__") ?: error("Página sem __NEXT_DATA__")
        val page = JSONObject(script.data()).getJSONObject("props").getJSONObject("pageProps")
        require(page.optString("websiteParam").isNotBlank()) { "Página sem título" }
        return page
    }
    fun episode(page: JSONObject, number: Int): JSONObject? {
        if (page.optInt("currentEpisodeNumber", -1) != number) return null
        return objects(page.optJSONArray("episodeVo")).firstOrNull { it.optInt("seriesNo", -1) == number }
    }
    fun movieEpisode(page: JSONObject): JSONObject? = page.optJSONArray("episodeVo")?.optJSONObject(0)
    fun season(page: JSONObject): Int? = page.optInt("seriesNo").takeIf { it > 0 }
        ?: objects(page.optJSONArray("seasons")).firstOrNull { it.optString("websiteParam") == page.optString("websiteParam") }?.optInt("seriesNo")?.takeIf { it > 0 }
    fun quality(code: String): Int = when (code) { "GROOT_HD" -> 1080; "GROOT_SD" -> 720; "GROOT_LD" -> 540; "GROOT_FD" -> 360; else -> 0 }
    fun language(page: JSONObject, episode: JSONObject): String {
        val code = page.optString("audioLanguageCode").takeUnless { it == "null" }.orEmpty()
        if (code == "pt" || code.equals("pt_BR", true) || code.equals("pt-br", true)) {
            return if (Regex("portugu[eê]s[\\s-]*(?:pt|portugal)\\b", RegexOption.IGNORE_CASE).containsMatchIn(page.optString("languageName"))) "Português (Portugal)" else "Português (Brasil)"
        }
        if (objects(episode.optJSONArray("subtitlingList")).any { Regex("^(pt|pob)([_-]|$)", RegexOption.IGNORE_CASE).containsMatchIn(it.optString("languageAbbr")) }) return "Legendado"
        return "${if (page.optString("dubMode") == "1") "Áudio" else "Original"} (${code.ifBlank { "idioma não informado" }})"
    }
    fun sources(page: JSONObject): List<Source> = objects(page.optJSONArray("mediaInfoList")).mapNotNull {
        val url = it.optString("mediaUrl")
        if (url.startsWith("https://") || url.startsWith("http://")) Source(url, quality(it.optString("currentDefinition"))) else null
    }.distinctBy { it.url }
    fun subtitles(episode: JSONObject): List<Subtitle> = objects(episode.optJSONArray("subtitlingList")).mapNotNull {
        val url = it.optString("subtitlingUrl")
        if (url.startsWith("https://") || url.startsWith("http://")) Subtitle(it.optString("language").ifBlank { it.optString("languageAbbr") }, url) else null
    }
    fun variants(page: JSONObject): List<JSONObject> {
        val options = (listOf(page) + objects(page.optJSONArray("dubbingList"))).filter { it.optString("websiteParam").isNotBlank() }
        val portuguese = options.filter { it.optString("audioLanguageCode").lowercase() in listOf("pt", "pt_br", "pt-br") }
        val br = portuguese.firstOrNull { language(it, JSONObject()) == "Português (Brasil)" } ?: portuguese.firstOrNull()
        val original = options.firstOrNull { it.optString("dubMode") == "0" && it.optString("audioLanguageCode") != "pt" }
        return (listOfNotNull(br, original).ifEmpty { listOf(page) }).distinctBy { it.optString("websiteParam") }
    }
}
