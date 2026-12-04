package com.donghuanosekai

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder

class DonghuaNoSekai : TmdbProvider() {
    override var mainUrl = "https://donghuanosekai.com"
    override var name = "Donghua No Sekai"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)
    private val headers = mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36", "Referer" to "$mainUrl/")
    override val mainPage = mainPageOf("ONA:new" to "Donghuas Recentes", "ONA:name" to "Catálogo de Donghuas", "Movie:name" to "Filmes")

    private fun card(item: DonghuaParser.Card): SearchResponse = newAnimeSearchResponse(item.title, item.url,
        if (item.movie) TvType.AnimeMovie else TvType.Anime) { posterUrl = item.poster; addDubStatus(DubStatus.Subbed) }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val type = request.data.substringBefore(':')
        val shellUrl = "$mainUrl/${if (type == "Movie") "filmes" else "donghuas"}"
        val shell = app.get(shellUrl, headers = headers, timeout = 15L).document
        val token = shell.selectFirst(".menu_filter_box[data-secury]")?.attr("data-secury")
            ?: throw ErrorLoadingException("Catálogo do Donghua No Sekai indisponível")
        val order = if (request.data.endsWith(":new")) "date" else "name"
        val filters = JSONObject().put("filter_data", "filter_letter=0&type_url=$type&filter_status=all&filter_animation=all&filter_audio=0&filter_order=$order")
            .put("filter_genre_add", "").put("filter_genre_del", "")
        val json = JSONObject(app.post("$mainUrl/wp-admin/admin-ajax.php", headers = headers, data = mapOf(
            "action" to "getListFilter", "token" to token, "pagina" to page.toString(), "search" to "0", "limit" to "30", "type" to "lista", "filters" to filters.toString()
        ), timeout = 20L).text)
        val html = json.optJSONArray("results")?.let { arr -> (0 until arr.length()).joinToString("\n") { arr.optString(it) } }.orEmpty()
        val items = DonghuaParser.cards(html, mainUrl).map(::card)
        return newHomePageResponse(request.name, items, page < json.optInt("total_page", page) && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> = DonghuaParser.cards(
        app.get("$mainUrl/?s=${URLEncoder.encode(query, "UTF-8")}", headers = headers, timeout = 15L).text, mainUrl).map(::card)

    override suspend fun load(url: String): LoadResponse {
        if (TmdbBridge.isTmdbInput(url)) {
            val meta = TmdbBridge.resolveIdentity(url) ?: throw ErrorLoadingException("Não foi possível identificar o título")
            for (candidate in TmdbBridge.rankCandidates(meta, ::search)) {
                val item = try { fetchDetail(candidate.url) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
                if (item.movie != meta.isMovie || !DonghuaParser.matches(item, listOf(meta.title, meta.origTitle) + meta.altTitles, meta.year)) continue
                // Native pages can represent arcs instead of TMDB seasons: don't guess a cross-season mapping.
                return response(candidate.url, item)
            }
            throw ErrorLoadingException("Título não encontrado no Donghua No Sekai")
        }
        return response(url, fetchDetail(url))
    }

    private suspend fun fetchDetail(url: String): DonghuaParser.Detail {
        val page = app.get(url, headers = headers, timeout = 15L)
        if (page.code !in 200..299) throw ErrorLoadingException("Ficha indisponível no Donghua No Sekai (${page.code})")
        return DonghuaParser.detail(page.text, page.url)
    }

    private suspend fun response(url: String, item: DonghuaParser.Detail): LoadResponse {
        if (item.title.isBlank()) throw ErrorLoadingException("Página de título inválida")
        if (item.movie) return newMovieLoadResponse(item.title, url, TvType.AnimeMovie, item.episodes.firstOrNull()?.url ?: url) {
            posterUrl = item.poster; year = item.year; plot = item.plot; tags = item.tags
        }
        return newAnimeLoadResponse(item.title, url, TvType.Anime) {
            posterUrl = item.poster; year = item.year; plot = item.plot; tags = item.tags
            addEpisodes(DubStatus.Subbed, item.episodes.map { ep -> newEpisode(ep.url) { name = ep.label; episode = ep.number; season = ep.season } })
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val html = app.get(data, headers = headers, timeout = 15L).text
        val wrappers = DonghuaParser.wrappers(html, data)
        val found = linkedMapOf<String, DonghuaParser.Media>()
        for (wrapper in wrappers) {
            try {
                val doc = app.get(wrapper, headers = headers + ("Referer" to data), timeout = 12L).document
                for (iframe in doc.select("iframe[src]")) {
                    val target = iframe.absUrl("src").ifBlank { fixUrl(iframe.attr("src")) }
                    DonghuaParser.media(target).forEach { found.putIfAbsent(it.url, it) }
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Independent player unavailable. */ }
        }
        for (media in found.values) callback(newExtractorLink(name, "$name • Legendado", media.url, ExtractorLinkType.M3U8) {
            referer = "$mainUrl/"; this.headers = this@DonghuaNoSekai.headers; quality = media.quality
        })
        return found.isNotEmpty()
    }
}
