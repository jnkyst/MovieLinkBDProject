package com.example.Hdhub4u

import android.content.Context
import android.util.Log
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
        // Printed on app start. If this line is missing, or shows a lower
        // version than the installed .cs3, CloudStream is still running an
        // older copy of the plugin — which makes every other log line
        // meaningless. Check this first when diagnosing.
        Log.i(
            "Hdhub4u",
            "PLUGIN LOADED v19 loader=${this.javaClass.classLoader?.hashCode()}",
        )
        // Mirror cache file. Kept on disk rather than in a static so that it
        // still works if CloudStream gives each provider instance its own
        // classloader, which would otherwise give us one copy of every field.
        Hdhub4u.configure(
            markerPath = runCatching {
                "${context.cacheDir.absolutePath}/hdhub4u_mirror.txt"
            }.getOrNull(),
        )
        registerMainAPI(Hdhub4u())
    }
}
