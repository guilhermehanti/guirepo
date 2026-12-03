package com.ultracinetv

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolves *.upns.xyz panel players in pure HTTP + AES-128-CBC (no WebView).
 * Mirrors GoAnime's startflix/upns.go protocol.
 */
internal class UpnsResolver {
    companion object {
        private const val AES_KEY = "kiemtienmua911ca"
        private const val AES_IV = "1234567890oiuytr"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val DEFAULT_ORDER = listOf("Cloudflare", "Tiktok", "Google", "In-House")
        private val RESOLUTION_RE = Regex("""RESOLUTION=\d+x(\d+)""")

        fun isUpnsUrl(rawUrl: String): Boolean {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
            val host = uri.host?.lowercase() ?: return false
            val isUpnsHost = host == "upns.xyz" || host.endsWith(".upns.xyz") ||
                host.endsWith(".upns.online") || host.endsWith(".upns.live") ||
                host.endsWith(".upns.one") || host.endsWith(".upns.ink")
            return isUpnsHost && extractKey(uri) != null
        }

        private fun extractKey(uri: URI): String? {
            uri.fragment?.trim('/', ' ')?.takeIf { it.isNotEmpty() }?.let { return it }
            val query = uri.rawQuery ?: return null
            for (pair in query.split('&')) {
                val k = pair.substringBefore('=')
                if (k == "id") {
                    val v = pair.substringAfter('=', "").trim()
                    if (v.isNotEmpty()) return v
                }
            }
            return null
        }
    }

    suspend fun resolve(
        sourceUrl: String,
        panelUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean = resolveInternal(sourceUrl, panelUrl, label, callback, depth = 0)

    private suspend fun resolveInternal(
        sourceUrl: String,
        panelUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
        depth: Int
    ): Boolean {
        if (depth > 2) return false
        val uri = runCatching { URI(sourceUrl) }.getOrNull() ?: return false
        val key = extractKey(uri) ?: return false
        val base = "${uri.scheme}://${uri.authority}"
        val embedderHost = runCatching { URI(panelUrl).host?.removePrefix("www.") }.getOrNull().orEmpty()

        var cfg: JSONObject = fetchConfig(base, key, embedderHost, "") ?: run {
            // Some *.upns.xyz wrappers (e.g. embedplayapiupn.upns.xyz) redirect via /api/public/resolve?file1=
            val redirectUrl = resolvePublicRedirect(base, key)
            if (!redirectUrl.isNullOrBlank() && redirectUrl != sourceUrl) {
                return resolveInternal(redirectUrl, panelUrl, label, callback, depth + 1)
            }
            return false
        }
        val delivery = cfg.optJSONObject("delivery")
        if (delivery != null && delivery.optString("inHouse") == "saturated") {
            val capTok = delivery.optString("capacityToken").trim()
            val capExp = delivery.optString("capacityTokenExpire").trim()
            if (capTok.isNotEmpty() && capExp.isNotEmpty()) {
                val extra = "&capacityToken=${URLEncoder.encode(capTok, "UTF-8")}" +
                    "&capacityTokenExpire=${URLEncoder.encode(capExp, "UTF-8")}"
                fetchConfig(base, key, embedderHost, extra)?.let { cfg = it }
            }
        }
        if (!cfg.optBoolean("player", false)) return false

        val candidates = collectCandidates(cfg)
        if (candidates.isEmpty()) return false

        val referer = "$base/"
        var bestUrl: String? = null
        var bestHeight = 0

        for (cand in candidates) {
            val h = probeHlsHeight(cand, referer)
            if (h != null && h > bestHeight) {
                bestUrl = cand
                bestHeight = h
            } else if (h != null && bestUrl == null) {
                bestUrl = cand
                bestHeight = h
            }
        }
        val finalUrl = bestUrl ?: return false

        callback(
            newExtractorLink(
                source = "UltraCineTV",
                name = "UPNs • $label",
                url = finalUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = referer
                this.headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer, "Origin" to base)
                this.quality = when {
                    bestHeight >= 1080 -> Qualities.P1080.value
                    bestHeight >= 720 -> Qualities.P720.value
                    bestHeight >= 480 -> Qualities.P480.value
                    else -> Qualities.Unknown.value
                }
            }
        )
        return true
    }

