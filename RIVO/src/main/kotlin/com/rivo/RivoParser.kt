package com.rivo

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer

internal object RivoParser {
    private const val API_BASE = "https://f.rivo.st"
    private const val TMDB_IMG_BASE = "https://image.tmdb.org/t/p"
    private val EXCLUDED_SERVER_IDS = setOf("4")

    data class Server(val id: String, val label: String)

    data class CatalogItem(
        val id: Int,
        val mediaType: String,
        val title: String,
        val posterUrl: String?,
        val backdropUrl: String?,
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

    data class RivoMeta(
        val title: String,
        val year: Int?,
        val posterUrl: String?,
        val backdropUrl: String?,
        val seasons: Map<Int, Int>
    )

    data class RawSource(
        val url: String,
        val kind: String,
        val rawQuality: String,
        val serverLabel: String,
        val languageHint: String?
    )

    data class SubtitleEntry(
        val url: String,
        val label: String,
        val priority: Int,
        val formatPriority: Int = 0
    )

    data class SourcePayload(
        val sources: List<RawSource>,
        val subtitles: List<SubtitleEntry>
    )

    data class HlsInspection(
        val maxHeight: Int,
        val audioTag: String?
    )

    fun tmdbImage(path: String?, size: String = "w500"): String? {
        val clean = path?.trim().orEmpty()
        if (clean.isBlank() || clean == "null") return null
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
        val pathMatch = Regex("""/(movie|tv|filme|serie)/(\d+)""", RegexOption.IGNORE_CASE).find(trimmed) ?: return null
        val tmdbId = pathMatch.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val kind = pathMatch.groupValues[1].lowercase()
        return tmdbId to (kind == "movie" || kind == "filme")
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
            val season = parts.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 1
            val episode = parts.getOrNull(3)?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 1
            return Triple("tv", tmdbId, season to episode)
        }
        val (tmdbId, isMovie) = parseTmdbTarget(trimmed) ?: return null
        if (isMovie) return Triple("movie", tmdbId, null)
        val json = runCatching { if (trimmed.startsWith("{")) JSONObject(trimmed) else null }.getOrNull()
        val s = json?.optInt("season", 0)?.takeIf { it > 0 } ?: 1
        val e = json?.optInt("episode", 0)?.takeIf { it > 0 } ?: 1
        return Triple("tv", tmdbId, s to e)
    }

