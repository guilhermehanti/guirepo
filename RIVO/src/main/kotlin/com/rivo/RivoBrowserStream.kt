package com.rivo

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Visible interactive WebView dialog + local HTTP proxy for RIVO.
 * Used as a fallback when direct HTTP calls to `f.rivo.st/api/source/...`
 * are rejected with 403 Forbidden.
 *
 * Loads RIVO's embed player (`https://f.rivo.st/embed/...`) inside a visible
 * fullscreen dialog hosted on `https://rivo.st/` (matching `frame-ancestors`
 * CSP and `Referer`), without spoofing attestation or auto-clicking widgets.
 * Once the player starts requesting an HLS stream (`/api/hls-proxy` or `.m3u8`),
 * this helper captures the stream URL + headers/cookies, dismisses the dialog,
 * and proxies the rewritten HLS playlist and segments locally to ExoPlayer.
 */
internal class RivoBrowserStream : Closeable {
    enum class Provider { RIVO, CINESRC }

    private val ui = Handler(Looper.getMainLooper())

    private fun resolveHostActivity(): Activity? {
        CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
        return try {
            val acra = Class.forName("com.lagradost.cloudstream3.AcraApplication")
            val act = acra.getMethod("getActivity").invoke(null) as? Activity
            act?.takeIf { !it.isFinishing && !it.isDestroyed }
        } catch (_: Throwable) {
            null
        }
    }

    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val secret = UUID.randomUUID().toString()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(
        6, 6, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { task -> Thread(task, "RIVO-stream").apply { isDaemon = true } }
    )
    private val http = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()
    private val probeHttp = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile private var closed = false

    init {
        Thread({
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                clients += socket
                try {
                    workers.execute { serve(socket) }
                } catch (_: Exception) {
                    clients -= socket
                    runCatching { socket.close() }
                }
            }
        }, "RIVO-listener").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun register(
        embedUrl: String,
        label: String,
        provider: Provider = Provider.RIVO,
        serverId: String? = null,
        serverLabel: String? = null,
        fallbackServers: List<Pair<String, String>> = emptyList()
    ): String {
        check(!closed)
        val cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(20)
        sessions.values.filter { it.touched < cutoff }.forEach {
            sessions.remove(it.id)
            it.close()
        }
        val sessionKey = "${provider.name}|$embedUrl|${serverId.orEmpty()}"
        sessions.values.firstOrNull { it.sessionKey == sessionKey }?.let {
            it.touched = System.currentTimeMillis()
            return localUrl(it.id, "master.m3u8")
        }
        while (sessions.size >= 128) {
            val oldest = sessions.values.minByOrNull { it.touched } ?: break
            sessions.remove(oldest.id)
            oldest.close()
        }
        val session = Session(embedUrl, label, provider, serverId, serverLabel, fallbackServers, sessionKey)
        sessions[session.id] = session
        return localUrl(session.id, "master.m3u8")
    }

    private fun localUrl(sessionId: String, resource: String): String =
        "http://127.0.0.1:${server.localPort}/$secret/$sessionId/$resource"

    private data class CapturedMedia(
        val url: String,
        val finalUrl: String,
        val headers: Map<String, String>,
        val userAgent: String,
        val isHls: Boolean,
        val stripReferer: Boolean = false,
        val initialPlaylist: ByteArray? = null
    )

