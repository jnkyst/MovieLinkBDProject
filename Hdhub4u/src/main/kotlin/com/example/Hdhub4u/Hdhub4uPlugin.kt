package com.example.Hdhub4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * Registers the Hdhub4u provider with the CloudStream app.
 *
 * One plugin class per .cs3. The class name here must match the
 * `pluginClassName` written into the .cs3 manifest.json.
 */
@CloudstreamPlugin
class Hdhub4uPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Hdhub4u())
    }
}
