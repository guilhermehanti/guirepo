// SPDX-License-Identifier: GPL-3.0-only
package com.superanimes

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.metaproviders.TmdbProvider
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@CloudstreamPlugin
class SuperAnimesPlugin : Plugin() {
    override fun load(context: Context) { registerMainAPI(SuperAnimes()) }
}

class SuperAnimes : TmdbProvider() {
    override var mainUrl = "https://animestvs.org"
    override var name = "SuperAnimes"
    override var lang = "pt-br"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val useMetaLoadResponse = false
    override val providerType = ProviderType.DirectProvider
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)
    override val mainPage = mainPageOf("all" to "Catálogo completo", "dub" to "Dublados", "sub" to "Legendados")

    private val headers get() = mapOf("User-Agent" to "Mozilla/5.0", "Accept" to "application/json", "Referer" to "$mainUrl/")
    private val catalogLock = Mutex()
    private val dubLock = Mutex()
    private val subLock = Mutex()
    private var catalogCache: Pair<Long, List<SuperCatalog.Item>>? = null
    private val episodeCache = java.util.concurrent.ConcurrentHashMap<Boolean, Pair<Long, List<SuperCatalog.Video>>>()
    private val ttl = 30 * 60 * 1000L
    private val maxBodyBytes = 60 * 1024 * 1024

    private suspend fun catalog(): List<SuperCatalog.Item> = catalogLock.withLock {
        catalogCache?.takeIf { System.currentTimeMillis() - it.first < ttl }?.let { return@withLock it.second }
        val response = app.get("https://api.animestvs.org/animes", headers = headers, timeout = 60L)
        if (response.code !in 200..299) throw ErrorLoadingException("Catálogo AnimesTVS indisponível (${response.code})")
        SuperCatalog.catalog(response.body.use { SuperCatalog.readLimited(it.byteStream(), maxBodyBytes) }).also { catalogCache = System.currentTimeMillis() to it }
    }

    private suspend fun episodes(dubbed: Boolean): List<SuperCatalog.Video> = (if (dubbed) dubLock else subLock).withLock {
        episodeCache[dubbed]?.takeIf { System.currentTimeMillis() - it.first < ttl }?.let { return@withLock it.second }
        val endpoint = if (dubbed) "episodios-dublados" else "episodios-legendados"
        val response = app.get("https://api.animestvs.org/$endpoint", headers = headers, timeout = 60L)
        if (response.code !in 200..299) throw ErrorLoadingException("Episódios AnimesTVS indisponíveis (${response.code})")
        SuperCatalog.episodes(response.body.use { SuperCatalog.readLimited(it.byteStream(), maxBodyBytes) }).also { episodeCache[dubbed] = System.currentTimeMillis() to it }
    }

    private fun card(item: SuperCatalog.Item): SearchResponse = newAnimeSearchResponse(
        item.title, "$mainUrl/anime/${item.key}", TvType.Anime
    ) {
        posterUrl = item.poster
        addDubStatus(item.dubbed, !item.dubbed)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val filtered = catalog().filter { request.data == "all" || it.dubbed == (request.data == "dub") }
        val start = ((page.coerceAtLeast(1) - 1).toLong() * 40).coerceAtMost(filtered.size.toLong()).toInt()
        return newHomePageResponse(request.name, filtered.drop(start).take(40).map(::card), start + 40 < filtered.size)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val normalized = SuperCatalog.normalize(query)
        if (normalized.length < 2) return emptyList()
        return catalog().filter { SuperCatalog.normalize(it.title).contains(normalized) }.take(100).map(::card)
    }

    override suspend fun load(url: String): LoadResponse {
        val grouped = TmdbBridge.isTmdbInput(url)
        val variants = if (grouped) {
            val identity = TmdbBridge.resolveIdentity(url) ?: throw ErrorLoadingException("Não foi possível resolver o título TMDB")
            val names = listOf(identity.title, identity.origTitle) + identity.altTitles
            val candidates = catalog().filter { SuperCatalog.matches(it.title, it.year, names, identity.year) }
            // Actual episode labels determine movie/series format; catalog counts are not a format field.
            val valid = candidates.mapNotNull { candidate ->
                val candidateRows = try { SuperCatalog.forTitle(episodes(candidate.dubbed), candidate.title) }
                catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    return@mapNotNull null
                }
                candidate.takeIf { candidateRows.isNotEmpty() && candidateRows.all { it.movie } == identity.isMovie }
            }
            val selected = valid.firstOrNull() ?: throw ErrorLoadingException("Sem correspondência exata no SuperAnimes; use o catálogo próprio")
            // Confirm title + year across audio, without merging separate arcs or sequel entries.
            SuperCatalog.counterparts(selected, valid)
        } else {
            val key = url.substringAfter("/anime/", "").substringBefore('?').substringBefore('#')
            val sourceCatalog = catalog()
            val selected = sourceCatalog.firstOrNull { it.key == key } ?: throw ErrorLoadingException("Anime não encontrado")
            SuperCatalog.counterparts(selected, sourceCatalog)
        }
        val item = variants.first()
        val rows = SuperCatalog.forTitle(episodes(item.dubbed), item.title)
        if (rows.isEmpty()) throw ErrorLoadingException("Nenhum episódio publicado para este título")
        val canonical = "$mainUrl/anime/${item.key}"
        if (rows.all { it.movie }) {
            return newMovieLoadResponse(if (grouped) SuperCatalog.cleanTitle(item.title) else item.title, canonical, TvType.AnimeMovie, SuperCatalog.playbackData(canonical, variants.map { it.key })) {
                posterUrl = item.poster; plot = item.plot; year = item.year; tags = item.genres
            }
        }
        // Separate source entries preserve their arc titles and absolute episode numbers.
        val audioEpisodes = variants.mapNotNull { variant ->
            val variantUrl = "$mainUrl/anime/${variant.key}"
            val nativeRows = if (variant.key == item.key) rows else try {
                SuperCatalog.forTitle(episodes(variant.dubbed), variant.title)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                return@mapNotNull null
            }
            val nativeEpisodes = nativeRows
                .groupBy { it.label }.map { (_, options) ->
                    val row = options.first()
                    newEpisode(SuperCatalog.playbackData(variantUrl, variants.map { it.key }, row.label)) {
                        name = row.label; episode = row.number; season = 1; posterUrl = variant.poster
                    }
                }
            (if (variant.dubbed) DubStatus.Dubbed else DubStatus.Subbed) to nativeEpisodes
        }.toMap()
        return newAnimeLoadResponse(if (grouped) SuperCatalog.cleanTitle(item.title) else item.title, canonical, TvType.Anime) {
            posterUrl = item.poster; plot = item.plot; year = item.year; tags = item.genres
            audioEpisodes.forEach { (audio, values) -> addEpisodes(audio, values) }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit,
                                   callback: (ExtractorLink) -> Unit): Boolean {
        val key = data.substringAfter("/anime/", "").substringBefore('#').substringBefore('?')
        val item = catalog().firstOrNull { it.key == key } ?: return false
        val label = SuperCatalog.fragmentParameter(data, "episode")
        val variantKeys = SuperCatalog.fragmentParameter(data, "variants")?.split(',') ?: listOf(key)
        val variants = SuperCatalog.counterparts(item, catalog().filter { it.key in variantKeys })
        var found = false
        for (variant in variants) {
            val videos = try { SuperCatalog.forTitle(episodes(variant.dubbed), variant.title) }
                catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    continue
                }
            for (video in SuperCatalog.forEpisode(videos, label).distinctBy { it.url }) {
                val resolution = SuperCatalog.quality(video.url)
                callback(newExtractorLink(name, "$name • ${if (variant.dubbed) "Dublado" else "Legendado"}${resolution?.let { " • ${it}p" }.orEmpty()}", video.url,
                    type = ExtractorLinkType.VIDEO) {
                    quality = resolution ?: Qualities.Unknown.value
                    referer = "$mainUrl/"
                })
                found = true
            }
        }
        return found
    }
}
