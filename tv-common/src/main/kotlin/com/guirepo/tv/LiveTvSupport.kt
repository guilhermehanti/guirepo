package com.guirepo.tv

import android.graphics.*
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.runBlocking
import java.net.*
import java.util.UUID
import java.util.concurrent.Executors

/** Shared TV player handling, compiled into each independent plugin. No media relay. */
internal object LiveTvSupport {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val legacy = Regex("""(?:(?:[a-z0-9-]+\.)?embedtv\.(?:cc|lat|cv|my)|delna76eiyecm\.cloudfront\.net)""", RegexOption.IGNORE_CASE)
    fun isEmbed(raw: String): Boolean = runCatching {
        val u = URI(raw)
        u.scheme in listOf("http", "https") && (legacy.matches(u.host.orEmpty()) || Regex("""(?:[a-z0-9-]+\.)*ebtv\.lat""").matches(u.host.orEmpty())) &&
            !Regex("""\.(m3u8|txt|mp4|ts|woff|key)$""", RegexOption.IGNORE_CASE).containsMatchIn(u.path.orEmpty())
    }.getOrDefault(false)
    fun normalizeEmbed(raw: String): String = if (isEmbed(raw) && legacy.matches(URI(raw).host)) {
        val u = URI(raw); "https://w1.ebtv.lat${u.rawPath.orEmpty()}${u.rawQuery?.let { "?$it" }.orEmpty()}"
    } else raw
    fun renewableBrFlix(raw: String): Boolean = runCatching {
        val u = URI(raw)
        u.scheme in listOf("http", "https") && u.host in listOf("rfc-infinite.top", "apontaaimeupatrao.lat") && u.userInfo == null && !raw.contains('\n') && !raw.contains('\r')
    }.getOrDefault(false)
    fun brFlixPlaylist(raw: String): String =
        "https://brflix.online/api/stream-proxy?url=${URLEncoder.encode(raw, "UTF-8")}"
    suspend fun embed(raw: String, source: String, label: String, callback: (ExtractorLink) -> Unit): Boolean {
        val url = normalizeEmbed(raw)
        val html = app.get(url, cacheTime = 0, headers = mapOf("User-Agent" to UA, "Referer" to "https://embedtv.my/", "Origin" to "https://embedtv.my")).text
        val src = Regex("""(?:const|var|let)\s+(?:src|SRC)\s*=\s*["'](https?://[^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""data-stream=["'](https?://[^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""startPlayer\(\s*["'](https?://[^"']+)["']""").findAll(html).map { it.groupValues[1] }.lastOrNull { !it.contains("live-chunks.mediacdn.net") }
            ?: return false
        val origin = URI(url).let { "${it.scheme}://${it.host}" }
        callback(newExtractorLink(source, label, src.replace("\\/", "/"), type = ExtractorLinkType.M3U8) {
            referer = "$origin/"
            headers = mapOf("User-Agent" to UA, "Referer" to "$origin/", "Origin" to origin)
        })
        return true
    }
    fun reiPlaylist(initial: String, ref: String, referer: String): String {
        if (ref.isBlank()) return initial
        val origin = URI(referer).let { "${it.scheme}://${it.authority}" }
        val headers = mapOf("User-Agent" to UA, "Referer" to referer, "Origin" to origin)
        val endpoint = URI(referer).resolve(ref).toString()
        return renewable(initial, headers) {
            runCatching {
                org.json.JSONObject(app.post(endpoint, headers = headers + ("Accept" to "application/json")).text)
                    .optString("src").replace("\\/", "/")
            }.getOrNull()
        }
    }
    fun renewable(initial: String, headers: Map<String,String>, refresh: suspend () -> String?): String =
        renewablePlaylist(initial, headers, UUID.randomUUID().toString(), refresh)

