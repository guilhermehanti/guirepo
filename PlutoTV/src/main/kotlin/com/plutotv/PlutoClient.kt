package com.plutotv

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

internal class PlutoClient {
    companion object {
        const val SITE_BASE = "https://pluto.tv"
        const val BOOT_URL = "https://boot.pluto.tv"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val SESSION_LIFETIME_MS = 30L * 60L * 1000L
        private const val MAX_INTERSTITIAL_SEGMENTS = 6

        private val ID_RE = Regex("^[0-9a-f]{24}$")
        private val SLUG_YEAR_RE = Regex("""-((?:19|20)\d{2})-\d+-\d+(?:-[a-z0-9]+)?$""")
        private val BANDWIDTH_RE = Regex("""[:,]BANDWIDTH=(\d+)""")
        private val RESOLUTION_RE = Regex("""RESOLUTION=\d+x(\d+)""")
        private val TAG_URI_RE = Regex("""URI="([^"]*)"""")
        private val KEY_METHOD_RE = Regex("""(?m)^#EXT-X-(?:SESSION-)?KEY:.*?METHOD=([A-Za-z0-9-]+)""")
        private val AD_CREATIVE_RE = Regex("""(?i)(?:ad%2f|/v1/mp4/|/mp4/v1/)""")
        private val AD_CLIP_RE = Regex("""(?i)(?:_ad_|_ad/|/ad/|ad%2f|bumper)""")
        private val CONTENT_SEGMENT_RE = Regex("""^(https?://[^\s?#]+/hls/)(\d+)-(\d+|end)/(hls_\d+)-\d+\.ts$""")
        private val CONTENT_SEGMENT_V2_RE = Regex("""^(https?://[^\s?#]+/)(\d+)-(\d+|end)/(hls/video_[A-Za-z0-9_]+)/seg_\d+\.ts$""")
    }

    data class Session(
        val token: String,
        val stitcherParams: String,
        val search: String,
        val vod: String,
        val stitcher: String,
        val country: String,
        val expiresAtMs: Long
    )

    data class VodItem(
        val id: String,
        val name: String,
        val slug: String,
        val isMovie: Boolean,
        val language: String,
        val posterUrl: String?,
        val backdropUrl: String?,
        val summary: String?,
        val year: Int?
    )

    data class VodCategory(
        val id: String,
        val name: String,
        val items: List<VodItem>
    )

    data class PlutoEpisode(
        val id: String,
        val name: String,
        val description: String?,
        val season: Int,
        val number: Int,
        val posterUrl: String?
    )

    data class PlutoShow(
        val id: String,
        val name: String,
        val episodes: List<PlutoEpisode>
    )

    data class ResolvedStream(
        val url: String,
        val playlistText: String?,
        val adFree: Boolean,
        val height: Int,
        val rebasePlan: PlutoTsRebaser.RebasePlan?
    )

    private data class Variant(
        val url: String,
        val bandwidth: Int,
        val height: Int
    )

    private val clientId = UUID.randomUUID().toString()
    private val http = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cachedSession: Session? = null
    private val sessionLock = Any()

    fun isTrusted(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.userInfo != null) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "pluto.tv" || host.endsWith(".pluto.tv") ||
            host == "plutotv.net" || host.endsWith(".plutotv.net")
    }

    private fun currentSession(): Session {
        val now = System.currentTimeMillis()
        cachedSession?.takeIf { now < it.expiresAtMs }?.let { return it }
        synchronized(sessionLock) {
            cachedSession?.takeIf { System.currentTimeMillis() < it.expiresAtMs }?.let { return it }
            val fresh = boot()
            cachedSession = fresh
            return fresh
        }
    }

    private fun dropSession(s: Session) {
        synchronized(sessionLock) {
            if (cachedSession === s) cachedSession = null
        }
    }

