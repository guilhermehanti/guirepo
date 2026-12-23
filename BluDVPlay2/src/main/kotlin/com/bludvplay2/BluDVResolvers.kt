package com.bludvplay2

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object BluDVResolvers {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val RESOLUTION_RE = Regex("""RESOLUTION=(\d+)x(\d+)""")
    private val MGEB_M3U8_RE = Regex("""https?://[^\s"'<>\\]+master\.m3u8[^\s"'<>\\]*""")
    private val VIDEO_OBJ_RE = Regex("""var\s+video\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
    private val TRACK_OBJ_RE = Regex("""\{[^{}]*"file"\s*:\s*"([^"]+\.(?:vtt|srt)[^"]*)"[^{}]*\}""", RegexOption.IGNORE_CASE)
    private val LABEL_RE = Regex(""""label"\s*:\s*"([^"]+)"""")
    private val DIRECT_M3U8_RE = Regex("""["'](https?://[^"']+\.m3u8[^"']*|/m3u8/[^"']+\.txt[^"']*)["']""")

    private const val UPNS_KEY = "kiemtienmua911ca"
    private const val UPNS_IV = "1234567890oiuytr"
    private val UPNS_ORDER = listOf("Cloudflare", "Tiktok", "Google", "In-House")

    fun isMgebUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "mgeb.lat" || host.endsWith(".mgeb.lat")
    }

    fun isBrStreamUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "watch.brstream.cc" || host == "watch.brplayer.cc" ||
            host.endsWith(".brstream.cc") || host.endsWith(".brplayer.cc")
    }

    fun isUpnsUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val isHost = host == "upns.xyz" || host.endsWith(".upns.xyz") ||
            host.endsWith(".upns.online") || host.endsWith(".upns.live") ||
            host.endsWith(".upns.one") || host.endsWith(".upns.ink")
        return isHost && extractUpnsKey(uri) != null
    }

    private fun isEmbedPlayPanelHost(host: String): Boolean {
        return host == "embedplay.vip" || host.endsWith(".embedplay.vip") ||
            host == "embedplay.site" || host.endsWith(".embedplay.site") ||
            host == "embedplay.top" || host.endsWith(".embedplay.top")
    }

    fun isEmbedPlayApiUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "embedplayapi.top" || host.endsWith(".embedplayapi.top") ||
            host == "embedplayapi.one" || host.endsWith(".embedplayapi.one") ||
            isEmbedPlayPanelHost(host)
    }

    private fun extractQueryParam(url: String, key: String): String? {
        val q = runCatching { URI(url).rawQuery }.getOrNull() ?: return null
        for (pair in q.split('&')) {
            if (pair.substringBefore('=') == key) {
                val rawVal = pair.substringAfter('=', "").trim()
                if (rawVal.isNotEmpty()) {
                    return runCatching { java.net.URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                }
            }
        }
        return null
    }

    private fun detectQualityFromM3u8(body: String, fallback: Int = Qualities.P720.value): Int {
        var maxW = 0
        var maxH = 0
        for (m in RESOLUTION_RE.findAll(body)) {
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            if (w > maxW) maxW = w
            if (h > maxH) maxH = h
        }
        return when {
            maxW >= 1900 || maxH >= 1080 -> Qualities.P1080.value
            maxW >= 1200 || maxH >= 720 -> Qualities.P720.value
            maxH >= 480 -> Qualities.P480.value
            else -> fallback
        }
    }

    private fun parseM3u8Variants(masterUrl: String, masterText: String): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val lines = masterText.lineSequence().map { it.trim() }.toList()
        var pendingHeight = Qualities.P720.value
        for (line in lines) {
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                val resM = RESOLUTION_RE.find(line)
                val w = resM?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val h = resM?.groupValues?.get(2)?.toIntOrNull() ?: 0
                pendingHeight = when {
                    w >= 1900 || h >= 1080 -> Qualities.P1080.value
                    w >= 1200 || h >= 720 -> Qualities.P720.value
                    h >= 480 -> Qualities.P480.value
                    h >= 360 -> Qualities.P360.value
                    else -> Qualities.P720.value
                }
            } else if (!line.startsWith("#")) {
                val abs = runCatching { URI(masterUrl).resolve(line).toString() }.getOrDefault(line)
                if (abs.startsWith("http")) {
                    out.add(pendingHeight to abs)
                }
                pendingHeight = Qualities.P720.value
            }
        }
        return out.distinctBy { it.second }.sortedByDescending { it.first }
    }

    private suspend fun isSegmentPlayable(segUrl: String, headers: Map<String, String>): Boolean {
        return try {
            val resp = app.get(segUrl, headers = headers + ("Range" to "bytes=0-1023"), timeout = 8L)
            if (resp.code !in 200..299) return false
            val bytes = resp.okhttpResponse.use { ok -> ok.body?.bytes() } ?: return false
            if (bytes.size < 16) return false
            val ct = resp.headers["Content-Type"]?.lowercase().orEmpty()
            if (ct.contains("text/html")) return false
            val prefix = bytes.take(16).toByteArray().toString(Charsets.ISO_8859_1).trimStart().lowercase()
            !prefix.startsWith("<!doctype") && !prefix.startsWith("<html")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Resolves mgeb.lat FirePlayer HLS embeds in pure HTTP (no Cloudflare, no WebView).
     * Note: mgeb.lat's hls.php proxy often requires Referer=mgeb.lat for master.m3u8
     * but Referer=embedplayer2.xyz (without Origin) for variant playlists & segments,
     * and some quality variants return 0 bytes. Emitting the verified working variant
     * URL directly guarantees ExoPlayer uses consistent working headers and skips dead variants.
     */
    suspend fun resolveMgeb(
        embedUrl: String,
        referer: String,
        label: String,
        sourceName: String = "BluDVPlay2",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(
                embedUrl,
                headers = mapOf("User-Agent" to UA, "Accept" to "text/html,*/*", "Referer" to referer),
                timeout = 12L
            ).text
        }.getOrNull() ?: return false

        val rawMaster = MGEB_M3U8_RE.find(html)?.value?.replace("\\/", "/")?.trim() ?: return false
        val embedOrigin = runCatching { URI(embedUrl).let { "${it.scheme}://${it.authority}" } }.getOrDefault("https://mgeb.lat")
        val queryRef = extractQueryParam(rawMaster, "referer")?.trim()?.takeIf { it.startsWith("http") }

        val masterCandidates = buildList {
            add("$embedOrigin/" to mapOf("User-Agent" to UA, "Referer" to "$embedOrigin/"))
            add("" to mapOf("User-Agent" to UA))
            if (queryRef != null) add(queryRef to mapOf("User-Agent" to UA, "Referer" to queryRef))
        }

        var masterText: String? = null
        for ((_, hdrs) in masterCandidates) {
            val probe = runCatching { app.get(rawMaster, headers = hdrs, timeout = 10L) }.getOrNull() ?: continue
            if (probe.code in 200..299 && probe.text.contains("#EXTM3U")) {
                masterText = probe.text
                break
            }
        }
        val finalMasterText = masterText ?: return false

        val variantHeaderCandidates = buildList {
            if (queryRef != null) add(queryRef to mapOf("User-Agent" to UA, "Referer" to queryRef))
            add("" to mapOf("User-Agent" to UA))
            add("$embedOrigin/" to mapOf("User-Agent" to UA, "Referer" to "$embedOrigin/"))
        }

        val displayName = if (label.isNotBlank()) "Mgeb HLS • $label" else "Mgeb HLS"

        // If rawMaster is already a media playlist (no variant stream list), verify its first segment directly.
        if (!finalMasterText.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val firstSeg = finalMasterText.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            val absSeg = firstSeg?.let { runCatching { URI(rawMaster).resolve(it).toString() }.getOrDefault(it) }
            for ((candRef, candHdrs) in variantHeaderCandidates) {
                if (absSeg == null || isSegmentPlayable(absSeg, candHdrs)) {
                    callback(
                        newExtractorLink(source = sourceName, name = displayName, url = rawMaster, type = ExtractorLinkType.M3U8) {
                            this.referer = candRef
                            this.headers = candHdrs
                            this.quality = detectQualityFromM3u8(finalMasterText, Qualities.P720.value)
                        }
                    )
                    return true
                }
            }
            return false
        }

        val variants = parseM3u8Variants(rawMaster, finalMasterText)
        var emitted = false
        for ((height, variantUrl) in variants) {
            for ((candRef, candHdrs) in variantHeaderCandidates) {
                val vProbe = runCatching { app.get(variantUrl, headers = candHdrs, timeout = 10L) }.getOrNull() ?: continue
                if (vProbe.code !in 200..299 || !vProbe.text.contains("#EXTM3U") || !vProbe.text.contains("#EXTINF")) {
                    continue
                }
                val firstSeg = vProbe.text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: continue
                val absSeg = runCatching { URI(variantUrl).resolve(firstSeg).toString() }.getOrDefault(firstSeg)
                if (!isSegmentPlayable(absSeg, candHdrs)) continue

                callback(
                    newExtractorLink(
                        source = sourceName,
                        name = displayName,
                        url = variantUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = candRef
                        this.headers = candHdrs
                        this.quality = height
                    }
                )
                emitted = true
                break
            }
            if (emitted) break
        }
        return emitted
    }

    /**
     * Resolves watch.brstream.cc / watch.brplayer.cc in pure HTTP.
     * IMPORTANT: Keeps the master playlist directly whenever `#EXT-X-MEDIA:TYPE=AUDIO` is present
     * so ExoPlayer preserves all separate audio tracks (PT-BR / EN dual audio).
     */
    suspend fun resolveBrStream(
        watchUrl: String,
        referer: String,
        label: String,
        sourceName: String = "BluDVPlay2",
        subtitleCallback: (SubtitleFile) -> Unit = {},
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val uri = runCatching { URI(watchUrl) }.getOrNull() ?: return false
        val origin = "${uri.scheme}://${uri.authority}"
        val html = runCatching {
            app.get(
                watchUrl,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "text/html,*/*",
                    "Accept-Language" to "pt-BR,pt;q=0.9",
                    "Referer" to referer.ifBlank { "$origin/" }
                ),
                timeout = 12L
            ).text
        }.getOrNull() ?: return false

        val unescaped = html.replace("\\/", "/")
        val seenSubs = HashSet<String>()
        for (m in TRACK_OBJ_RE.findAll(unescaped)) {
            val block = m.value
            if (block.contains("thumbnails", true)) continue
            var subU = m.groupValues[1].trim()
            if (subU.startsWith("/")) subU = "$origin$subU"
            if (!subU.startsWith("http") || !seenSubs.add(subU)) continue
            val lbl = LABEL_RE.find(block)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { "Português" } ?: "Português"
            subtitleCallback(newSubtitleFile(lbl, subU))
        }

        var masterUrl: String? = null
        val vidMatch = VIDEO_OBJ_RE.find(html)
        if (vidMatch != null) {
            val obj = runCatching { JSONObject(vidMatch.groupValues[1]) }.getOrNull()
            if (obj != null) {
                val uid = obj.optString("uid").trim()
                val md5 = obj.optString("md5").trim().takeIf { it.isNotEmpty() && !it.equals("null", true) }
                val id = obj.optString("id").trim()
                val status = obj.optString("status").trim().ifBlank { "1" }
                if (uid.isNotEmpty() && md5 != null && id.isNotEmpty()) {
                    masterUrl = "$origin/m3u8/$uid/$md5/master.txt?s=1&id=$id&cache=$status"
                }
            }
        }
        if (masterUrl == null) {
            val raw = DIRECT_M3U8_RE.find(html)?.groupValues?.getOrNull(1)?.trim()
            if (!raw.isNullOrBlank()) {
                masterUrl = if (raw.startsWith("/")) "$origin$raw" else raw
            }
        }
        val finalMaster = masterUrl ?: return false

        val hlsHeaders = mapOf("User-Agent" to UA, "Referer" to watchUrl, "Origin" to origin)
        val probe = runCatching { app.get(finalMaster, headers = hlsHeaders, timeout = 10L) }.getOrNull() ?: return false
        if (probe.code !in 200..299 || !probe.text.contains("#EXTM3U")) return false

        val displayName = if (label.isNotBlank()) "BrStream • $label" else "BrStream"
        val hasSeparateAudio = probe.text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)

        if (!hasSeparateAudio) {
            val generated = runCatching {
                M3u8Helper.generateM3u8(source = sourceName, streamUrl = finalMaster, referer = watchUrl, headers = hlsHeaders)
            }.getOrDefault(emptyList())

            if (generated.isNotEmpty()) {
                generated.forEach { link ->
                    callback(
                        newExtractorLink(source = sourceName, name = displayName, url = link.url, type = ExtractorLinkType.M3U8) {
                            this.referer = watchUrl
                            this.headers = hlsHeaders
                            this.quality = link.quality
                        }
                    )
                }
                return true
            }
        }

        val quality = detectQualityFromM3u8(probe.text, Qualities.P720.value)
        callback(
            newExtractorLink(source = sourceName, name = displayName, url = finalMaster, type = ExtractorLinkType.M3U8) {
                this.referer = watchUrl
                this.headers = hlsHeaders
                this.quality = quality
            }
        )
        return true
    }

    /**
     * Resolves embedplayapi.top -> /ajax/get_stream_link -> embedplay.vip -> POST /api (getPlayer)
     * yielding Abyss, UPNs, VidSrc, and direct HLS/MP4 streams across Dublado & Legendado tabs.
     */
    suspend fun resolveEmbedPlayApi(
        embedUrl: String,
        referer: String,
        sourceName: String,
        abyssResolver: AbyssResolver,
        vidSrcResolver: VidSrcDirectResolver,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val uri = runCatching { URI(embedUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()

        val vipUrls = mutableListOf<String>()
        if (isEmbedPlayPanelHost(host)) {
            vipUrls.add(embedUrl)
        } else {
            val pageResp = runCatching {
                app.get(embedUrl, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 12L)
            }.getOrNull() ?: return false
            val finalUrl = pageResp.url.ifBlank { embedUrl }
            val finalUri = runCatching { URI(finalUrl) }.getOrDefault(uri)
            val origin = "${finalUri.scheme}://${finalUri.authority}"
            val html = pageResp.text
            if (html.contains("movie-not-found", ignoreCase = true)) return false

            val doc = Jsoup.parse(html, finalUrl)
            val movieId = doc.selectFirst("#embed-player")?.attr("data-movie-id")?.trim().orEmpty()
            val serverIds = doc.select("a.server[data-id]").map { it.attr("data-id").trim() }
                .filter { it.isNotEmpty() }.distinct()
            if (movieId.isEmpty() || serverIds.isEmpty()) return false

            for (sid in serverIds) {
                val ajaxUrl = "$origin/ajax/get_stream_link?id=${URLEncoder.encode(sid, "UTF-8")}&movie=${URLEncoder.encode(movieId, "UTF-8")}&is_init=false&captcha=&ref="
                val raw = runCatching {
                    app.get(
                        ajaxUrl,
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Referer" to finalUrl,
                            "X-Requested-With" to "XMLHttpRequest",
                            "Accept" to "application/json, */*"
                        ),
                        timeout = 10L
                    ).text
                }.getOrNull() ?: continue
                val link = runCatching {
                    JSONObject(raw).optJSONObject("data")?.optString("link")?.trim()
                }.getOrNull().orEmpty()
                if (link.startsWith("http") && !vipUrls.contains(link)) {
                    vipUrls.add(link)
                }
            }
        }
        if (vipUrls.isEmpty()) return false

        return vipUrls.amap { targetUrl ->
            val tHost = runCatching { URI(targetUrl).host?.lowercase() }.getOrNull().orEmpty()
            when {
                isEmbedPlayPanelHost(tHost) ->
                    resolveEmbedPlayVip(targetUrl, embedUrl, sourceName, abyssResolver, vidSrcResolver, subtitleCallback, callback)
                AbyssResolver.isAbyssUrl(targetUrl) ->
                    abyssResolver.resolve(targetUrl, embedUrl, "EmbedPlay", callback)
                isUpnsUrl(targetUrl) ->
                    resolveUpns(targetUrl, embedUrl, "EmbedPlay", sourceName, callback)
                isBrStreamUrl(targetUrl) ->
                    resolveBrStream(targetUrl, embedUrl, "EmbedPlay", sourceName, subtitleCallback, callback)
                VidSrcDirectResolver.isDirectVidSrcUrl(targetUrl) ->
                    vidSrcResolver.resolve(targetUrl, "Legendado", callback)
                else -> false
            }
        }.any { it }
    }

    private suspend fun resolveEmbedPlayVip(
        vipUrl: String,
        referer: String,
        sourceName: String,
        abyssResolver: AbyssResolver,
        vidSrcResolver: VidSrcDirectResolver,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = runCatching { URI(vipUrl).let { "${it.scheme}://${it.authority}" } }
            .getOrDefault("https://embedplay.vip")
        val html = runCatching {
            app.get(vipUrl, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 12L).text
        }.getOrNull() ?: return false
        val doc = Jsoup.parse(html, vipUrl)

        data class VipOption(val langLabel: String, val videoId: String?, val directUrl: String?)
        val options = mutableListOf<VipOption>()

        val groups = doc.select(".players_select_items")
        if (groups.isNotEmpty()) {
            for (grp in groups) {
                val targetNum = grp.attr("data-target").trim()
                val langLbl = when (targetNum) {
                    "1" -> "Dublado"
                    "2" -> "Legendado"
                    else -> doc.selectFirst(".select_language[data-target=$targetNum]")?.text()?.trim()?.ifBlank { "PT-BR" } ?: "PT-BR"
                }
                for (item in grp.select(".player_select_item")) {
                    val vid = item.attr("data-id").trim().takeIf { it.isNotEmpty() }
                    val dUrl = item.attr("data-url").trim().takeIf { it.startsWith("http") }
                    if (vid != null || dUrl != null) {
                        options.add(VipOption(langLbl, vid, dUrl))
                    }
                }
            }
        } else {
            for (item in doc.select(".player_select_item")) {
                val vid = item.attr("data-id").trim().takeIf { it.isNotEmpty() }
                val dUrl = item.attr("data-url").trim().takeIf { it.startsWith("http") }
                if (vid != null || dUrl != null) {
                    options.add(VipOption("PT-BR", vid, dUrl))
                }
            }
        }

        // TV series layout on embedplay.vip/serie/<tmdb>/<season>/<ep>:
        // <div class="episodes-of-season" data-season="1"><episode-item data-contentid="33122" data-epi-num="1">
        // -> POST /api action=getOptions&contentid=33122 -> options[{ID, type, url, server}]
        if (options.isEmpty()) {
            val seMatch = Regex("""/(?:serie|tvshow)/[^/]+/(\d+)/(\d+)""").find(vipUrl)
            val targetSeason = seMatch?.groupValues?.get(1)
            val targetEp = seMatch?.groupValues?.get(2)
            val epEl = if (targetSeason != null && targetEp != null) {
                doc.selectFirst("div.episodes-of-season[data-season=$targetSeason] episode-item[data-epi-num=$targetEp]")
                    ?: doc.selectFirst("episode-item.active[data-contentid]")
            } else {
                doc.selectFirst("episode-item.active[data-contentid]")
                    ?: doc.selectFirst("episode-item[data-contentid]")
            }
            val contentId = epEl?.attr("data-contentid")?.trim().orEmpty()
            if (contentId.isNotEmpty()) {
                val optResp = runCatching {
                    app.post(
                        "$origin/api",
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Referer" to vipUrl,
                            "Origin" to origin,
                            "X-Requested-With" to "XMLHttpRequest",
                            "Accept" to "application/json, */*"
                        ),
                        data = mapOf("action" to "getOptions", "contentid" to contentId),
                        timeout = 10L
                    ).text
                }.getOrNull()
                val arr = runCatching {
                    JSONObject(optResp.orEmpty()).optJSONObject("data")?.optJSONArray("options")
                }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val langLbl = when (o.optString("type").trim()) {
                            "1" -> "Dublado"
                            "2" -> "Legendado"
                            else -> "PT-BR"
                        }
                        val directU = o.optString("url").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
                        val vid = o.optString("ID").trim().ifBlank { o.optString("id").trim() }.takeIf { it.isNotEmpty() }
                        if (directU != null || vid != null) {
                            options.add(VipOption(langLbl, vid, directU))
                        }
                    }
                }
            }
        }
        if (options.isEmpty()) return false

        return options.amap { opt ->
            try {
                if (opt.directUrl != null) {
                    val u = opt.directUrl
                    when {
                        VidSrcDirectResolver.isDirectVidSrcUrl(u) ->
                            vidSrcResolver.resolve(u, opt.langLabel, callback)
                        AbyssResolver.isAbyssUrl(u) ->
                            abyssResolver.resolve(u, vipUrl, opt.langLabel, callback)
                        isUpnsUrl(u) ->
                            resolveUpns(u, vipUrl, opt.langLabel, sourceName, callback)
                        isBrStreamUrl(u) ->
                            resolveBrStream(u, vipUrl, opt.langLabel, sourceName, subtitleCallback, callback)
                        else -> {
                            val links = mutableListOf<ExtractorLink>()
                            loadExtractor(u, vipUrl, subtitleCallback) { links.add(it) }
                            for (link in links) {
                                callback(
                                    newExtractorLink(sourceName, "${link.name} • ${opt.langLabel}", link.url, link.type) {
                                        this.referer = link.referer
                                        this.headers = link.headers
                                        this.quality = link.quality
                                    }
                                )
                            }
                            links.isNotEmpty()
                        }
                    }
                } else {
                    val vid = opt.videoId ?: return@amap false
                    val resp = runCatching {
                        app.post(
                            "$origin/api",
                            headers = mapOf(
                                "User-Agent" to UA,
                                "Referer" to vipUrl,
                                "Origin" to origin,
                                "X-Requested-With" to "XMLHttpRequest",
                                "Accept" to "application/json, */*"
                            ),
                            data = mapOf("action" to "getPlayer", "video_id" to vid),
                            timeout = 10L
                        ).text
                    }.getOrNull() ?: return@amap false

                    val dataObj = runCatching { JSONObject(resp).optJSONObject("data") }.getOrNull() ?: return@amap false
                    val videoUrl = dataObj.optString("video_url").replace("\\/", "/").trim()
                    if (!videoUrl.startsWith("http")) return@amap false

                    val capUrl = dataObj.optString("video_caption_url").replace("\\/", "/").trim()
                    if (capUrl.startsWith("http")) {
                        subtitleCallback(newSubtitleFile("Português", capUrl))
                    }

                    when {
                        AbyssResolver.isAbyssUrl(videoUrl) ->
                            abyssResolver.resolve(videoUrl, vipUrl, opt.langLabel, callback)
                        isUpnsUrl(videoUrl) ->
                            resolveUpns(videoUrl, vipUrl, opt.langLabel, sourceName, callback)
                        isBrStreamUrl(videoUrl) ->
                            resolveBrStream(videoUrl, vipUrl, opt.langLabel, sourceName, subtitleCallback, callback)
                        VidSrcDirectResolver.isDirectVidSrcUrl(videoUrl) ->
                            vidSrcResolver.resolve(videoUrl, opt.langLabel, callback)
                        videoUrl.contains(".m3u8") || videoUrl.contains("/hls/") -> {
                            callback(
                                newExtractorLink(sourceName, "EmbedPlay • ${opt.langLabel}", videoUrl, ExtractorLinkType.M3U8) {
                                    this.referer = "$origin/"
                                    this.headers = mapOf("User-Agent" to UA, "Referer" to "$origin/")
                                    this.quality = Qualities.P1080.value
                                }
                            )
                            true
                        }
                        videoUrl.contains(".mp4") -> {
                            callback(
                                newExtractorLink(sourceName, "EmbedPlay • ${opt.langLabel}", videoUrl, ExtractorLinkType.VIDEO) {
                                    this.referer = "$origin/"
                                    this.headers = mapOf("User-Agent" to UA, "Referer" to "$origin/")
                                    this.quality = Qualities.P1080.value
                                }
                            )
                            true
                        }
                        else -> {
                            val links = mutableListOf<ExtractorLink>()
                            loadExtractor(videoUrl, vipUrl, subtitleCallback) { links.add(it) }
                            for (link in links) {
                                callback(
                                    newExtractorLink(sourceName, "${link.name} • ${opt.langLabel}", link.url, link.type) {
                                        this.referer = link.referer
                                        this.headers = link.headers
                                        this.quality = link.quality
                                    }
                                )
                            }
                            links.isNotEmpty()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }.any { it }
    }

    /**
     * Resolves *.upns.* embeds in pure HTTP (AES-128-CBC + /api/public/resolve redirect).
     */
    suspend fun resolveUpns(
        sourceUrl: String,
        panelUrl: String,
        label: String,
        sourceName: String = "BluDVPlay2",
        callback: (ExtractorLink) -> Unit,
        depth: Int = 0
    ): Boolean {
        if (depth > 2) return false
        val uri = runCatching { URI(sourceUrl) }.getOrNull() ?: return false
        val key = extractUpnsKey(uri) ?: return false
        val base = "${uri.scheme}://${uri.authority}"
        val embedderHost = runCatching { URI(panelUrl).host?.removePrefix("www.") }.getOrNull().orEmpty()

        var cfg: JSONObject = fetchUpnsConfig(base, key, embedderHost, "") ?: run {
            val redir = resolveUpnsRedirect(base, key)
            if (!redir.isNullOrBlank() && redir != sourceUrl) {
                return resolveUpns(redir, panelUrl, label, sourceName, callback, depth + 1)
            }
            return false
        }
        val delivery = cfg.optJSONObject("delivery")
        if (delivery != null && delivery.optString("inHouse") == "saturated") {
            val capTok = delivery.optString("capacityToken").trim()
            val capExp = delivery.optString("capacityTokenExpire").trim()
            if (capTok.isNotEmpty() && capExp.isNotEmpty()) {
                val extra = "&capacityToken=${URLEncoder.encode(capTok, "UTF-8")}&capacityTokenExpire=${URLEncoder.encode(capExp, "UTF-8")}"
                fetchUpnsConfig(base, key, embedderHost, extra)?.let { cfg = it }
            }
        }
        if (!cfg.optBoolean("player", false)) return false

        val sc = cfg.optJSONObject("streamingConfig")
        val orderArr = sc?.optJSONArray("order")
        val order = if (orderArr != null && orderArr.length() > 0) {
            (0 until orderArr.length()).mapNotNull { orderArr.optString(it).takeIf { s -> s.isNotBlank() } }
        } else UPNS_ORDER
        val adjust = sc?.optJSONObject("adjust")
        val candidates = mutableListOf<String>()
        val seen = HashSet<String>()
        for (slot in order) {
            val rawVal: Any? = when (slot) {
                "Cloudflare" -> cfg.opt("cfNative")?.takeIf { it != JSONObject.NULL && it.toString().isNotBlank() } ?: cfg.opt("cf")
                "Tiktok" -> cfg.opt("hlsVideoTiktok")
                "Google" -> cfg.opt("hlsVideoGoogle")
                "In-House" -> cfg.opt("source")
                else -> null
            }
            val u = extractUpnsUrl(rawVal, adjust?.optJSONObject(slot))
            if (!u.isNullOrBlank() && seen.add(u)) candidates.add(u)
        }
        if (candidates.isEmpty()) return false

        val referer = "$base/"
        for (cand in candidates) {
            val resp = runCatching {
                app.get(cand, headers = mapOf("User-Agent" to UA, "Accept" to "*/*", "Referer" to referer), timeout = 10L)
            }.getOrNull() ?: continue
            if (resp.code !in 200..299 || !resp.text.contains("#EXTM3U")) continue
            val quality = detectQualityFromM3u8(resp.text, Qualities.P720.value)
            callback(
                newExtractorLink(
                    source = sourceName,
                    name = if (label.isNotBlank()) "UPNs • $label" else "UPNs",
                    url = cand,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = referer
                    this.headers = mapOf("User-Agent" to UA, "Referer" to referer, "Origin" to base)
                    this.quality = quality
                }
            )
            return true
        }
        return false
    }

    private fun extractUpnsKey(uri: URI): String? {
        uri.fragment?.trim('/', ' ')?.takeIf { it.isNotEmpty() }?.let { return it }
        val q = uri.rawQuery ?: return null
        for (pair in q.split('&')) {
            if (pair.substringBefore('=') == "id") {
                pair.substringAfter('=', "").trim().takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        return null
    }

    private suspend fun resolveUpnsRedirect(base: String, key: String): String? {
        val r = runCatching {
            app.get("$base/api/public/resolve?file1=${URLEncoder.encode(key, "UTF-8")}",
                headers = mapOf("User-Agent" to UA, "Referer" to "$base/"), timeout = 8L)
        }.getOrNull() ?: return null
        if (r.code !in 200..299) return null
        return runCatching { JSONObject(r.text.trim()).optString("url").trim() }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    private suspend fun fetchUpnsConfig(base: String, key: String, embedder: String, extra: String): JSONObject? {
        val url = "$base/api/v1/video?id=${URLEncoder.encode(key, "UTF-8")}&w=1280&h=720&r=${URLEncoder.encode(embedder, "UTF-8")}$extra"
        val r = runCatching {
            app.get(url, headers = mapOf("User-Agent" to UA, "Accept" to "*/*", "Referer" to "$base/"), timeout = 10L)
        }.getOrNull() ?: return null
        if (r.code !in 200..299) return null
        val hexStr = r.text.trim()
        if (hexStr.isEmpty() || hexStr.length % 32 != 0) return null
        val plain = runCatching {
            val data = ByteArray(hexStr.length / 2)
            for (i in data.indices) data[i] = hexStr.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(UPNS_KEY.toByteArray(), "AES"), IvParameterSpec(UPNS_IV.toByteArray()))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrNull() ?: return null
        return runCatching { JSONObject(plain) }.getOrNull()
    }

    private fun extractUpnsUrl(v: Any?, adjustObj: JSONObject?): String? {
        if (v == null || v == JSONObject.NULL) return null
        if (v is String) return v.trim().takeIf { it.startsWith("http") }
        if (v !is JSONObject) return null
        var built = v.optString("url").trim()
        if (!built.startsWith("http")) return null
        val domain = v.optString("domain").ifBlank { adjustObj?.optString("domain").orEmpty() }.trim()
        if (domain.isNotEmpty() && built.contains("/hls/")) built = built.replaceFirst("/hls/", "/hlsmod/$domain/")
        val params = LinkedHashMap<String, String>()
        for (layer in listOf(v.optJSONObject("params"), adjustObj?.optJSONObject("params"))) {
            if (layer == null) continue
            val it = layer.keys()
            while (it.hasNext()) {
                val k = it.next()
                val pv = layer.optString(k).trim()
                if (pv.isNotEmpty() && !params.containsKey(k)) params[k] = pv
            }
        }
        if (params.isNotEmpty()) {
            val sep = if (built.contains('?')) '&' else '?'
            built += sep + params.entries.joinToString("&") { (k, pv) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(pv, "UTF-8")}"
            }
        }
        return built
    }
}