    private fun playlistRefs(body: String): List<String> = body.lineSequence().flatMap { line ->
        if (line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) Regex("""URI="([^"]+)"""").findAll(line).map { it.groupValues[1] }
        else if(line.startsWith("#")) emptySequence()
        else if (line.isBlank()) emptySequence() else sequenceOf(line.trim())
    }.toList()

    private fun renewablePlaylist(initial: String, headers: Map<String,String>, key: String, refresh: suspend () -> String?): String {
        var current = initial
        return LocalTvServer.register("application/vnd.apple.mpegurl", key) {
            runBlocking {
                var r = app.get(current, headers = headers, cacheTime = 0)
                if (r.code in listOf(401,403,410)) {
                    current = refresh()?.takeIf { it.startsWith("http") } ?: return@runBlocking LocalTvServer.Reply(410, ByteArray(0))
                    r = app.get(current, headers = headers, cacheTime = 0)
                }
                if (r.code !in 200..299) return@runBlocking LocalTvServer.Reply(r.code, ByteArray(0))
                if (!r.text.trimStart().startsWith("#EXTM3U")) return@runBlocking LocalTvServer.Reply(422, ByteArray(0))
                val base = r.url
                val master = r.text.contains("#EXT-X-STREAM-INF")
                var childIndex = 0
                fun resolve(raw: String, playlist: Boolean = master): String {
                    val absolute = URI(base).resolve(raw).toString()
                    if (!playlist) return absolute
                    val index = childIndex++
                    return renewablePlaylist(absolute, headers, "$key:$index") {
                        val fresh = refresh()?.takeIf { it.startsWith("http") }
                        if (fresh == null) null else {
                            current = fresh
                            val updated = app.get(fresh, headers=headers, cacheTime=0)
                            if (updated.code !in 200..299) null else playlistRefs(updated.text).getOrNull(index)?.let { URI(updated.url).resolve(it).toString() }
                        }
                    }
                }
                val body = r.text.lineSequence().joinToString("\n") { line ->
                    if (line.startsWith("#")) Regex("""URI="([^"]+)"""").replace(line) { "URI=\"${resolve(it.groupValues[1], master && (line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")))}\"" }
                    else if (line.isBlank()) line else resolve(line.trim())
                }
                LocalTvServer.Reply(200, body.toByteArray())
            }
        }
    }
    fun matchCard(home: String, away: String, homeName: String, awayName: String, live: Boolean): String =
        LocalTvServer.register("image/png", "card:$home|$away|$homeName|$awayName|$live", cache = true) {
            fun logo(raw: String): Bitmap {
                val connection = URL(raw).openConnection() as HttpURLConnection
                connection.connectTimeout = 8000; connection.readTimeout = 8000
                connection.setRequestProperty("User-Agent", UA)
                return try { connection.inputStream.use { BitmapFactory.decodeStream(it) ?: error("Invalid crest") } } finally { connection.disconnect() }
            }
            val bitmap = Bitmap.createBitmap(480,270,Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap); canvas.drawColor(Color.rgb(16,16,16))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            for ((raw,cx) in listOf(home to 112f, away to 368f)) {
                val img = logo(raw); val scale = 108f / maxOf(img.width,img.height)
                val w = img.width*scale; val h = img.height*scale
                canvas.drawBitmap(img,null,RectF(cx-w/2,126-h/2,cx+w/2,126+h/2),paint); img.recycle()
            }
            paint.color = if(live) Color.rgb(239,52,52) else Color.rgb(43,157,234)
            canvas.drawRoundRect(RectF(212f,115f,268f,144f),14f,14f,paint)
            paint.color = Color.WHITE; paint.typeface = Typeface.DEFAULT_BOLD; paint.textAlign = Paint.Align.CENTER; paint.textSize = 17f
            canvas.drawText("VS",240f,136f,paint)
            for ((name,cx) in listOf(homeName to 112f, awayName to 368f)) {
                var text = name.uppercase(); while(text.length>1 && paint.measureText(text)>200f) text=text.dropLast(1)
                if(text.length<name.length) text=text.dropLast(2)+".."
                canvas.drawText(text,cx,213f,paint)
            }
            val out = java.io.ByteArrayOutputStream(); bitmap.compress(Bitmap.CompressFormat.PNG,100,out); bitmap.recycle()
            LocalTvServer.Reply(200,out.toByteArray())
        }
}

private object LocalTvServer {
    data class Reply(val status: Int, val body: ByteArray)
    private class Entry(val mime: String,val block:()->Reply,val cache: Boolean) { var saved: Reply? = null
        @Synchronized fun read(): Reply { saved?.let { return it }; return block().also { if(cache && it.status==200) saved=it } }
    }
    private val entries = object: LinkedHashMap<String,Entry>(128,0.75f,true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String,Entry>?)=size>128
    }
    private val workers = Executors.newCachedThreadPool { task -> Thread(task,"TvLoopbackRequest").apply { isDaemon=true } }
    private var socket: ServerSocket? = null
    @Synchronized fun register(mime: String,key: String=UUID.randomUUID().toString(),cache: Boolean=false,block:()->Reply): String {
        if(socket==null) {
            val server=ServerSocket(0,16,InetAddress.getByName("127.0.0.1"));socket=server
            Thread {
                while(!server.isClosed) {
                    val client=runCatching { server.accept() }.getOrNull()?:break
                    workers.execute { client.use { sock -> runCatching {
                        sock.soTimeout=10000
                        val reader=sock.getInputStream().bufferedReader();val parts=(reader.readLine()?:return@runCatching).split(' ')
                        while(!reader.readLine().isNullOrEmpty()) { }
                        val id=parts.getOrNull(1)?.substringBefore('?')?.substringAfterLast('/')?.substringBeforeLast('.').orEmpty()
                        val entry=synchronized(this){entries[id]}
                        val reply=runCatching { entry?.read() }.getOrNull()?:Reply(if(entry==null)404 else 502,ByteArray(0))
                        val output=sock.getOutputStream();val header="HTTP/1.1 ${reply.status} ${if(reply.status==200) "OK" else "Unavailable"}\r\nContent-Type: ${entry?.mime?:"text/plain"}\r\nContent-Length: ${reply.body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                        output.write(header.toByteArray());if(parts[0]!="HEAD")output.write(reply.body);output.flush()
                    } } }
                }
            }.apply { isDaemon=true;name="TvLocalPlaylists";start() }
        }
        val id=java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(16).joinToString(""){"%02x".format(it)}
        entries.getOrPut(id){Entry(mime,block,cache)}
        return "http://127.0.0.1:${socket!!.localPort}/$id.${if(mime=="image/png") "png" else "m3u8"}"
    }
}
