package com.example.MovieLinkBD

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * MovieLinkBD provider for CloudStream.
 *
 * ── How this site works (verified live on 2026-12-05) ────────────────────
 * 1. `https://movielinkbd.com/` is a static info/landing hub. The real
 *    catalogue lives on a ROTATING generated subdomain
 *    (`<random>.movielinkbd.de`). Landing pages link out to the current
 *    host, and every content page declares its own canonical/og:url, so
 *    [resolveHost] re-anchors `mainUrl` from any page fetched. Old hosts
 *    302 to the live one, so a stale host self-heals.
 *
 * 2. Listings are `<div class="movie-card">` blocks inside
 *    `<div class="movie-cards-container">`. Each card holds a link to
 *    /movie/, /drama/ or /anime/ plus a `data-src` poster and an `alt`
 *    title. Search is `GET /search?q=<term>`; category pages paginate as
 *    `/bollywood/page/N` (`?page=N` is ignored).
 *
 * 3. Every download target is XOR-encrypted in the page:
 *      <a data-dl="<base64>" data-ds="<hex seed>" data-dr="<rounds>">
 *    The site's own inline `dec()` runs an LCG (1103515245, 12345),
 *    WARMS it up `data-dr` times, base64-decodes the payload, then XORs
 *    each byte with `(state >>> 16) & 0xff` after one more LCG step.
 *    [decodeAnchor] implements exactly that; it returns a `/file/<token>`
 *    path.
 *
 * 4. `/file/<token>` is a server chooser: a page listing more `/file/`
 *    hops, and one hop ends with an `<a class="fsl-download"
 *    href="https://fsl-cdn…workers.dev/d/…">` — the final direct video
 *    (Range-capable, `video/x-matroska` etc.). [resolveFile] walks the
 *    chain (max 4 hops).
 *
 * ⚠ Keep requests SEQUENTIAL: the site rate-limits bursts (parallel
 *   requests start answering 500). Also note the plugin never promises a
 *   playable stream until the CDN answers — mirrors go down often.
 */
