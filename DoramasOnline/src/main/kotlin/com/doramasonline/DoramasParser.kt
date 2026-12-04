package com.doramasonline

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.text.Normalizer

/** DooPlay/Booonceivu/IncVideo parsing ported from nuvio-fontes, GPL-3.0. See NOTICE. */
internal object DoramasParser {
    data class Card(val title: String, val url: String, val series: Boolean, val poster: String?, val year: Int?)
    data class Episode(val url: String, val title: String, val season: Int, val number: Int, val poster: String?)
    data class Option(val number: String, val post: String, val type: String, val label: String, val url: String?)
    fun image(el: Element?): String? = listOf("data-src", "data-lazy-src", "data-original", "src").firstNotNullOfOrNull { key ->
        el?.absUrl(key)?.takeIf { it.startsWith("http") }?.replace(Regex("/t/p/[^/]+/"), "/t/p/w500/")
    }
    fun year(text: String?): Int? = Regex("\\b(?:19|20)\\d{2}\\b").find(text.orEmpty())?.value?.toIntOrNull()
    fun cards(doc: Document, search: Boolean): List<Card> = doc.select(if (search) ".search-page article" else "#archive-content article.item").mapNotNull { el ->
        val link = el.selectFirst(if (search) ".title a[href]" else ".data h3 a[href], h3 a[href]") ?: return@mapNotNull null
        val url = link.absUrl("href")
        if (!url.contains("/br/series/") && !url.contains("/br/filmes/")) return@mapNotNull null
        Card(link.text(), url, url.contains("/br/series/"), image(el.selectFirst("img")), year(el.selectFirst(if (search) ".meta .year" else ".data span")?.text()))
    }.distinctBy { it.url }
    fun episodes(doc: Document): List<Episode> = doc.select("div.se-c ul.episodios li").mapNotNull { el ->
        val pair = Regex("^(\\d+)\\s*-\\s*(\\d+)$").find(el.selectFirst(".numerando")?.text().orEmpty()) ?: return@mapNotNull null
        val a = el.selectFirst(".episodiotitle a[href]") ?: return@mapNotNull null
        Episode(a.absUrl("href"), a.text(), pair.groupValues[1].toInt(), pair.groupValues[2].toInt(), image(el.selectFirst("img")))
    }.distinctBy { it.url }
    fun options(doc: Document): List<Option> = doc.select("li.dooplay_player_option").mapNotNull { el ->
        val number = el.attr("data-nume")
        val label = el.selectFirst(".title")?.text().orEmpty()
        if (number.contains("trailer", true) || label.contains("trailer", true)) return@mapNotNull null
        val iframe = doc.getElementById("source-player-$number")?.selectFirst("iframe")
        val url = listOf("src", "data-src").firstNotNullOfOrNull { iframe?.absUrl(it)?.takeIf { u -> u.startsWith("http") } }
        Option(number, el.attr("data-post"), el.attr("data-type"), label.ifBlank { "Player $number" }, url)
    }
    // SD/LD/FD are opaque player codes; their old 1080/720/360 map is demonstrably wrong.
    fun quality(label: String?): Int? = Regex("(?i)^(\\d{3,4})p?$").find(label.orEmpty().trim())?.groupValues?.get(1)?.toIntOrNull()
    fun hlsVariants(text: String, base: String): List<Pair<String, Int>> {
        val lines = text.lines(); val result = mutableListOf<Pair<String, Int>>()
        lines.forEachIndexed { i, line ->
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val height = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.toIntOrNull()
                val path = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                if (height != null && path != null) result.add(URI(base).resolve(path.trim()).toString() to height)
            }
        }
        return result
    }
    fun playerFile(html: String): String? = Regex("""["']?\bfile["']?\s*:\s*(["'])(.*?)\1""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(2)?.replace("\\/", "/")
    fun jwSources(html: String): List<Pair<String, Int?>> = Regex("""\{[^{}]*\}""", RegexOption.DOT_MATCHES_ALL).findAll(html).mapNotNull { match ->
        val source = match.value
        val url = playerFile(source)?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return@mapNotNull null
        if (Regex("""["']?\bkind["']?\s*:\s*["'](?:captions|subtitles)["']""", RegexOption.IGNORE_CASE).containsMatchIn(source)) return@mapNotNull null
        val path = runCatching { URI(url).path.lowercase() }.getOrDefault("")
        if (listOf(".vtt", ".srt", ".ass", ".ttml", ".jpg", ".jpeg", ".png", ".webp").any { path.endsWith(it) }) return@mapNotNull null
        val label = Regex("""["']?\blabel["']?\s*:\s*(["'])(.*?)\1""").find(source)?.groupValues?.get(2)
        url to quality(label)
    }.toList().distinctBy { it.first }
    fun isVideoResponse(url: String, contentType: String): Boolean {
        val mime = contentType.substringBefore(';').trim().lowercase()
        if (mime.startsWith("text/") || mime.startsWith("image/") || mime.contains("xml") || mime.contains("json")) return false
        return mime.startsWith("video/") || runCatching { URI(url).path.endsWith(".mp4", true) }.getOrDefault(false)
    }
    fun fileSources(file: String): List<Pair<String, Int?>> = Regex("""(?:\[([^\]]+)\])?\s*(https?://[^,\s"']+)""").findAll(file).mapNotNull {
        val url = it.groupValues[2]
        if (url.contains("/get_file/")) url to quality(it.groupValues[1]) else null
    }.toList().distinctBy { it.first }
    fun searchQueries(titles: List<String>): List<String> = titles.flatMap { title ->
        listOf(title, title.replace(Regex("[^\\p{L}\\p{N}\\s]+"), " ").replace(Regex("\\s+"), " ").trim())
    }.filter { it.length >= 2 }.distinct()
    fun pageTitles(doc: Document): List<String> = buildList {
        doc.selectFirst(".sheader .data h1")?.text()?.let { add(it) }
        doc.select(".custom_fields").filter { it.selectFirst(".variante")?.text()?.equals("Título original", true) == true }
            .forEach { it.selectFirst(".valor")?.text()?.let { title -> add(title) } }
    }
    fun sourceName(label: String, height: Int?, declaredHeight: Int? = null): String = "DoramasOnline • $label • ${height?.takeIf { it > 0 }?.let { "${it}p" } ?: declaredHeight?.takeIf { it > 0 }?.let { "${it}p (informado)" } ?: "Qualidade desconhecida"}"
    private fun normalize(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    fun matches(title: String, sourceYear: Int?, titles: List<String>, targetYear: Int?): Boolean {
        if (targetYear != null && sourceYear != targetYear) return false
        val variants = listOf(title, title.replace(Regex("\\([^)]*\\)"), " ")) + Regex("\\(([^)]+)\\)").findAll(title).map { it.groupValues[1] }.toList()
        return variants.any { v -> normalize(v).takeIf { it.isNotBlank() }?.let { candidate -> titles.any { candidate == normalize(it) } } == true }
    }
}
