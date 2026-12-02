package com.ultracinetv

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/**
 * Resolves vidsrc.sh / vsembed.ru panel embeds headlessly (no dialog/UI popup):
 *  1. GET {base}/vs_src.php?type={movie|tv}&id={id}
 *  2. GET landing -> window.CFG.playerUrl
 *  3. GET playerUrl -> window.CONFIG (streamBase/api, apiToken)
 *  4. GET stream envelope -> stream_urls (plain or ChaCha20 WASM decrypted via invisible about:blank WebView)
 *  5. Refresh apiToken + GET {streamOrigin}/generate.php?api_token={fresh} -> stamp ?token={jwt}
 *  6. Probe HLS master and emit direct ExtractorLink.
 */
internal class VidSrcDirectResolver {
    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val EMBED_PATH_RE = Regex("""^/embed/(movie|tv|series)(?:/(tt\d+|\d+))?(?:/(\d+))?(?:/(\d+))?/?$""")
        private val ID_RE = Regex("""^(?:tt)?\d+$""")
        private val RESOLUTION_RE = Regex("""RESOLUTION=(\d+)x(\d+)""")
        private val ui = Handler(Looper.getMainLooper())

        fun isDirectVidSrcUrl(rawUrl: String): Boolean {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
            val host = uri.host?.lowercase() ?: return false
            if (host != "vidsrc.sh" && host != "vsembed.ru" && !host.endsWith(".vidsrc.sh")) return false
            return parseEmbedKey(uri) != null
        }

        private data class EmbedKey(
            val base: String,
            val kind: String,
            val id: String,
            val season: Int,
            val episode: Int
        )

        private fun parseEmbedKey(uri: URI): EmbedKey? {
            val path = uri.path ?: return null
            val m = EMBED_PATH_RE.matchEntire(path) ?: return null
            val rawKind = m.groupValues[1]
            val kind = if (rawKind == "movie") "movie" else "tv"
            val q = parseQuery(uri.rawQuery)
            val id = m.groupValues[2].ifBlank {
                if (kind == "movie") q["imdb"].orEmpty().ifBlank { q["tmdb"].orEmpty() }
                else q["tmdb"].orEmpty().ifBlank { q["imdb"].orEmpty() }
            }
            if (!ID_RE.matches(id)) return null
            val season = m.groupValues[3].toIntOrNull() ?: q["season"]?.toIntOrNull() ?: 0
            val episode = m.groupValues[4].toIntOrNull() ?: q["episode"]?.toIntOrNull() ?: 0
            return EmbedKey("${uri.scheme}://${uri.authority}", kind, id, season, episode)
        }