    private fun boot(): Session {
        val url = "$BOOT_URL/v4/start?" +
            "appName=web&appVersion=9.0.0&deviceVersion=126.0.0&deviceModel=web&deviceMake=chrome&deviceType=web" +
            "&clientID=${URLEncoder.encode(clientId, "UTF-8")}&clientModelNumber=1.0.0" +
            "&serverSideAds=false&drmCapabilities=&blockingMode=&notificationVersion=1&appLaunchCount=0&lastAppLaunchDate="
        val (status, body) = getText(url, token = null, accept = "application/json")
        require(status in 200..299) { "Pluto TV boot HTTP $status" }
        val obj = JSONObject(body)
        val token = obj.optString("sessionToken").trim()
        require(token.isNotEmpty()) { "Pluto TV boot missing sessionToken" }
        val stitcherParams = obj.optString("stitcherParams").trim().trim('&', '?')
        val servers = obj.optJSONObject("servers") ?: error("Pluto TV boot missing servers")
        val search = servers.optString("search").trimEnd('/')
        val vod = servers.optString("vod").trimEnd('/')
        val stitcher = servers.optString("stitcher").trimEnd('/')
        require(isTrusted(search) && isTrusted(vod) && isTrusted(stitcher)) { "Untrusted Pluto TV hosts" }
        val country = obj.optJSONObject("session")?.optString("countryCode")?.uppercase().orEmpty()
        val refreshSec = obj.optInt("refreshInSec", 0)
        val ttlMs = if (refreshSec > 0) minOf(refreshSec * 1000L, SESSION_LIFETIME_MS) else SESSION_LIFETIME_MS
        return Session(
            token = token,
            stitcherParams = stitcherParams,
            search = search,
            vod = vod,
            stitcher = stitcher,
            country = country,
            expiresAtMs = System.currentTimeMillis() + ttlMs
        )
    }

    private fun <T> withSession(block: (Session) -> Pair<Int, T>): T {
        for (attempt in 0..1) {
            val s = currentSession()
            val (status, value) = block(s)
            if (status == 401 && attempt == 0) {
                dropSession(s)
                continue
            }
            if (status !in 200..299) error("Pluto TV HTTP $status")
            return value
        }
        error("Pluto TV unauthorized")
    }

