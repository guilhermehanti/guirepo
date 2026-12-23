package com.rivo

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class RivoPlugin : Plugin() {
    private var browserStream: RivoBrowserStream? = null

    override fun load(context: Context) {
        val stream = RivoBrowserStream().also { browserStream = it }
        registerMainAPI(Rivo(stream))
    }

    override fun beforeUnload() {
        runCatching { browserStream?.close() }
        browserStream = null
    }
}
