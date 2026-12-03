package com.redecanais.tv

import com.guirepo.tv.LiveTvSupport
import android.content.Context
import org.jsoup.Jsoup
import org.json.JSONObject
import java.net.URI
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*

@CloudstreamPlugin
class RedeCanaisTvPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(RedeCanaisTV())
    }
}

@OptIn(ExperimentalEncodingApi::class)
class RedeCanaisTV : MainAPI() {
    override var mainUrl = "https://redecanais.ga"
    override var name = "RedeCanais TV"
    override val hasMainPage = true
    override var lang = "pt-br"
    override val hasDownloadSupport = false
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Live)

    companion object {
        private const val IN_URL = "https://www10.redecanaistv.in"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val CACHE_TTL_MS = 60 * 60 * 1000L

        private val CATEGORY_ORDER = listOf(
            "Esportes",
            "TV Aberta",
            "Filmes e Séries",
            "Infantis",
            "Notícias",
            "Documentários",
            "Variedades e Outros"
        )

        @Volatile
        private var cachedChannels: List<LiveChannel>? = null

        @Volatile
        private var lastFetchMs: Long = 0L
    }

    private fun defaultHeaders(referer: String = "$mainUrl/canais-de-tv/"): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "pt-BR,pt;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to referer
    )

    private suspend fun getChannels(): List<LiveChannel> {
        val now = System.currentTimeMillis()
        val cached = cachedChannels
        if (cached != null && (now - lastFetchMs) < CACHE_TTL_MS) {
            return cached
        }
        val primary=runCatching {
            val response=app.get("$mainUrl/canais-de-tv/",headers=defaultHeaders())
            if(response.code !in 200..299) error("Catalog unavailable")
            RedeCanaisTvParser.parseChannels(response.document,mainUrl).takeIf { it.isNotEmpty() }
        }.getOrNull() ?: cached.orEmpty().filter { it.url.startsWith(mainUrl) }
        val supplemental=runCatching { getSupplementalChannels() }.getOrNull()
            ?: cached.orEmpty().filter { it.url.startsWith(IN_URL) }
        val parsed=(primary+supplemental).distinctBy { it.url }
        if(parsed.isNotEmpty()) { cachedChannels=parsed;lastFetchMs=now }
        return parsed.ifEmpty { cached.orEmpty() }
    }

    private suspend fun getSupplementalChannels(): List<LiveChannel> {
        val pages=mutableListOf<LiveChannel>();val visited=mutableSetOf<String>();var next=IN_URL
        while(next.isNotBlank() && visited.add(next)) {
            val response=app.get(next,headers=defaultHeaders())
            if(response.code !in 200..299) error("Supplemental catalog unavailable")
            val doc=response.document
            pages.addAll(RedeCanaisTvParser.parseGroupedChannels(doc,IN_URL))
            next=doc.selectFirst("a.next[href]")?.attr("abs:href").orEmpty()
        }
        val channels=mutableListOf<LiveChannel>()
        for(batch in pages.distinctBy { it.url }.chunked(4)) {
            channels.addAll(batch.amap { page ->
                runCatching { RedeCanaisTvParser.splitOptions(app.get(page.url,headers=defaultHeaders()).document,page).ifEmpty { listOf(page) } }.getOrDefault(listOf(page))
            }.flatten())
        }
        return channels
    }

    private fun LiveChannel.toSearchResponse(): SearchResponse {
        return newLiveSearchResponse(name, url, TvType.Live) {
            this.posterUrl = this@toSearchResponse.posterUrl
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val channels = getChannels()
        if (channels.isEmpty()) {
            throw ErrorLoadingException("Nenhum canal encontrado no RedeCanais TV.")
        }

        val grouped = channels.groupBy { it.category }
        val homeLists = mutableListOf<HomePageList>()

        for (cat in CATEGORY_ORDER) {
            val items = grouped[cat]?.map { it.toSearchResponse() }.orEmpty()
            if (items.isNotEmpty()) {
                homeLists.add(HomePageList(cat, items, isHorizontalImages = true))
            }
        }

        homeLists.add(
            HomePageList("Todos os Canais", channels.map { it.toSearchResponse() }, isHorizontalImages = true)
        )

        return newHomePageResponse(homeLists, hasNext = false)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim().lowercase()
        if (term.isBlank()) return emptyList()
        return getChannels()
            .filter { it.name.lowercase().contains(term) || it.category.lowercase().contains(term) }
            .map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val fullUrl = RedeCanaisTvParser.resolveUrl(url.replace("https://redecanais.ro",mainUrl), mainUrl)
        val cached = cachedChannels?.firstOrNull { it.url == fullUrl }

        val title = cached?.name ?: run {
            val doc = app.get(fullUrl, headers = defaultHeaders()).document
            doc.selectFirst("h1")?.text()?.trim()
                ?.ifBlank { doc.title().replace(Regex("""\s*[-–|].*$"""), "").trim() }
                ?: "Canal Ao Vivo"
        }

        return newMovieLoadResponse(title, fullUrl, TvType.Live, fullUrl) {
            this.posterUrl = cached?.posterUrl
            this.plot = "Assista $title ao vivo no RedeCanais TV"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val channelUrl = RedeCanaisTvParser.resolveUrl(data.replace("https://redecanais.ro",mainUrl),mainUrl)
        val pageUrl=channelUrl.substringBefore('#')
        val option=channelUrl.substringAfter("#option=","")
        return try {
            val page=app.get(pageUrl,headers=defaultHeaders()).document
            if(pageUrl.startsWith(IN_URL)) {
                val config=Regex("""var\s+dtAjax\s*=\s*(\{[^;]+\});""").find(page.html())?.groupValues?.get(1)?:return false
                val api=JSONObject(config).optString("player_api")
                if(!api.startsWith("$IN_URL/")) return false
                var found=false
                for(li in page.select("li[data-post][data-nume][data-type]").filter { option.isBlank() || it.attr("data-nume")==option }) {
                    val json=JSONObject(app.get("$api${li.attr("data-post")}/${li.attr("data-type")}/${li.attr("data-nume")}",headers=defaultHeaders(pageUrl)).text)
                    val target=json.optString("embed_url")
                    if(target.startsWith("http") && resolveNested(target,pageUrl,callback)) found=true
                }
                found
            } else {
                val iframe=RedeCanaisTvParser.extractLiveIframe(page.html(),mainUrl)
                    ?: page.select("iframe[src]").map { RedeCanaisTvParser.resolveUrl(it.attr("src"),pageUrl) }.firstOrNull { LiveTvSupport.isEmbed(it) }
                    ?: return false
                resolveNested(iframe,pageUrl,callback)
            }
        } catch (_: Exception) { false }
    }

    private suspend fun resolveNested(start: String, initialReferer: String, callback:(ExtractorLink)->Unit): Boolean {
        var current=start;var referer=initialReferer
        repeat(4) {
            if(LiveTvSupport.isEmbed(current)) return LiveTvSupport.embed(current,name,name,callback)
            var html=RedeCanaisTvParser.decodePlayer(app.get(current,headers=defaultHeaders(referer)).text)
            val direct=RedeCanaisTvParser.extractLiveStream(html)
            if(direct!=null) {
                val playerUrl = current
                val streamHeaders = defaultHeaders(playerUrl)
                val playable = if (html.contains("data-c=")) LiveTvSupport.renewable(direct, streamHeaders) {
                    RedeCanaisTvParser.extractLiveStream(app.get(playerUrl, headers=defaultHeaders(referer), cacheTime=0).text)
                } else direct
                callback(newExtractorLink(name,name,playable,type=if(direct.contains(".mp4")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8) {
                    this.referer=playerUrl
                    this.headers=streamHeaders
                });return true
            }
            var nested=Jsoup.parse(html).selectFirst("iframe[src]")?.attr("src")
            if(nested==null && html.contains(".reverse()")) {
                val parts=Regex("""atob\('([^']+)'\)""").findAll(html).toList()
                if(parts.size==2) {
                    val payload=Base64.decode(parts[0].groupValues[1]);val key=Base64.decode(parts[1].groupValues[1])
                    nested=payload.mapIndexed { i,b -> (b.toInt() xor key[i%key.size].toInt()).toChar() }.joinToString("").reversed()
                }
            }
            if(nested.isNullOrBlank())return false
            referer=current;current=URI(current).resolve(nested).toString()
        }
        return false
    }
}
