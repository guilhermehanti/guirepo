package com.vilibazmioarchive

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

@CloudstreamPlugin
class VilibazmioArchivePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VilibazmioArchive())
    }
}

class VilibazmioArchive : MainAPI() {
    override var mainUrl = "https://archive.org"
    override var name = "Vilibazmio Archive"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = true
    override val usesWebView = false
    override val supportedTypes = setOf(TvType.Movie)

    companion object {
        private const val SHEET_HTML_URL =
            "https://docs.google.com/spreadsheets/d/1feZ2FLcP7QGUhzy6pgrwyhSBDViXHk5h/htmlview/sheet?headers=true&gid=1446593859"
        private const val SHEET_CSV_URL =
            "https://docs.google.com/spreadsheets/d/1feZ2FLcP7QGUhzy6pgrwyhSBDViXHk5h/export?format=csv&gid=1446593859"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val CACHE_TTL_MS = 30L * 60L * 1000L // 30 minutos
        private const val LIGHT_STREAM_MAX_GB = 8.0
        private const val PAGE_SIZE = 40

        private val DEFAULT_HEADERS = mapOf(
            "User-Agent" to UA,
            "Accept" to "*/*"
        )

        private val BRAZILIAN_DIRECTORS = setOf(
            "glauber rocha",
            "nelson pereira dos santos",
            "eduardo coutinho",
            "joaquim pedro de andrade",
            "adirley queiros",
            "affonso uchoa",
            "rogerio sganzerla",
            "carlos reichenbach",
            "julio bressane",
            "walter salles",
            "kleber mendonca filho",
            "hector babenco",
            "jose mojica marins",
            "ruy guerra",
            "leon hirszman",
            "paulo cesar saraceni",
            "cacá diegues",
            "caca diegues",
            "carlos diegues",
            "fernando meirelles",
            "karim ainouz",
            "andrea tonacci",
            "ozualdo candeias",
            "humberto mauro",
            "mario peixoto",
            "anselmo duarte",
            "arthur omar",
            "helena ignez",
            "joao pedro rodrigues",
            "gabriel mascaro",
            "adolfo celi"
        )

        private val WORLD_MASTERS = setOf(
            "akira kurosawa",
            "ingmar bergman",
            "andrei tarkovsky",
            "john ford",
            "kenji mizoguchi",
            "yasujiro ozu",
            "abbas kiarostami",
            "jean-luc godard",
            "michelangelo antonioni",
            "bela tarr",
            "hou hsiao-hsien",
            "agnes varda",
            "wim wenders",
            "federico fellini",
            "alfred hitchcock",
            "stanley kubrick",
            "david lynch",
            "wong kar-wai",
            "edward yang",
            "robert bresson",
            "luis bunuel",
            "sidney lumet",
            "aleksandr sokurov",
            "nobuhiko obayashi",
            "apichatpong weerasethakul",
            "krzysztof kieslowski",
            "sergei parajanov"
        )

        private val cacheMutex = Mutex()
        @Volatile
        private var cachedCatalog: List<FilmEntry> = emptyList()
        @Volatile
        private var cacheTimestamp: Long = 0L
    }

    data class FilmVersion(
        val rawName: String,
        val archiveId: String,
        val sizeGb: Double?
    )

    data class FilmEntry(
        val key: String,
        val title: String,
        val normalizedTitle: String,
        val director: String,
        val normalizedDirector: String,
        val year: Int?,
        val minSizeGb: Double?,
        val hasEnSubs: Boolean,
        val versions: List<FilmVersion>
    ) {
        val primaryArchiveId: String get() = versions.first().archiveId
        val posterUrl: String get() = "https://archive.org/services/img/$primaryArchiveId"
        val canonicalUrl: String
            get() {
                val ids = versions.joinToString(",") { it.archiveId }
                return "https://archive.org/details/$primaryArchiveId#vilibazmio=$ids"
            }
    }

    override val mainPage = mainPageOf(
        "cat:favorites" to "Vilibazmio favorite films",
        "cat:light" to "Streaming Leve (Até 8 GB)",
        "cat:br" to "Cinema Brasileiro Cult",
        "cat:masters" to "Grandes Mestres do Cinema",
        "cat:classics" to "Clássicos (Antes de 1970)",
        "cat:70s80s" to "Anos 70 & 80",
        "cat:90s2000s" to "Anos 90 & 2000",
        "cat:recent" to "Contemporâneos (2010+)",
        "cat:all" to "Catálogo Completo (A–Z)"
    )