    private suspend fun resolvePublicRedirect(base: String, key: String): String? {
        val url = "$base/api/public/resolve?file1=${URLEncoder.encode(key, "UTF-8")}"
        val resp = runCatching {
            app.get(
                url,
                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json, */*", "Referer" to "$base/"),
                timeout = 8L
            )
        }.getOrNull() ?: return null
        if (resp.code !in 200..299) return null
        val obj = runCatching { JSONObject(resp.text.trim()) }.getOrNull() ?: return null
        return obj.optString("url").trim().takeIf { it.startsWith("http") }
    }

    private suspend fun fetchConfig(base: String, key: String, embedderHost: String, extra: String): JSONObject? {
        val url = "$base/api/v1/video?id=${URLEncoder.encode(key, "UTF-8")}&w=1280&h=720&r=${URLEncoder.encode(embedderHost, "UTF-8")}$extra"
        val resp = runCatching {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "*/*",
                    "Referer" to "$base/"
                ),
                timeout = 10L
            )
        }.getOrNull() ?: return null
        if (resp.code !in 200..299) return null
        val plain = decryptHexAesCbc(resp.text.trim()) ?: return null
        return runCatching { JSONObject(plain) }.getOrNull()
    }

    private fun decryptHexAesCbc(hexStr: String): String? {
        if (hexStr.isEmpty() || hexStr.length % 32 != 0) return null
        return runCatching {
            val data = ByteArray(hexStr.length / 2)
            for (i in data.indices) {
                data[i] = hexStr.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
                IvParameterSpec(AES_IV.toByteArray(Charsets.UTF_8))
            )
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun collectCandidates(cfg: JSONObject): List<String> {
        val sc = cfg.optJSONObject("streamingConfig")
        val orderArr = sc?.optJSONArray("order")
        val order = if (orderArr != null && orderArr.length() > 0) {
            (0 until orderArr.length()).mapNotNull { orderArr.optString(it).takeIf { s -> s.isNotBlank() } }
        } else {
            DEFAULT_ORDER
        }
        val adjust = sc?.optJSONObject("adjust")
        val out = mutableListOf<String>()
        val seen = HashSet<String>()
        for (name in order) {
            val rawVal: Any? = when (name) {
                "Cloudflare" -> firstPresent(cfg.opt("cfNative"), cfg.opt("cf"))
                "Tiktok" -> cfg.opt("hlsVideoTiktok")
                "Google" -> cfg.opt("hlsVideoGoogle")
                "In-House" -> cfg.opt("source")
                else -> null
            }
            val url = extractSourceUrl(rawVal, adjust?.optJSONObject(name))
            if (!url.isNullOrBlank() && seen.add(url)) out.add(url)
        }
        return out
    }

    private fun firstPresent(a: Any?, b: Any?): Any? {
        if (a != null && a != JSONObject.NULL && a.toString().isNotBlank()) return a
        if (b != null && b != JSONObject.NULL && b.toString().isNotBlank()) return b
        return null
    }

    private fun extractSourceUrl(v: Any?, adjustObj: JSONObject?): String? {
        if (v == null || v == JSONObject.NULL) return null
        if (v is String) return v.trim().takeIf { it.startsWith("http") }
        if (v !is JSONObject) return null
        val rawUrl = v.optString("url").trim()
        if (!rawUrl.startsWith("http")) return null
        var built = rawUrl
        val domain = v.optString("domain").ifBlank { adjustObj?.optString("domain").orEmpty() }.trim()
        if (domain.isNotEmpty() && built.contains("/hls/")) {
            built = built.replaceFirst("/hls/", "/hlsmod/$domain/")
        }
        val extraParams = LinkedHashMap<String, String>()
        for (layer in listOf(v.optJSONObject("params"), adjustObj?.optJSONObject("params"))) {
            if (layer == null) continue
            val keys = layer.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val pv = layer.optString(k).trim()
                if (pv.isNotEmpty() && !extraParams.containsKey(k)) extraParams[k] = pv
            }
        }
        if (extraParams.isNotEmpty()) {
            val sep = if (built.contains('?')) '&' else '?'
            val q = extraParams.entries.joinToString("&") { (k, pv) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(pv, "UTF-8")}"
            }
            built = "$built$sep$q"
        }
        return built
    }

    private suspend fun probeHlsHeight(masterUrl: String, referer: String): Int? {
        val resp = runCatching {
            app.get(
                masterUrl,
                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*", "Referer" to referer),
                timeout = 10L
            )
        }.getOrNull() ?: return null
        if (resp.code !in 200..299) return null
        val text = resp.text
        if (!text.contains("#EXTM3U")) return null
        return RESOLUTION_RE.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 720
    }
}
