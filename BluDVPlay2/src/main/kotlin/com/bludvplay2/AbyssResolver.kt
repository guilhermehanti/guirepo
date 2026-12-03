package com.bludvplay2

import android.util.Base64
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URI

internal class AbyssResolver(private val proxy: AbyssProxy) {
    companion object {
        private val ABYSS_HOSTS = listOf(
            "abyssplayer.com",
            "embedplayabyss.top",
            "abysscdn.com",
            "abyss.to",
            "short.icu",
            "hydrax.net"
        )

        fun isAbyssUrl(url: String): Boolean {
            val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
            return ABYSS_HOSTS.any { host == it || host.endsWith(".$it") }
        }

        /**
         * Normalizes wrapper URLs like:
         *  - https://embedplayabyss.top/player.html?v=KaARQSUE1&...
         *  - https://player.abyssplayer.com/?v=KaARQSUE1
         * into direct https://abyssplayer.com/<slug> URLs that contain `datas`.
         */
        fun normalizeAbyssUrl(rawUrl: String): String {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return rawUrl
            val host = uri.host?.lowercase() ?: return rawUrl
            if (host.contains("embedplayabyss") || host.startsWith("player.abyssplayer")) {
                val q = uri.rawQuery.orEmpty()
                for (pair in q.split('&')) {
                    if (pair.substringBefore('=') == "v") {
                        val slug = pair.substringAfter('=', "").trim()
                        if (slug.isNotEmpty()) return "https://abyssplayer.com/$slug"
                    }
                }
            }
            return rawUrl
        }
    }

    suspend fun resolve(url: String, parent: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        val targetUrl = normalizeAbyssUrl(url)
        val html = app.get(targetUrl, referer = parent).text
        val encoded = Regex("(?:const|var|let)\\s+datas\\s*=\\s*[\"']([^\"']+)").find(html)?.groupValues?.get(1)
            ?: return false
        val data = JSONObject(String(Base64.decode(encoded, Base64.DEFAULT), Charsets.ISO_8859_1))
        val seed = "${data.get("user_id")}:${data.getString("slug")}:${data.get("md5_id")}"
        val media = if (data.get("media") is JSONObject) data.getJSONObject("media") else JSONObject(
            String(AbyssProtocol.decrypt(data.getString("media").toByteArray(Charsets.ISO_8859_1), seed), Charsets.UTF_8)
        )
        val mp4 = media.getJSONObject("mp4")
        val sources = mp4.getJSONArray("sources")
        val referer = URI(targetUrl).let { "${it.scheme}://${it.authority}/" }

        val activeSources = (0 until sources.length())
            .map { sources.getJSONObject(it) }
            .filter { it.optBoolean("status", false) }
            .sortedWith(
                compareByDescending<JSONObject> {
                    Regex("\\d+").find(it.optString("label", ""))?.value?.toIntOrNull() ?: 0
                }.thenByDescending { it.optLong("size", 0L) }
            )

        val seenQualityCounts = mutableMapOf<Int, Int>()
        var found = false
        for (source in activeSources) {
            val quality = source.optString("label", "MP4")
            val height = Regex("\\d+").find(quality)?.value?.toIntOrNull() ?: Qualities.Unknown.value
            val occurrence = (seenQualityCounts[height] ?: 0) + 1
            seenQualityCounts[height] = occurrence
            val cleanLbl = label.ifBlank { "PT-BR" }
            val linkName = if (occurrence > 1) "Abyss • $cleanLbl (Alt $occurrence)" else "Abyss • $cleanLbl"

            val path = source.optString("path").trimStart('/')
            val base = source.optString("url").trimEnd('/')
            if (path.isBlank() || base.isBlank()) {
                val sub = source.optString("sub")
                val domains = mp4.getJSONArray("domains")
                val domain = (0 until domains.length()).map { domains.getString(it) }
                    .firstOrNull { sub.isNotBlank() && it.contains(sub) && Regex("[a-zA-Z0-9.-]+").matches(it) } ?: continue
                val size = source.getLong("size")
                val route = "/mp4/${data.get("md5_id")}/${source.get("res_id")}/$size?v=${data.getString("slug")}"
                val native = "https://$domain/sora/$size/${AbyssProtocol.legacyToken(route, size)}"
                callback(newExtractorLink("BluDVPlay2", linkName, native, ExtractorLinkType.VIDEO) {
                    this.quality = height
                    this.referer = referer
                })
                found = true
                continue
            }
            if (URI(base).scheme != "https" || path.contains("..")) continue
            val origins = mutableListOf("$base/$path")
            val domains = mp4.optJSONArray("domains")
            if (domains != null) {
                for (j in 0 until domains.length()) {
                    val domain = domains.getString(j)
                    if (Regex("[a-zA-Z0-9.-]+").matches(domain)) origins += "https://$domain/$path"
                }
            }
            val size = source.getLong("size")
            val partSize = source.optLong("partSize").takeIf { it > 0 } ?: size
            val local = proxy.register(
                AbyssProxy.Source(origins.distinct(), size, partSize, path.substringAfterLast('/'), referer)
            )
            callback(newExtractorLink("BluDVPlay2", linkName, local, ExtractorLinkType.VIDEO) {
                this.quality = height
            })
            found = true
        }
        return found
    }
}
