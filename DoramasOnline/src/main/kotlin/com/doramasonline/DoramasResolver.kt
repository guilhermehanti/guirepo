package com.doramasonline

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder

/** HTTP-only players ported from nuvio-fontes; option failures never discard siblings. */
internal object DoramasResolver {
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val headers = mapOf("User-Agent" to UA)
    private fun http(url: String) = runCatching { URI(url).scheme in listOf("http", "https") && URI(url).host != null }.getOrDefault(false)
    suspend fun resolve(page: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        if (!http(page)) return false
        val doc = Jsoup.parse(app.get(page, headers = headers, timeout = 15L).text, page)
        val seen = mutableSetOf<String>(); var found = false
        for (option in DoramasParser.options(doc)) {
            try {
                var target = option.url
                if (target == null) {
                    val json = JSONObject(app.post("https://doramasonline.net/wp-admin/admin-ajax.php", headers = headers, referer = page,
                        data = mapOf("action" to "doo_player_ajax", "post" to option.post, "nume" to option.number, "type" to option.type), timeout = 15L).text)
                    val embed = json.optString("embed_url")
                    target = if (embed.trim().startsWith("<")) Jsoup.parse(embed, page).selectFirst("iframe")?.absUrl("src") else embed
                }
                val raw = target ?: continue
                val audio = option.label
                val emitted: (ExtractorLink) -> Unit = { link -> if (seen.add(link.url + audio)) { found = true; callback(link) } }
                resolveTarget(raw, page, audio, subtitleCallback, emitted)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* independent player unavailable */ }
        }
        return found
    }
    private suspend fun resolveTarget(raw: String, page: String, label: String, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        if (!http(raw)) return
        var target = raw
        val parsed = URI(target)
        if (parsed.host.endsWith("doramasonline.net") && parsed.path.trimEnd('/') == "/aviso") {
            val value = parsed.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("url=") }?.substringAfter('=') ?: return
            target = URLDecoder.decode(value, "UTF-8")
            if (!http(target)) return
        }
        val host = URI(target).host.lowercase()
        when {
            host.contains("booonceivu") || (host == "doramasonline.net" && (URI(target).path.startsWith("/do/") || URI(target).path.startsWith("/cdn9/odacdn/"))) -> {
                val request = if (host.contains("booonceivu")) "$target${if ('?' in target) '&' else '?'}mode=to-salvando-seu-ip" else target
                val response = app.get(request, headers = headers, referer = page, timeout = 15L)
                if (response.code !in 200..299) return
                val json = runCatching { JSONObject(response.text) }.getOrNull()
                if (json == null) {
                    // These players now also serve JWPlayer HTML. Its nominal label is not a measured resolution.
                    for ((media, declaredHeight) in DoramasParser.jwSources(response.text)) {
                        try { emitMedia(media, label, declaredHeight, callback, response.url) }
                        catch (e: CancellationException) { throw e } catch (_: Exception) { }
                    }
                    return
                }
                if (json.optString("status") != "success") return
                val subs = json.optJSONArray("legendas")
                if (subs != null) for (i in 0 until subs.length()) {
                    val sub = subs.optJSONObject(i) ?: continue
                    if (http(sub.optString("url"))) subtitleCallback(SubtitleFile(sub.optString("label", "Português"), sub.optString("url")))
                }
                val sources = json.optJSONArray("midias") ?: return
                for (i in 0 until sources.length()) {
                    val source = sources.optJSONObject(i) ?: continue
                    val url = source.optString("url")
                    if (!http(url)) continue
                    try { emitMedia(url, label, DoramasParser.quality(source.optString("qualidade")), callback, response.url) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { }
                }
            }
            host == "csst.online" || host.endsWith(".csst.online") || host == "incvideo1.online" || host.endsWith(".incvideo1.online") -> {
                val embed = app.get(target, headers = headers, referer = page, timeout = 15L)
                val file = DoramasParser.playerFile(embed.text) ?: return
                for ((source, declaredHeight) in DoramasParser.fileSources(file)) {
                    try {
                        // HEAD follows redirects without downloading a direct MP4 response.
                        val media = app.head(source, headers = headers, cookies = embed.cookies, referer = embed.url, timeout = 15L)
                        if (media.code !in 200..299 || !http(media.url)) continue
                        val contentType = media.headers["Content-Type"].orEmpty()
                        if (!contentType.contains("video/mp4", true) && !URI(media.url).path.endsWith(".mp4", true)) continue
                        callback(newExtractorLink("DoramasOnline", DoramasParser.sourceName("$label • IncVideo", null, declaredHeight), media.url, ExtractorLinkType.VIDEO) {
                            // Playerjs labels are nominal: Parasita's "1080p" is actually 1920x800.
                            // Without container dimensions, leave MP4 resolution unknown.
                            this.quality = Qualities.Unknown.value
                            this.headers = DoramasResolver.headers
                            referer = embed.url
                        })
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                }
            }
            else -> {
                val links = mutableListOf<ExtractorLink>()
                loadExtractor(target, page, subtitleCallback) { links.add(it) }
                for (link in links) callback(newExtractorLink("DoramasOnline", DoramasParser.sourceName("$label • ${link.name}", link.quality), link.url, link.type) {
                    referer = link.referer; quality = link.quality; headers = link.headers
                })
            }
        }
    }
    private suspend fun emitMedia(url: String, label: String, declaredHeight: Int?, callback: (ExtractorLink) -> Unit, referer: String = "") {
        val hls = URI(url).path.endsWith(".m3u8", true)
        if (hls) {
            val response = app.get(url, headers = headers, referer = referer, timeout = 12L)
            if (response.code !in 200..299) return
            val text = response.text
            if (!text.trimStart().startsWith("#EXTM3U")) return
            val variants = DoramasParser.hlsVariants(text, url)
            if (variants.isNotEmpty()) {
                variants.forEach { (variant, height) -> callback(newExtractorLink("DoramasOnline", DoramasParser.sourceName(label, height), variant, ExtractorLinkType.M3U8) { this.quality = height; this.headers = DoramasResolver.headers; this.referer = referer }) }
                return
            }
        } else {
            val response = app.head(url, headers = headers, referer = referer, timeout = 12L)
            if (response.code !in 200..299) return
            if (!DoramasParser.isVideoResponse(response.url, response.headers["Content-Type"].orEmpty())) return
        }
        callback(newExtractorLink("DoramasOnline", DoramasParser.sourceName(label, null, declaredHeight), url, if (hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
            this.quality = Qualities.Unknown.value
            this.headers = DoramasResolver.headers
            this.referer = referer
        })
    }
}