    private fun getText(url: String, token: String?, accept: String): Pair<Int, String> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", accept)
            .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
            .header("Origin", SITE_BASE)
            .header("Referer", "$SITE_BASE/")
        if (!token.isNullOrBlank()) req.header("Authorization", "Bearer $token")
        http.newCall(req.build()).execute().use { resp ->
            return resp.code to (resp.body?.string().orEmpty())
        }
    }

    fun getBytes(targetUrl: String, limit: Int, prefix: Boolean): ByteArray {
        require(isTrusted(targetUrl)) { "Untrusted host: $targetUrl" }
        val req = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Origin", SITE_BASE)
            .header("Referer", "$SITE_BASE/")
        if (prefix) {
            req.header("Range", "bytes=0-${limit - 1}")
        }
        http.newCall(req.build()).execute().use { resp ->
            if (resp.code != 200 && resp.code != 206) {
                error("Pluto TV CDN HTTP ${resp.code}")
            }
            val stream = resp.body?.byteStream() ?: error("Empty body")
            val out = ByteArrayOutputStream(minOf(limit, 65536))
            val buf = ByteArray(16384)
            var total = 0
            while (true) {
                val want = if (prefix) minOf(buf.size, limit - total) else buf.size
                if (want <= 0) break
                val n = stream.read(buf, 0, want)
                if (n <= 0) break
                total += n
                if (!prefix && total > limit) error("Segment exceeds limit")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    fun fetchCategories(offset: Int = 50): List<VodCategory> = withSession { s ->
        val url = "${s.vod}/v4/vod/categories?includeItems=true&offset=$offset&page=1"
        val (status, body) = getText(url, s.token, "application/json")
        if (status !in 200..299) return@withSession status to emptyList()
        val arr = JSONObject(body).optJSONArray("categories") ?: return@withSession status to emptyList()
        val out = mutableListOf<VodCategory>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val cid = c.optString("_id").trim()
            val cname = c.optString("name").trim()
            val itemsArr = c.optJSONArray("items") ?: continue
            val items = mutableListOf<VodItem>()
            for (j in 0 until itemsArr.length()) {
                parseVodItem(itemsArr.optJSONObject(j) ?: continue)?.let { items.add(it) }
            }
            if (cname.isNotEmpty() && items.isNotEmpty()) {
                out.add(VodCategory(cid, cname, items))
            }
        }
        status to out
    }

    fun search(query: String): List<VodItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val rawHits = withSession { s ->
            val url = "${s.search}/v1/search?q=${URLEncoder.encode(q, "UTF-8")}&limit=60"
            val (status, body) = getText(url, s.token, "application/json")
            if (status !in 200..299) return@withSession status to emptyList()
            val arr = JSONObject(body).optJSONArray("data") ?: return@withSession status to emptyList()
            val seen = HashSet<String>()
            val list = mutableListOf<VodItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val type = obj.optString("type").lowercase()
                if (type != "movie" && type != "series") continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                if (!ID_RE.matches(id) || name.isEmpty() || !seen.add(id)) continue
                val slug = obj.optString("slug").trim()
                val lang = obj.optString("language").trim().uppercase()
                list.add(
                    VodItem(
                        id = id,
                        name = name,
                        slug = slug,
                        isMovie = type == "movie",
                        language = lang,
                        posterUrl = null,
                        backdropUrl = null,
                        summary = null,
                        year = extractYear(slug)
                    )
                )
            }
            status to list
        }
        if (rawHits.isEmpty()) return emptyList()
        val detailsById = runCatching { fetchItemsByIds(rawHits.take(25).map { it.id }) }.getOrDefault(emptyMap())
        return rawHits.map { hit ->
            val det = detailsById[hit.id]
            if (det != null) {
                hit.copy(
                    posterUrl = det.posterUrl ?: hit.posterUrl,
                    backdropUrl = det.backdropUrl ?: hit.backdropUrl,
                    summary = det.summary ?: hit.summary,
                    year = hit.year ?: det.year
                )
            } else {
                hit
            }
        }
    }

    fun fetchItemsByIds(ids: List<String>): Map<String, VodItem> {
        val valid = ids.filter { ID_RE.matches(it) }.distinct()
        if (valid.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, VodItem>()
        for (chunk in valid.chunked(40)) {
            val part = withSession { s ->
                val url = "${s.vod}/v4/vod/items?ids=${chunk.joinToString(",")}"
                val (status, body) = getText(url, s.token, "application/json")
                if (status !in 200..299) return@withSession status to emptyMap()
                val arr = runCatching { JSONArray(body) }.getOrNull() ?: return@withSession status to emptyMap()
                val map = LinkedHashMap<String, VodItem>()
                for (i in 0 until arr.length()) {
                    val item = parseVodItem(arr.optJSONObject(i) ?: continue) ?: continue
                    map[item.id] = item
                }
                status to map
            }
            out.putAll(part)
        }
        return out
    }

    fun fetchShow(seriesId: String): PlutoShow = withSession { s ->
        val url = "${s.vod}/v4/vod/series/$seriesId/seasons?offset=1000&page=1"
        val (status, body) = getText(url, s.token, "application/json")
        if (status !in 200..299) return@withSession status to PlutoShow(seriesId, "", emptyList())
        val obj = JSONObject(body)
        val showName = obj.optString("name").trim()
        val seasonsArr = obj.optJSONArray("seasons") ?: JSONArray()
        val allEpisodes = mutableListOf<PlutoEpisode>()
        val seen = HashSet<String>()
        for (i in 0 until seasonsArr.length()) {
            val sObj = seasonsArr.optJSONObject(i) ?: continue
            val sNum = sObj.optInt("number", i + 1)
            val epsArr = sObj.optJSONArray("episodes") ?: continue
            val seasonEps = mutableListOf<PlutoEpisode>()
            for (j in 0 until epsArr.length()) {
                val e = epsArr.optJSONObject(j) ?: continue
                val eid = e.optString("_id").trim()
                if (!ID_RE.matches(eid) || !seen.add(eid)) continue
                val eNum = e.optInt("number", j + 1)
                val eName = e.optString("name").trim().ifEmpty { "Episódio $eNum" }
                val eDesc = e.optString("description").trim().ifBlank { null }
                val (poster, backdrop) = extractCovers(e.optJSONArray("covers"))
                seasonEps.add(
                    PlutoEpisode(
                        id = eid,
                        name = eName,
                        description = eDesc,
                        season = sNum,
                        number = eNum,
                        posterUrl = backdrop ?: poster
                    )
                )
            }
            seasonEps.sortBy { it.number }
            val needRenumber = seasonEps.withIndex().any { (idx, ep) ->
                ep.number <= 0 || (idx > 0 && ep.number <= seasonEps[idx - 1].number)
            }
            if (needRenumber) {
                for (k in seasonEps.indices) {
                    seasonEps[k] = seasonEps[k].copy(number = k + 1)
                }
            }
            allEpisodes.addAll(seasonEps)
        }
        allEpisodes.sortWith(compareBy<PlutoEpisode>({ it.season }, { it.number }))
        status to PlutoShow(seriesId, showName, allEpisodes)
    }

    fun resolveStream(playId: String): ResolvedStream? {
        require(ID_RE.matches(playId)) { "Invalid Pluto TV play ID" }
        var masterUrl = ""
        val masterText = withSession { s ->
            masterUrl = "${s.stitcher}/v2/stitch/hls/episode/$playId/master.m3u8?" +
                "${s.stitcherParams}&jwt=${URLEncoder.encode(s.token, "UTF-8")}&masterJWTPassthrough=true"
            getText(masterUrl, token = null, accept = "application/x-mpegURL, */*")
        }
        if (isProtected(masterText)) return null
        val variants = parseMaster(masterText, masterUrl)
            .sortedByDescending { it.bandwidth }
        if (variants.isEmpty()) return null

        for (v in variants.take(3)) {
            if (!isTrusted(v.url)) continue
            val (st, stitched) = runCatching {
                getText(v.url, token = null, accept = "application/x-mpegURL, */*")
            }.getOrNull() ?: continue
            if (st !in 200..299 || stitched.isBlank()) continue
            if (isProtected(stitched)) return null

            val contentUrl = contentPlaylistUrl(stitched, v.url)
            if (contentUrl == null || !isTrusted(contentUrl)) {
                // Multi-clip title: fall back to stitched playlist rather than failing
                break
            }

            // Layer 1: Try uninterrupted 0-end playlist directly
            val directAttempt = runCatching {
                val (cst, cbody) = getText(contentUrl, token = null, accept = "application/x-mpegURL, */*")
                if (cst in 200..299 && cbody.trimStart().startsWith("#EXTM3U") && cbody.contains("#EXTINF")) {
                    if (isProtected(cbody)) return null
                    absolutePlaylist(cbody, contentUrl)
                } else null
            }.getOrNull()

            if (directAttempt != null) {
                return ResolvedStream(
                    url = contentUrl,
                    playlistText = directAttempt,
                    adFree = true,
                    height = inferHeight(v),
                    rebasePlan = null
                )
            }

            // Layer 2: Strip ads from the stitched playlist, keeping only the title's ranges
            val ownPlaylist = buildTitlePlaylist(stitched, v.url, contentUrl)
            if (ownPlaylist != null) {
                // Layer 3: Probe range clocks; rebase MPEG-TS timestamps only if clocks restart
                val plan = runCatching {
                    PlutoTsRebaser.planRebase(
                        playlist = ownPlaylist,
                        isTrusted = ::isTrusted,
                        fetch = ::getBytes
                    )
                }.getOrNull()
                return ResolvedStream(
                    url = masterUrl,
                    playlistText = ownPlaylist,
                    adFree = true,
                    height = inferHeight(v),
                    rebasePlan = plan
                )
            }
        }

        // Fallback: return stitched master with breaks rather than failing completely
        return ResolvedStream(
            url = masterUrl,
            playlistText = null,
            adFree = false,
            height = inferHeight(variants.first()),
            rebasePlan = null
        )
    }

    private fun inferHeight(v: Variant): Int {
        if (v.height > 0) return v.height
        return when {
            v.bandwidth >= 2_800_000 -> 720
            v.bandwidth >= 2_000_000 -> 576
            v.bandwidth >= 1_300_000 -> 480
            v.bandwidth >= 800_000 -> 360
            else -> 240
        }
    }

    private fun parseVodItem(obj: JSONObject): VodItem? {
        val id = obj.optString("_id").ifBlank { obj.optString("id") }.trim()
        val name = obj.optString("name").trim()
        val type = obj.optString("type").lowercase()
        if (!ID_RE.matches(id) || name.isEmpty() || (type != "movie" && type != "series")) return null
        val slug = obj.optString("slug").trim()
        val (poster, backdrop) = extractCovers(obj.optJSONArray("covers"))
        val summary = obj.optString("description").ifBlank { obj.optString("summary") }.trim().ifBlank { null }
        val lang = obj.optString("language").trim().uppercase()
        return VodItem(
            id = id,
            name = name,
            slug = slug,
            isMovie = type == "movie",
            language = lang,
            posterUrl = poster,
            backdropUrl = backdrop,
            summary = summary,
            year = extractYear(slug)
        )
    }

    private fun extractCovers(covers: JSONArray?): Pair<String?, String?> {
        if (covers == null) return null to null
        var poster: String? = null
        var backdrop: String? = null
        var fallback: String? = null
        for (i in 0 until covers.length()) {
            val c = covers.optJSONObject(i) ?: continue
            val url = c.optString("url").trim().takeIf { it.startsWith("http") } ?: continue
            val ar = c.optString("aspectRatio").trim()
            if (fallback == null) fallback = url
            when (ar) {
                "347:500", "2:3" -> if (poster == null) poster = url
                "16:9" -> if (backdrop == null) backdrop = url
            }
        }
        return (poster ?: fallback) to backdrop
    }

    private fun extractYear(slug: String): Int? =
        SLUG_YEAR_RE.find(slug)?.groupValues?.get(1)?.toIntOrNull()

    private fun isProtected(playlist: String): Boolean {
        for (m in KEY_METHOD_RE.findAll(playlist)) {
            val method = m.groupValues[1].uppercase()
            if (method != "NONE" && method != "AES-128") return true
        }
        return false
    }

    private fun parseMaster(master: String, masterUrl: String): List<Variant> {
        val base = runCatching { URI(masterUrl) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Variant>()
        var pendingBw = 0
        var pendingH = 0
        var hasPending = false
        for (rawLine in master.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    pendingBw = BANDWIDTH_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    pendingH = RESOLUTION_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    hasPending = true
                }
                line.isEmpty() || line.startsWith("#") -> Unit
                hasPending -> {
                    runCatching { base.resolve(line).toString() }.getOrNull()?.let { resolved ->
                        out.add(Variant(resolved, pendingBw, pendingH))
                    }
                    hasPending = false
                }
            }
        }
        return out
    }

    private fun resolveUri(base: URI, ref: String): String =
        runCatching { base.resolve(ref.trim()).toString() }.getOrDefault(ref.trim())

    private fun absolutePlaylist(playlist: String, baseUrl: String): String {
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return playlist
        return playlist.replace("\r\n", "\n").lineSequence().joinToString("\n") { rawLine ->
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> ""
                trimmed.startsWith("#") -> TAG_URI_RE.replace(trimmed) { m ->
                    """URI="${resolveUri(base, m.groupValues[1])}""""
                }
                else -> resolveUri(base, trimmed)
            }
        }
    }

    private fun matchContentSegment(line: String): MatchResult? =
        CONTENT_SEGMENT_RE.matchEntire(line) ?: CONTENT_SEGMENT_V2_RE.matchEntire(line)

    private fun contentPlaylistUrl(stitched: String, baseUrl: String): String? {
        data class Clip(
            val dir: String,
            val rendition: String,
            var segments: Int = 0,
            var fromStart: Boolean = false,
            var toEnd: Boolean = false
        )
        val abs = absolutePlaylist(stitched, baseUrl)
        val clips = mutableListOf<Clip>()
        val byKey = LinkedHashMap<String, Clip>()
        var total = 0
        for (rawLine in abs.lineSequence()) {
            val line = rawLine.trim()
            if (line.isNotEmpty() && !line.startsWith("#") && !AD_CREATIVE_RE.containsMatchIn(line)) {
                total++
            }
            val m = matchContentSegment(line) ?: continue
            val dir = m.groupValues[1]
            val startStr = m.groupValues[2]
            val endStr = m.groupValues[3]
            val rendition = m.groupValues[4]
            val key = "$dir\u0000$rendition"
            val clip = byKey.getOrPut(key) { Clip(dir, rendition).also { clips.add(it) } }
            clip.segments++
            if (startStr == "0") clip.fromStart = true
            if (endStr == "end") clip.toEnd = true
        }
        val title = clips.maxByOrNull { it.segments } ?: return null
        if (!title.fromStart || !title.toEnd) return null
        if (title.segments * 2 < total || AD_CLIP_RE.containsMatchIn(title.dir)) return null
        for (c in clips) {
            if (c !== title && c.segments > MAX_INTERSTITIAL_SEGMENTS) return null
        }
        return "${title.dir}0-end/${title.rendition}.m3u8"
    }

    private fun buildTitlePlaylist(stitched: String, baseUrl: String, contentUrl: String): String? {
        val cut = contentUrl.lastIndexOf("0-end/")
        if (cut < 0) return null
        val dir = contentUrl.substring(0, cut)
        val rendition = contentUrl.substring(cut + "0-end/".length).removeSuffix(".m3u8")

        val body = StringBuilder()
        var key = ""
        var duration = ""
        var lastRange = ""
        var segments = 0
        var longest = 0.0

        for (rawLine in absolutePlaylist(stitched, baseUrl).lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-KEY:") -> key = line
                line.startsWith("#EXTINF:") -> duration = line
                line.isEmpty() || line.startsWith("#") -> Unit
                else -> {
                    val m = matchContentSegment(line)
                    val segDuration = duration
                    duration = ""
                    val seconds = segDuration.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull()
                    if (m == null || m.groupValues[1] != dir || m.groupValues[4] != rendition) {
                        continue
                    }
                    if (seconds == null || seconds <= 0.0) return null
                    if (key.isNotEmpty() && !key.contains("METHOD=NONE", true) && !key.contains("IV=", true)) {
                        return null
                    }
                    val rangeKey = "${m.groupValues[2]}-${m.groupValues[3]}"
                    if (rangeKey != lastRange) {
                        if (lastRange.isNotEmpty()) body.append("#EXT-X-DISCONTINUITY\n")
                        lastRange = rangeKey
                    }
                    if (key.isNotEmpty()) body.append(key).append('\n')
                    body.append(segDuration).append('\n').append(line).append('\n')
                    segments++
                    if (seconds > longest) longest = seconds
                }
            }
        }
        if (segments == 0) return null
        val targetDur = ceil(longest).toInt().coerceAtLeast(1)
        return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-TARGETDURATION:$targetDur\n#EXT-X-MEDIA-SEQUENCE:0\n" +
            body.toString() + "#EXT-X-ENDLIST\n"
    }
}
