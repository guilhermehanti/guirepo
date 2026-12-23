version = 10

cloudstream {
    setRepo("https://github.com/guilhermehanti/guirepo")
    description = "Filmes e séries em até 4K/1080p com múltiplas faixas de áudio e legendas no RIVO"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://f.rivo.st/images/rivo_icon_192.png"
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
