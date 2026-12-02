package com.ultracinetv

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight loopback (.m3u8 playlist-only) server for VidSrc streams.
 *
 * VidSrc's HLS CDN omits `?token=<jwt>` on child variant and segment paths inside
 * playlists (expecting hls.js xhrSetup to append it). This server rewrites ONLY
 * the `.m3u8` text so every variant and segment URL carries `?token=<jwt>` as an
 * absolute HTTPS URL; ExoPlayer fetches all media bytes directly from the CDN.
 */
internal object VidSrcLocalM3u8Server {
    private val URI_ATTR_RE = Regex("""URI="([^"]+)"""")
    private val started = AtomicBoolean(false)
    @Volatile
    private var port: Int = 0
    private val executor = Executors.newCachedThreadPool()

    private class Session(
        val masterBody: String,
        val variantUpstreamUrls: List<String>,
        val token: String,
        val referer: String,
        val origin: String,
        val userAgent: String,
        val variantCache: MutableMap<Int, String> = HashMap()
    )

    private val sessions = object : LinkedHashMap<String, Session>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Session>?): Boolean = size > 16
    }

    private fun ensureStarted(): Int {
        if (started.get() && port > 0) return port
        synchronized(this) {
            if (started.get() && port > 0) return port
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            port = server.localPort
            started.set(true)
            val acceptThread = Thread {
                while (started.get()) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    executor.execute { handleClient(client) }
                }
            }
            acceptThread.isDaemon = true
            acceptThread.name = "VidSrcM3u8Server"
            acceptThread.start()
        }
        return port
    }

    fun registerPlaylist(
        upstreamUrl: String,
        rawPlaylist: String,
        token: String,
        referer: String,
        origin: String,
        userAgent: String
    ): String {
        val listenPort = ensureStarted()
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        val isMaster = rawPlaylist.contains("#EXT-X-STREAM-INF")
        val variants = mutableListOf<String>()

        val rewrittenMaster = if (isMaster) {
            val out = StringBuilder()
            for (rawLine in rawPlaylist.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#")) {
                    out.append(rewriteUriAttribute(line, upstreamUrl, token)).append('\n')
                } else {
                    val abs = absolutizeAndStamp(line, upstreamUrl, token)
                    val idx = variants.size
                    variants.add(abs)
                    out.append("http://127.0.0.1:").append(listenPort)
                        .append("/vidsrc/").append(id).append("/v").append(idx).append(".m3u8\n")
                }
            }
            out.toString()
        } else {
            rewriteMediaPlaylist(rawPlaylist, upstreamUrl, token)
        }

        val session = Session(
            masterBody = rewrittenMaster,
            variantUpstreamUrls = variants,
            token = token,
            referer = referer,
            origin = origin,
            userAgent = userAgent
        )
        synchronized(sessions) {
            sessions[id] = session
        }
        return "http://127.0.0.1:$listenPort/vidsrc/$id/master.m3u8"
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                }
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeResponse(sock, 400, "Bad Request", "text/plain", ByteArray(0), headOnly = false)
                    return
                }
                val method = parts[0].uppercase()
                val headOnly = method == "HEAD"
                val path = parts[1].substringBefore('?')
                val segs = path.trim('/').split('/')
                if (segs.size != 3 || segs[0] != "vidsrc") {
                    writeResponse(sock, 404, "Not Found", "text/plain", ByteArray(0), headOnly)
                    return
                }
                val sessionId = segs[1]
                val file = segs[2]
                val session = synchronized(sessions) { sessions[sessionId] }
                if (session == null) {
                    writeResponse(sock, 404, "Not Found", "text/plain", ByteArray(0), headOnly)
                    return
                }

                val bodyText: String? = when {
                    file == "master.m3u8" -> session.masterBody
                    file.startsWith("v") && file.endsWith(".m3u8") -> {
                        val idx = file.removePrefix("v").removeSuffix(".m3u8").toIntOrNull()
                        if (idx != null && idx in session.variantUpstreamUrls.indices) {
                            resolveVariant(session, idx)
                        } else null
                    }
                    else -> null
                }

                if (bodyText == null) {
                    writeResponse(sock, 502, "Bad Gateway", "text/plain", ByteArray(0), headOnly)
                } else {
                    val bytes = bodyText.toByteArray(Charsets.UTF_8)
                    writeResponse(sock, 200, "OK", "application/vnd.apple.mpegurl; charset=utf-8", bytes, headOnly)
                }
            }
        }
    }

    private fun resolveVariant(session: Session, idx: Int): String? {
        synchronized(session) {
            session.variantCache[idx]?.let { return it }
        }
        val upstreamUrl = session.variantUpstreamUrls[idx]
        val raw = runCatching {
            runBlocking {
                val r = app.get(
                    upstreamUrl,
                    headers = mapOf(
                        "User-Agent" to session.userAgent,
                        "Accept" to "*/*",
                        "Referer" to session.referer,
                        "Origin" to session.origin
                    ),
                    timeout = 10L
                )
                if (r.code in 200..299 && r.text.contains("#EXTM3U")) r.text else null
            }
        }.getOrNull() ?: return null

        val rewritten = rewriteMediaPlaylist(raw, upstreamUrl, session.token)
        synchronized(session) {
            session.variantCache[idx] = rewritten
        }
        return rewritten
    }

    private fun rewriteMediaPlaylist(raw: String, baseUrl: String, token: String): String {
        val out = StringBuilder()
        for (rawLine in raw.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                out.append(rewriteUriAttribute(line, baseUrl, token)).append('\n')
            } else {
                out.append(absolutizeAndStamp(line, baseUrl, token)).append('\n')
            }
        }
        return out.toString()
    }

    private fun rewriteUriAttribute(line: String, baseUrl: String, token: String): String {
        if (!line.contains("URI=\"")) return line
        return URI_ATTR_RE.replace(line) { m ->
            val stamped = absolutizeAndStamp(m.groupValues[1], baseUrl, token)
            "URI=\"$stamped\""
        }
    }

    private fun absolutizeAndStamp(ref: String, baseUrl: String, token: String): String {
        val abs = if (ref.startsWith("http://") || ref.startsWith("https://")) {
            ref
        } else {
            runCatching { URI(baseUrl).resolve(ref).toString() }.getOrDefault(ref)
        }
        if (token.isBlank() || abs.contains("token=")) return abs
        val sep = if (abs.contains('?')) '&' else '?'
        return "$abs${sep}token=${URLEncoder.encode(token, "UTF-8")}"
    }

    private fun writeResponse(
        socket: Socket,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }
}
