package com.overflix

import org.json.JSONObject
import org.json.JSONArray
import org.jsoup.Jsoup
import java.net.URI

// VideoBox protocol ported from nathanael540/brunosoares9 (GPL-3.0),
// src/overflix/site.js; upstream origin: codeberg.org/prismastream/install prisma_sites.py.
internal object OverflixParser {
    data class Card(val title: String, val url: String, val poster: String?, val year: Int?, val series: Boolean)
    data class Episode(val url: String, val season: Int, val number: Int, val title: String, val poster: String?)
    data class Option(val host: String, val url: String, val language: String)

    fun doodPass(html: String, embed: String): String? =
        Regex("""/pass_md5/[^'"\s<>]+""").find(html)?.value?.let { absolute(it, embed) }

    fun doodMedia(response: String, pass: String, suffix: String, now: Long): String? {
        val base = response.trim().takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return null
        if (base.any { it.isWhitespace() || it == '<' || it == '>' }) return null
        return absolute(base + suffix + "?token=" + pass.substringAfterLast('/') + "&expiry=$now", pass)
    }

    fun absolute(raw: String, base: String): String? = runCatching {
        URI(base).resolve(raw.trim()).takeIf { it.scheme in listOf("http", "https") && it.host != null }?.toString()
    }.getOrNull()

    fun cards(html: String, base: String): List<Card> = Jsoup.parse(html, base).select("a.block[href]").mapNotNull { a ->
        val url = absolute(a.attr("href"), base) ?: return@mapNotNull null
        if (!url.contains("/filmes/online/") && !url.contains("/series/online/")) return@mapNotNull null
        val title = a.selectFirst("h3")?.text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val img = a.selectFirst("img")
        val poster = listOf("data-src", "data-lazy-src", "src").firstNotNullOfOrNull { attr ->
            img?.attr(attr)?.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { absolute(it, base) }
        }
        Card(title, url, poster, Regex("""\b(19\d{2}|20\d{2})\b""").find(a.select("p").text())?.value?.toIntOrNull(), url.contains("/series/"))
    }.distinctBy { it.url }

    private fun objects(array: JSONArray?): List<JSONObject> = if (array == null) emptyList() else
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }

    fun episodes(json: String, base: String, season: Int): List<Episode> {
        val arr = JSONObject(json).optJSONArray("episodes") ?: return emptyList()
        return objects(arr).mapNotNull { obj ->
            fun str(key: String) = if (obj.isNull(key)) "" else obj.optString(key)
            val number = str("number").toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val url = absolute(str("url").removePrefix("serie3="), base) ?: return@mapNotNull null
            if (!url.contains("/episodios/")) return@mapNotNull null
            Episode(url, season, number, str("title").ifBlank { "Episódio $number" }, str("thumb").ifBlank { str("image") }.ifBlank { str("poster") }.takeIf { it.isNotBlank() }?.let { absolute(it, base) })
        }
    }

    fun options(json: String): List<Option> {
        val root = JSONObject(json)
        val players = linkedMapOf("mixdrop" to ("MixDrop" to "https://mixdrop.top/e/"), "streamtape" to ("Streamtape" to "https://streamtape.com/e/"), "doodstream" to ("DoodStream" to "https://playmogo.com/e/"), "byse" to ("Byse" to "https://bysebuho.com/e/"))
        objects(root.optJSONArray("players")).forEach { obj ->
            val label = obj.optString("label").ifBlank { obj.optString("name") }.takeIf { it.isNotBlank() } ?: return@forEach
            val url = obj.optString("url").takeIf { it.isNotBlank() } ?: return@forEach
            if (absolute(url, url) != null) players[label.lowercase().replace(Regex("[^a-z0-9]"), "")] = label to url
        }
        return listOf("servers_dub" to "Dublado", "servers_leg" to "Legendado").flatMap { (field, language) ->
            (if (root.isNull(field)) "" else root.optString(field)).replace("&amp;", "&").split('&').mapNotNull { pair ->
                val key = pair.substringBefore('=').lowercase().replace(Regex("[^a-z0-9]"), "")
                val id = pair.substringAfter('=', "").trim()
                val player = players[key] ?: return@mapNotNull null
                if (id.isBlank() || id == "hide") return@mapNotNull null
                val url = absolute("${player.second.trimEnd('/')}/$id", player.second) ?: return@mapNotNull null
                Option(player.first, url, language)
            }
        }.distinctBy { it.url to it.language }
    }

    // Same pure HTTP unpacking approach as ComandoPlay/ComandoResolvers.kt.
    fun mixdrop(html: String): String? {
        val packer = Regex("""eval\(function\(p,a,c,k,e,d\)\{.*?\}\('((?:[^'\\]|\\.)*)',(\d+),(\d+),'((?:[^'\\]|\\.)*)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
        val scripts = mutableListOf(html)
        for (match in packer.findAll(html)) {
            val radix = match.groupValues[2].toIntOrNull()?.takeIf { it in 2..62 } ?: continue
            val count = match.groupValues[3].toIntOrNull()?.takeIf { it in 0..10000 } ?: continue
            val symbols = match.groupValues[4].split('|')
            val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            fun key(value: Int): String {
                var n = value
                var result = ""
                do { result = alphabet[n % radix] + result; n /= radix } while (n > 0)
                return result
            }
            val map = (0 until count).mapNotNull { i -> symbols.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { key(i) to it } }.toMap()
            scripts += Regex("""\b\w+\b""").replace(match.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")) { map[it.value] ?: it.value }
        }
        return scripts.firstNotNullOfOrNull { script ->
            Regex("""wurl\s*=\s*["']([^"']+)["']""").find(script)?.groupValues?.get(1)?.replace("\\/", "/")?.let { absolute(it, "https://mixdrop.top/") }
        }
    }
}
