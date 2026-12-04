package com.seekee
import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
@CloudstreamPlugin
class SeekeePlugin : Plugin() {
    override fun load(context: Context) { registerMainAPI(Seekee()) }
}
