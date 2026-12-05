version = 1

cloudstream {
    setRepo("https://github.com/guilhermehanti/guirepo")
    description = "Filmes, séries e animes do Vizer em MP4 direto, dublados e legendados"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://vizer.courses/favicon.ico"
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
