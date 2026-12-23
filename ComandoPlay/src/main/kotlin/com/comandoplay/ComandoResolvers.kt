package com.comandoplay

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
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object ComandoResolvers {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val RESOLUTION_RE = Regex("""RESOLUTION=(\d+)x(\d+)""")
    private val VIDEO_OBJ_RE = Regex("""var\s+video\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
    private val TRACK_OBJ_RE = Regex("""\{[^{}]*"file"\s*:\s*"([^"]+\.(?:vtt|srt)[^"]*)"[^{}]*\}""", RegexOption.IGNORE_CASE)
    private val LABEL_RE = Regex(""""label"\s*:\s*"([^"]+)"""")
    private val DIRECT_M3U8_RE = Regex("""["'](https?://[^"']+\.m3u8[^"']*|/m3u8/[^"']+\.txt[^"']*)["']""")
    private val PLAY_VIDEO_BTN_RE = Regex("""playVideo\(\s*['"](https?://[^'"]+)['"]\s*\)[^>]*>(.*?)</button>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val PLAY_VIDEO_ANY_RE = Regex("""playVideo\(\s*['"](https?://[^'"]+)['"]\s*\)[^>]*>([^<]*)<""", RegexOption.IGNORE_CASE)
    private val GSTREAM_KEYS_RE = Regex("""new\s+GStream\(\s*(\{.*?\})\s*\)""", RegexOption.DOT_MATCHES_ALL)
    private val BASE_ATTR_RE = Regex("""<base[^>]+base=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val FIREPLAYER_VIDEO_RE = Regex("""https?://([^/]+)/video/([a-fA-F0-9]{16,64})""")
    private val PACKER_RE = Regex("""eval\(function\(p,a,c,k,e,d\)\{.*?\}\('((?:[^'\\]|\\.)*)',(\d+),(\d+),'((?:[^'\\]|\\.)*)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
    private val WURL_RE = Regex("""wurl\s*=\s*["']([^"']+)["']""")
    private val VOE_REDIRECT_RE = Regex("""window\.location\.href\s*=\s*['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE)
    private val VOE_APP_JSON_RE = Regex("""<script[^>]*type=["']application/json["'][^>]*>\s*\[?\s*"([^"]{40,})"\s*\]?\s*</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val LINKS_OBJ_RE = Regex("""var\s+links\s*=\s*(\{[^}]+\})""", RegexOption.DOT_MATCHES_ALL)
    private val FILE_M3U8_RE = Regex("""file\s*:\s*["'](https?://[^"']+\.(?:m3u8|txt)[^"']*)["']""", RegexOption.IGNORE_CASE)
    private val NUXT_DATA_RE = Regex("""<script[^>]*id=["']__NUXT_DATA__["'][^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
    private val ANY_M3U8_RE = Regex("""https?://[^\s"'<>\\]+/master\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)

    private const val JS_ENCODE_URI_SAFE =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'();/?:@&=+$,#"

    private val BLOCKED_HOST_TOKENS = listOf(
        "youtube.com",
        "youtu.be",
        "youtube-nocookie.com",
        "vimeo.com",
        "dailymotion.com",
        "facebook.com",
        "instagram.com",
        "twitter.com",
        "x.com",
        "t.me",
        "telegram.",
        "whatsapp.",
        "google.com",
        "paste4.org",
        "comandoplay.com",
        "comandoplay.tv",
        "zunsoach.com"
    )

    fun isBlockedOrTrailer(url: String, label: String = ""): Boolean {
        if (label.contains("trailer", ignoreCase = true)) return true
        val lowUrl = url.lowercase().trim()
        if (!lowUrl.startsWith("http")) return true
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return true
        if (BLOCKED_HOST_TOKENS.any { host == it || host.endsWith(".$it") || host.contains(it) }) return true
        if (lowUrl.contains("trailer")) return true
        return false
    }

    fun isBrStreamUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "watch.brstream.cc" || host == "watch.brplayer.cc" ||
            host.endsWith(".brstream.cc") || host.endsWith(".brplayer.cc")
    }

    fun isEmbedPlayIcu(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "embedplay.icu" || host.endsWith(".embedplay.icu")
    }

    fun isEmbedPlayerSite(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "embed.embedplayer.site" || host.endsWith(".embedplayer.site") || host == "embedplayer.site"
    }

    private const val UPNS_KEY = "kiemtienmua911ca"
    private const val UPNS_IV = "1234567890oiuytr"
    private val UPNS_ORDER = listOf("Cloudflare", "Tiktok", "Google", "In-House")

    fun isFirePlayerVideo(url: String): Boolean = FIREPLAYER_VIDEO_RE.containsMatchIn(url)

    fun isMixDropUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host.contains("mixdrop.") || host.contains("mxdrop.")
    }

    fun isVoeUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "voe.sx" || host.endsWith(".voe.sx") || host.contains("voe.")
    }

    fun isMorenciusLikeUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "morencius.com" || host.endsWith(".morencius.com") ||
            host.contains("vidhide") || host.contains("filemoon") ||
            host.contains("streamwish") || host.contains("dinisglows") ||
            host.contains("movearnpre") || host.contains("ryderjet")
    }

    fun isUfoLoadUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "andromedans.live" || host.endsWith(".andromedans.live") ||
            host == "ufoload.com" || host.endsWith(".ufoload.com")
    }

    suspend fun resolveUfoLoad(
        rawUrl: String,
        referer: String,
        label: String,
        sourceName: String = "ComandoPlay",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val resp = runCatching {
            app.get(
                rawUrl,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "text/html,*/*",
                    "Referer" to referer.ifBlank { "https://comandoplay.tv/" }
                ),
                timeout = 12L
            )
        }.getOrNull() ?: return false
        if (resp.code !in 200..299) return false

        val finalUrl = resp.url.ifBlank { rawUrl }
        val finalOrigin = runCatching { URI(finalUrl).let { "${it.scheme}://${it.authority}" } }
            .getOrDefault("https://iframe.andromedans.live")

        val nuxtRaw = NUXT_DATA_RE.find(resp.text)?.groupValues?.getOrNull(1) ?: resp.text
        val unescaped = nuxtRaw.replace("\\u002F", "/").replace("\\/", "/")
        val m3u8Url = ANY_M3U8_RE.find(unescaped)?.value?.trim()
        val mediaHeaders = mapOf("User-Agent" to UA, "Referer" to "$finalOrigin/", "Origin" to finalOrigin)
        val displayName = if (label.isNotBlank() && !label.all { it.isDigit() } && !label.startsWith("SERVIDOR", true)) {
            "Andromeda • $label"
        } else {
            "Andromeda"
        }

        if (!m3u8Url.isNullOrBlank()) {
            val probe = runCatching { app.get(m3u8Url, headers = mediaHeaders, timeout = 10L) }.getOrNull()
            if (probe != null && probe.code in 200..299 && probe.text.contains("#EXTM3U")) {
                val quality = detectQualityFromM3u8(probe.text, Qualities.P720.value)
                callback(
                    newExtractorLink(source = sourceName, name = displayName, url = m3u8Url, type = ExtractorLinkType.M3U8) {
                        this.referer = "$finalOrigin/"
                        this.headers = mediaHeaders
                        this.quality = quality
                    }
                )
                return true
            }
        }

        // Fallback to direct MP4 rendition if HLS master was absent
        val mp4Candidates = Regex("""https?://[^\s"'<>\\]+/\d{3,4}\.mp4[^\s"'<>\\]*""")
            .findAll(unescaped)
            .map { it.value.trim() }
            .distinct()
            .sortedByDescending { u ->
                Regex("""/(\d{3,4})\.mp4""").find(u)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
            .toList()
        val bestMp4 = mp4Candidates.firstOrNull() ?: return false
        val q = Regex("""/(\d{3,4})\.mp4""").find(bestMp4)?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.P720.value
        callback(
            newExtractorLink(source = sourceName, name = displayName, url = bestMp4, type = ExtractorLinkType.VIDEO) {
                this.referer = "$finalOrigin/"
                this.headers = mediaHeaders
                this.quality = q
            }
        )
        return true
    }

    fun isDoodStreamUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "my3cloud.com" || host.endsWith(".my3cloud.com") ||
            host == "playmogo.com" || host.endsWith(".playmogo.com") ||
            host == "myvidplay.com" || host.endsWith(".myvidplay.com") ||
            host.contains("dood.") || host.contains("doodstream.") ||
            host.contains("d000d.") || host.contains("d0000d.") ||
            host.contains("ds2play.") || host.contains("doodcdn.") ||
            host.contains("do7go.")
    }

    private fun decodeVoePayload(encoded: String): JSONObject? {
        return runCatching {
            val rot13 = StringBuilder(encoded.length)
            for (ch in encoded) {
                rot13.append(
                    when (ch) {
                        in 'A'..'Z' -> ('A'.code + (ch.code - 'A'.code + 13) % 26).toChar()
                        in 'a'..'z' -> ('a'.code + (ch.code - 'a'.code + 13) % 26).toChar()
                        else -> ch
                    }
                )
            }
            var s = rot13.toString()
            for (tok in listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")) {
                s = s.replace(tok, "")
            }
            val b1 = android.util.Base64.decode(s, android.util.Base64.DEFAULT).toString(Charsets.UTF_8)
            val shifted = StringBuilder(b1.length)
            for (ch in b1) shifted.append((ch.code - 3).toChar())
            val rev = shifted.reverse().toString()
            val plain = android.util.Base64.decode(rev, android.util.Base64.DEFAULT).toString(Charsets.UTF_8)
            JSONObject(plain)
        }.getOrNull()
    }

    /**
     * Pure-HTTP VOE resolver (follows JS domain redirect + decodes obfuscated application/json payload).
     */
    suspend fun resolveVoe(
        rawUrl: String,
        referer: String,
        label: String,
        sourceName: String = "ComandoPlay",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrl = if (rawUrl.contains("/e/")) rawUrl else rawUrl.replaceFirst("voe.sx/", "voe.sx/e/")
        val r1 = runCatching {
            app.get(
                embedUrl,
                headers = mapOf("User-Agent" to UA, "Accept" to "text/html,*/*", "Referer" to referer.ifBlank { "https://comandoplay.tv/" }),
                timeout = 12L
            )
        }.getOrNull() ?: return false
        if (r1.code !in 200..299) return false

        var pageUrl = r1.url.ifBlank { embedUrl }
        var html = r1.text
        val jsRedir = VOE_REDIRECT_RE.find(html)?.groupValues?.getOrNull(1)?.trim()
        if (!jsRedir.isNullOrBlank() && jsRedir.startsWith("http")) {
            val r2 = runCatching {
                app.get(jsRedir, headers = mapOf("User-Agent" to UA, "Accept" to "text/html,*/*", "Referer" to pageUrl), timeout = 12L)
            }.getOrNull()
            if (r2 != null && r2.code in 200..299) {
                pageUrl = r2.url.ifBlank { jsRedir }
                html = r2.text
            }
        }

        val origin = runCatching { URI(pageUrl).let { "${it.scheme}://${it.authority}" } }.getOrDefault("https://voe.sx")
        var hlsUrl: String? = null
        var mp4Url: String? = null

        val encodedJson = VOE_APP_JSON_RE.find(html)?.groupValues?.getOrNull(1)?.trim()
        if (!encodedJson.isNullOrBlank()) {
            val obj = decodeVoePayload(encodedJson)
            if (obj != null) {
                hlsUrl = obj.optString("source").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
                    ?: obj.optString("hls").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
                mp4Url = obj.optString("direct_access_url").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
                    ?: obj.optString("mp4").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
            }
        }
        if (hlsUrl == null) {
            hlsUrl = Regex("""['"]hls['"]\s*:\s*['"](https?://[^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
                ?: Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(html)?.value
        }

        val mediaHeaders = mapOf("User-Agent" to UA, "Referer" to "$origin/", "Origin" to origin)
        val displayName = if (label.isNotBlank() && !label.equals("Voe", true) && !label.startsWith("SERVIDOR", true)) {
            "Voe • $label"
        } else {
            "Voe"
        }

        if (!hlsUrl.isNullOrBlank()) {
            val probe = runCatching { app.get(hlsUrl, headers = mediaHeaders, timeout = 10L) }.getOrNull()
            val quality = if (probe != null && probe.code in 200..299 && probe.text.contains("#EXTM3U")) {
                detectQualityFromM3u8(probe.text, Qualities.P720.value)
            } else {
                Qualities.P720.value
            }
            callback(
                newExtractorLink(source = sourceName, name = displayName, url = hlsUrl, type = ExtractorLinkType.M3U8) {
                    this.referer = "$origin/"
                    this.headers = mediaHeaders
                    this.quality = quality
                }
            )
            return true
        }
        if (!mp4Url.isNullOrBlank()) {
            callback(
                newExtractorLink(source = sourceName, name = displayName, url = mp4Url, type = ExtractorLinkType.VIDEO) {
                    this.referer = "$origin/"
                    this.headers = mediaHeaders
                    this.quality = Qualities.P720.value
                }
            )
            return true
        }
        return false
    }

    /**
     * Pure-HTTP resolver for Morencius / VidHide / FileMoon packed-JS HLS embeds (`var links = {"hls2":..., "hls3":...}`).
     */
    suspend fun resolveMorenciusLike(
        rawUrl: String,
        referer: String,
        label: String,
        sourceName: String = "ComandoPlay",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val urlCandidates = buildList {
            val baseEmbed = rawUrl.replaceFirst("/file/", "/embed/")
            if (baseEmbed.contains("morencius.com/e/", ignoreCase = true)) {
                add(baseEmbed.replaceFirst("/e/", "/embed/"))
            }
            if (baseEmbed !in this) add(baseEmbed)
            if (rawUrl !in this) add(rawUrl)
        }
        var resp: com.lagradost.nicehttp.NiceResponse? = null
        var usedUrl = urlCandidates.first()
        for (cand in urlCandidates) {
            val r = runCatching {
                app.get(
                    cand,
                    headers = mapOf("User-Agent" to UA, "Accept" to "text/html,*/*", "Referer" to referer.ifBlank { "https://comandoplay.tv/" }),
                    timeout = 12L
                )
            }.getOrNull()
            if (r != null && r.code in 200..299 && r.text.length > 500) {
                resp = r
                usedUrl = cand
                break
            }
        }
        val okResp = resp ?: return false

        val finalUrl = okResp.url.ifBlank { usedUrl }
        val finalOrigin = runCatching { URI(finalUrl).let { "${it.scheme}://${it.authority}" } }.getOrDefault("https://morencius.com")
        val scripts = mutableListOf(okResp.text)
        for (m in PACKER_RE.findAll(okResp.text)) {
            val p = m.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
            val a = m.groupValues[2].toIntOrNull() ?: continue
            val c = m.groupValues[3].toIntOrNull() ?: continue
            val k = m.groupValues[4].split('|')
            scripts.add(unpackDeanEdwards(p, a, c, k))
        }

        val candidates = LinkedHashSet<String>()
        for (script in scripts) {
            LINKS_OBJ_RE.find(script)?.groupValues?.getOrNull(1)?.let { objStr ->
                val obj = runCatching { JSONObject(objStr) }.getOrNull()
                if (obj != null) {
                    for (k in listOf("hls4", "hls2", "hls3", "hls")) {
                        val u = obj.optString(k).replace("\\/", "/").trim()
                        if (u.startsWith("http")) candidates.add(u)
                    }
                }
            }
            for (fm in FILE_M3U8_RE.findAll(script)) {
                val u = fm.groupValues[1].replace("\\/", "/").trim()
                if (u.startsWith("http")) candidates.add(u)
            }
        }
        if (candidates.isEmpty()) return false

        val mediaHeaders = mapOf("User-Agent" to UA, "Referer" to "$finalOrigin/", "Origin" to finalOrigin)
        val hostTitle = runCatching { URI(finalUrl).host?.substringBefore('.')?.replaceFirstChar { it.uppercase() } }.getOrNull() ?: "HLS"
        val displayName = if (label.isNotBlank() && !label.startsWith("SERVIDOR", true) && !label.equals(hostTitle, true)) {
            "$hostTitle • $label"
        } else {
            hostTitle
        }

        for (cand in candidates) {
            val probe = runCatching { app.get(cand, headers = mediaHeaders, timeout = 10L) }.getOrNull() ?: continue
            if (probe.code !in 200..299 || !probe.text.contains("#EXTM3U")) continue
            val quality = detectQualityFromM3u8(probe.text, Qualities.P720.value)
            callback(
                newExtractorLink(source = sourceName, name = displayName, url = cand, type = ExtractorLinkType.M3U8) {
                    this.referer = "$finalOrigin/"
                    this.headers = mediaHeaders
                    this.quality = quality
                }
            )
            return true
        }
        return false
    }

    suspend fun resolveDoodStream(
        rawUrl: String,
        referer: String,
        label: String,
        sourceName: String = "ComandoPlay",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrl = rawUrl.replaceFirst("/d/", "/e/")
        val videoId = runCatching {
            URI(embedUrl).path.trim('/').substringAfterLast('/').takeIf { it.length >= 6 }
        }.getOrNull()
        val tryUrls = buildList {
            add(embedUrl)
            if (videoId != null && !embedUrl.contains("my3cloud.com", ignoreCase = true)) {
                add("https://my3cloud.com/e/$videoId")
            }
        }

        var finalUrl = embedUrl
        var passPath: String? = null
        for (cand in tryUrls) {
            val resp = runCatching {
                app.get(
                    cand,
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Accept" to "text/html,*/*",
                        "Referer" to referer.ifBlank { "https://comandoplay.tv/" }
                    ),
                    timeout = 12L
                )
            }.getOrNull() ?: continue
            if (resp.code !in 200..299) continue
            val foundPass = Regex("""/pass_md5/[^'"\s<>]+""").find(resp.text)?.value
            if (foundPass != null) {
                finalUrl = resp.url.ifBlank { cand }
                passPath = foundPass
                break
            }
        }
        val resolvedPass = passPath ?: return false
        val passUrl = runCatching { URI(finalUrl).resolve(resolvedPass).toString() }.getOrNull() ?: return false
        val finalOrigin = runCatching { URI(finalUrl).let { "${it.scheme}://${it.authority}" } }.getOrNull() ?: return false

        val passResp = runCatching {
            app.get(
                passUrl,
                headers = mapOf("User-Agent" to UA, "Referer" to finalUrl),
                timeout = 10L
            )
        }.getOrNull() ?: return false
        if (passResp.code !in 200..299) return false

        val base = passResp.text.trim().takeIf {
            (it.startsWith("https://") || it.startsWith("http://")) &&
                it.none { ch -> ch.isWhitespace() || ch == '<' || ch == '>' }
        } ?: return false
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val suffix = (1..10).map { chars.random() }.joinToString("")
        val token = passUrl.substringAfterLast('/')
        val mediaUrl = "$base$suffix?token=$token&expiry=${System.currentTimeMillis()}"

        val displayName = if (label.isNotBlank() && !label.equals("DoodStream", true) && !label.startsWith("SERVIDOR", true)) {
            "DoodStream • $label"
        } else {
            "DoodStream"
        }
        callback(
            newExtractorLink(
                source = sourceName,
                name = displayName,
                url = mediaUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "$finalOrigin/"
                this.headers = mapOf("User-Agent" to UA, "Referer" to "$finalOrigin/")
                this.quality = Qualities.P720.value
            }
        )
        return true
    }

    private fun unpackDeanEdwards(payload: String, radix: Int, count: Int, symtab: List<String>): String {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun encodeBase(num: Int, base: Int): String {
            if (num == 0) return "0"
            var n = num
            val sb = StringBuilder()
            while (n > 0) {
                sb.append(alphabet[n % base])
                n /= base
            }
            return sb.reverse().toString()
        }
        val map = HashMap<String, String>(count)
        for (i in 0 until count) {
            val word = symtab.getOrNull(i).orEmpty()
            if (word.isNotEmpty()) {
                map[encodeBase(i, radix)] = word
            }
        }
        return Regex("""\b\w+\b""").replace(payload) { m -> map[m.value] ?: m.value }
    }

    /**
     * Pure-HTTP self-contained MixDrop resolver (handles mixdrop.top -> mxdrop.click redirects
     * and works identically in both CloudStream and NuvioTV).
     */
    suspend fun resolveMixDrop(
        rawUrl: String,
        referer: String,
        label: String,
        sourceName: String = "ComandoPlay",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrl = rawUrl.replaceFirst("/f/", "/e/")
        val resp = runCatching {
            app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "text/html,*/*",
                    "Referer" to referer.ifBlank { "https://comandoplay.tv/" }
                ),
                timeout = 12L
            )
        }.getOrNull() ?: return false
        if (resp.code !in 200..299) return false

        val finalUrl = resp.url.ifBlank { embedUrl }

        val scripts = mutableListOf(resp.text)
        for (m in PACKER_RE.findAll(resp.text)) {
            val p = m.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
            val a = m.groupValues[2].toIntOrNull() ?: continue
            val c = m.groupValues[3].toIntOrNull() ?: continue
            val k = m.groupValues[4].split('|')
            scripts.add(unpackDeanEdwards(p, a, c, k))
        }

        var mp4Url: String? = null
        for (script in scripts) {
            val w = WURL_RE.find(script)?.groupValues?.getOrNull(1)?.replace("\\/", "/")?.trim().orEmpty()
            if (w.isNotBlank() && (w.contains("http", ignoreCase = true) || w.startsWith("//"))) {
                val fixed = if (w.startsWith("//")) "https:$w" else w
                if (fixed.startsWith("http") && !fixed.endsWith(".jpg", true) && !fixed.endsWith(".png", true)) {
                    mp4Url = fixed
                    break
                }
            }
        }
        val finalMp4 = mp4Url ?: return false

        val displayName = if (label.isNotBlank() && !label.equals("MixDrop", true) && !label.startsWith("SERVIDOR", true)) {
            "MixDrop • $label"
        } else {
            "MixDrop"
        }
        callback(
            newExtractorLink(
                source = sourceName,
                name = displayName,
                url = finalMp4,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = finalUrl
                this.headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to finalUrl,
                    "Accept-Language" to "pt-BR,pt;q=0.9"
                )
                this.quality = Qualities.P720.value
            }
        )
        return true
    }

    fun isUpnsUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val isHost = host == "upns.xyz" || host.endsWith(".upns.xyz") ||
            host.endsWith(".upns.online") || host.endsWith(".upns.live") ||
            host.endsWith(".upns.one") || host.endsWith(".upns.ink") ||
            host.endsWith(".seekplays.online") || host == "seekplays.online"
        return isHost && extractUpnsKey(uri) != null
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

    suspend fun resolveUpns(
        sourceUrl: String,
        panelUrl: String,
        label: String,
        sourceName: String = "ComandoPlay",
        callback: (ExtractorLink) -> Unit,
        depth: Int = 0
    ): Boolean {
        if (depth > 2) return false
        val uri = runCatching { URI(sourceUrl) }.getOrNull() ?: return false
        val key = extractUpnsKey(uri) ?: return false
        val base = "${uri.scheme}://${uri.authority}"
        val embedderHost = runCatching { URI(panelUrl).host?.removePrefix("www.") }.getOrNull().orEmpty()

        val cfg = fetchUpnsConfig(base, key, embedderHost) ?: run {
            val r = runCatching {
                app.get("$base/api/public/resolve?file1=${URLEncoder.encode(key, "UTF-8")}",
                    headers = mapOf("User-Agent" to UA, "Referer" to "$base/"), timeout = 8L)
            }.getOrNull()
            val redir = r?.takeIf { it.code in 200..299 }?.let {
                runCatching { JSONObject(it.text.trim()).optString("url").trim() }.getOrNull()
            }?.takeIf { it.startsWith("http") && it != sourceUrl }
            if (redir != null) return resolveUpns(redir, panelUrl, label, sourceName, callback, depth + 1)
            return false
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
        val referer = "$base/"
        for (cand in candidates) {
            val resp = runCatching {
                app.get(cand, headers = mapOf("User-Agent" to UA, "Accept" to "*/*", "Referer" to referer), timeout = 10L)
            }.getOrNull() ?: continue
            if (resp.code !in 200..299 || !resp.text.contains("#EXTM3U")) continue
            val quality = detectQualityFromM3u8(resp.text, Qualities.P720.value)
            callback(
                newExtractorLink(sourceName, if (label.isNotBlank()) "UPNs • $label" else "UPNs", cand, ExtractorLinkType.M3U8) {
                    this.referer = referer
                    this.headers = mapOf("User-Agent" to UA, "Referer" to referer, "Origin" to base)
                    this.quality = quality
                }
            )
            return true
        }
        return false
    }

    private suspend fun fetchUpnsConfig(base: String, key: String, embedder: String): JSONObject? {
        val url = "$base/api/v1/video?id=${URLEncoder.encode(key, "UTF-8")}&w=1280&h=720&r=${URLEncoder.encode(embedder, "UTF-8")}"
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

    private fun jsEncodeUriAndHex(input: String): String {
        val encoded = StringBuilder(input.length * 2)
        for (b in input.toByteArray(Charsets.UTF_8)) {
            val ch = b.toInt() and 0xFF
            if (ch < 128 && JS_ENCODE_URI_SAFE.indexOf(ch.toChar()) >= 0) {
                encoded.append(ch.toChar())
            } else {
                encoded.append('%')
                encoded.append(ch.toString(16).uppercase().padStart(2, '0'))
            }
        }
        val encStr = encoded.toString()
        val hex = StringBuilder(encStr.length * 2)
        for (c in encStr) {
            hex.append(c.code.toString(16).padStart(2, '0'))
        }
        return hex.toString()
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

    /**
     * Resolves FirePlayer `/video/<hash>` embeds (e.g. embedplayer2.xyz/video/<hash>) in pure HTTP.
     */
    suspend fun resolveFirePlayer(
        videoUrl: String,
        referer: String,
        label: String,
        sourceName: String = "ComandoPlay",
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val m = FIREPLAYER_VIDEO_RE.find(videoUrl) ?: return false
        val host = m.groupValues[1]
        val hash = m.groupValues[2]
        val origin = "https://$host"

        val resp = runCatching {
            app.post(
                "$origin/player/index.php?data=$hash&do=getVideo",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to videoUrl,
                    "Origin" to origin,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, */*"
                ),
                data = mapOf("hash" to hash, "r" to referer),
                timeout = 12L
            ).text
        }.getOrNull() ?: return false

        val obj = runCatching { JSONObject(resp) }.getOrNull() ?: return false
        val m3u8 = obj.optString("securedLink").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
            ?: obj.optString("videoSource").replace("\\/", "/").trim().takeIf { it.startsWith("http") }
            ?: return false

        val hlsHeaders = mapOf("User-Agent" to UA, "Referer" to "$origin/", "Origin" to origin)
        val probe = runCatching { app.get(m3u8, headers = hlsHeaders, timeout = 10L) }.getOrNull()
        val quality = if (probe != null && probe.code in 200..299 && probe.text.contains("#EXTM3U")) {
            detectQualityFromM3u8(probe.text, Qualities.P720.value)
        } else {
            Qualities.P720.value
        }

        val displayName = if (label.isNotBlank()) "EmbedPlayer • $label" else "EmbedPlayer"
        callback(
            newExtractorLink(
                source = sourceName,
                name = displayName,
                url = m3u8,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "$origin/"
                this.headers = hlsHeaders
                this.quality = quality
            }
        )
        return true
    }

    /**
     * Resolves embed.embedplayer.site (GStream) series episodes in pure HTTP:
     *  1. GET embedUrl -> extract GStream keys + base API URL
     *  2. POST {apiUrl}getData with Auth0=bin2hex(encodeURI(keysJson))
     *  3. Index arr[0][season-1][episode-1] -> dubbed + subtitled server objects
     *  4. POST {apiUrl}stream with Auth0=bin2hex(encodeURI(serverJson)) -> FirePlayer / HLS URL
     */
    suspend fun resolveEmbedPlayerSite(
        embedUrl: String,
        season: Int,
        episode: Int,
        referer: String,
        sourceName: String = "ComandoPlay",
        subtitleCallback: (SubtitleFile) -> Unit = {},
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(embedUrl, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 12L).text
        }.getOrNull() ?: return false

        val keysJson = GSTREAM_KEYS_RE.find(html)?.groupValues?.get(1)?.trim() ?: return false
        val apiBase = (BASE_ATTR_RE.find(html)?.groupValues?.get(1)?.trim() ?: "https://embed.embedplayer.site/")
            .replace("http://", "https://")
            .let { if (it.endsWith("/")) it else "$it/" }
        val origin = runCatching { URI(apiBase).let { "${it.scheme}://${it.authority}" } }
            .getOrDefault("https://embed.embedplayer.site")

        val dataResp = runCatching {
            app.post(
                "${apiBase}getData",
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to embedUrl,
                    "Origin" to origin,
                    "Accept" to "application/json, */*"
                ),
                data = mapOf("Auth0" to jsEncodeUriAndHex(keysJson)),
                timeout = 12L
            ).text
        }.getOrNull() ?: return false

        val rootArr = runCatching { JSONArray(dataResp.trim()) }.getOrNull() ?: return false
        val seasonsArr = rootArr.optJSONArray(0) ?: return false
        val epArr = seasonsArr.optJSONArray(season - 1) ?: return false
        val epObj = epArr.optJSONObject(episode - 1) ?: return false

        val servers = mutableListOf<Pair<String, JSONObject>>()
        for ((field, lbl) in listOf("dubbed" to "Dublado", "subtitled" to "Legendado")) {
            val arr = epObj.optJSONArray(field) ?: continue
            for (i in 0 until arr.length()) {
                val srv = arr.optJSONObject(i) ?: continue
                servers.add(lbl to srv)
            }
        }
        if (servers.isEmpty()) return false

        return servers.amap { (langLbl, srvObj) ->
            try {
                val streamResp = runCatching {
                    app.post(
                        "${apiBase}stream",
                        headers = mapOf(
                            "User-Agent" to UA,
                            "Referer" to embedUrl,
                            "Origin" to origin,
                            "Accept" to "application/json, */*"
                        ),
                        data = mapOf(
                            "Auth0" to jsEncodeUriAndHex(srvObj.toString()),
                            "referrer" to referer
                        ),
                        timeout = 12L
                    ).text
                }.getOrNull() ?: return@amap false

                val streamJson = runCatching { JSONObject(streamResp.trim()) }.getOrNull() ?: return@amap false
                val sourcesArr = streamJson.optJSONObject("resources")?.optJSONArray("sources") ?: return@amap false
                var ok = false
                for (i in 0 until sourcesArr.length()) {
                    val fileUrl = sourcesArr.optJSONObject(i)?.optString("file")?.replace("\\/", "/")?.trim().orEmpty()
                    if (isBlockedOrTrailer(fileUrl)) continue
                    val resolved = when {
                        isFirePlayerVideo(fileUrl) ->
                            resolveFirePlayer(fileUrl, embedUrl, langLbl, sourceName, callback)
                        isBrStreamUrl(fileUrl) ->
                            resolveBrStream(fileUrl, embedUrl, langLbl, sourceName, subtitleCallback, callback)
                        fileUrl.contains(".m3u8") -> {
                            callback(
                                newExtractorLink(sourceName, "EmbedPlayer • $langLbl", fileUrl, ExtractorLinkType.M3U8) {
                                    this.referer = embedUrl
                                    this.headers = mapOf("User-Agent" to UA, "Referer" to embedUrl)
                                    this.quality = Qualities.P720.value
                                }
                            )
                            true
                        }
                        fileUrl.contains(".mp4") -> {
                            callback(
                                newExtractorLink(sourceName, "EmbedPlayer • $langLbl", fileUrl, ExtractorLinkType.VIDEO) {
                                    this.referer = embedUrl
                                    this.headers = mapOf("User-Agent" to UA, "Referer" to embedUrl)
                                    this.quality = Qualities.P720.value
                                }
                            )
                            true
                        }
                        else -> resolveTargetUrl(langLbl, fileUrl, embedUrl, sourceName, subtitleCallback, callback)
                    }
                    if (resolved) ok = true
                }
                ok
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }.any { it }
    }

    /**
     * Resolves watch.brstream.cc / watch.brplayer.cc in pure HTTP.
     * Keeps master playlist directly when `#EXT-X-MEDIA:TYPE=AUDIO` is present so ExoPlayer
     * preserves both Portuguese and English audio tracks!
     */
    suspend fun resolveBrStream(
        watchUrl: String,
        referer: String,
        label: String,
        sourceName: String = "ComandoPlay",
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

    suspend fun resolveEmbedPlayIcu(
        embedUrl: String,
        referer: String,
        parentLabel: String,
        sourceName: String = "ComandoPlay",
        subtitleCallback: (SubtitleFile) -> Unit = {},
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(embedUrl, headers = mapOf("User-Agent" to UA, "Referer" to referer), timeout = 10L).text
        }.getOrNull() ?: return false

        val targets = mutableListOf<Pair<String, String>>()
        val seen = HashSet<String>()
        for (m in PLAY_VIDEO_BTN_RE.findAll(html)) {
            val u = m.groupValues[1].trim()
            val lbl = m.groupValues[2].replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim().ifBlank { parentLabel }
            if (!isBlockedOrTrailer(u, lbl) && seen.add(u)) {
                targets.add(lbl to u)
            }
        }
        for (m in PLAY_VIDEO_ANY_RE.findAll(html)) {
            val u = m.groupValues[1].trim()
            val lbl = m.groupValues[2].trim().ifBlank { parentLabel }
            if (!isBlockedOrTrailer(u, lbl) && seen.add(u)) {
                targets.add(lbl to u)
            }
        }
        if (targets.isEmpty()) return false

        return targets.amap { (lbl, targetUrl) ->
            resolveTargetUrl(lbl, targetUrl, embedUrl, sourceName, subtitleCallback, callback)
        }.any { it }
    }

    suspend fun resolveTargetUrl(
        label: String,
        targetUrl: String,
        referer: String,
        sourceName: String = "ComandoPlay",
        subtitleCallback: (SubtitleFile) -> Unit = {},
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (isBlockedOrTrailer(targetUrl, label)) return false
        return try {
            when {
                isBrStreamUrl(targetUrl) ->
                    resolveBrStream(targetUrl, referer, label, sourceName, subtitleCallback, callback)
                isEmbedPlayIcu(targetUrl) ->
                    resolveEmbedPlayIcu(targetUrl, referer, label, sourceName, subtitleCallback, callback)
                isUpnsUrl(targetUrl) ->
                    resolveUpns(targetUrl, referer, label, sourceName, callback)
                isMixDropUrl(targetUrl) ->
                    resolveMixDrop(targetUrl, referer, label, sourceName, callback)
                isDoodStreamUrl(targetUrl) ->
                    resolveDoodStream(targetUrl, referer, label, sourceName, callback)
                isVoeUrl(targetUrl) ->
                    resolveVoe(targetUrl, referer, label, sourceName, callback)
                isMorenciusLikeUrl(targetUrl) ->
                    resolveMorenciusLike(targetUrl, referer, label, sourceName, callback)
                isUfoLoadUrl(targetUrl) ->
                    resolveUfoLoad(targetUrl, referer, label, sourceName, callback)
                isFirePlayerVideo(targetUrl) ->
                    resolveFirePlayer(targetUrl, referer, label, sourceName, callback)
                else -> {
                    var extHit = false
                    loadExtractor(targetUrl, referer, subtitleCallback) { link ->
                        if (!isBlockedOrTrailer(link.url, link.name)) {
                            extHit = true
                            callback(link)
                        }
                    }
                    extHit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
}
