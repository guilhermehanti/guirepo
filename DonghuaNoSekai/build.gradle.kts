version = 3
cloudstream {
    setRepo("https://github.com/guilhermehanti/guirepo")
    description = "Donghua No Sekai — catálogo próprio e reprodução no player do aplicativo"
    language = "pt-br"
    authors = listOf("guilhermehanti")
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie")
    iconUrl = "https://donghuanosekai.com/favicon.ico"
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
