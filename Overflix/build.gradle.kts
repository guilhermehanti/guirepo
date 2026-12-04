version = 2

cloudstream {
    description = "Filmes e séries do Overflix, dublados e legendados"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://www.google.com/s2/favicons?domain=www.overflix.cafe&sz=128"
}

dependencies { testImplementation("junit:junit:4.13.2"); testImplementation("org.json:json:20240303") }
