package com.vizer

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VizerPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Vizer())
    }
}
