version = 2

cloudstream {
    setRepo("https://github.com/guilhermehanti/guirepo")
    description = "Doramas e filmes asiáticos, dublados e legendados; catálogo nativo e TMDB/Nuvio"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://doramasonline.net/favicon.ico"
}
dependencies { testImplementation("junit:junit:4.13.2") }
