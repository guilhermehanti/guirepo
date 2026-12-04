version = 1
cloudstream {
    setRepo("https://github.com/guilhermehanti/guirepo")
    description = "Catálogo próprio de animes e filmes do SuperAnimes / AnimesTVS"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie")
    iconUrl = "https://animestvs.org/favicon.ico"
}
dependencies { testImplementation("junit:junit:4.13.2"); testImplementation("org.json:json:20240303") }
