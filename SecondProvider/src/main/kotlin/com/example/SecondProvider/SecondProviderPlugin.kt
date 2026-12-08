package com.example.SecondProvider

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * Registers the SecondProvider with the CloudStream app.
 *
 * One plugin class per .cs3. The class name here must match the
 * `pluginClassName` written into the .cs3 manifest.json.
 */
@CloudstreamPlugin
class SecondProviderPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SecondProvider())
    }
}