    private fun stripDiacritics(input: String): String =
        Normalizer.normalize(input, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")

    private fun normalize(input: String): String =
        stripDiacritics(input)
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    private fun cleanFilmTitle(raw: String, year: Int?): String {
        var s = raw.trim()
        // Detect scene-style dot-separated names (e.g. Wings.of.Desire.1987.2160p.BluRay.REMUX...)
        val dotCount = s.count { it == '.' }
        val spaceCount = s.count { it == ' ' }
        if (dotCount >= 3 && spaceCount <= 1) {
            s = s.replace('.', ' ')
        }

        // Remove year in parentheses or bare year followed by release tags
        if (year != null) {
            s = s.replace(Regex("""\s*\(\s*$year\s*\).*$"""), "")
            s = s.replace(Regex("""\s+$year\s+(?:\d{3,4}p|BluRay|REMUX|WEB[- ]?DL|HDTV|DVB|DVDRip|BDRip|Criterion|AVC|HEVC|H\.?264|H\.?265|x264|x265|DTS).*$""", RegexOption.IGNORE_CASE), "")
            s = s.replace(Regex("""\s+$year\s*$"""), "")
        }

        // Remove trailing (YYYY) and quality/release suffixes
        s = s.replace(Regex("""\s*\(\s*(?:18|19|20)\d{2}\s*\).*$"""), "")
        s = s.replace(
            Regex(
                """\s+(?:Blu[- ]?Ray|REMUX|WEB[- ]?DL|WEBRip|DVDRip|BDRip|HDTV|DVB|Criterion|2160p|1080p|1040p|720p|576p|480p|368p|360p|4K|UHD|HEVC|AVC|H\.?264|H\.?265|x264|x265|DTS[- ]?HD|TrueHD|FLAC|AAC|MP2).*$""",
                RegexOption.IGNORE_CASE
            ),
            ""
        )

        return s.replace(Regex("\\s+"), " ").trim().ifBlank { raw.trim() }
    }

    private fun parseCsvRows(csvText: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = csvText.length

        while (i < n) {
            val c = csvText[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && csvText[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(cell.toString())
                        cell.clear()
                    }
                    '\r' -> {
                        // ignore CR, handle on LF
                    }
                    '\n' -> {
                        currentRow.add(cell.toString())
                        cell.clear()
                        rows.add(currentRow.toList())
                        currentRow.clear()
                    }
                    else -> cell.append(c)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(cell.toString())
            rows.add(currentRow.toList())
        }
        return rows
    }

    private suspend fun fetchSheetRows(): List<List<String>> {
        // 1. Primário: htmlview/sheet via CDN do Google (não sofre HTTP 429)
        try {
            val doc = app.get(SHEET_HTML_URL, headers = DEFAULT_HEADERS, timeout = 25L).document
            val rows = mutableListOf<List<String>>()
            for (tr in doc.select("tr")) {
                val tds = tr.select("td")
                if (tds.size < 6) continue
                val cols = MutableList(6) { idx -> tds[idx].text().trim() }
                if (!cols[5].contains("archive.org/", ignoreCase = true)) {
                    val href = tds[5].selectFirst("a[href]")?.attr("href").orEmpty()
                    val m = Regex("""archive\.org/(?:details|download)/([^/?#&"]+)""", RegexOption.IGNORE_CASE).find(href)
                    if (m != null) cols[5] = "https://archive.org/details/${m.groupValues[1]}"
                }
                rows.add(cols)
            }
            if (rows.size > 50) return rows
        } catch (_: Exception) {
        }

        // 2. Fallback: CSV direto
        return try {
            val csvText = app.get(SHEET_CSV_URL, headers = DEFAULT_HEADERS, timeout = 20L).text
            parseCsvRows(csvText)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun getCatalog(forceRefresh: Boolean = false): List<FilmEntry> {
        val now = System.currentTimeMillis()
        val current = cachedCatalog
        if (!forceRefresh && current.isNotEmpty() && (now - cacheTimestamp) < CACHE_TTL_MS) {
            return current
        }

        return cacheMutex.withLock {
            val recheckNow = System.currentTimeMillis()
            if (!forceRefresh && cachedCatalog.isNotEmpty() && (recheckNow - cacheTimestamp) < CACHE_TTL_MS) {
                return@withLock cachedCatalog
            }

            val parsedRows = fetchSheetRows()
            val headerIdx = parsedRows.indexOfFirst { row ->
                row.size >= 6 &&
                    row[0].trim().equals("Film Name", ignoreCase = true) &&
                    row[5].trim().contains("Archive", ignoreCase = true)
            }

            data class RawRow(
                val rawName: String,
                val cleanTitle: String,
                val normTitle: String,
                val director: String,
                val year: Int?,
                val sizeGb: Double?,
                val hasEnSubs: Boolean,
                val archiveId: String
            )

            val grouped = linkedMapOf<String, MutableList<RawRow>>()

            if (headerIdx >= 0) {
                for (idx in (headerIdx + 1) until parsedRows.size) {
                    val cols = parsedRows[idx]
                    if (cols.size < 6) continue
                    val rawName = cols[0].trim()
                    val director = cols[1].trim()
                    val year = cols[2].trim().toIntOrNull()?.takeIf { it in 1880..2100 }
                    val sizeGb = cols[3].trim().replace(',', '.').toDoubleOrNull()
                    val enSubs = cols[4].trim().equals("yes", ignoreCase = true) ||
                        cols[4].trim().equals("sim", ignoreCase = true)
                    val link = cols[5].trim()

                    val archiveId = Regex("""archive\.org/(?:details|download)/([^/?#]+)""", RegexOption.IGNORE_CASE)
                        .find(link)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
                        ?: continue
                    if (rawName.isBlank()) continue

                    val cleanTitle = cleanFilmTitle(rawName, year)
                    val normTitle = normalize(cleanTitle)
                    if (normTitle.isBlank()) continue

                    val groupKey = "$normTitle|${year ?: 0}"
                    grouped.getOrPut(groupKey) { mutableListOf() }.add(
                        RawRow(
                            rawName = rawName,
                            cleanTitle = cleanTitle,
                            normTitle = normTitle,
                            director = director,
                            year = year,
                            sizeGb = sizeGb,
                            hasEnSubs = enSubs,
                            archiveId = archiveId
                        )
                    )
                }
            }

            // Integra os filmes extras do ranking Vilibazmio Favorite Films verificados no Internet Archive
            for (extra in VilibazmioFavorites.EXTRA_ARCHIVE_FILMS) {
                val nt = normalize(extra.title)
                if (nt.isBlank()) continue
                val groupKey = "$nt|${extra.year ?: 0}"
                val bucket = grouped.getOrPut(groupKey) { mutableListOf() }
                if (bucket.none { it.archiveId.equals(extra.archiveId, ignoreCase = true) }) {
                    bucket.add(
                        RawRow(
                            rawName = extra.title,
                            cleanTitle = extra.title,
                            normTitle = nt,
                            director = extra.director,
                            year = extra.year,
                            sizeGb = extra.sizeGb,
                            hasEnSubs = true,
                            archiveId = extra.archiveId
                        )
                    )
                }
            }

            val entries = grouped.map { (key, list) ->
                // Prefer lighter version first as primary poster/default, keep all unique archive IDs
                val sortedVersions = list
                    .distinctBy { it.archiveId }
                    .sortedBy { it.sizeGb ?: Double.MAX_VALUE }
                val first = sortedVersions.first()
                val director = list.firstOrNull { it.director.isNotBlank() }?.director.orEmpty()
                val minSize = sortedVersions.mapNotNull { it.sizeGb }.minOrNull()
                val hasSubs = list.any { it.hasEnSubs }

                FilmEntry(
                    key = key,
                    title = first.cleanTitle,
                    normalizedTitle = first.normTitle,
                    director = director,
                    normalizedDirector = normalize(director),
                    year = first.year,
                    minSizeGb = minSize,
                    hasEnSubs = hasSubs,
                    versions = sortedVersions.map {
                        FilmVersion(it.rawName, it.archiveId, it.sizeGb)
                    }
                )
            }

            if (entries.isNotEmpty()) {
                cachedCatalog = entries
                cacheTimestamp = System.currentTimeMillis()
            }
            cachedCatalog
        }
    }

    private fun FilmEntry.toSearchResponse(): MovieSearchResponse {
        val displayTitle = if (year != null) "$title ($year)" else title
        return newMovieSearchResponse(displayTitle, canonicalUrl, TvType.Movie) {
            this.posterUrl = this@toSearchResponse.posterUrl
            this.year = this@toSearchResponse.year
        }
    }

    private fun matchesDirectorSet(entry: FilmEntry, targetSet: Set<String>): Boolean {
        if (entry.normalizedDirector.isBlank()) return false
        return targetSet.any { target ->
            entry.normalizedDirector.contains(target)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val catalog = getCatalog()
        if (catalog.isEmpty()) return newHomePageResponse(request.name, emptyList(), hasNext = false)

        val filtered: List<FilmEntry> = when (request.data) {
            "cat:favorites" -> {
                val byArchiveId = mutableMapOf<String, FilmEntry>()
                for (e in catalog) {
                    for (v in e.versions) {
                        byArchiveId.putIfAbsent(v.archiveId.lowercase(Locale.ROOT), e)
                    }
                }
                val seenKeys = mutableSetOf<String>()
                VilibazmioFavorites.RANKED_FAVORITES.mapNotNull { rf ->
                    val hit = byArchiveId[rf.archiveId.lowercase(Locale.ROOT)]
                        ?: catalog.firstOrNull { e ->
                            e.normalizedTitle == normalize(rf.title) &&
                                (rf.year == null || e.year == null || abs(e.year - rf.year) <= 1)
                        }
                    if (hit != null && seenKeys.add(hit.key)) hit else null
                }
            }
            "cat:light" -> catalog
                .filter { (it.minSizeGb ?: 999.0) <= LIGHT_STREAM_MAX_GB }
                .sortedBy { it.minSizeGb ?: 999.0 }
            "cat:br" -> catalog
                .filter { matchesDirectorSet(it, BRAZILIAN_DIRECTORS) }
                .sortedBy { it.title }
            "cat:masters" -> catalog
                .filter { matchesDirectorSet(it, WORLD_MASTERS) }
                .sortedWith(compareBy<FilmEntry> { it.director }.thenBy { it.year ?: 9999 })
            "cat:classics" -> catalog
                .filter { (it.year ?: 9999) < 1970 }
                .sortedBy { it.year ?: 9999 }
            "cat:70s80s" -> catalog
                .filter { (it.year ?: 0) in 1970..1989 }
                .sortedBy { it.year ?: 9999 }
            "cat:90s2000s" -> catalog
                .filter { (it.year ?: 0) in 1990..2009 }
                .sortedByDescending { it.year ?: 0 }
            "cat:recent" -> catalog
                .filter { (it.year ?: 0) >= 2010 }
                .sortedByDescending { it.year ?: 0 }
            else -> catalog.sortedBy { it.title }
        }

        val start = (page - 1) * PAGE_SIZE
        if (start >= filtered.size) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
        val end = minOf(start + PAGE_SIZE, filtered.size)
        val pageItems = filtered.subList(start, end).map { it.toSearchResponse() }
        return newHomePageResponse(request.name, pageItems, hasNext = end < filtered.size)
    }

    private fun scoreSearchMatch(entry: FilmEntry, normQuery: String, queryTokens: List<String>, queryYear: Int?): Double {
        val nt = entry.normalizedTitle
        val nd = entry.normalizedDirector
        var score = when {
            nt == normQuery -> 1.00
            nt.startsWith("$normQuery ") || normQuery.startsWith("$nt ") -> 0.90
            nt.contains(normQuery) && normQuery.length >= 3 -> 0.84
            nd == normQuery -> 0.82
            nd.contains(normQuery) && normQuery.length >= 3 -> 0.76
            else -> {
                val titleTokens = nt.split(" ").filter { it.length > 1 }.toSet()
                val dirTokens = nd.split(" ").filter { it.length > 1 }.toSet()
                val allTokens = titleTokens + dirTokens
                if (queryTokens.isEmpty() || allTokens.isEmpty()) {
                    0.0
                } else {
                    val titleHits = queryTokens.count { it in titleTokens }
                    val allHits = queryTokens.count { it in allTokens }
                    val titleRatio = titleHits.toDouble() / queryTokens.size
                    val allRatio = allHits.toDouble() / queryTokens.size
                    when {
                        titleRatio >= 1.0 -> 0.85
                        allRatio >= 1.0 -> 0.78
                        titleRatio >= 0.75 -> 0.70
                        else -> 0.0
                    }
                }
            }
        }
        if (score > 0.0 && queryYear != null && entry.year != null) {
            val diff = abs(entry.year - queryYear)
            score = when {
                diff == 0 -> (score + 0.08).coerceAtMost(1.0)
                diff == 1 -> (score + 0.02).coerceAtMost(1.0)
                else -> score - 0.15
            }
        }
        return score
    }

    private fun localSearch(catalog: List<FilmEntry>, query: String): List<FilmEntry> {
        val raw = query.trim()
        if (raw.length < 2) return emptyList()
        val yearMatch = Regex("""\b((?:18|19|20)\d{2})\b""").find(raw)
        val queryYear = yearMatch?.groupValues?.get(1)?.toIntOrNull()
        val stripped = if (yearMatch != null) raw.replace(yearMatch.value, " ").trim() else raw
        val normQuery = normalize(stripped).ifBlank { normalize(raw) }
        if (normQuery.length < 2) return emptyList()
        val tokens = normQuery.split(" ").filter { it.length > 1 }

        return catalog
            .mapNotNull { entry ->
                val s = scoreSearchMatch(entry, normQuery, tokens, queryYear)
                if (s >= 0.68) entry to s else null
            }
            .sortedWith(compareByDescending<Pair<FilmEntry, Double>> { it.second }.thenBy { it.first.title })
            .take(40)
            .map { it.first }
    }

    private suspend fun translateQueryViaTmdb(query: String): List<Pair<String, Int?>> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val urls = listOf(
            "https://api.themoviedb.org/3/search/movie?api_key=e6333b32409e02a4a6eba6fb7ff866bb&query=$encoded&language=en-US" to "https://www.themoviedb.org/",
            "https://brflix.lat/tmdb-cached/search/movie?query=$encoded&language=en-US" to "https://brflix.lat/"
        )
        for ((u, ref) in urls) {
            val text = try {
                app.get(
                    u,
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Accept" to "application/json, */*",
                        "Referer" to ref
                    ),
                    timeout = 8L
                ).text
            } catch (_: Exception) {
                continue
            }
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val results = obj.optJSONArray("results") ?: continue
            val out = mutableListOf<Pair<String, Int?>>()
            for (i in 0 until minOf(results.length(), 4)) {
                val item = results.optJSONObject(i) ?: continue
                val yr = item.optString("release_date").take(4).toIntOrNull()
                item.optString("title").trim().takeIf { it.length >= 2 }?.let { out.add(it to yr) }
                item.optString("original_title").trim().takeIf { it.length >= 2 }?.let { orig ->
                    if (out.none { it.first.equals(orig, ignoreCase = true) }) out.add(orig to yr)
                }
            }
            if (out.isNotEmpty()) return out
        }
        return emptyList()
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val catalog = getCatalog()
        if (catalog.isEmpty()) return emptyList()

        val direct = localSearch(catalog, query)
        if (direct.isNotEmpty()) return direct.map { it.toSearchResponse() }

        // Fallback: se o usuário buscou em PT-BR (ex: "Os Sete Samurais"), traduz via TMDB para EN/Original
        val translated = translateQueryViaTmdb(query)
        val merged = linkedMapOf<String, FilmEntry>()
        for ((altTitle, yr) in translated) {
            val q = if (yr != null) "$altTitle $yr" else altTitle
            for (hit in localSearch(catalog, q)) {
                merged.putIfAbsent(hit.key, hit)
            }
            if (merged.size >= 15) break
        }
        return merged.values.map { it.toSearchResponse() }
    }

    private suspend fun resolveTmdbInput(rawUrl: String, catalog: List<FilmEntry>): FilmEntry? {
        val t = rawUrl.trim()
        val tmdbId = when {
            t.startsWith("{") -> {
                val obj = runCatching { JSONObject(t) }.getOrNull() ?: return null
                val type = obj.optString("type").lowercase()
                if (type.isNotBlank() && type != "movie" && !obj.optBoolean("isMovie", false)) return null
                obj.optInt("id", 0).takeIf { it > 0 } ?: obj.optInt("tmdbID", 0).takeIf { it > 0 }
            }
            t.contains("themoviedb.org/movie/", true) -> {
                t.substringBefore("?").trimEnd('/').substringAfterLast("/").substringBefore("-").toIntOrNull()
            }
            else -> null
        } ?: return null

        val urls = listOf(
            "https://api.themoviedb.org/3/movie/$tmdbId?api_key=e6333b32409e02a4a6eba6fb7ff866bb&language=en-US&append_to_response=alternative_titles" to "https://www.themoviedb.org/",
            "https://brflix.lat/tmdb-cached/movie/$tmdbId?language=en-US&append_to_response=alternative_titles" to "https://brflix.lat/"
        )
        for ((u, ref) in urls) {
            val text = try {
                app.get(
                    u,
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Accept" to "application/json, */*",
                        "Referer" to ref
                    ),
                    timeout = 8L
                ).text
            } catch (_: Exception) {
                continue
            }
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val year = obj.optString("release_date").take(4).toIntOrNull()
            val candidates = mutableListOf<String>()
            obj.optString("title").trim().takeIf { it.length >= 2 }?.let { candidates.add(it) }
            obj.optString("original_title").trim().takeIf { it.length >= 2 && it !in candidates }?.let { candidates.add(it) }
            val altArr = obj.optJSONObject("alternative_titles")?.optJSONArray("titles")
            if (altArr != null) {
                for (i in 0 until altArr.length()) {
                    val item = altArr.optJSONObject(i) ?: continue
                    val iso = item.optString("iso_3166_1").uppercase()
                    if (iso in setOf("US", "GB", "BR", "PT", "FR", "IT", "JP")) {
                        item.optString("title").trim().takeIf { it.length >= 2 && it !in candidates }?.let { candidates.add(it) }
                    }
                }
            }
            for (cand in candidates) {
                val q = if (year != null) "$cand $year" else cand
                val hit = localSearch(catalog, q).firstOrNull()
                if (hit != null) return hit
            }
            return null
        }
        return null
    }

    private fun stripHtml(raw: String): String =
        raw.replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()

    override suspend fun load(url: String): LoadResponse {
        val catalog = getCatalog()

        val entry: FilmEntry? = if (url.trim().startsWith("{") || url.contains("themoviedb.org/movie/", true)) {
            resolveTmdbInput(url, catalog)
        } else {
            val idFromFragment = url.substringAfter("#vilibazmio=", "").substringBefore(",").trim()
            val idFromPath = Regex("""archive\.org/(?:details|download)/([^/?#]+)""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.trim().orEmpty()
            val lookupId = idFromFragment.ifBlank { idFromPath }
            catalog.firstOrNull { e -> e.versions.any { it.archiveId.equals(lookupId, ignoreCase = true) } }
        }

        if (entry == null) {
            // Fallback: carregar qualquer link direto do archive.org/details/<id>
            val fallbackId = Regex("""archive\.org/(?:details|download)/([^/?#]+)""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.trim()
                ?: throw ErrorLoadingException("Filme não encontrado no Vilibazmio Archive")
            return newMovieLoadResponse(fallbackId, url, TvType.Movie, "ids=$fallbackId") {
                this.posterUrl = "https://archive.org/services/img/$fallbackId"
            }
        }

        // Busca descrição opcional nos metadados do Archive.org
        var archiveDesc = ""
        val metaTags = mutableListOf<String>()
        if (entry.director.isNotBlank()) metaTags.add("Dir. ${entry.director}")
        if (entry.hasEnSubs) metaTags.add("Legendas EN")
        entry.minSizeGb?.let { gb ->
            metaTags.add(if (gb <= LIGHT_STREAM_MAX_GB) "Streaming Leve" else "REMUX + MP4 Leve")
        }

        try {
            val metaText = app.get(
                "https://archive.org/metadata/${entry.primaryArchiveId}",
                headers = DEFAULT_HEADERS,
                timeout = 10L
            ).text
            val metaJson = JSONObject(metaText).optJSONObject("metadata")
            val rawDesc = metaJson?.opt("description")?.let { d ->
                when (d) {
                    is String -> d
                    else -> d.toString()
                }
            }.orEmpty()
            archiveDesc = stripHtml(rawDesc).take(600)
        } catch (_: Exception) {
        }

        val headerLine = buildString {
            if (entry.director.isNotBlank()) append("Direção: ${entry.director}")
            if (entry.year != null) {
                if (isNotEmpty()) append(" • ")
                append("Ano: ${entry.year}")
            }
            if (entry.hasEnSubs) {
                if (isNotEmpty()) append(" • ")
                append("Legendas em inglês disponíveis")
            }
            val sizes = entry.versions.mapNotNull { it.sizeGb }.sorted()
            if (sizes.isNotEmpty()) {
                if (isNotEmpty()) append(" • ")
                append("Arquivo original: ${String.format(Locale.US, "%.1f GB", sizes.first())}")
            }
        }

        val plot = if (archiveDesc.isNotBlank()) "$headerLine\n\n$archiveDesc" else headerLine

        // Recomendações do mesmo diretor presentes na planilha
        val recs = if (entry.normalizedDirector.isNotBlank()) {
            catalog
                .filter { it.key != entry.key && it.normalizedDirector == entry.normalizedDirector }
                .take(15)
                .map { it.toSearchResponse() }
        } else {
            emptyList()
        }

        val idsCsv = entry.versions.joinToString(",") { it.archiveId }
        return newMovieLoadResponse(entry.title, entry.canonicalUrl, TvType.Movie, "ids=$idsCsv") {
            this.posterUrl = entry.posterUrl
            this.year = entry.year
            this.plot = plot
            this.tags = metaTags
            this.recommendations = recs
        }
    }

    private fun encodeArchivePath(fileName: String): String =
        fileName.split("/").joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    private fun inferQuality(width: Int, height: Int, fileName: String): Pair<Int, String> {
        val h = when {
            height > 0 -> height
            width >= 3800 -> 2160
            width >= 1800 -> 1080
            width >= 1200 -> 720
            width >= 600 -> 480
            else -> 0
        }
        return when {
            h >= 2000 || fileName.contains("2160p", true) || fileName.contains("4k", true) -> Qualities.P2160.value to "4K"
            h >= 1000 || fileName.contains("1080p", true) -> Qualities.P1080.value to "1080p"
            h >= 680 || fileName.contains("720p", true) -> Qualities.P720.value to "720p"
            h >= 420 || fileName.contains("480p", true) -> Qualities.P480.value to "480p"
            h > 0 -> Qualities.P360.value to "${h}p"
            else -> Qualities.P720.value to "HD"
        }
    }

    private fun extractPartLabel(fileName: String): String {
        val m = Regex("""(?:part|pt|cd|disc|disco)[\s._-]*(\d+)""", RegexOption.IGNORE_CASE).find(fileName)
        return if (m != null) "Parte ${m.groupValues[1]}" else ""
    }

    private fun formatSizeGb(bytes: Long): String {
        val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.1f GB", gb)
        } else {
            val mb = bytes.toDouble() / (1024.0 * 1024.0)
            String.format(Locale.US, "%.0f MB", mb)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ids = data.substringAfter("ids=", "")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .ifEmpty {
                Regex("""archive\.org/(?:details|download)/([^/?#]+)""", RegexOption.IGNORE_CASE)
                    .find(data)?.groupValues?.get(1)?.let { listOf(it) } ?: emptyList()
            }
            .distinct()

        if (ids.isEmpty()) return false

        data class VideoCandidate(
            val archiveId: String,
            val url: String,
            val fileName: String,
            val ext: String,
            val isDerivative: Boolean,
            val sizeBytes: Long,
            val sizeGb: Double,
            val qualityValue: Int,
            val qualityTag: String,
            val partTag: String
        )

        val candidates = mutableListOf<VideoCandidate>()
        val seenSubUrls = mutableSetOf<String>()

        val payloads = ids.amap { id ->
            val json = try {
                JSONObject(
                    app.get(
                        "https://archive.org/metadata/$id",
                        headers = DEFAULT_HEADERS,
                        timeout = 12L
                    ).text
                )
            } catch (_: Exception) {
                null
            }
            id to json
        }

        for ((id, json) in payloads) {
            if (json == null || json.optBoolean("is_dark", false)) continue
            val filesArr = json.optJSONArray("files") ?: continue

            for (i in 0 until filesArr.length()) {
                val f = filesArr.optJSONObject(i) ?: continue
                val fileName = f.optString("name").trim()
                if (fileName.isBlank()) continue
                val lower = fileName.lowercase(Locale.ROOT)
                val ext = lower.substringAfterLast('.', "")
                val encodedPath = encodeArchivePath(fileName)
                val fileUrl = "https://archive.org/download/$id/$encodedPath"

                if (ext in setOf("srt", "vtt", "ass")) {
                    if (seenSubUrls.add(fileUrl)) {
                        val subLabel = when {
                            lower.contains("pt") || lower.contains("por") -> "Português"
                            lower.contains("en") || lower.contains("eng") -> "Inglês"
                            lower.contains("es") || lower.contains("spa") -> "Espanhol"
                            else -> fileName.substringAfterLast('/').substringBeforeLast('.')
                        }
                        subtitleCallback.invoke(newSubtitleFile(subLabel, fileUrl))
                    }
                    continue
                }

                if (ext !in setOf("mp4", "mkv", "m4v", "webm", "mov", "avi")) continue
                val source = f.optString("source").trim().lowercase(Locale.ROOT)
                val format = f.optString("format").trim().lowercase(Locale.ROOT)
                // Ignora thumbnails ou derivados OGV/GIF/etc. que não são vídeo útil
                if (format.contains("thumb") || lower.contains(".thumbs/")) continue

                val sizeBytes = f.optString("size").toLongOrNull() ?: f.optLong("size", 0L)
                if (sizeBytes in 1L until (5L * 1024L * 1024L)) continue // ignora clipes/amostras < 5 MB

                val width = f.optString("width").toIntOrNull() ?: f.optInt("width", 0)
                val height = f.optString("height").toIntOrNull() ?: f.optInt("height", 0)
                val (qVal, qTag) = inferQuality(width, height, fileName)
                val sizeGb = sizeBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)

                candidates.add(
                    VideoCandidate(
                        archiveId = id,
                        url = fileUrl,
                        fileName = fileName,
                        ext = ext.uppercase(Locale.ROOT),
                        isDerivative = source == "derivative" || lower.endsWith(".ia.mp4"),
                        sizeBytes = sizeBytes,
                        sizeGb = sizeGb,
                        qualityValue = qVal,
                        qualityTag = qTag,
                        partTag = extractPartLabel(fileName)
                    )
                )
            }
        }

        if (candidates.isEmpty()) return false

        val uniqueCandidates = candidates.distinctBy { it.url }

        // Priorização anti-travamento:
        // Tier 0: Original leve (<= 8 GB) — melhor equilíbrio (720p/1080p + legendas embutidas sem travar)
        // Tier 1: Derivado MP4 leve (~0.3–1.2 GB) — zero travamento (vira 1ª opção em filmes REMUX > 8 GB!)
        // Tier 2: Original pesado (> 8 GB) — listado por último, com aviso de tamanho em GB
        fun tierOf(c: VideoCandidate): Int = when {
            !c.isDerivative && c.sizeBytes > 0L && c.sizeGb <= LIGHT_STREAM_MAX_GB -> 0
            c.isDerivative -> 1
            else -> 2
        }

        val ordered = uniqueCandidates.sortedWith(
            compareBy<VideoCandidate> { tierOf(it) }
                .thenByDescending { if (tierOf(it) == 0) it.qualityValue else 0 }
                .thenBy { it.partTag }
                .thenBy { if (tierOf(it) == 2) it.sizeBytes else -it.sizeBytes }
        )

        var found = false
        ordered.forEach { c ->
            val sizeLabel = if (c.sizeBytes > 0L) formatSizeGb(c.sizeBytes) else ""
            val kindLabel = when {
                c.isDerivative -> "Stream Leve ${c.ext}"
                c.sizeGb > LIGHT_STREAM_MAX_GB -> "Original ${c.ext} (Pesado)"
                else -> "Original ${c.ext}"
            }
            val labelParts = listOfNotNull(
                kindLabel,
                c.qualityTag.takeIf { it.isNotBlank() },
                c.partTag.takeIf { it.isNotBlank() },
                sizeLabel.takeIf { it.isNotBlank() }
            )

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = labelParts.joinToString(" • "),
                    url = c.url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = c.qualityValue
                    this.referer = "https://archive.org/details/${c.archiveId}"
                    this.headers = mapOf(
                        "User-Agent" to UA,
                        "Referer" to "https://archive.org/details/${c.archiveId}"
                    )
                }
            )
            found = true
        }

        return found
    }
}
