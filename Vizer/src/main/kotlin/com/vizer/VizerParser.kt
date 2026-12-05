package com.vizer

import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI

internal object VizerParser {
    private const val SITE_URL = "https://vizer.courses"
    private const val TMDB_IMG_BASE = "https://image.tmdb.org/t/p"
    private const val REDIRECT_PATH = "/player/vod-redirect.php"

    data class NativeCard(
        val title: String,
        val url: String,
        val posterUrl: String?,
        val year: Int?,
        val isSeries: Boolean,
        val isAnime: Boolean = false
    )

    data class TmdbItem(
        val id: Int,
        val mediaType: String,
        val title: String,
        val posterUrl: String?,
        val year: Int?,
        val isAnime: Boolean
    )

    data class TmdbEpisode(
        val season: Int,
        val episode: Int,
        val name: String,
        val overview: String?,
        val posterUrl: String?
    )

    data class NativePageInfo(
        val title: String,
        val tmdbId: Int?,
        val posterUrl: String?,
        val seasonNumbers: List<Int>,
        val episodes: List<TmdbEpisode>
    )

    data class ParsedSource(
        val url: String,
        val needsRedirectFollow: Boolean,
        val subtitleUrl: String?,
        val quality: Int = 0
    )

    fun resolveUrl(raw: String?, baseUrl: String = SITE_URL): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        return runCatching {
            val resolved = URI(baseUrl.trimEnd('/') + "/").resolve(trimmed)
            resolved.takeIf { (it.scheme == "http" || it.scheme == "https") && !it.host.isNullOrBlank() }?.toString()
        }.getOrNull()
    }

    fun tmdbImage(path: String?, size: String = "w500"): String? {
        val clean = path?.trim().orEmpty()
        if (clean.isBlank() || clean == "null" || clean.contains("poster-placeholder", true)) return null
        return if (clean.startsWith("http://") || clean.startsWith("https://")) clean else "$TMDB_IMG_BASE/$size$clean"
    }

    fun parseTmdbTarget(rawUrl: String): Pair<Int, Boolean>? {
        val trimmed = rawUrl.trim()
        if (trimmed.startsWith("{")) {
            val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            val tmdbId = json.optInt("id", 0).takeIf { it > 0 }
                ?: json.optInt("tmdbID", 0).takeIf { it > 0 }
                ?: return null
            val rawType = json.optString("type").trim().lowercase()
            val hasPositiveSeason = !json.isNull("season") && json.optInt("season", 0) > 0
            val isMovie = when (rawType) {
                "tv", "series" -> false
                "movie", "filme" -> true
                else -> json.optBoolean("isMovie", !hasPositiveSeason)
            }
            return tmdbId to isMovie
        }
        val tmdbHit = Regex("""themoviedb\.org/(movie|tv)/(\d+)""", RegexOption.IGNORE_CASE).find(trimmed)
        if (tmdbHit != null) {
            val id = tmdbHit.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            return id to tmdbHit.groupValues[1].equals("movie", ignoreCase = true)
        }
        val numericSiteHit = Regex("""/(movie|tv)/(\d+)/?$""", RegexOption.IGNORE_CASE).find(trimmed.substringBefore("?").substringBefore("#"))
        if (numericSiteHit != null) {
            val id = numericSiteHit.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            return id to numericSiteHit.groupValues[1].equals("movie", ignoreCase = true)
        }
        return null
    }

    fun parseLoadData(rawData: String): Triple<String, Int, Pair<Int, Int>?>? {
        val trimmed = rawData.trim()
        if (trimmed.contains("|")) {
            val rawParts = trimmed.split("|")
            val parts = if (rawParts.firstOrNull()?.contains("/play") == true) rawParts.drop(1) else rawParts
            val kind = parts.getOrNull(0)?.trim()?.lowercase() ?: return null
            if (kind != "movie" && kind != "tv") return null
            val tmdbId = parts.getOrNull(1)?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            if (kind == "movie") return Triple("movie", tmdbId, null)
            val s = parts.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 1
            val e = parts.getOrNull(3)?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 1
            return Triple("tv", tmdbId, s to e)
        }
        val (tmdbId, isMovie) = parseTmdbTarget(trimmed) ?: return null
        if (isMovie) return Triple("movie", tmdbId, null)
        val json = runCatching { if (trimmed.startsWith("{")) JSONObject(trimmed) else null }.getOrNull()
        val s = json?.optInt("season", 0)?.takeIf { it > 0 } ?: 1
        val e = json?.optInt("episode", 0)?.takeIf { it > 0 } ?: 1
        return Triple("tv", tmdbId, s to e)
    }

    fun parseNativeCards(html: String, baseUrl: String = SITE_URL, forceAnime: Boolean = false): List<NativeCard> {
        val doc = Jsoup.parse(html, baseUrl)
        return doc.select("a.gPoster[href]").mapNotNull { a ->
            val href = resolveUrl(a.attr("href"), baseUrl) ?: return@mapNotNull null
            if (!href.contains("/movie/") && !href.contains("/tv/")) return@mapNotNull null
            val title = a.selectFirst(".infos span[title]")?.attr("title")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: a.selectFirst(".infos span")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: a.attr("title").trim()
                    .replace(Regex("""^Assistir\s+""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""\s+online$""", RegexOption.IGNORE_CASE), "")
                    .trim()
            if (title.isBlank()) return@mapNotNull null

            val imgRaw = a.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }
            }
            val poster = resolveUrl(imgRaw, baseUrl)
                ?.takeUnless { it.contains("poster-placeholder", ignoreCase = true) }
            val year = a.selectFirst(".b .y")?.text()?.trim()?.toIntOrNull()
            val isSeries = href.contains("/tv/") || a.hasClass("serie")
            NativeCard(
                title = title,
                url = href,
                posterUrl = poster,
                year = year,
                isSeries = isSeries,
                isAnime = forceAnime
            )
        }.distinctBy { it.url }
    }

    fun parseNativePage(html: String, pageUrl: String, seasonNumber: Int = 1): NativePageInfo {
        val doc = Jsoup.parse(html, pageUrl)
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?.replace(Regex("""^Assistir\s+""", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("""\s+Online(?:\s+Gr[aá]tis)?$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
            .orEmpty()
            .ifBlank {
                doc.title()
                    .replace(Regex("""^Assistir\s+""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""\s+Online.*$""", RegexOption.IGNORE_CASE), "")
                    .trim()
            }

        val playerSrc = doc.selectFirst("iframe#mainPlayerIframe, iframe[src*=player/index.php]")?.attr("src").orEmpty()
        val tmdbId = extractTmdbIdFromHtml(playerSrc) ?: extractTmdbIdFromHtml(html)

        val posterFromPlayer = Regex("""[?&]p=([^&"'\s<>]+)""").find(playerSrc.ifBlank { html })?.groupValues?.get(1)?.let { encoded ->
            runCatching { java.net.URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
        }?.takeIf { it.startsWith("http") && !it.contains("poster-placeholder", true) }
        val poster = posterFromPlayer
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.startsWith("http") && !it.contains("poster-placeholder", true) }

        val seasonNumbers = doc.select("#seasons a.item[href]").mapNotNull { a ->
            val fromQuery = Regex("""[?&]s=(\d+)""").find(a.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
            fromQuery ?: a.text().trim().toIntOrNull()
        }.filter { it > 0 }.distinct().sorted()

        val episodes = doc.select("#episodes .item a[href]").mapNotNull { a ->
            val href = a.attr("href")
            val epNum = Regex("""[?&]ep=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val rawName = a.selectFirst(".title")?.text()?.trim().orEmpty()
                .replace(Regex("""^\d+\.\s*"""), "")
                .trim()
                .ifBlank { "Episódio $epNum" }
            val style = a.selectFirst(".img")?.attr("style").orEmpty()
            val epPoster = Regex("""url\(['"]?(https?://[^'")\s]+)['"]?\)""").find(style)?.groupValues?.get(1)
            TmdbEpisode(season = seasonNumber, episode = epNum, name = rawName, overview = null, posterUrl = epPoster)
        }.distinctBy { it.episode }

        return NativePageInfo(
            title = rawTitle,
            tmdbId = tmdbId,
            posterUrl = poster,
            seasonNumbers = seasonNumbers,
            episodes = episodes
        )
    }

    fun extractTmdbIdFromHtml(html: String): Int? {
        val m = Regex("""player/index\.php\?[^"'\s<>]*?\bid=(\d+)""", RegexOption.IGNORE_CASE).find(html) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
    }

    fun parseTmdbList(jsonText: String, forcedMediaType: String? = null): Pair<List<TmdbItem>, Boolean> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList<TmdbItem>() to false
        val page = root.optInt("page", 1)
        val totalPages = root.optInt("total_pages", 1)
        val arr = root.optJSONArray("results") ?: return emptyList<TmdbItem>() to false
        val items = mutableListOf<TmdbItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val mediaType = forcedMediaType ?: obj.optString("media_type").trim().lowercase().ifBlank {
                if (obj.has("title")) "movie" else "tv"
            }
            if (mediaType != "movie" && mediaType != "tv") continue
            val id = obj.optInt("id", 0).takeIf { it > 0 } ?: continue
            val title = obj.optString("title").ifBlank {
                obj.optString("name").ifBlank {
                    obj.optString("original_title").ifBlank { obj.optString("original_name") }
                }
            }.trim()
            if (title.isBlank()) continue
            val year = obj.optString("release_date").ifBlank { obj.optString("first_air_date") }.take(4).toIntOrNull()
            val origLang = obj.optString("original_language").lowercase()
            val genreIds = obj.optJSONArray("genre_ids")
            var hasAnimation = false
            if (genreIds != null) {
                for (g in 0 until genreIds.length()) {
                    if (genreIds.optInt(g) == 16) hasAnimation = true
                }
            }
            items.add(
                TmdbItem(
                    id = id,
                    mediaType = mediaType,
                    title = title,
                    posterUrl = tmdbImage(obj.optString("poster_path"), "w500"),
                    year = year,
                    isAnime = hasAnimation && origLang == "ja"
                )
            )
        }
        return items.distinctBy { "${it.mediaType}:${it.id}" } to (page < totalPages)
    }

    fun parseSeasonEpisodes(jsonText: String, seasonNumber: Int): List<TmdbEpisode> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("episodes") ?: return emptyList()
        val list = mutableListOf<TmdbEpisode>()
        for (i in 0 until arr.length()) {
            val ep = arr.optJSONObject(i) ?: continue
            val num = ep.optInt("episode_number", i + 1)
            val name = ep.optString("name").trim().ifBlank { "Episódio $num" }
            val overview = ep.optString("overview").trim().takeIf { it.isNotBlank() && it != "null" }
            val still = tmdbImage(ep.optString("still_path"), "w500")
            list.add(TmdbEpisode(season = seasonNumber, episode = num, name = name, overview = overview, posterUrl = still))
        }
        return list
    }

    fun extractSourcesToken(html: String): String? {
        val m = Regex("""(?:^|[^\w$])sourcesToken\s*[:=]\s*(["'])((?:\\[\s\S]|(?!\1)[^\\])*)\1""").find(html)
            ?: return null
        return unescapeJs(m.groupValues[2]).trim().takeIf { it.isNotBlank() }
    }

    fun parseSetCookiePairs(setCookieHeader: String?): Map<String, String> {
        if (setCookieHeader.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        // Strip Expires=... values containing commas before splitting combined header values.
        val cleaned = setCookieHeader.replace(Regex("""(?i)\bexpires=[^;]+"""), "")
        val attrNames = setOf("path", "domain", "max-age", "samesite", "httponly", "secure", "expires", "priority")
        for (segment in cleaned.split(Regex("[,;]"))) {
            val trimmed = segment.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val key = trimmed.substring(0, eq).trim()
            if (key.lowercase() in attrNames) continue
            val value = trimmed.substring(eq + 1).trim()
            if (value.isNotEmpty()) result[key] = value
        }
        return result
    }

    fun parseSourcesResponse(jsonText: String, expectedLabel: String, siteUrl: String = SITE_URL): List<ParsedSource> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("sources") ?: return emptyList()
        val targetLabel = expectedLabel.trim().uppercase()
        val out = mutableListOf<ParsedSource>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = obj.optString("type").trim()
            if (!Regex("""^video/mp4\b""", RegexOption.IGNORE_CASE).containsMatchIn(type)) continue
            val label = obj.optString("label").trim().uppercase()
            if (label.isBlank()) continue
            val expectingDub = targetLabel.contains("DUB")
            val expectingLeg = targetLabel.contains("LEG")
            val isExactMatch = label == targetLabel
            val isNonConflictingVariant = when {
                expectingDub -> label.contains("DUB") && !Regex("""\bLEG\b|LEGENDAD""").containsMatchIn(label)
                expectingLeg -> Regex("""\bLEG\b|LEGENDAD""").containsMatchIn(label) && !Regex("""\bDUB\b|DUBLAD""").containsMatchIn(label)
                else -> false
            }
            if (!isExactMatch && !isNonConflictingVariant) continue
            val fileUrl = resolveUrl(obj.optString("file"), siteUrl) ?: continue
            val needsFollow = runCatching { URI(fileUrl).path == REDIRECT_PATH }.getOrDefault(false)
            val subUrl = resolveUrl(obj.optString("subtitle"), siteUrl)
            val quality = inferHeightFromText(label)
            out.add(ParsedSource(url = fileUrl, needsRedirectFollow = needsFollow, subtitleUrl = subUrl, quality = quality))
        }
        return out
    }

    fun inferHeightFromText(raw: String?): Int {
        val lower = raw?.lowercase().orEmpty()
        return when {
            lower.contains("2160") || lower.contains("4k") || lower.contains("uhd") -> 2160
            lower.contains("1440") || lower.contains("2k") -> 1440
            lower.contains("1080") || lower.contains("fhd") -> 1080
            lower.contains("720") -> 720
            lower.contains("480") -> 480
            lower.contains("360") -> 360
            else -> 0
        }
    }

    private fun unescapeJs(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '/', '"', '\'', '\\' -> {
                        sb.append(next)
                        i += 2
                        continue
                    }
                    'u' -> if (i + 5 < raw.length) {
                        val hex = raw.substring(i + 2, i + 6).toIntOrNull(16)
                        if (hex != null) {
                            sb.append(hex.toChar())
                            i += 6
                            continue
                        }
                    }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }
}
