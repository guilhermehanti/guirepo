package com.donghuanosekai

import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.text.Normalizer

internal object DonghuaParser {
    data class Card(val title: String, val url: String, val poster: String?, val movie: Boolean)
    data class Episode(val url: String, val label: String, val number: Int?, val season: Int = 1)
    data class Detail(val title: String, val poster: String?, val plot: String?, val year: Int?, val movie: Boolean,
                      val tags: List<String>, val episodes: List<Episode>, val alternative: String?)
    data class Media(val url: String, val quality: Int)

    fun cards(html: String, base: String): List<Card> = Jsoup.parse(html, base)
        .select(".itemE.capa, .itemAnimes, article").mapNotNull { item ->
            val a = item.selectFirst("a[href]") ?: return@mapNotNull null
            val title = item.selectFirst("h3, h2, .title")?.text()?.trim().orEmpty()
                .ifBlank { a.attr("title").removePrefix("Assistir ").substringBefore(" Online") }
            val url = a.absUrl("href")
            if (title.isBlank() || !url.startsWith("http")) return@mapNotNull null
            Card(title, url, item.selectFirst("img")?.let { img ->
                img.absUrl("data-src").ifBlank { img.absUrl("src") }.takeIf { it.startsWith("http") }
            }, item.selectFirst("[data-ona]")?.attr("data-ona").equals("Movie", true) || title.contains("O Filme", true))
        }.distinctBy { it.url }

    fun detail(html: String, base: String): Detail {
        val doc = Jsoup.parse(html, base)
        require(!doc.body().hasClass("error404") && doc.selectFirst("h1")?.text()?.trim() != "404") { "Página de título não encontrada" }
        fun field(key: String) = doc.select("li").firstOrNull { it.selectFirst("b")?.text()?.trimEnd(':').equals(key, true) }
            ?.let { it.text().substringAfter(':').trim() }
        val episodes = doc.select(".episode_list a[href]").map { a ->
            val label = a.selectFirst(".episode")?.text()?.trim().orEmpty().ifBlank { a.attr("title").substringBefore(" Online") }
            Episode(a.absUrl("href"), label, Regex("\\d+").find(label)?.value?.toIntOrNull())
        }.distinctBy { it.url }.sortedWith(compareBy<Episode> { it.number ?: Int.MAX_VALUE }.thenBy { it.label })
        return Detail(doc.selectFirst("h1")?.text().orEmpty(), doc.selectFirst(".capa img, .poster img, .thumb img, img")?.absUrl("src"),
            doc.selectFirst(".articleContent .context, .sinopse, .synopsis, .sinopseBox, #sinopse, .description")?.text()
                ?: doc.selectFirst("meta[name=description]")?.attr("content"),
            field("Ano")?.take(4)?.toIntOrNull(), field("Tipo").equals("Movie", true),
            doc.select(".genresL a").map { it.text() }, episodes, field("Titulo Alternativo"))
    }

    fun matches(item: Detail, names: List<String>, year: Int?): Boolean {
        fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        val variants = listOf(item.title, item.title.replace(Regex("(?i)\\s*[–-]\\s*O Filme$"), "")) + item.alternative.orEmpty().split(',')
        return (year == null || item.year == null || year == item.year) &&
            variants.any { v -> names.any { normalize(v).isNotBlank() && normalize(v) == normalize(it) } }
    }

    fun wrappers(html: String, base: String): List<String> = Jsoup.parse(html, base).select("[data-video-url]")
        .map { URI(base).resolve(it.attr("data-video-url")).toString() }.distinct()

    fun media(playerUrl: String): List<Media> {
        val uri = runCatching { URI(playerUrl) }.getOrNull() ?: return emptyList()
        val values = uri.rawQuery.orEmpty().split('&').mapNotNull { pair ->
            if (!pair.contains('=')) return@mapNotNull null
            pair.substringBefore('=') to runCatching { URLDecoder.decode(pair.substringAfter('='), "UTF-8") }.getOrDefault("")
        }
        return values.mapNotNull { (key, value) ->
            if (key !in setOf("v", "url", "1080", "720", "480", "360") || !value.startsWith("http") || !value.contains(".m3u8")) null
            else Media(value, key.toIntOrNull() ?: 0)
        }.distinctBy { it.url }
    }
}
