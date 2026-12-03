package com.bludvplay2

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Headless invisible WebView sniffer for VidFast (vidfast.vc / vidfast.pro) embeds.
 * VidFast is a normal Next.js HLS player with NO CAPTCHA / NO Turnstile gate.
 * Captures the HLS master/variant URL + headers and any VTT/SRT subtitle tracks.
 */
internal object VidFastResolver {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val RESOLUTION_RE = Regex("""RESOLUTION=(\d+)x(\d+)""")
    private val ui = Handler(Looper.getMainLooper())

    fun isVidFastUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "vidfast.vc" || host.endsWith(".vidfast.vc") ||
            host == "vidfast.pro" || host.endsWith(".vidfast.pro") ||
            host == "vidfast.in" || host.endsWith(".vidfast.in")
    }

    private fun resolveHostActivity(): Activity? {
        CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
        return runCatching {
            val acra = Class.forName("com.lagradost.cloudstream3.AcraApplication")
            (acra.getMethod("getActivity").invoke(null) as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
        }.getOrNull()
    }

    private data class CapturedStream(
        val url: String,
        val headers: Map<String, String>
    )

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun resolve(
        embedUrl: String,
        pageReferer: String,
        label: String,
        sourceName: String = "BluDVPlay2",
        subtitleCallback: (SubtitleFile) -> Unit = {},
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val activity = resolveHostActivity() ?: return false
        val origin = runCatching { URI(embedUrl).let { "${it.scheme}://${it.authority}" } }
            .getOrDefault("https://vidfast.vc")

        val firstHit = CompletableDeferred<CapturedStream>()
        val capturedStreams = CopyOnWriteArrayList<CapturedStream>()
        val capturedSubs = CopyOnWriteArrayList<Pair<String, String>>()
        val seenUrls = java.util.Collections.synchronizedSet(HashSet<String>())
        var webViewRef: WebView? = null

        ui.post {
            try {
                val wv = WebView(activity)
                webViewRef = wv
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    userAgentString = UA
                    blockNetworkImage = true
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString()?.trim() ?: return null
                        val low = reqUrl.lowercase()

                        // Ignore trackers/analytics/fonts
                        if (low.contains("umami.") || low.contains("cloudflareinsights") ||
                            low.contains("google-analytics") || low.contains("doubleclick") ||
                            low.contains("googlesyndication")
                        ) {
                            return null
                        }

                        // Capture subtitles (.vtt / .srt)
                        if ((low.contains(".vtt") || low.contains(".srt")) &&
                            !low.contains("thumb") && !low.contains("sprite") &&
                            seenUrls.add("sub:$reqUrl")
                        ) {
                            val subLbl = guessSubLabel(reqUrl)
                            capturedSubs.add(subLbl to reqUrl)
                            return null
                        }

                        // Capture HLS master/playlist URLs
                        val isHls = low.contains(".m3u8") ||
                            (low.contains("/playlist/") && low.contains("m3u")) ||
                            (low.contains("master.txt") && !low.contains("robots"))
                        if (isHls && !low.contains("preview") && !low.contains("thumb") &&
                            seenUrls.add("hls:$reqUrl")
                        ) {
                            val hdrs = LinkedHashMap<String, String>()
                            hdrs["User-Agent"] = UA
                            request.requestHeaders?.forEach { (k, v) ->
                                if (k.equals("Referer", true) || k.equals("Origin", true) ||
                                    k.equals("Authorization", true) || k.equals("Cookie", true)
                                ) {
                                    hdrs[k] = v
                                }
                            }
                            if (!hdrs.keys.any { it.equals("Referer", true) }) {
                                hdrs["Referer"] = "$origin/"
                            }
                            if (!hdrs.keys.any { it.equals("Origin", true) }) {
                                hdrs["Origin"] = origin
                            }
                            val cap = CapturedStream(reqUrl, hdrs)
                            capturedStreams.add(cap)
                            if (!firstHit.isCompleted) {
                                firstHit.complete(cap)
                            }
                        }
                        return null
                    }
                }
                wv.loadUrl(embedUrl, mapOf("Referer" to pageReferer.ifBlank { "https://bludvplay2.com/" }))
            } catch (_: Throwable) {
                if (!firstHit.isCompleted) firstHit.cancel()
            }
        }

        try {
            val hit = withTimeoutOrNull(13_000L) { firstHit.await() }
            if (hit != null) {
                // Brief grace period to let subtitle VTT tracks finish requesting
                delay(1_500L)
            }
        } finally {
            ui.post {
                runCatching {
                    webViewRef?.stopLoading()
                    webViewRef?.loadUrl("about:blank")
                    webViewRef?.destroy()
                }
                webViewRef = null
            }
        }

        if (capturedStreams.isEmpty()) return false

        // Emit captured subtitles (Portuguese first)
        capturedSubs.sortedByDescending { (lbl, u) ->
            val t = "$lbl $u".lowercase()
            when {
                t.contains("por") || t.contains("pt-br") || t.contains("brazil") || t.contains("pob") -> 3
                t.contains("eng") -> 2
                else -> 1
            }
        }.distinctBy { it.second }.forEach { (lbl, u) ->
            subtitleCallback(newSubtitleFile(lbl, u))
        }

        var emitted = false
        val cleanLbl = label.ifBlank { "Legendado" }
        // Probe captured streams (prefer master playlist)
        val sortedStreams = capturedStreams.sortedByDescending {
            val low = it.url.lowercase()
            if (low.contains("master") || low.contains("index") || low.contains("playlist")) 2 else 1
        }
        for (stream in sortedStreams) {
            val probe = runCatching {
                app.get(stream.url, headers = stream.headers, timeout = 8L)
            }.getOrNull() ?: continue
            if (probe.code !in 200..299 || !probe.text.contains("#EXTM3U")) continue

            var maxH = 0
            for (m in RESOLUTION_RE.findAll(probe.text)) {
                val h = m.groupValues[2].toIntOrNull() ?: 0
                if (h > maxH) maxH = h
            }
            val quality = when {
                maxH >= 1080 -> Qualities.P1080.value
                maxH >= 720 -> Qualities.P720.value
                maxH >= 480 -> Qualities.P480.value
                else -> Qualities.P1080.value
            }
            val ref = stream.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value ?: "$origin/"
            callback(
                newExtractorLink(
                    source = sourceName,
                    name = "VidFast • $cleanLbl",
                    url = stream.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = ref
                    this.headers = stream.headers
                    this.quality = quality
                }
            )
            emitted = true
            break
        }
        return emitted
    }

    private fun guessSubLabel(url: String): String {
        val low = url.lowercase()
        return when {
            low.contains("pt-br") || low.contains("pob") || low.contains("brazil") -> "Português (BR)"
            low.contains("por") || low.contains("/pt.") || low.contains("_pt") -> "Português"
            low.contains("spa") || low.contains("/es.") || low.contains("_es") -> "Espanhol"
            low.contains("eng") || low.contains("/en.") || low.contains("_en") -> "Inglês"
            else -> "Legenda"
        }
    }
}
