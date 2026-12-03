version = 7

cloudstream {
    description = "Embed TV - O melhor site de TV online. "
    language = "pt-br"
    authors = listOf("guilhermehanti")
    status = 1
    tvTypes = listOf("Live")
    iconUrl = "https://raw.githubusercontent.com/guilhermehanti/guirepo/main/icons/embedtv.png"
}

android { sourceSets.getByName("main").java.srcDir(rootProject.file("tv-common/src/main/kotlin")) }
