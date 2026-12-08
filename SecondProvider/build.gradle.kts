// Build metadata for the SecondProvider plugin.
// Docs: https://recloudstream.github.io/csdocs/devs/using-plugin-template/

version = 2

cloudstream {
    description = "Movies, web series and episodes from HDHub4u, 720p and above"
    authors = listOf("jnkyst")

    /**
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 1

    tvTypes = listOf("Movie", "TvSeries")
    language = "hi"

    iconUrl = "https://new17.hdhub4u.cl/wp-content/uploads/2021/05/cropped-cropped-1-1-1-2-1-192x192.png"
}

android {
    // MUST be unique per plugin. Do not reuse com.example.MovieLinkBD.
    namespace = "com.example.SecondProvider"
}
