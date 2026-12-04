version = 2
cloudstream {
    setRepo("https://github.com/guilhermehanti/guirepo")
    description = "Catálogo próprio de animes e filmes do SuperAnimes / AnimesTVS"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie")
    iconUrl = "https://play-lh.googleusercontent.com/RbXGWRBkdp7B2XLkggg5pm4Sbl8ns4qFIo165r8DDkQPZkZKGcfpiAFGynau-NfgFmtYUuuqcy4XPnT1DfUU=s0-br30"
}
dependencies { testImplementation("junit:junit:4.13.2"); testImplementation("org.json:json:20240303") }
