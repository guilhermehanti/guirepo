// SPDX-License-Identifier: GPL-3.0-only
// AnimesTVS API port based on nathanael540/brunosoares9 (nuvio-fontes).
package com.superanimes

import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.text.Normalizer

internal object SuperCatalog {
    data class Item(val key: String, val title: String, val dubbed: Boolean, val year: Int?,
                    val poster: String?, val plot: String?, val genres: List<String>, val count: Int?)
    data class Video(val title: String, val label: String, val number: Int?, val movie: Boolean, val url: String, val titleKey: String)

    private fun JSONObject.text(key: String): String = opt(key)?.takeUnless { it === JSONObject.NULL }?.toString()?.trim().orEmpty()
    private fun objects(json: String): Sequence<JSONObject> = sequence {
        val reader = JSONTokener(json)
        require(reader.nextClean() == '[') { "Resposta AnimesTVS inválida" }
        if (reader.nextClean() != ']') {
            reader.back()
            while (true) {
                val entry = reader.nextValue()
                if (entry is JSONObject) yield(entry)
                when (reader.nextClean()) {
                    ']' -> break
                    ',' -> Unit
                    else -> error("Lista AnimesTVS incompleta")
                }
            }
        }
    }

    fun readLimited(input: java.io.InputStream, limit: Int): String {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            // Read at most one byte past the bound, including chunked/gzip responses.
            val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
            if (count < 0) break
            if (count > limit - output.size()) throw java.io.IOException("Resposta AnimesTVS excede o limite de tamanho")
            output.write(buffer, 0, count)
        }
        return output.toString("UTF-8")
    }

    fun catalog(json: String): List<Item> = objects(json).mapNotNull { obj ->
        val title = obj.text("titulo").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val id = obj.text("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val audio = obj.text("audio").ifBlank { obj.text("tipo") }.lowercase()
        if (audio !in setOf("dublado", "legendado")) return@mapNotNull null
        val dub = audio == "dublado"
        Item("${if (dub) "dub" else "sub"}:$id", title, dub, obj.text("ano").toIntOrNull(),
            obj.text("imagem").takeIf(::httpUrl), obj.text("sinopse").takeIf { it.isNotBlank() },
            obj.text("generos").split(',').map { it.trim() }.filter { it.isNotBlank() },
            obj.text("episodios").toIntOrNull())
    }.distinctBy { it.key }.toList()

    fun episodes(json: String): List<Video> {
        val titleKeys = mutableMapOf<String, String>()
        return objects(json).mapNotNull { obj ->
        val title = obj.text("anime").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val url = obj.text("link_video").takeIf(::httpUrl) ?: return@mapNotNull null
        val label = obj.text("episodio")
        val movie = normalize(label) == "filme"
        val number = episodeNumber(label)
        Video(title, label, number, movie, url, titleKeys.getOrPut(title) { normalize(title) })
        }.distinctBy { Triple(it.titleKey, it.label, it.url) }.toList()
    }

    fun forTitle(rows: List<Video>, title: String): List<Video> {
        val key = normalize(title)
        return rows.filter { it.titleKey == key }.sortedWith(compareBy<Video> { it.number ?: Int.MAX_VALUE }.thenBy { it.label })
    }

    private fun episodeNumber(label: String): Int? = Regex("""(?i)^(?:(?:Epis[oó]dio|Episode)\s*)?0*(\d+)$""")
        .find(label)?.groupValues?.get(1)?.toIntOrNull()

    fun playbackData(url: String, keys: List<String>, label: String? = null): String =
        "$url#variants=${keys.joinToString(",")}" + (label?.let { "&episode=${java.net.URLEncoder.encode(it, "UTF-8")}" } ?: "")

    fun fragmentParameter(data: String, key: String): String? = data.substringAfter('#', "").split('&')
        .firstOrNull { it.substringBefore('=') == key }?.substringAfter('=', "")?.takeIf { it.isNotBlank() }
        ?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    fun forEpisode(rows: List<Video>, label: String?): List<Video> {
        val number = label?.let(::episodeNumber)
        return rows.filter { if (label == null) it.movie else it.label == label || (number != null && it.number == number) }
    }

    fun counterparts(item: Item, catalog: List<Item>): List<Item> = (listOf(item) + catalog).filter {
        it.key == item.key || (item.year != null && it.year == item.year &&
            normalize(cleanTitle(it.title)) == normalize(cleanTitle(item.title)))
    }.distinctBy { it.dubbed }

    fun playbackVariants(item: Item, catalog: List<Item>, data: String): List<Item> {
        val keys = fragmentParameter(data, "variants")?.split(',')
        return counterparts(item, catalog.filter { keys == null || it.key in keys })
    }

    fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
    fun cleanTitle(text: String): String = text.replace(Regex("""(?i)\s*\((?:dublado|legendado)\)\s*$"""), "").trim()
    fun matches(title: String, year: Int?, names: List<String>, targetYear: Int?): Boolean =
        names.any { normalize(cleanTitle(title)) == normalize(it) } &&
            (year == null || targetYear == null || year == targetYear)

    fun httpUrl(url: String): Boolean = runCatching {
        val parsed = URI(url)
        parsed.scheme in setOf("http", "https") && !parsed.host.isNullOrBlank() && parsed.userInfo == null
    }.getOrDefault(false)

    // Only stable resolution directories verified on source media. Mixed/server names stay unknown.
    fun quality(url: String): Int? = when (Regex("""/(?:dublados|legendados)/([^/]+)/""").find(url)?.groupValues?.get(1)?.lowercase()) {
        "fullhd" -> 1080
        "hd3", "hd2" -> 720
        else -> null
    }
}
