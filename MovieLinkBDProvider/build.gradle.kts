// Build metadata for the MovieLinkBD plugin.
// Docs: https://recloudstream.github.io/csdocs/devs/using-plugin-template/

version = 1

cloudstream {
    description = "Movies & web series from MovieLinkBD (Hindi / Bollywood / dual-audio)"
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

    iconUrl = "https://img.movielinkapp.com/img/movielinkbd.webp"
}

android {
    // Unique namespace (this repo may hold several plugins later).
    namespace = "com.example.MovieLinkBD"
}