    fun parseTmdbList(jsonText: String, forcedMediaType: String? = null): Pair<List<CatalogItem>, Boolean> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList<CatalogItem>() to false
        val page = root.optInt("page", 1)
        val totalPages = root.optInt("total_pages", 1)
        val arr = root.optJSONArray("results") ?: return emptyList<CatalogItem>() to false
        val items = mutableListOf<CatalogItem>()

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
            val date = obj.optString("release_date").ifBlank { obj.optString("first_air_date") }
            val year = date.take(4).toIntOrNull()
            val origLang = obj.optString("original_language").lowercase()
            val genreIds = obj.optJSONArray("genre_ids")
            var hasAnimation = false
            if (genreIds != null) {
                for (g in 0 until genreIds.length()) {
                    if (genreIds.optInt(g) == 16) hasAnimation = true
                }
            }
            items.add(
                CatalogItem(
                    id = id,
                    mediaType = mediaType,
                    title = title,
                    posterUrl = tmdbImage(obj.optString("poster_path"), "w500"),
                    backdropUrl = tmdbImage(obj.optString("backdrop_path"), "w1280"),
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

    fun parseMetaResponse(jsonText: String): RivoMeta? {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val title = root.optString("title").trim().ifBlank { return null }
        val year = root.optString("year").trim().take(4).toIntOrNull()
            ?: root.optInt("year", 0).takeIf { it > 1800 }
        val poster = root.optString("poster").trim().takeIf { it.startsWith("http") }
        val backdrop = root.optString("backdrop").trim().takeIf { it.startsWith("http") }
        val seasonsObj = root.optJSONObject("seasons")
        val seasons = sortedMapOf<Int, Int>()
        if (seasonsObj != null) {
            val keys = seasonsObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val sNum = key.trim().toIntOrNull()?.takeIf { it > 0 } ?: continue
                val epCount = seasonsObj.optInt(key, 0).takeIf { it > 0 } ?: continue
                seasons[sNum] = epCount
            }
        }
        return RivoMeta(title = title, year = year, posterUrl = poster, backdropUrl = backdrop, seasons = seasons)
    }

    fun parseServers(jsonText: String): List<Server> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("servers") ?: return emptyList()
        val list = mutableListOf<Server>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val label = obj.optString("label").trim()
            if (id.isBlank() || label.isBlank() || id in EXCLUDED_SERVER_IDS) continue
            list.add(Server(id = id, label = label))
        }
        return list
    }

    fun parseSourceResponse(jsonText: String, defaultServerLabel: String, baseUrl: String = API_BASE): SourcePayload {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return SourcePayload(emptyList(), emptyList())
        val sources = mutableListOf<RawSource>()
        val srcArr = root.optJSONArray("sources")
        if (srcArr != null) {
            for (i in 0 until srcArr.length()) {
                val obj = srcArr.optJSONObject(i) ?: continue
                val kind = obj.optString("kind").trim().lowercase()
                if (kind != "hls" && kind != "mp4") continue
                val url = obj.optString("url").trim()
                if (!isHttpUrl(url)) continue
                val rawQuality = obj.optString("quality").trim()
                val subProvider = obj.optString("subProvider").trim().ifBlank { defaultServerLabel }
                val langHint = languageFromQuality(rawQuality)
                sources.add(
                    RawSource(
                        url = url,
                        kind = kind,
                        rawQuality = rawQuality,
                        serverLabel = subProvider,
                        languageHint = langHint
                    )
                )
            }
        }

        val subtitles = mutableListOf<SubtitleEntry>()
        val subArr = root.optJSONArray("subtitles")
        val seenSubUrls = HashSet<String>()
        if (subArr != null) {
            val cleanBase = baseUrl.trimEnd('/')
            for (i in 0 until subArr.length()) {
                val obj = subArr.optJSONObject(i) ?: continue
                val rawUrl = obj.optString("url").trim()
                if (!isHttpUrl(rawUrl)) continue
                val label = obj.optString("label").trim().ifBlank {
                    obj.optString("lang").trim().uppercase()
                }
                if (label.isBlank()) continue
                val isDirect = obj.optBoolean("direct", false)
                val finalUrl = if (isDirect) {
                    rawUrl
                } else {
                    "$cleanBase/api/subtitle?url=${URLEncoder.encode(rawUrl, "UTF-8")}"
                }
                if (!seenSubUrls.add(finalUrl)) continue
                val langCode = obj.optString("lang").trim().lowercase()
                val (normLabel, priority) = normalizeSubtitleLabel(langCode, label)
                val fmtPriority = if (rawUrl.contains("format=sub", ignoreCase = true) || rawUrl.endsWith(".sub", ignoreCase = true)) 1 else 0
                subtitles.add(SubtitleEntry(url = finalUrl, label = normLabel, priority = priority, formatPriority = fmtPriority))
            }
        }

        return SourcePayload(
            sources = sources.distinctBy { it.url },
            subtitles = subtitles.sortedWith(
                compareBy<SubtitleEntry> { it.priority }
                    .thenBy { it.formatPriority }
                    .thenBy { it.label }
            )
        )
    }

    private fun normalizeSubtitleLabel(lang: String, rawLabel: String): Pair<String, Int> {
        val low = "${normalizeText(lang)} ${normalizeText(rawLabel)}".trim()
        return when {
            lang == "pb" || lang == "pt-br" || lang == "pt_br" || lang == "pob" ||
                low.contains("brazil") || low.contains("brasil") || low.contains("(br)") ->
                "Português (Brasil)" to 0
            lang == "pt" || lang == "por" || low.startsWith("portuguese") || low.startsWith("portugues") ->
                "Português" to 1
            lang == "en" || lang == "eng" || low.startsWith("english") ->
                "Inglês" to 2
            lang == "es" || lang == "spa" || low.startsWith("spanish") ->
                "Espanhol" to 3
            else -> rawLabel to 10
        }
    }

    fun languageFromQuality(quality: String?): String? {
        if (quality.isNullOrBlank()) return null
        val match = Regex("""\(([^()]*)\)\s*$""").find(quality.trim()) ?: return null
        var text = normalizeText(match.groupValues[1])
        if (text == "br" || text == "brasil" || text == "brazil") {
            val prefix = normalizeText(quality.trim().substring(0, match.range.first))
            text = "$prefix $text".trim()
        }
        val hasPt = Regex("""\b(?:portuguese|portugues)\b""").containsMatchIn(text)
        if (hasPt) {
            val hasBr = Regex("""\b(?:brazil|brazilian|brasil|brasileiro|brasileira|br)\b""").containsMatchIn(text)
            val hasSub = Regex("""\b(?:sub|subs|subtitled|subtitles?|legendado|legendada|legendas?)\b""").containsMatchIn(text)
            return when {
                hasBr && hasSub -> "Legendado"
                hasBr -> "Dublado"
                hasSub -> "Legendado (PT-PT)"
                else -> "Dublado (PT-PT)"
            }
        }
        val hasDualAudio = Regex("""\bdual\s*audio\b""").containsMatchIn(text)
        if (hasDualAudio) return "Dual Áudio"
        val hasForeign = Regex(
            """\b(?:english|ingles|spanish|espanhol|espanol|latino|castellano|french|frances|german|alemao|italian|italiano|japanese|japones|korean|coreano|chinese|chines|mandarim|turkish|turco|arabic|arabe|hindi|bengali|tamil|telugu|tagalog|indonesian|indonesio|kurdish|kurdo|ukr|ukrainian|ucraniano|russian|russo|dutch|holandes|polish|polones|swedish|sueco|danish|dinamarques|norwegian|noruegues|finnish|finlandes|greek|grego|hebrew|hebraico|czech|tcheco|hungarian|hungaro|romanian|romeno|persian|persa|thai|tailandes|vietnamese|vietnamita)\b"""
        ).containsMatchIn(text)
        return if (hasForeign) "Original / Estrangeiro" else null
    }

    fun inspectHlsManifest(manifestText: String, sourceUrl: String): HlsInspection? {
        val trimmed = manifestText.trimStart()
        if (!trimmed.startsWith("#EXTM3U")) return null

        var maxHeight = 0
        for (line in trimmed.lineSequence()) {
            val clean = line.trim()
            if (clean.startsWith("#EXT-X-STREAM-INF:")) {
                val resH = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
                    .find(clean)?.groupValues?.get(1)?.toIntOrNull()
                if (resH != null && resH > maxHeight) maxHeight = resH
                val nameH = Regex("""NAME="(\d{3,4})p""", RegexOption.IGNORE_CASE)
                    .find(clean)?.groupValues?.get(1)?.toIntOrNull()
                if (nameH != null && nameH > maxHeight) maxHeight = nameH
            }
        }
        if (maxHeight == 0) {
            maxHeight = inferHeightFromProxyParam(sourceUrl) ?: 0
        }

        var hasPt = false
        var hasEn = false
        var hasOther = false
        for (line in trimmed.lineSequence()) {
            val clean = line.trim()
            if (!clean.startsWith("#EXT-X-MEDIA:") || !clean.contains("TYPE=AUDIO", ignoreCase = true)) continue
            val nameVal = Regex("""NAME="([^"]+)"""").find(clean)?.groupValues?.get(1).orEmpty()
            val langVal = Regex("""LANGUAGE="([^"]+)"""").find(clean)?.groupValues?.get(1).orEmpty()
            val norm = normalizeText("$langVal $nameVal")
            if (norm.contains("commentary")) continue
            val isPt = Regex("""\b(pt|por|pb|pob|portuguese|portugues|brazilian|brasil|dublado)\b""").containsMatchIn(norm)
            val isEn = Regex("""\b(en|eng|english|ingles|original)\b""").containsMatchIn(norm)
            if (isPt) hasPt = true
            else if (isEn) hasEn = true
            else if (norm.isNotBlank()) hasOther = true
        }

        val audioTag = when {
            hasPt && (hasEn || hasOther) -> "Dual Áudio (PT/EN)"
            hasPt -> "Dublado (PT)"
            hasEn || hasOther -> "Original (Leg)"
            else -> null
        }

        return HlsInspection(maxHeight = maxHeight, audioTag = audioTag)
    }

    fun inferHeightFromProxyParam(url: String): Int? {
        val query = url.substringAfter("?", "").ifBlank { return null }
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq)
            if (k != "u") continue
            val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrNull() ?: continue
            val decoded = decodeBase64Utf8(v) ?: continue
            val h = Regex("""(\d{3,4})p(?:\.m3u8|$|/)""", RegexOption.IGNORE_CASE).find(decoded)?.groupValues?.get(1)?.toIntOrNull()
            if (h != null && h in 240..4320) return h
        }
        return inferHeightFromText(url)
    }

    private fun decodeBase64Utf8(input: String): String? {
        val clean = input.trim().replace('-', '+').replace('_', '/')
        if (clean.isEmpty()) return null
        val out = ByteArray((clean.length * 3) / 4 + 3)
        var outLen = 0
        var acc = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in 'a'..'z' -> ch.code - 'a'.code + 26
                in '0'..'9' -> ch.code - '0'.code + 52
                '+' -> 62
                '/' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[outLen++] = ((acc ushr bits) and 0xFF).toByte()
            }
        }
        return String(out, 0, outLen, Charsets.UTF_8)
    }

    fun inferHeightFromText(raw: String?): Int? {
        val lower = raw?.lowercase().orEmpty()
        return when {
            lower.contains("2160") || lower.contains("4k") || lower.contains("uhd") -> 2160
            lower.contains("1440") || lower.contains("2k") -> 1440
            lower.contains("1080") || lower.contains("fhd") || lower.contains("full hd") || lower.contains("fullhd") -> 1080
            lower.contains("900") -> 900
            lower.contains("720") -> 720
            lower.contains("540") -> 540
            lower.contains("480") -> 480
            lower.contains("360") -> 360
            else -> null
        }
    }

    fun serverPriority(serverLabel: String): Int {
        return when (serverLabel.trim().lowercase()) {
            "phoenix" -> 0
            "kraken" -> 1
            "oracle" -> 3
            else -> 2
        }
    }

    fun formatStreamName(serverLabel: String, audioTag: String?, height: Int): String {
        val qualityBadge = when {
            height >= 2160 -> "4K"
            height > 0 -> "${height}p"
            else -> null
        }
        return listOfNotNull("RIVO", serverLabel.takeIf { it.isNotBlank() }, audioTag?.takeIf { it.isNotBlank() }, qualityBadge)
            .joinToString(" • ")
    }

    private fun isHttpUrl(value: String): Boolean {
        return runCatching {
            val uri = URI(value.trim())
            (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    private fun normalizeText(value: String): String {
        return Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("""\p{InCombiningDiacriticalMarks}+"""), "")
            .lowercase()
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
    }
}
