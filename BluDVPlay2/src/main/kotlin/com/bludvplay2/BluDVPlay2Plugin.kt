package com.bludvplay2

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class BluDVPlay2Plugin : Plugin() {
    private var abyssHttp: AbyssHttp? = null
    private var abyssProxy: AbyssProxy? = null
    private var browserStreams: BluDVBrowserStream? = null

    override fun load(context: Context) {
        val upstream = AbyssHttp()
        val proxy = AbyssProxy(upstream::fetch)
        val browser = BluDVBrowserStream()
        abyssHttp = upstream
        abyssProxy = proxy
        browserStreams = browser
        registerMainAPI(BluDVPlay2(proxy, browser))
    }

    override fun beforeUnload() {
        browserStreams?.close()
        abyssProxy?.close()
        abyssHttp?.close()
        browserStreams = null
        abyssProxy = null
        abyssHttp = null
    }
}