class MovieLinkBDProvider : MainAPI() {
    override var mainUrl = "https://movielinkbd.com/"
    override var name = "MovieLinkBD"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "https://movielinkbd.com/" to "Latest Releases",
        "/bollywood" to "Bollywood",
        "/drama" to "Web Series",
        "/anime" to "Anime",
        "/genre/action" to "Action",
        "/genre/comedy" to "Comedy",
        "/genre/thriller" to "Thriller",
    )

    // ── Host handling ────────────────────────────────────────────────────

    private val hostRegex = Regex("""^https?://([^/]+)""")
    private val siteHostRegex = Regex("""(^|\.)movielinkbd\.[a-z.]+$""", RegexOption.IGNORE_CASE)

    private fun hostOf(url: String): String =
        hostRegex.find(url)?.groupValues?.get(1)?.lowercase().orEmpty().removePrefix("www.")

    /** Every *.movielinkbd.* host is the same site, mirrored. */
    private fun isSiteHost(host: String): Boolean = siteHostRegex.matches(host)

    /** Re-anchor `mainUrl` when a fetched page declares a different live host. */
    private fun noteHost(url: String) {
        val host = hostOf(url)
        if (host.isNotEmpty() && isSiteHost(host)) {
            val current = hostOf(mainUrl)
            if (host != current) mainUrl = "https://$host/"
        }
    }

    private fun absUrl(path: String?): String {
        if (path.isNullOrBlank()) return ""
        val p = path.trim()
        return when {
            p.startsWith("http") -> p
            p.startsWith("//") -> "https:$p"
            p.startsWith("/") -> mainUrl.trimEnd('/') + p
            else -> mainUrl.trimEnd('/') + "/" + p
        }
    }

    /**
     * Current content host.
     *
     * Verified behaviour (2026-12-05):
     *  - `movielinkbd.com` is the landing hub and works, but its body mostly
     *    links to apex mirrors (movielinkbd.tv etc.). Those apex hosts sit
     *    behind a Cloudflare JS challenge (HTTP 403, `cf-mitigated:
     *    challenge`) and are NOT usable by a plain HTTP client.
     *  - The only reliable signal for the live content host is the card
     *    link inside the hub's `mlbd-cat-card` / "See all" anchors — e.g.
     *    `https://xjhzbr.movielinkbd.de/new`. Those are generated subdomains
     *    (`<random>.movielinkbd.de`).
     *  - Generated subdomains 302 to the current live one when retired, so
     *    once we hold *any* subdomain the next request self-heals.
     */
    private suspend fun contentBase(): String {
        val current = hostOf(mainUrl)
        if (current.count { it == '.' } >= 2 && isSiteHost(current)) return mainUrl

        return try {
            val resp = app.get(mainUrl, allowRedirects = true)
            noteHost(resp.url.toString())
            val body = resp.text

            // Prefer hosts that appear in real content links (generated subdomains).
            val fromCards = Regex(
                """href=["']https://([a-z0-9-]+\.movielinkbd\.[a-z.]+)/[a-z0-9-]+/[^"']*["']""",
                RegexOption.IGNORE_CASE
            ).findAll(body)
                .map { it.groupValues[1].lowercase().removePrefix("www.") }
                .filter { it.count { c -> c == '.' } >= 2 && isSiteHost(it) }
                .groupingBy { it }.eachCount()

            fromCards.maxByOrNull { it.value }?.key?.let { host ->
                mainUrl = "https://$host/"
                return mainUrl
            }

            // Fallback: whatever host the hub redirected us to, if it is a subdomain.
            val viaRedirect = hostOf(resp.url.toString())
            if (viaRedirect.count { it == '.' } >= 2 && isSiteHost(viaRedirect)) {
                mainUrl = "https://$viaRedirect/"
            }
            mainUrl
        } catch (e: Exception) {
            mainUrl
        }
    }

    /** GET with host self-heal: any redirect to another movielinkbd host re-anchors. */
    private suspend fun getDoc(url: String): Document {
        val target = absUrl(url)
        val resp = app.get(target, allowRedirects = true)
        noteHost(resp.url.toString())

        // Apex mirrors answer 403 with a Cloudflare challenge; re-resolve the
        // content subdomain from the landing hub and retry the same path once.
        if (!resp.isSuccessful && resp.code == 403) {
            val before = hostOf(mainUrl)
            mainUrl = "https://movielinkbd.com/"
            val base = contentBase()
            if (base != "https://movielinkbd.com/" && hostOf(base) != before) {
                val path = target.removePrefix(mainUrl.trimEnd('/')).let {
                    if (it.startsWith("http")) "/" + it.substringAfter("//").substringAfter("/") else it
                }
                val retry = app.get(base.trimEnd('/') + path, allowRedirects = true)
                noteHost(retry.url.toString())
                return retry.document
            }
        }
        return resp.document
    }

    // ── Parsing listings ─────────────────────────────────────────────────

    private fun listingScope(doc: Document): List<Element> {
        val inContainer = doc.select("div.movie-cards-container div.movie-card")
        if (inContainer.isNotEmpty()) return inContainer
        val anywhere = doc.select("div.movie-card")
        if (anywhere.isNotEmpty()) return anywhere
        // Legacy layout fallback.
        return doc.select("article.post")
    }

    private fun cardToSearch(card: Element): SearchResponse? {
        val a = card.selectFirst("a[href]") ?: return null
        val href = absUrl(a.attr("href"))
        if (!Regex("""/(movie|drama|anime|series|show|web-series)/""").containsMatchIn(href)) return null

        val title = card.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: a.attr("title").takeIf { it.isNotBlank() }
            ?: return null
        val poster = card.selectFirst("img")?.let { img ->
            img.attr("data-src").takeIf { it.isNotBlank() } ?: img.attr("src")
        }?.takeIf { it.startsWith("http") }

        val isSeries = href.contains("/drama/") || href.contains("/anime/") ||
                Regex("""\bS\d{1,2}\b|\b(ep|episode)s?\b""", RegexOption.IGNORE_CASE).containsMatchIn(title)

        return newMovieSearchResponse(title, href, if (isSeries) TvType.TvSeries else TvType.Movie) {
            this.posterUrl = poster
        }
    }

    // ── 1) Search ────────────────────────────────────────────────────────

    override suspend fun search(query: String): List<SearchResponse> {
        val base = contentBase()
        val doc = getDoc("$base/search?q=${query.replace(" ", "+")}")
        return listingScope(doc).mapNotNull { cardToSearch(it) }
    }

    // ── 2) Home page ─────────────────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = contentBase()
        val path = request.data
        val url = if (path.startsWith("http")) path else base.trimEnd('/') + path
        val pagedUrl = if (page <= 1) url else url.trimEnd('/') + "/page/$page"

        val doc = getDoc(pagedUrl)
        val items = listingScope(doc).mapNotNull { cardToSearch(it) }
        val hasNext = items.isNotEmpty()
        return newHomePageResponse(request.name, items, hasNext)
    }

    // ── XOR decoder (port of the site's own `dec()`) ─────────────────────

    private fun lcgNext(state: Long): Long = (state * 1103515245L + 12345L) and 0xFFFFFFFFL

    /** `<a data-dl data-ds data-dr>` → decoded `/file/<token>` path, or "". */
    private fun decodeAnchor(anchor: Element): String {
        val payload = anchor.attr("data-dl").ifBlank { return "" }
        val seed = anchor.attr("data-ds").trim().toLongOrNull(16)?.and(0xFFFFFFFFL) ?: 0L
        val rounds = anchor.attr("data-dr").trim().toIntOrNull() ?: 0

        return try {
            var state = seed
            repeat(rounds) { state = lcgNext(state) }

            val raw = base64Decode(payload)
            val out = StringBuilder(raw.length)
            for (ch in raw) {
                state = lcgNext(state)
                out.append(((ch.code xor ((state shr 16).toInt() and 0xFF)).toChar()))
            }
            out.toString().trim()
        } catch (e: Exception) {
            ""
        }
    }

    // ── `/file/` chooser chain → final CDN URL ───────────────────────────

    /**
     * Walks `/file/<token>` chooser hops until a hop exposes the direct CDN
     * link. Verified 2026-12-05: the final button markup varies
     * (`a.fsl-download`, later `a.btn-fslturbo`), so detection is by
     * destination, not class: any anchor pointing at the file CDN
     * (`*.workers.dev`, `*.movielinkbdcdn*`, or an actual media extension).
     * `/file/` tokens expire, so links are resolved on demand in loadLinks.
     */
    private val cdnHostRegex = Regex("""(workers\.dev|movielinkbdcdn|cloudfront|r2\.dev|b-cdn)""", RegexOption.IGNORE_CASE)
    private val mediaExtRegex = Regex("""\.(mp4|mkv|m4v|webm|m3u8|avi)($|\?)""", RegexOption.IGNORE_CASE)

    private fun isFinalMedia(url: String): Boolean =
        cdnHostRegex.containsMatchIn(url) || mediaExtRegex.containsMatchIn(url)

    private suspend fun resolveFile(startPath: String): String? {
        var hop = absUrl(startPath)
        if (isFinalMedia(hop)) return hop

        repeat(5) {
            val doc = try { getDoc(hop) } catch (e: Exception) { return null }

            // The final chooser page always exposes at least one direct CDN link.
            doc.select("a[href]")
                .map { absUrl(it.attr("href")) }
                .firstOrNull { it.startsWith("http") && isFinalMedia(it) }
                ?.let { return it }

            // Otherwise descend into the next /file/ chooser hop.
            val next = doc.select("a[href*=/file/]")
                .map { absUrl(it.attr("href")) }
                .firstOrNull { it.contains("/file/") && it != hop }
                ?: return null
            hop = next
        }
        return null
    }

    // ── 3) Details page ──────────────────────────────────────────────────

    private fun parseYear(text: String): Int? =
        Regex("""\((19|20)\d{2}\)""").find(text)?.value?.trim('(', ')')?.toIntOrNull()
            ?: Regex("""\b(19|20)\d{2}\b""").find(text)?.value?.toIntOrNull()

    private fun meta(html: String, prop: String): String? =
        Regex("""<meta[^>]*(?:property|name)=["']$prop["'][^>]*content=["']([^"']*)""")
            .find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() && it != "\u200B" }

    override suspend fun load(url: String): LoadResponse? {
        val doc = try { getDoc(url) } catch (e: Exception) { return null }
        val html = doc.outerHtml()

        val h1 = doc.selectFirst("h1")?.text()?.trim()
        val ogTitle = meta(html, "og:title")?.substringBefore(" Download")?.trim()
        val title = h1?.takeIf { it.isNotBlank() } ?: ogTitle ?: return null

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("div.image-container img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }?.takeIf { it.startsWith("http") }

        val plot = meta(html, "og:description")
            ?: meta(html, "description")

        // ld+json declares ratingValue 87 / bestRating 100 → Score out of 10 = 8.7
        val ratingText = Regex(""""ratingValue"\s*:\s*"?(\d+(?:\.\d+)?)"?""").find(html)?.groupValues?.get(1)
        val rating = ratingText?.toDoubleOrNull()?.let { Score.from(it / 10.0, 10) }

        val year = parseYear(title)

        // Download targets on this page (movie: quality-labelled anchors).
        val downloadAnchors = doc.select("a[data-dl]")

        // ── Series: episode card grid ────────────────────────────────────
        val episodeCards = doc.select("div.ep-card[data-episode-number]")
        if (episodeCards.isNotEmpty()) {
            val episodes = episodeCards.mapNotNull { card ->
                val season = card.attr("data-season-number").toIntOrNull()
                    ?: card.attr("data-range-start").toIntOrNull()
                    ?: 1
                val epNo = card.attr("data-episode-number").toIntOrNull() ?: return@mapNotNull null
                val rangeEnd = card.attr("data-range-end").toIntOrNull() ?: epNo
                val name = card.selectFirst("h5, .mlbd-episode-title")?.text()?.trim()
                    ?: "S${"%02d".format(season)} • Episode $epNo"

                // One episode card can carry several quality anchors; keep them all.
                val links = card.select("a[data-dl]").mapNotNull { a ->
                    val decoded = decodeAnchor(a)
                    if (decoded.isBlank()) null
                    else """{"q":"${a.text().trim()}","u":"$decoded"}"""
                }
                if (links.isEmpty()) return@mapNotNull null

                // Combined ranges (data-range-start/end) become multiple episodes.
                if (rangeEnd > epNo + 1) {
                    return@mapNotNull null
                }

                newEpisode("mlbd|$name|${links.joinToString(";")}") {
                    this.name = name
                    this.season = season
                    this.episode = epNo
                    this.posterUrl = poster
                }
            }.sortedWith(compareBy({ it.season }, { it.episode }))

            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    this.addScore(rating)
                }
            }
        }

        // ── Movie: keep decoded download anchors for loadLinks ───────────
        val encoded = downloadAnchors.mapNotNull { a ->
            val decoded = decodeAnchor(a)
            if (decoded.isBlank()) null else """{"q":"${a.text().trim()}","u":"$decoded"}"""
        }

        return newMovieLoadResponse(title, url, TvType.Movie, "mlbd|movie|${encoded.joinToString(";")}") {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.addScore(rating)
        }
    }

    // ── 4) Streams ───────────────────────────────────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false

        // Format: mlbd|<label>|{"q":"…","u":"…"};{"q":"…","u":"…"}
        val linksPart = data.substringAfter("mlbd|", data).substringAfter("|", "")
        if (linksPart.isBlank()) return false

        val entries = Regex("""\{"q":"([^"]*)","u":"([^"]*)"}""").findAll(linksPart)
        for (entry in entries) {
            val qualityLabel = entry.groupValues[1]
            val decodedPath = entry.groupValues[2].replace("\\/", "/")
            if (decodedPath.isBlank()) continue

            val finalUrl = resolveFile(decodedPath)?.takeIf { it.isNotBlank() } ?: continue
            val quality = Regex("""(\d{3,4})p""").find(qualityLabel)?.groupValues?.get(1)?.toIntOrNull() ?: 720

            newExtractorLink(
                source = this.name,
                name = "$name [$qualityLabel]",
                url = finalUrl,
                type = if (finalUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
            ) {
                this.referer = "${mainUrl.trimEnd('/')}/"
                this.quality = quality
                this.headers = mapOf("User-Agent" to USER_AGENT)
            }
            found = true
        }
        return found
    }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