        private fun parseQuery(rawQuery: String?): Map<String, String> {
            if (rawQuery.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (part in rawQuery.split('&')) {
                val k = part.substringBefore('=').trim()
                if (k.isNotEmpty()) out[k] = part.substringAfter('=', "").trim()
            }
            return out
        }

        private fun resolveHostActivity(): Activity? {
            CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
            return runCatching {
                val acra = Class.forName("com.lagradost.cloudstream3.AcraApplication")
                (acra.getMethod("getActivity").invoke(null) as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
            }.getOrNull()
        }
    }

    suspend fun resolve(
        sourceUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val uri = runCatching { URI(sourceUrl) }.getOrNull() ?: return false
        val key = parseEmbedKey(uri) ?: return false

        // Step 1: vs_src.php
        val vsUrl = "${key.base}/vs_src.php?type=${key.kind}&id=${URLEncoder.encode(key.id, "UTF-8")}"
        val vsResp = runCatching {
            app.get(vsUrl, headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json, */*"), timeout = 6L)
        }.getOrNull() ?: return false
        if (vsResp.code !in 200..299) return false
        val landing = runCatching { JSONObject(vsResp.text.removePrefix("\uFEFF")).optString("src").trim() }.getOrNull()
        if (landing.isNullOrBlank()) return false

        // Step 2: Landing -> window.CFG.playerUrl
        val landResp = runCatching {
            app.get(landing, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "${key.base}/"), timeout = 8L)
        }.getOrNull() ?: return false
        if (landResp.code !in 200..299) return false
        val cfgObj = extractWindowJson(landResp.text, "window.CFG") ?: return false
        val playerRef = cfgObj.optString("playerUrl").trim()
        if (playerRef.isEmpty()) return false
        val playerUrl = absolutize(playerRef, landing)

        // Step 3: Player page -> window.CONFIG
        val playerResp = runCatching {
            app.get(playerUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to landing), timeout = 8L)
        }.getOrNull() ?: return false
        if (playerResp.code !in 200..299) return false
        val config = extractWindowJson(playerResp.text, "window.CONFIG") ?: return false
        val streamBase = config.optString("streamBase").trim()
        val dataBase = streamBase.ifEmpty { config.optString("api").trim() }
        val apiToken = config.optString("apiToken").trim()
        if (dataBase.isEmpty()) return false

        var season = key.season
        var episode = key.episode
        val isSeries = key.kind == "tv" || streamBase.isNotEmpty()
        if (isSeries && (season <= 0 || episode <= 0)) {
            runCatching {
                val epsText = app.get(dataBase, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to playerUrl), timeout = 6L).text
                val d = JSONObject(epsText.removePrefix("\uFEFF")).optJSONObject("data")
                if (d != null) {
                    if (season <= 0) season = d.optInt("season", 1)
                    if (episode <= 0) episode = d.optString("episode").toIntOrNull() ?: d.optInt("episode", 1)
                }
            }
        }

        // Step 4: Stream envelope (+ decrypt WASM headlessly if protected)
        val urls = fetchStreamUrls(playerUrl, dataBase, isSeries, season, episode, apiToken, allowRetry = true)
            ?: return false
        if (urls.isEmpty()) return false

        // Step 5: Mint fresh host token + probe first playable master
        val playerOrigin = runCatching { URI(playerUrl).let { "${it.scheme}://${it.authority}" } }.getOrDefault(key.base)
        val referer = "$playerOrigin/"
        val hostAuth = refreshApiToken(playerUrl) ?: apiToken

        for (rawMaster in urls) {
            val mu = runCatching { URI(rawMaster.trim()) }.getOrNull() ?: continue
            val mOrigin = "${mu.scheme}://${mu.authority}"
            val hostTok = fetchHostToken(mOrigin, referer, playerUrl, hostAuth) ?: continue
            val sep = if (rawMaster.contains('?')) '&' else '?'
            val stamped = "$rawMaster${sep}token=${URLEncoder.encode(hostTok, "UTF-8")}"
            val probed = probeMaster(stamped, referer, playerOrigin) ?: continue
            val localMasterUrl = VidSrcLocalM3u8Server.registerPlaylist(
                upstreamUrl = stamped,
                rawPlaylist = probed.playlistText,
                token = hostTok,
                referer = referer,
                origin = playerOrigin,
                userAgent = USER_AGENT
            )

            val cleanLabel = if (label.contains("VidSrc", true)) "$label (Direto)" else "VidSrc Direto • $label"
            callback(
                newExtractorLink(
                    source = "UltraCineTV",
                    name = cleanLabel,
                    url = localMasterUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = referer
                    this.headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer, "Origin" to playerOrigin)
                    this.quality = when {
                        probed.maxWidth >= 1900 || probed.maxHeight >= 1080 -> Qualities.P1080.value
                        probed.maxWidth >= 1200 || probed.maxHeight >= 720 -> Qualities.P720.value
                        probed.maxHeight >= 480 -> Qualities.P480.value
                        else -> Qualities.Unknown.value
                    }
                }
            )
            return true
        }
        return false
    }

    private suspend fun fetchStreamUrls(
        playerUrl: String,
        dataBase: String,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        apiToken: String,
        allowRetry: Boolean
    ): List<String>? {
        val sb = StringBuilder(dataBase)
        var sep = if (dataBase.contains('?')) '&' else '?'
        if (isSeries) {
            if (season > 0) { sb.append(sep).append("season=").append(season); sep = '&' }
            if (episode > 0) { sb.append(sep).append("episode=").append(episode); sep = '&' }
        }
        sb.append(sep).append("stream_urls=&api_token=").append(URLEncoder.encode(apiToken, "UTF-8"))

        val resp = runCatching {
            app.get(sb.toString(), headers = mapOf("User-Agent" to USER_AGENT, "Referer" to playerUrl), timeout = 8L)
        }.getOrNull() ?: return null
        if (resp.code !in 200..299 && resp.code != 403) return null

        val env = runCatching { JSONObject(resp.text.removePrefix("\uFEFF")) }.getOrNull() ?: return null
        val statusCode = env.optInt("status_code", env.optString("status_code").toIntOrNull() ?: 200)
        if (statusCode == 403 && allowRetry) {
            val fresh = refreshApiToken(playerUrl)
            if (!fresh.isNullOrBlank() && fresh != apiToken) {
                return fetchStreamUrls(playerUrl, dataBase, isSeries, season, episode, fresh, allowRetry = false)
            }
            return null
        }
        if (statusCode != 200) return null

        val data = env.optJSONObject("data") ?: return null
        val rawUrls = data.opt("stream_urls") ?: return null
        if (rawUrls is JSONArray) {
            return (0 until rawUrls.length()).mapNotNull { rawUrls.optString(it).trim().takeIf { s -> s.startsWith("http") } }
        }
        val encStr = rawUrls.toString().trim()
        if (encStr.isEmpty()) return null

        val vs = env.optJSONObject("vs")
        val wasmInline = vs?.optString("wasm")?.trim().orEmpty()
        val wasmUrl = vs?.optString("wasm_url")?.trim().orEmpty()
        if (wasmInline.isNotEmpty() || wasmUrl.isNotEmpty()) {
            val wasmB64 = if (wasmInline.isNotEmpty()) {
                wasmInline
            } else {
                val resolvedWasmUrl = absolutize(wasmUrl, dataBase)
                val wBytes = runCatching {
                    app.get(resolvedWasmUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to playerUrl), timeout = 8L)
                        .okhttpResponse.use { ok -> if (ok.code in 200..299) ok.body?.bytes() else null }
                }.getOrNull() ?: return null
                Base64.encodeToString(wBytes, Base64.NO_WRAP)
            }
            val plain = decryptWasmHeadless(wasmB64, encStr) ?: return null
            return plain.lineSequence().map { it.trim() }.filter { it.startsWith("http") }.toList()
        }
        return encStr.lineSequence().map { it.trim() }.filter { it.startsWith("http") }.toList()
    }

    /**
     * Runs the tiny (~7 KB) VidSrc ChaCha20 WASM decryptor inside an off-screen about:blank WebView
     * (no Dialog, no network access, destroyed immediately after returning plaintext).
     */
    private suspend fun decryptWasmHeadless(wasmB64: String, encB64: String): String? {
        val activity = resolveHostActivity() ?: return null
        val result = CompletableDeferred<String?>()
        val safeWasm = JSONObject.quote(wasmB64)
        val safeEnc = JSONObject.quote(encB64)

        val html = """<!doctype html><script>
            (async()=>{
              try{
                const wb=Uint8Array.from(atob($safeWasm),c=>c.charCodeAt(0));
                const eb=Uint8Array.from(atob($safeEnc),c=>c.charCodeAt(0));
                const {instance}=await WebAssembly.instantiate(wb,{});
                const {alloc,decrypt,memory}=instance.exports;
                const ptr=alloc(eb.length);
                new Uint8Array(memory.buffer,ptr,eb.length).set(eb);
                const outLen=decrypt(ptr,eb.length);
                const plain=new TextDecoder().decode(new Uint8Array(memory.buffer,ptr+12,outLen));
                window.__VSRES=JSON.stringify({ok:true,plain});
              }catch(e){
                window.__VSRES=JSON.stringify({ok:false,err:String(e)});
              }
            })();
        </script>""".trimIndent()

        var webRef: WebView? = null
        ui.post {
            try {
                val wv = WebView(activity)
                webRef = wv
                wv.settings.javaScriptEnabled = true
                wv.settings.allowFileAccess = false
                wv.settings.allowContentAccess = false
                wv.loadDataWithBaseURL("https://localhost/", html, "text/html", "UTF-8", null)
                var polls = 0
                fun poll() {
                    if (result.isCompleted) return
                    wv.evaluateJavascript("window.__VSRES||''") { raw ->
                        val cleaned = raw?.trim().orEmpty()
                        if (cleaned.length > 2 && cleaned != "\"\"" && cleaned != "null") {
                            val jsonStr = runCatching { JSONObject("{\"v\":$cleaned}").optString("v") }.getOrNull()
                            val obj = jsonStr?.let { runCatching { JSONObject(it) }.getOrNull() }
                            if (obj != null && obj.optBoolean("ok", false)) {
                                result.complete(obj.optString("plain"))
                            } else {
                                result.complete(null)
                            }
                            runCatching { wv.destroy() }
                        } else if (++polls < 30) {
                            ui.postDelayed({ poll() }, 50)
                        } else {
                            result.complete(null)
                            runCatching { wv.destroy() }
                        }
                    }
                }
                ui.postDelayed({ poll() }, 60)
            } catch (_: Throwable) {
                result.complete(null)
            }
        }
        return try {
            withTimeoutOrNull(3500L) { result.await() }
        } finally {
            ui.post { runCatching { webRef?.destroy() } }
        }
    }

    private suspend fun refreshApiToken(playerUrl: String): String? {
        val resp = runCatching {
            app.get(playerUrl, headers = mapOf("User-Agent" to USER_AGENT), timeout = 6L)
        }.getOrNull() ?: return null
        if (resp.code !in 200..299) return null
        return extractWindowJson(resp.text, "window.CONFIG")?.optString("apiToken")?.trim()?.takeIf { it.isNotEmpty() }
    }

    private suspend fun fetchHostToken(origin: String, referer: String, playerUrl: String, apiToken: String): String? {
        suspend fun once(tok: String): Pair<Int, String> {
            val u = if (tok.isNotEmpty()) "$origin/generate.php?api_token=${URLEncoder.encode(tok, "UTF-8")}"
            else "$origin/generate.php"
            val r = runCatching {
                app.get(u, headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*", "Referer" to referer), timeout = 8L)
            }.getOrNull() ?: return 0 to ""
            return r.code to r.text.trim()
        }

        var (code, text) = once(apiToken)
        if (code == 403 && playerUrl.isNotEmpty()) {
            val fresh = refreshApiToken(playerUrl)
            if (!fresh.isNullOrBlank() && fresh != apiToken) {
                val retry = once(fresh)
                code = retry.first
                text = retry.second
            }
        }
        if (code !in 200..299 || text.isEmpty()) return null
        if (text.startsWith("{")) {
            val obj = runCatching { JSONObject(text) }.getOrNull() ?: return null
            return obj.optString("token").ifBlank { obj.optString("data") }.trim().takeIf { it.isNotEmpty() }
        }
        return text
    }

    private data class MasterProbe(val playlistText: String, val maxWidth: Int, val maxHeight: Int)

    private suspend fun probeMaster(masterUrl: String, referer: String, origin: String): MasterProbe? {
        val resp = runCatching {
            app.get(
                masterUrl,
                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "*/*", "Referer" to referer, "Origin" to origin),
                timeout = 10L
            )
        }.getOrNull() ?: return null
        if (resp.code !in 200..299) return null
        val text = resp.text
        if (!text.contains("#EXTM3U")) return null
        var maxW = 0
        var maxH = 0
        for (m in RESOLUTION_RE.findAll(text)) {
            val w = m.groupValues[1].toIntOrNull() ?: 0
            val h = m.groupValues[2].toIntOrNull() ?: 0
            if (w > maxW) maxW = w
            if (h > maxH) maxH = h
        }
        return MasterProbe(text, maxW, if (maxH > 0) maxH else 720)
    }

    private fun extractWindowJson(body: String, marker: String): JSONObject? {
        val idx = body.indexOf(marker)
        if (idx < 0) return null
        val brace = body.indexOf('{', idx)
        if (brace < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in brace until body.length) {
            val c = body[i]
            if (inStr) {
                if (esc) esc = false
                else if (c == '\\') esc = true
                else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return runCatching { JSONObject(body.substring(brace, i + 1)) }.getOrNull()
                        }
                    }
                }
            }
        }
        return null
    }

    private fun absolutize(ref: String, pageUrl: String): String {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
        return runCatching { URI(pageUrl).resolve(ref).toString() }.getOrDefault(ref)
    }
}
