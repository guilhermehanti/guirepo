version = 1
cloudstream {
    setRepo("https://github.com/guilhermehanti/guirepo")
    description = "Busca de filmes e séries no Seekee com reprodução no player do aplicativo"
    language = "pt-br"
    authors = listOf("guilhermehanti", "nathanael540", "brunosoares9")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    iconUrl = "https://es.cuevana4br.com/favicon.ico"
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