    private inner class Session(
        val embedUrl: String,
        val label: String,
        val provider: Provider,
        val serverId: String?,
        val serverLabel: String?,
        val fallbackServers: List<Pair<String, String>>,
        val sessionKey: String
    ) : Closeable {
        val id = UUID.randomUUID().toString()
        @Volatile var touched = System.currentTimeMillis()
        private val captured = CompletableDeferred<CapturedMedia>()
        private val resources = ConcurrentHashMap<String, String>()
        private val reverseResources = ConcurrentHashMap<String, String>()
        private val loggedFirstChunk = AtomicBoolean(false)
        private val usedIframeFallback = AtomicBoolean(false)
        private var started = false
        @Volatile private var disposed = false
        private var browser: WebView? = null
        private var dialog: Dialog? = null
        @Volatile var browserUserAgent: String = DEFAULT_UA

        @Synchronized
        fun start() {
            check(!disposed)
            if (started) return
            started = true
            ui.post {
                try {
                    val activity = resolveHostActivity() ?: error("Host activity indisponível")
                    val web = WebView(activity).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                    }
                    browser = web
                    browserUserAgent = web.settings.userAgentString?.takeIf { it.isNotBlank() } ?: DEFAULT_UA
                    web.settings.javaScriptEnabled = true
                    web.settings.domStorageEnabled = true
                    web.settings.mediaPlaybackRequiresUserGesture = false
                    web.settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    web.settings.setSupportMultipleWindows(false)
                    web.settings.javaScriptCanOpenWindowsAutomatically = false
                    web.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
                        ): Boolean = false
                    }
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

                    web.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            runCatching { CookieManager.getInstance().flush() }
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            Log.w(TAG, "onReceivedError: ${request?.url} -> ${error?.errorCode} ${error?.description}")
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            val status = errorResponse?.statusCode ?: 0
                            Log.w(TAG, "onReceivedHttpError: ${request?.url} -> HTTP $status (main=${request?.isForMainFrame})")
                            if (provider == Provider.RIVO &&
                                request?.isForMainFrame == true &&
                                status == 403 &&
                                view != null &&
                                usedIframeFallback.compareAndSet(false, true)
                            ) {
                                ui.post { loadRivoIframeFallback(view) }
                            }
                        }

                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest
                        ): WebResourceResponse? {
                            if (!request.method.equals("GET", ignoreCase = true)) return null
                            val uri = request.url
                            val scheme = uri.scheme?.lowercase() ?: return null
                            if (scheme != "https" && scheme != "http") return null
                            val host = uri.host?.lowercase() ?: return null
                            val reqPath = uri.path.orEmpty()
                            val fullUrl = uri.toString()

                            if (isBlockedAdHost(host)) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }

                            // When a specific RIVO server was selected in CloudStream/Nuvio, place it
                            // FIRST in `/api/servers` while keeping the remaining servers as fallback
                            // (matching CineSrc's server-order behavior). For Splaturn, adjust its
                            // label slightly so f.rivo.st does not auto-skip it on initial load.
                            if (provider == Provider.RIVO && serverId != null && host.endsWith("rivo.st") && reqPath == "/api/servers") {
                                val ordered = ArrayList<Pair<String, String>>()
                                val chosenLabel = (serverLabel ?: "Server $serverId").let {
                                    if (it.equals("Splaturn", ignoreCase = true)) "Splaturn (Direct)" else it
                                }
                                ordered.add(serverId to chosenLabel)
                                val basePool = fallbackServers.ifEmpty { DEFAULT_RIVO_SERVERS }
                                for ((fid, flbl) in basePool) {
                                    if (fid != serverId) ordered.add(fid to flbl)
                                }
                                val arrJson = ordered.joinToString(",") { (fid, flbl) ->
                                    """{"id":${org.json.JSONObject.quote(fid)},"label":${org.json.JSONObject.quote(flbl)}}"""
                                }
                                val body = """{"servers":[$arrJson]}""".toByteArray(Charsets.UTF_8)
                                return WebResourceResponse(
                                    "application/json",
                                    "utf-8",
                                    200,
                                    "OK",
                                    mapOf(
                                        "Access-Control-Allow-Origin" to "*",
                                        "Cache-Control" to "no-store"
                                    ),
                                    ByteArrayInputStream(body)
                                )
                            }

                            val candidate = inspectStreamCandidate(fullUrl, host, reqPath, request.requestHeaders)
                            if (candidate != null) {
                                val verified = verifyAndEnrichCandidate(candidate)
                                if (verified != null) {
                                    Log.i(TAG, "CAPTURED verified stream: ${verified.finalUrl} (stripRef=${verified.stripReferer})")
                                    ui.post { completeWith(verified) }
                                    return WebResourceResponse("application/vnd.apple.mpegurl", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                } else {
                                    Log.w(TAG, "Skipping non-playable candidate: $fullUrl")
                                }
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest
                        ): Boolean {
                            val scheme = request.url.scheme?.lowercase().orEmpty()
                            if (scheme != "http" && scheme != "https") return true
                            val host = request.url.host?.lowercase().orEmpty()
                            if (isBlockedAdHost(host)) return true
                            if (request.isForMainFrame) {
                                val allowed = host == "rivo.st" || host.endsWith(".rivo.st") ||
                                    host == "cinesrc.st" || host.endsWith(".cinesrc.st")
                                if (!allowed) return true
                            }
                            return false
                        }
                    }

                    val layout = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(Color.rgb(12, 12, 16))
                    }
                    val topBar = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(24, 14, 24, 14)
                    }
                    val titleView = TextView(activity).apply {
                        text = "$label — Aguarde ou selecione o servidor no player"
                        setTextColor(Color.WHITE)
                        textSize = 15f
                    }
                    val reloadBtn = Button(activity).apply {
                        text = "Recarregar"
                        setOnClickListener { loadEmbedHtml(web) }
                    }
                    val cancelBtn = Button(activity).apply {
                        text = "Cancelar"
                        setOnClickListener { fail(IllegalStateException("Reprodução cancelada")) }
                    }
                    topBar.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    topBar.addView(reloadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    topBar.addView(cancelBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    layout.addView(topBar, LinearLayout.LayoutParams(-1, -2))
                    layout.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))

                    dialog = Dialog(activity).also { d ->
                        d.setContentView(layout)
                        d.setOnCancelListener { fail(IllegalStateException("Reprodução cancelada")) }
                        d.show()
                        d.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    }

                    loadEmbedHtml(web)
                    web.requestFocus()

                    ui.postDelayed({
                        if (!captured.isCompleted) {
                            fail(IllegalStateException("Tempo esgotado aguardando o player do RIVO"))
                        }
                    }, 150_000L)
                } catch (e: Exception) {
                    fail(e)
                }
            }
        }

        private fun loadEmbedHtml(web: WebView) {
            if (provider == Provider.CINESRC) {
                val safeEmbedJs = org.json.JSONObject.quote(embedUrl)
                val orderStmt = if (!serverId.isNullOrBlank()) {
                    // CineSrc's d0() re-inserts any missing server before a 1-item array to minimize
                    // inversions. Including all known server IDs with the selected server at index 0
                    // guarantees CineSrc requests the chosen server first while keeping full fallback.
                    val fullOrder = buildList {
                        add(serverId)
                        for (id in DEFAULT_CINESRC_SERVERS) {
                            if (!id.equals(serverId, ignoreCase = true)) add(id)
                        }
                    }
                    val orderJson = fullOrder.joinToString(",", "[", "]") { org.json.JSONObject.quote(it) }
                    "localStorage.setItem('server-order', JSON.stringify($orderJson));"
                } else {
                    "localStorage.removeItem('server-order');"
                }
                val bootHtml = "<!doctype html><html><body style='margin:0;background:#000'>" +
                    "<script>try{$orderStmt}catch(e){};window.location.replace($safeEmbedJs);</script>" +
                    "</body></html>"
                web.loadDataWithBaseURL("https://cinesrc.st/", bootHtml, "text/html", "UTF-8", null)
                return
            }
            usedIframeFallback.set(false)
            // Load f.rivo.st directly as the top-level first-party document with Referer: https://rivo.st/
            // so Sec-Fetch-Site is strictly same-origin on /api/source and __Host-rivo_stream cookies
            // (required by Elsa) are stored first-party in CookieManager.
            web.loadUrl(embedUrl, mapOf("Referer" to "https://rivo.st/"))
        }

        private fun loadRivoIframeFallback(web: WebView) {
            val safeEmbed = embedUrl.replace("\"", "&quot;")
            val html = "<!doctype html><meta name=viewport content=width=device-width,initial-scale=1>" +
                "<style>html,body,iframe{margin:0;width:100%;height:100%;border:0;background:#000}</style>" +
                "<iframe src=\"$safeEmbed\" allow=\"autoplay *; encrypted-media *; picture-in-picture *; fullscreen *\" allowfullscreen></iframe>"
            web.loadDataWithBaseURL("https://rivo.st/", html, "text/html", "UTF-8", "https://rivo.st/")
        }

        private fun inspectStreamCandidate(
            fullUrl: String,
            host: String,
            path: String,
            reqHeaders: Map<String, String>?
        ): CapturedMedia? {
            if (captured.isCompleted) return null
            if (isIgnoredHost(host)) return null
            val lowerUrl = fullUrl.lowercase()
            val lowerPath = path.lowercase()

            // RIVO's HLS proxy endpoint on f.rivo.st / 67.rivo.st / b.rivo.st
            val isRivoHlsProxy = host.endsWith("rivo.st") && (
                lowerPath.startsWith("/api/hls-proxy") ||
                    lowerPath.startsWith("/api/proxy") ||
                    lowerPath.contains("m3u8-proxy") ||
                    (lowerPath == "/proxy" && lowerUrl.contains("u="))
                )
            if (isRivoHlsProxy) {
                if (lowerUrl.contains("subtitle") || lowerUrl.contains(".vtt") || lowerUrl.contains(".srt")) return null
                if (lowerUrl.contains(".ts&") || lowerUrl.endsWith(".ts") || lowerUrl.contains(".m4s")) return null
                val hdrs = LinkedHashMap<String, String>()
                reqHeaders?.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) hdrs[k] = v }
                if (!hdrs.keys.any { it.equals("Referer", true) }) hdrs["Referer"] = "https://f.rivo.st/"
                return CapturedMedia(fullUrl, fullUrl, hdrs, browserUserAgent, isHls = true)
            }

            if (host.endsWith("rivo.st") && lowerPath.startsWith("/api/")) return null
            if (host.endsWith("cinesrc.st") && lowerPath.startsWith("/api/")) return null
            if (isNonManifestExtension(lowerPath)) return null

            val isHls = lowerPath.endsWith(".m3u8") ||
                lowerUrl.contains(".m3u8") ||
                lowerPath.contains("m3u8") ||
                lowerPath.endsWith("/master.txt")
            if (!isHls) return null
            if (lowerUrl.contains("subtitle") || lowerUrl.contains(".vtt") || lowerUrl.contains(".srt")) return null
            if (lowerUrl.contains(".ts&") || lowerUrl.endsWith(".ts") || lowerUrl.contains(".m4s")) return null

            val defaultRef = if (provider == Provider.CINESRC) "https://cinesrc.st/" else "https://f.rivo.st/"
            val hdrs = LinkedHashMap<String, String>()
            reqHeaders?.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) hdrs[k] = v }
            if (!hdrs.keys.any { it.equals("Referer", true) }) hdrs["Referer"] = defaultRef
            return CapturedMedia(fullUrl, fullUrl, hdrs, browserUserAgent, isHls = true)
        }

        private fun verifyAndEnrichCandidate(candidate: CapturedMedia): CapturedMedia? {
            if (captured.isCompleted || disposed) return null
            for (stripRef in listOf(false, true)) {
                var shouldRetryWithoutRef = false
                try {
                    val hdrs = buildRequestHeaders(candidate.url, candidate.copy(stripReferer = stripRef), range = null)
                    val reqBuilder = Request.Builder().url(candidate.url).get()
                    hdrs.forEach { (k, v) -> reqBuilder.header(k, v) }
                    probeHttp.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.code in setOf(401, 403, 404)) {
                            shouldRetryWithoutRef = true
                            return@use
                        }
                        if (resp.code !in 200..299) return@use
                        val rawBytes = resp.body?.bytes() ?: return@use
                        if (rawBytes.isEmpty() || rawBytes.size > 8 * 1024 * 1024) return@use
                        val prefix = rawBytes.take(32).toByteArray()
                            .toString(Charsets.UTF_8)
                            .removePrefix("\uFEFF")
                            .trimStart()
                        if (!prefix.startsWith("#EXTM3U")) return@use
                        val resolvedFinal = resp.request.url.toString()
                        return candidate.copy(
                            finalUrl = resolvedFinal,
                            stripReferer = stripRef,
                            initialPlaylist = rawBytes
                        )
                    }
                } catch (_: Exception) {
                    // Timeout or network error: don't stall WebView IO thread with a second slow probe
                    return null
                }
                if (!shouldRetryWithoutRef) return null
            }
            return null
        }

        private fun completeWith(media: CapturedMedia) {
            if (disposed || captured.isCompleted) return
            runCatching { CookieManager.getInstance().flush() }
            captured.complete(media)
            dismissUi()
        }

        private fun dismissUi() {
            val d = dialog
            dialog = null
            runCatching { d?.dismiss() }
            val w = browser
            browser = null
            if (w != null) {
                runCatching {
                    (w.parent as? ViewGroup)?.removeView(w)
                    w.stopLoading()
                    w.loadUrl("about:blank")
                    w.destroy()
                }
            }
        }

        private fun fail(error: Exception) {
            sessions.remove(id, this)
            captured.completeExceptionally(error)
            close()
        }

        fun awaitCaptured(): CapturedMedia {
            touched = System.currentTimeMillis()
            start()
            return runBlocking { withTimeout(155_000L) { captured.await() } }
        }

        fun registerResource(targetUrl: String, isSegment: Boolean = true): String {
            reverseResources[targetUrl]?.let { return localUrl(id, "res/$it") }
            val cleanPath = targetUrl.substringBefore("?").lowercase()
            val ext = when {
                cleanPath.endsWith(".m3u8") -> ".m3u8"
                cleanPath.endsWith(".key") -> ".key"
                isSegment -> ".ts"
                else -> ""
            }
            val token = UUID.randomUUID().toString().replace("-", "") + ext
            resources[token] = targetUrl
            reverseResources[targetUrl] = token
            return localUrl(id, "res/$token")
        }

        fun resolveResource(token: String): String? = resources[token]

        fun buildRequestHeaders(url: String, media: CapturedMedia, range: String?): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            val urlHost = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
            val mediaHost = runCatching { URI(media.url).host.orEmpty().lowercase() }.getOrDefault("")
            if (!media.stripReferer && urlHost == mediaHost) {
                media.headers.forEach { (k, v) ->
                    val low = k.lowercase()
                    if (low !in setOf("host", "connection", "content-length", "accept-encoding", "range")) {
                        map[k] = v
                    }
                }
            }
            map["User-Agent"] = media.userAgent
            map["Accept"] = "*/*"
            if (!media.stripReferer) {
                val defaultRef = if (provider == Provider.CINESRC) "https://cinesrc.st/" else "https://f.rivo.st/"
                val referer = map.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                    ?.takeIf { it.isNotBlank() }
                    ?: media.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                    ?.takeIf { it.isNotBlank() }
                    ?: defaultRef
                map["Referer"] = referer
                runCatching {
                    val u = URI(referer)
                    if (!u.authority.isNullOrBlank()) map["Origin"] = "${u.scheme}://${u.authority}"
                }
            } else {
                map.keys.removeAll { it.equals("Referer", true) || it.equals("Origin", true) }
            }
            val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: runCatching {
                    if (urlHost.isNotBlank()) CookieManager.getInstance().getCookie("https://$urlHost/") else null
                }.getOrNull()
            if (!cookies.isNullOrBlank()) map["Cookie"] = cookies
            if (!range.isNullOrBlank()) map["Range"] = range
            return map
        }

        private fun resolveRelativeUrl(baseUri: URI, raw: String): String {
            val clean = raw.trim().replace(" ", "%20")
            if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) return clean
            return runCatching { baseUri.resolve(clean).toString() }.getOrDefault(clean)
        }

        fun rewritePlaylist(baseUrl: String, body: ByteArray): ByteArray {
            val baseUri = URI(baseUrl)
            val text = body.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            val isMaster = text.contains("#EXT-X-STREAM-INF")
            val rewritten = text.lineSequence().joinToString("\n") { line ->
                val trimmed = line.trim()
                when {
                    trimmed.isEmpty() -> line
                    trimmed.startsWith("#") -> {
                        URI_ATTR_REGEX.replace(line) { m ->
                            val raw = m.groupValues[1]
                            if (raw.startsWith("data:", ignoreCase = true)) {
                                m.value
                            } else {
                                val abs = resolveRelativeUrl(baseUri, raw)
                                val isKeyOrMedia = trimmed.startsWith("#EXT-X-KEY", true) ||
                                    trimmed.startsWith("#EXT-X-MAP", true) ||
                                    trimmed.startsWith("#EXT-X-MEDIA", true)
                                "URI=\"${registerResource(abs, isSegment = !isKeyOrMedia)}\""
                            }
                        }
                    }
                    else -> {
                        val abs = resolveRelativeUrl(baseUri, trimmed)
                        registerResource(abs, isSegment = !isMaster)
                    }
                }
            }
            return rewritten.toByteArray(Charsets.UTF_8)
        }

        fun logFirstChunk(url: String, code: Int, contentType: String) {
            if (loggedFirstChunk.compareAndSet(false, true)) {
                Log.i(TAG, "Streaming upstream: $url (code=$code, ct=$contentType)")
            }
        }

        override fun close() {
            if (disposed) return
            disposed = true
            resources.clear()
            reverseResources.clear()
            ui.post { dismissUi() }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val headerBytes = readHttpHeaders(input) ?: return
            val headerLines = headerBytes.toString(Charsets.ISO_8859_1).split("\r\n")
            val requestLine = headerLines.firstOrNull().orEmpty().split(" ")
            if (requestLine.size < 2) {
                writeSimpleResponse(output, 400, "text/plain", ByteArray(0))
                return
            }
            val method = requestLine[0].uppercase()
            val rawPath = requestLine[1].substringBefore("?")
            val reqHeaders = headerLines.drop(1)
                .mapNotNull { line ->
                    val idx = line.indexOf(':')
                    if (idx > 0) line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim() else null
                }.toMap()
            val range = reqHeaders["range"]

            val segments = rawPath.trimStart('/').split("/")
            if (segments.size < 3 || segments[0] != secret) {
                writeSimpleResponse(output, 404, "text/plain", ByteArray(0))
                return
            }
            val session = sessions[segments[1]]
            if (session == null) {
                writeSimpleResponse(output, 404, "text/plain", ByteArray(0))
                return
            }
            session.touched = System.currentTimeMillis()

            val media = try {
                session.awaitCaptured()
            } catch (e: Exception) {
                writeSimpleResponse(output, 502, "text/plain", (e.message ?: "Erro").toByteArray())
                return
            }

            val isEntry = segments[2] == "master.m3u8" || segments[2] == "video.mp4"
            if (isEntry && media.isHls && media.initialPlaylist != null && method != "HEAD") {
                val outBytes = session.rewritePlaylist(media.finalUrl, media.initialPlaylist)
                session.logFirstChunk(media.finalUrl, 200, "application/vnd.apple.mpegurl (cached)")
                writeSimpleResponse(output, 200, "application/vnd.apple.mpegurl", outBytes)
                return
            }

            val upstreamUrl = when {
                isEntry -> media.finalUrl
                segments[2] == "res" && segments.size >= 4 -> session.resolveResource(segments[3])
                else -> null
            }
            if (upstreamUrl == null) {
                writeSimpleResponse(output, 404, "text/plain", ByteArray(0))
                return
            }

            val isSegmentToken = segments.getOrNull(3)?.endsWith(".ts") == true
            val reqRange = if (isEntry && media.isHls) null else range

            fun openUpstream(stripRef: Boolean): okhttp3.Response {
                val hdrs = session.buildRequestHeaders(upstreamUrl, media.copy(stripReferer = stripRef), reqRange)
                val reqBuilder = Request.Builder().url(upstreamUrl)
                if (method == "HEAD") reqBuilder.head() else reqBuilder.get()
                hdrs.forEach { (k, v) -> reqBuilder.header(k, v) }
                return http.newCall(reqBuilder.build()).execute()
            }

            var resp = openUpstream(media.stripReferer)
            if (resp.code in setOf(403, 404)) {
                resp.close()
                resp = openUpstream(!media.stripReferer)
            }

            resp.use { upstreamResp ->
                val upstreamCt = upstreamResp.header("Content-Type")
                    ?: if (media.isHls) "application/vnd.apple.mpegurl" else "video/mp4"
                val finalUrl = upstreamResp.request.url.toString()
                session.logFirstChunk(finalUrl, upstreamResp.code, upstreamCt)

                val contentLength = upstreamResp.header("Content-Length")?.toLongOrNull()
                val couldBePlaylist = !isSegmentToken &&
                    upstreamResp.code in 200..299 &&
                    method != "HEAD" &&
                    (contentLength == null || contentLength <= 8 * 1024 * 1024L) &&
                    !upstreamCt.startsWith("video/", ignoreCase = true) &&
                    !upstreamCt.startsWith("audio/", ignoreCase = true)

                if (couldBePlaylist) {
                    val rawBytes = upstreamResp.body?.bytes() ?: ByteArray(0)
                    val trimmedText = rawBytes.take(32).toByteArray().toString(Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
                    if (trimmedText.startsWith("#EXTM3U")) {
                        val outBytes = session.rewritePlaylist(finalUrl, rawBytes)
                        writeSimpleResponse(output, upstreamResp.code, "application/vnd.apple.mpegurl", outBytes)
                    } else {
                        writeSimpleResponse(output, upstreamResp.code, upstreamCt, rawBytes)
                    }
                } else {
                    val contentRange = upstreamResp.header("Content-Range")
                    val head = buildString {
                        append("HTTP/1.1 ${upstreamResp.code} ${statusText(upstreamResp.code)}\r\n")
                        append("Content-Type: $upstreamCt\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        if (!contentRange.isNullOrBlank()) append("Content-Range: $contentRange\r\n")
                        if (contentLength != null && contentLength >= 0) append("Content-Length: $contentLength\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    output.write(head.toByteArray(Charsets.ISO_8859_1))
                    if (method != "HEAD") {
                        upstreamResp.body?.byteStream()?.use { stream ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = stream.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                            }
                        }
                    }
                    output.flush()
                }
            }
        } catch (_: Exception) {
            // Client aborted or upstream closed
        } finally {
            clients -= socket
            runCatching { socket.close() }
        }
    }

    private fun readHttpHeaders(input: InputStream): ByteArray? {
        val buf = java.io.ByteArrayOutputStream(512)
        var prev1 = 0
        var prev2 = 0
        var prev3 = 0
        while (buf.size() < 16_384) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toByteArray()
            buf.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                return buf.toByteArray()
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return buf.toByteArray()
    }

    private fun writeSimpleResponse(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val head = "HTTP/1.1 $status ${statusText(status)}\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        502 -> "Bad Gateway"
        else -> "Status"
    }

    override fun close() {
        closed = true
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        runCatching { server.close() }
        runCatching { workers.shutdownNow() }
    }

    companion object {
        private const val TAG = "RivoWebView"
        private val DEFAULT_RIVO_SERVERS = listOf(
            "4" to "Phoenix",
            "2" to "Mirage",
            "1" to "Elsa",
            "3" to "Splaturn",
            "5" to "Vesper",
            "6" to "Truffule",
            "7" to "Titan",
            "8" to "Zenith"
        )
        private val DEFAULT_CINESRC_SERVERS = listOf(
            "nebula",
            "light",
            "flux",
            "lisbon",
            "thunder",
            "erebus",
            "ember",
            "comet",
            "frost",
            "wave",
            "orbit",
            "storm",
            "aurora",
            "river",
            "surge",
            "mist",
            "tempest",
            "paris",
            "brisa"
        )
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")

        private fun isBlockedAdHost(host: String): Boolean {
            return host.contains("doubleclick") ||
                host.contains("googlesyndication") ||
                host.contains("popads") ||
                host.contains("acscdn") ||
                host.contains("adsterra") ||
                host.contains("histats") ||
                host.contains("layla.wtf")
        }

        private fun isIgnoredHost(host: String): Boolean {
            return host.contains("youtube.com") ||
                host.contains("youtu.be") ||
                host.contains("googlevideo.com") ||
                host.contains("vimeo.com") ||
                host.contains("image.tmdb.org") ||
                host.contains("gstatic.com") ||
                host.contains("google-analytics.com") ||
                host.contains("googletagmanager.com") ||
                host.contains("mom.rivo.st")
        }

        private fun isNonManifestExtension(lower: String): Boolean {
            val clean = lower.substringBefore("?").substringBefore("#")
            return clean.endsWith(".vtt") || clean.endsWith(".srt") || clean.endsWith(".ass") ||
                clean.endsWith(".jpg") || clean.endsWith(".jpeg") || clean.endsWith(".png") ||
                clean.endsWith(".webp") || clean.endsWith(".svg") || clean.endsWith(".gif") ||
                clean.endsWith(".ico") || clean.endsWith(".css") || clean.endsWith(".js") ||
                clean.endsWith(".woff") || clean.endsWith(".woff2") || clean.endsWith(".ttf") ||
                clean.endsWith(".json") || clean.endsWith(".ts") || clean.endsWith(".m4s") ||
                clean.endsWith(".aac") || clean.endsWith(".key")
        }
    }
}
