package com.mehmetalin.ddizi

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DDiziPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DDiziProvider())
    }
}
