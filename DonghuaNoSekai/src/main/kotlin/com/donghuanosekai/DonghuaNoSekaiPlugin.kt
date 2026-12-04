package com.donghuanosekai
import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
@CloudstreamPlugin
class DonghuaNoSekaiPlugin : Plugin() {
    override fun load(context: Context) { registerMainAPI(DonghuaNoSekai()) }
}
