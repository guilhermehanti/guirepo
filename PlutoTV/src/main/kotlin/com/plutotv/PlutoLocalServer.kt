package com.plutotv

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Local loopback HTTP server serving cleaned ad-free Pluto TV HLS playlists (and, for
 * clock-restarting titles, decrypted + timestamp-rebased MPEG-TS segments with 2-ahead prefetch).
 */
internal class PlutoLocalServer : Closeable {
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val workers = ThreadPoolExecutor(
        6, 6, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32)
    ) { task -> Thread(task, "PlutoTV-local").apply { isDaemon = true } }
    private val prefetchWorkers = ThreadPoolExecutor(
        3, 3, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32)
    ) { task -> Thread(task, "PlutoTV-prefetch").apply { isDaemon = true } }
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val entries = LinkedHashMap<String, ServedEntry>(64, 0.75f, true)
    @Volatile private var closed = false

    private class ServedEntry(
        val id: String,
        val playlistText: String,
        val plan: PlutoTsRebaser.RebasePlan?
    ) {
        val keys = PlutoTsRebaser.KeyCache()
        private val segFutures = ConcurrentHashMap<Int, CompletableFuture<ByteArray>>()

        fun getSegment(index: Int, prefetchExec: ThreadPoolExecutor): ByteArray {
            val p = plan ?: error("No rebase plan for entry")
            val primary = startFetch(index, p, prefetchExec)
            for (ahead in 1..2) {
                val next = index + ahead
                if (next < p.segs.size) startFetch(next, p, prefetchExec)
            }
            trimCache(index)
            return primary.get(60, TimeUnit.SECONDS)
        }

        private fun startFetch(
            index: Int,
            p: PlutoTsRebaser.RebasePlan,
            exec: ThreadPoolExecutor
        ): CompletableFuture<ByteArray> {
            segFutures[index]?.let { return it }
            val created = CompletableFuture<ByteArray>()
            val existing = segFutures.putIfAbsent(index, created)
            if (existing != null) return existing
            try {
                exec.execute {
                    try {
                        created.complete(p.fetchAndRebaseSegment(index, keys))
                    } catch (t: Throwable) {
                        segFutures.remove(index, created)
                        created.completeExceptionally(t)
                    }
                }
            } catch (t: Throwable) {
                segFutures.remove(index, created)
                created.completeExceptionally(t)
            }
            return created
        }

        private fun trimCache(current: Int) {
            val minKeep = current - 2
            val maxKeep = current + 3
            for (k in segFutures.keys.toList()) {
                if (k < minKeep || k > maxKeep) segFutures.remove(k)
            }
        }
    }

    init {
        Thread({
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                clients += socket
                try {
                    workers.execute { serve(socket) }
                } catch (_: Exception) {
                    clients -= socket
                    runCatching { socket.close() }
                }
            }
        }, "PlutoTV-listener").apply { isDaemon = true; start() }
    }

    fun publishPlaylist(playlistText: String): String {
        check(!closed)
        val clean = playlistText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        require(clean.startsWith("#EXTM3U")) { "Not an M3U8 playlist" }
        val id = UUID.randomUUID().toString().replace("-", "")
        synchronized(entries) {
            entries[id] = ServedEntry(id, clean, null)
            while (entries.size > 48) {
                val oldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(oldestKey)
            }
        }
        return "http://127.0.0.1:${server.localPort}/plutotv/$id.m3u8"
    }

    fun publishPlan(plan: PlutoTsRebaser.RebasePlan): String {
        check(!closed)
        val id = UUID.randomUUID().toString().replace("-", "")
        val rendered = plan.render(id)
        synchronized(entries) {
            entries[id] = ServedEntry(id, rendered, plan)
            while (entries.size > 48) {
                val oldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(oldestKey)
            }
        }
        return "http://127.0.0.1:${server.localPort}/plutotv/$id.m3u8"
    }

    private fun lookup(id: String): ServedEntry? = synchronized(entries) { entries[id] }

    private fun serve(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 25_000
                val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                val first = reader.readLine()?.split(' ') ?: return
                val method = first.getOrNull(0) ?: return
                val rawPath = first.getOrNull(1)?.substringBefore('?') ?: return
                if (method != "GET" && method != "HEAD") {
                    writeResponse(client, 405, ByteArray(0), "text/plain", null, false)
                    return
                }
                var rangeHeader: String? = null
                var hdrCount = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (++hdrCount > 64) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }
                if (!rawPath.startsWith("/plutotv/")) {
                    writeResponse(client, 404, ByteArray(0), "text/plain", null, method == "HEAD")
                    return
                }
                val rest = rawPath.removePrefix("/plutotv/")
                if (rest.contains('/')) {
                    val id = rest.substringBefore('/')
                    val segFile = rest.substringAfter('/')
                    val idx = if (segFile.endsWith(".ts")) segFile.removeSuffix(".ts").toIntOrNull() else null
                    val entry = lookup(id)
                    if (idx == null || entry == null || entry.plan == null || idx !in entry.plan.segs.indices) {
                        writeResponse(client, 404, ByteArray(0), "text/plain", null, method == "HEAD")
                        return
                    }
                    val bytes = entry.getSegment(idx, prefetchWorkers)
                    serveBytesWithRange(client, bytes, "video/mp2t", rangeHeader, method == "HEAD")
                    return
                }
                if (!rest.endsWith(".m3u8")) {
                    writeResponse(client, 404, ByteArray(0), "text/plain", null, method == "HEAD")
                    return
                }
                val id = rest.removeSuffix(".m3u8")
                val entry = lookup(id)
                if (entry == null) {
                    writeResponse(client, 404, ByteArray(0), "text/plain", null, method == "HEAD")
                    return
                }
                val body = entry.playlistText.toByteArray(Charsets.UTF_8)
                writeResponse(client, 200, body, "application/vnd.apple.mpegurl", null, method == "HEAD")
            } catch (_: Exception) {
                runCatching { writeResponse(client, 502, ByteArray(0), "text/plain", null, false) }
            } finally {
                clients -= client
            }
        }
    }

    private fun serveBytesWithRange(
        socket: Socket,
        bytes: ByteArray,
        contentType: String,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        if (rangeHeader != null) {
            val m = Regex("""bytes=(\d+)-(\d*)""").matchEntire(rangeHeader)
            if (m != null) {
                val start = m.groupValues[1].toIntOrNull() ?: 0
                val endReq = m.groupValues[2].toIntOrNull() ?: (bytes.size - 1)
                if (start in 0 until bytes.size) {
                    val end = minOf(endReq, bytes.size - 1).coerceAtLeast(start)
                    val slice = bytes.copyOfRange(start, end + 1)
                    writeResponse(
                        socket,
                        206,
                        slice,
                        contentType,
                        "bytes $start-$end/${bytes.size}",
                        headOnly
                    )
                    return
                }
            }
        }
        writeResponse(socket, 200, bytes, contentType, null, headOnly)
    }

    private fun writeResponse(
        socket: Socket,
        status: Int,
        body: ByteArray,
        contentType: String,
        contentRange: String?,
        headOnly: Boolean
    ) {
        val statusText = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Bad Gateway"
        }
        val headers = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Cache-Control: no-store\r\n")
            if (contentRange != null) append("Content-Range: $contentRange\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        workers.shutdownNow()
        prefetchWorkers.shutdownNow()
        synchronized(entries) { entries.clear() }
    }
}
