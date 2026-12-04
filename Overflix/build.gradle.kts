version = 1

cloudstream {
    description = "Filmes e séries do Overflix, dublados e legendados"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://www.overflix.cafe/favicon.ico"
}

dependencies { testImplementation("junit:junit:4.13.2"); testImplementation("org.json:json:20240303") }
