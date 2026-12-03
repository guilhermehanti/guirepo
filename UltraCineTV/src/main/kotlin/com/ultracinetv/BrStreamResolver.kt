package com.ultracinetv

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URI

/**
 * Pure-HTTP resolver for watch.brstream.cc / watch.brplayer.cc embeds (zero WebView).
 * Extracts `var video = { uid, md5, id, status }` -> `/m3u8/{uid}/{md5}/master.txt`,
 * verifies `#EXTM3U` before emitting links, and forwards any VTT/SRT subtitles.
 */
internal class BrStreamResolver {
    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val VIDEO_OBJ_RE = Regex("""var\s+video\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
        private val RESOLUTION_RE = Regex("""RESOLUTION=(\d+)x(\d+)""")
        private val TRACK_OBJ_RE = Regex("""\{[^{}]*"file"\s*:\s*"([^"]+\.(?:vtt|srt)[^"]*)"[^{}]*\}""", RegexOption.IGNORE_CASE)
        private val LABEL_RE = Regex(""""label"\s*:\s*"([^"]+)"""")
        private val DIRECT_M3U8_RE = Regex("""["'](https?://[^"']+\.m3u8[^"']*|/m3u8/[^"']+\.txt[^"']*)["']""")

        fun isBrStreamUrl(rawUrl: String): Boolean {
            val host = runCatching { URI(rawUrl).host?.lowercase() }.getOrNull() ?: return false
            return host == "watch.brstream.cc" || host == "watch.brplayer.cc" ||
                host.endsWith(".brstream.cc") || host.endsWith(".brplayer.cc")
        }
    }

    suspend fun resolve(
        watchUrl: String,
        pageReferer: String,
        label: String,
        sourceName: String = "UltraCineTV",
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
                    "Accept" to "text/html,application/xhtml+xml,*/*",
                    "Accept-Language" to "pt-BR,pt;q=0.9",
                    "Referer" to pageReferer.ifBlank { "$origin/" }
                ),
                timeout = 12L
            ).text
        }.getOrNull() ?: return false

        emitSubtitles(html, origin, subtitleCallback)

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

        val hlsHeaders = mapOf(
            "User-Agent" to UA,
            "Referer" to watchUrl,
            "Origin" to origin
        )

        // Probe master playlist to make sure it returns a real #EXTM3U (skip dead/broken uploads)
        val probeResp = runCatching {
            app.get(finalMaster, headers = hlsHeaders, timeout = 10L)
        }.getOrNull() ?: return false
        if (probeResp.code !in 200..299 || !probeResp.text.contains("#EXTM3U")) return false

        val displayName = if (label.contains("BrStream", true)) label else "BrStream • $label"
        val hasSeparateAudio = probeResp.text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)

        if (!hasSeparateAudio) {
            val generated = runCatching {
                M3u8Helper.generateM3u8(
                    source = sourceName,
                    streamUrl = finalMaster,
                    referer = watchUrl,
                    headers = hlsHeaders
                )
            }.getOrDefault(emptyList())

            if (generated.isNotEmpty()) {
                generated.forEach { link ->
                    callback(
                        newExtractorLink(
                            source = sourceName,
                            name = displayName,
                            url = link.url,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = watchUrl
                            this.headers = hlsHeaders
                            this.quality = link.quality
                        }
                    )
                }
                return true
            }
        }

        var maxW = 0
        var maxH = 0
        for (m in RESOLUTION_RE.findAll(probeResp.text)) {
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            if (w > maxW) maxW = w
            if (h > maxH) maxH = h
        }
        val detectedQuality = when {
            maxW >= 1900 || maxH >= 1080 -> Qualities.P1080.value
            maxW >= 1200 || maxH >= 720 -> Qualities.P720.value
            maxH >= 480 -> Qualities.P480.value
            else -> Qualities.P720.value
        }

        callback(
            newExtractorLink(
                source = sourceName,
                name = displayName,
                url = finalMaster,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = watchUrl
                this.headers = hlsHeaders
                this.quality = detectedQuality
            }
        )
        return true
    }

    private suspend fun emitSubtitles(html: String, origin: String, subtitleCallback: (SubtitleFile) -> Unit) {
        val unescaped = html.replace("\\/", "/")
        val seen = HashSet<String>()
        for (m in TRACK_OBJ_RE.findAll(unescaped)) {
            val block = m.value
            if (block.contains("thumbnails", ignoreCase = true)) continue
            var u = m.groupValues[1].trim()
            if (u.startsWith("/")) u = "$origin$u"
            if (!u.startsWith("http") || !seen.add(u)) continue
            val lbl = LABEL_RE.find(block)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { "Português" } ?: "Português"
            subtitleCallback(newSubtitleFile(lbl, u))
        }
    }
}
