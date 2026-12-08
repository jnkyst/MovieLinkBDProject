package com.example.MovieLinkBD

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * Registers the MovieLinkBD provider with the CloudStream app.
 * See the docs: https://recloudstream.github.io/csdocs/devs/create-your-own-providers/
 */
@CloudstreamPlugin
class MovieLinkBDPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(MovieLinkBDProvider())
        registerMainAPI(HDhub4uProvider())
    }
}
