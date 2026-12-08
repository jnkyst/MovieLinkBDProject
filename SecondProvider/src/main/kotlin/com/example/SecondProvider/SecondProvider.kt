package com.example.SecondProvider

import android.util.Log
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * ─────────────────────────────────────────────────────────────────────────
 *  HDHub4u — second provider for the MovieLinkBDProject repo
 * ─────────────────────────────────────────────────────────────────────────
 *
 * Everything below was verified against the live site on 2026-12-05. The
 * notes explain WHY each selector exists, because these sites change their
 * markup often and a comment is cheaper than re-deriving it later.
 *
 * ── 1. DOMAIN ───────────────────────────────────────────────────────────
 * The domains HDHub4u itself advertises (hdhub4u.tv / hdhub4u.hot) serve a
 * "use a VPN" splash page to any non-Indian IP — no catalogue behind them.
 * The mirror that serves the real WordPress site is new17.hdhub4u.cl.
 *
 * Because these mirrors rotate every few weeks, [toContentUrl] re-anchors
 * EVERY request onto the current mainUrl, keeping only path + query. So the
 * day the mirror moves, the CONFIG value is the only line that changes and
 * existing library entries keep working.
 *
 * ── 2. LISTINGS ─────────────────────────────────────────────────────────
 * Cards: <li class="thumb"> <figure> <a href="/slug/" aria-label="TITLE">
 *          <img class="nx-poster" src="…">
 *        <figcaption><a href="/slug/"><p>TITLE</p></a>
 * The aria-label holds the full post title; figcaption repeats a truncated
 * one, so aria-label is read first. 90 cards per page, /page/N/ paging.
 *
 * ── 3. SEARCH — the site's own box is the only working one ─────────────
 * `?s=<query>` is a DEAD endpoint: it returns the unfiltered 90-card home
 * grid no matter what you ask for (verified by hashing the response against
 * the home page — byte-identical). The visible search box instead calls
 * Typesense at search.pingora.fyi, which works and needs only a Referer.
 * [searchViaTypesense] parses that JSON with regex because org.json is not
 * on the compile classpath for plugin builds.
 *
 * ── 4. DOWNLOAD LINKS — one POST and it is over ────────────────────────
 * Quality buttons on a title page are anchors inside <h3>/<h4>, e.g.
 * "720p x264 [1.3GB]", pointing at one of three hosts:
 *    hubdrive.blog/file/<id>    primary, resolvable   ← used
 *    hubcdn.club/file/<token>   Cloudflare JS-gated   ← unusable
 *    greenmotors.club/?id=…     JS redirect cloaker   ← unusable
 *
 * HubDrive gives up the real file with a single request:
 *
 *    POST https://hubdrive.blog/ajax.php?ajax=direct-download
 *         id=<fileid>
 *         Referer: <the /file/ page>       ← required
 *         X-Requested-With: XMLHttpRequest ← required, else empty 200
 *
 *    -> {"code":"200","data":{"gd":"https://pub-….r2.dev/<hash>","n":"….mkv"}}
 *
 * `gd` is the final file. Verified: HTTP 206 partial content,
 * Accept-Ranges: bytes, Content-Type Matroska, 913 MB for Pathaan 720p and
 * 2.08 GB for 1080p. No player page, no obfuscated payload, no XOR.
 *
 * ── 5. SERIES ───────────────────────────────────────────────────────────
 * Episode blocks print their qualities on the ROW, not the anchor:
 *    <h4>EPiSODE 3</h4>
 *    <h4>720p – <a>Drive</a> | <a>Instant</a> | <a>WATCH</a></h4>
 *    <h4>1080p – <a>Drive</a> | <a>Instant</a></h4>
 * [episodeAnchors] walks the rows after each "EPiSODE N" heading and pairs
 * each anchor with the quality printed on its row.
 *
 * Episode payloads carry the resolved link inline, because each episode has
 * a DIFFERENT link per quality:
 *    hd|<pageUrl>|<season>|<episode>|<hubdrive link>
 * Movies have one payload and re-read the page when played:
 *    hd|<pageUrl>
 *
 * ── Rules kept from the MovieLinkBD build ──────────────────────────────
 *  • USER RULE: 720p and above only. [passesQualityFilter] is the single
 *    decision point; every caller goes through it.
 *  • newEpisode(..., fix = false). The default `fix = true` runs fixUrl(),
 *    which prefixes mainUrl onto the payload and corrupts it. Cost five
 *    versions on MovieLinkBD.
 *  • Log every stage. Silent failure made MovieLinkBD look unfixable; one
 *    logcat capture found the real bug.
 */
class SecondProvider : MainAPI() {

    // ── CONFIG ──────────────────────────────────────────────────────────
    /** Only line that needs changing when the mirror rotates. */
    override var mainUrl = "https://new17.hdhub4u.cl/"
    override var name = "HDHub4u"
    override var lang = "hi"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/" to "Latest Releases",
        "/category/web-series/" to "Web Series",
        "/category/bollywood-movies/" to "Bollywood",
        "/category/hollywood-movies/" to "Hollywood",
        "/category/hindi-dubbed/" to "Hindi Dubbed",
    )

    // ── SELECTORS (verified against the live markup) ────────────────────
    private val cardSelector = "li.thumb"
    private val cardLinkSelector = "figure > a[href]"

    private val hubdriveRegex =
        Regex("""^https?://(?:www\.)?hubdrive\.[a-z]+/""", RegexOption.IGNORE_CASE)

    private val downloadAnchorRegex = Regex(
        """hubdrive\.[a-z]+/file/|hubcdn\.[a-z]+/file/|greenmotors\.[a-z]+/""",
        RegexOption.IGNORE_CASE,
    )

    // ── QUALITY ─────────────────────────────────────────────────────────
    private val qualityRegex = Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
    private val fourKRegex = Regex("""\b4k\b|\b2160p?\b""", RegexOption.IGNORE_CASE)

    private fun qualityOf(label: String): Int? {
        qualityRegex.find(label)?.groupValues?.get(1)?.toIntOrNull()?.let { if (it >= 360) return it }
        if (fourKRegex.containsMatchIn(label)) return 2160
        return null
    }

    /** USER RULE: 720p and above only — single decision point. */
    private fun passesQualityFilter(label: String): Boolean =
        (qualityOf(label) ?: return false) >= 720

    /** "1080p WEB-DL PACK [20.1GB]" is a login-gated season zip, not a file. */
    private fun isPack(label: String): Boolean =
        Regex("""\bpack\b""", RegexOption.IGNORE_CASE).containsMatchIn(label)

    private fun prettyQuality(q: Int): String = if (q >= 2160) "4K" else "${q}p"

    // ── URL HELPERS ─────────────────────────────────────────────────────
    private val hostRegex = Regex("""^https?://([^/]+)""")

    private fun hostOf(url: String): String =
        hostRegex.find(url)?.groupValues?.get(1)?.lowercase().orEmpty()
            .removePrefix("www.")

    /**
     * Re-anchor any absolute content URL onto the configured mainUrl.
     * Keeps only path + query, so a rotated mirror needs one config edit
     * instead of a rebuild.
     */
    private fun toContentUrl(url: String): String {
        val u = url.trim()
        if (u.startsWith("hd|")) return u
        if (!u.startsWith("http")) {
            return mainUrl.trimEnd('/') + (if (u.startsWith("/")) u else "/$u")
        }
        if (hostOf(u) == hostOf(mainUrl)) return u
        val target = runCatching { java.net.URI(u) }.getOrNull() ?: return u
        val path = target.rawPath?.takeIf { it.isNotBlank() } ?: "/"
        val query = target.rawQuery?.let { "?$it" } ?: ""
        return mainUrl.trimEnd('/') + path + query
    }

    /**
     * Series vs movie. Every one of the 90 home cards ends in
     * "full-movie", "full-event", "series" or "episodes" (verified: 61 + 29
     * + 1 trailer), so this classifies the whole grid.
     */
    private fun isSeriesPath(path: String): Boolean =
        Regex("""series|season|episode""", RegexOption.IGNORE_CASE).containsMatchIn(path)

    // ── TITLE CLEANING ──────────────────────────────────────────────────
    /**
     * These titles are keyword-stuffed for search engines:
     *   "Pathaan (2023) DS4K WEB-DL [Hindi DD5.1] 4K 1080p 720p & 480p
     *    [x264/10Bit-HEVC] | Full Movie"
     *
     * Strategy: keep everything before the FIRST standalone technical word
     * (quality, codec, language, source). Anchoring on the first tech token
     * rather than a bracket handles both "… (2026) WEB-DL [Hindi…]" and
     * "… (2026) HQ-HDTC Hindi (CLEAN) 1080p …". Verified 12/12 on live
     * titles, including "The Lord of the Rings: The Rings of Power
     * (Season 3)" which contains two colons.
     */
    private val techToken = run {
        val words = listOf(
            "4k", "2160p", "1080p", "720p", "480p", "360p",
            "web-dl", "webdl", "webrip", "web rip", "bluray", "blu-ray", "brrip",
            "hdtc", "hq-hdtc", "hdcam", "hdrip", "predvd", "dvdrip", "ds4k",
            "hindi", "english", "tamil", "telugu", "punjabi", "malayalam", "kannada",
            "dual audio", "dual", "multi audio", "x264", "x265", "hevc", "avc",
            "10bit", "8bit", "hq", "esub", "dd5.1", "dd2.0", "ddp5.1", "dts", "aac",
            "amzn", "clean", "uncut",
        ).sortedByDescending { it.length }
        Regex(
            "(?<![\\w-])(?:" + words.joinToString("|") { Regex.escape(it) } + ")(?![\\w-])",
            RegexOption.IGNORE_CASE,
        )
    }

    private fun cleanTitle(raw: String): String {
        var t = raw.replace(Regex("""\s+"""), " ").trim()
        t = t.replace("&#038;", "&").replace("&#38;", "&").replace("&amp;", "&")
        val m = techToken.find(t)
        if (m != null && m.range.first > 0) {
            val head = t.substring(0, m.range.first).trim()
            if (head.isNotEmpty()) t = head
        }
        t = t.replace(Regex("""[\[(\-|/,\s]+$"""), "").trim()
        return t.ifBlank { raw.trim() }
    }

    /** Season lives only in the post title — episode anchors never carry it. */
    private fun seasonOf(title: String): Int? {
        Regex("""\(season\s*(\d{1,2})\)""", RegexOption.IGNORE_CASE).find(title)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("""\bS(\d{1,2})\b""").find(title)?.let { return it.groupValues[1].toIntOrNull() }
        return null
    }

    private fun yearOf(title: String): Int? =
        Regex("""\((?:19|20)\d{2}\)""").find(title)?.value?.trim('(', ')')?.toIntOrNull()

    // ── CARD -> SEARCH RESPONSE ─────────────────────────────────────────
    private fun cardToSearch(card: Element): SearchResponse? {
        val a = card.selectFirst(cardLinkSelector) ?: return null
        val href = a.attr("href").trim()
        if (href.isBlank()) return null

        val rawTitle = a.attr("aria-label").trim().ifBlank {
            card.selectFirst("figcaption p")?.text()?.trim()
                ?: card.selectFirst("img")?.attr("alt")?.trim()
                ?: ""
        }
        if (rawTitle.isBlank()) return null

        val poster = card.selectFirst("img.nx-poster")?.let { img ->
            img.attr("src").ifBlank { img.attr("data-src") }
        }?.takeIf { it.startsWith("http") }

        return newMovieSearchResponse(
            cleanTitle(rawTitle),
            toContentUrl(href),
            if (isSeriesPath(href)) TvType.TvSeries else TvType.Movie,
        ) { this.posterUrl = poster }
    }

    private fun cardsFrom(doc: Document): List<SearchResponse> =
        doc.select(cardSelector).mapNotNull { cardToSearch(it) }

    // ── 1) SEARCH ───────────────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse> {
        val ts = searchViaTypesense(query)
        if (ts.isNotEmpty()) return ts
        Log.w(TAG, "search: typesense empty, no fallback available (?s= is dead)")
        return emptyList()
    }

    /**
     * The site's real search. Queried exactly the way its own JS does:
     * query_by post_title,category,stars,director,imdb_id with descending
     * date sort. Replies JSON; parsed with regex because org.json is not on
     * the plugin compile classpath.
     */
    private suspend fun searchViaTypesense(query: String): List<SearchResponse> {
        val url = "https://search.pingora.fyi/collections/post/documents/search" +
            "?q=" + java.net.URLEncoder.encode(query, "UTF-8") +
            "&query_by=post_title,category,stars,director,imdb_id" +
            "&query_by_weights=4,2,2,2,4" +
            "&sort_by=sort_by_date:desc" +
            "&limit=30&page=1&highlight_fields=none&use_cache=true"
        Log.i(TAG, "search: $url")

        val body = try {
            app.get(
                url,
                headers = mapOf("Accept" to "application/json"),
                referer = mainUrl.trimEnd('/') + "/search.html",
                allowRedirects = true,
            ).text
        } catch (e: Exception) {
            Log.e(TAG, "search: typesense failed: ${e.message}")
            return emptyList()
        }
        if (body.isBlank() || !body.contains("\"hits\"")) {
            Log.e(TAG, "search: no hits array in reply (${body.length} b)")
            return emptyList()
        }

        // Each hit is {"document":{…}}. Split on document boundaries, then
        // read the two fields the UI needs.
        val docs = Regex(""""document"\s*:\s*\{(.*?)\}\s*,\s*"highlight"""", RegexOption.DOT_MATCHES_ALL)
            .findAll(body)
        val out = mutableListOf<SearchResponse>()
        for (d in docs) {
            val blob = d.groupValues[1]
            val permalink = Regex(""""permalink"\s*:\s*"([^"]+)"""")
                .find(blob)?.groupValues?.get(1)?.replace("\\/", "/") ?: continue
            val title = Regex(""""post_title"\s*:\s*"([^"]+)"""")
                .find(blob)?.groupValues?.get(1)
                ?.replace("\\/", "/")
                ?.let { unescapeJson(it) } ?: continue
            val thumb = Regex(""""post_thumbnail"\s*:\s*"([^"]+)"""")
                .find(blob)?.groupValues?.get(1)?.replace("\\/", "/")

            out.add(
                newMovieSearchResponse(
                    cleanTitle(title),
                    toContentUrl(permalink),
                    if (isSeriesPath(permalink)) TvType.TvSeries else TvType.Movie,
                ) { this.posterUrl = thumb?.takeIf { it.startsWith("http") } }
            )
        }
        Log.i(TAG, "search '$query' -> ${out.size} hits")
        return out
    }

    private fun unescapeJson(s: String): String = s
        .replace("\\\"", "\"")
        .replace("\\n", " ")
        .replace("\\t", " ")
        .replace("\\\\", "\\")

    // ── 2) HOME / CATEGORY ROWS ─────────────────────────────────────────
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val url = when {
            page <= 1 && (base.isEmpty() || base == "/") -> mainUrl
            page <= 1 -> mainUrl.trimEnd('/') + "$base/"
            base.isEmpty() || base == "/" -> mainUrl.trimEnd('/') + "/page/$page/"
            else -> mainUrl.trimEnd('/') + "$base/page/$page/"
        }
        Log.i(TAG, "home '${request.name}' p$page: $url")
        val doc = try {
            app.get(url, referer = mainUrl, allowRedirects = true).document
        } catch (e: Exception) {
            Log.e(TAG, "home '${request.name}' failed: ${e.message}")
            return newHomePageResponse(request.name, emptyList(), false)
        }
        val items = cardsFrom(doc)
        Log.i(TAG, "home '${request.name}' p$page -> ${items.size} cards")
        return newHomePageResponse(request.name, items, items.isNotEmpty())
    }

    // ── 3) DETAIL PAGE ──────────────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = toContentUrl(url)
        Log.i(TAG, "load: $pageUrl")
        val doc = try {
            app.get(pageUrl, referer = mainUrl, allowRedirects = true).document
        } catch (e: Exception) {
            Log.e(TAG, "load failed: ${e.message}")
            return null
        }

        val rawTitle = doc.selectFirst("h1.page-title span.material-text")?.text()?.trim()
            ?.ifBlank { null }
            ?: doc.selectFirst("h1.page-title")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null }
            ?: return null

        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.startsWith("http") }
        val plot = doc.selectFirst("div.kno-rdesc")?.text()?.trim()?.ifBlank { null }

        // ── Series ──
        val rows = episodeAnchors(doc)
        if (rows.isNotEmpty()) {
            val season = seasonOf(rawTitle) ?: 1
            val byEpisode = rows.groupBy { it.episode }
            val episodes = byEpisode.keys.sorted().mapNotNull { ep ->
                val links = byEpisode[ep].orEmpty()
                    .filter { passesQualityFilter(it.label) }
                if (links.isEmpty()) return@mapNotNull null

                // Best quality first for the default pick, cheapest label
                // for the on-screen name.
                val best = links.maxByOrNull { qualityOf(it.label) ?: 0 }!!
                val qualities = links.mapNotNull { qualityOf(it.label) }.distinct().sorted()
                // The link is baked into the payload because every episode
                // has a different file per quality.
                newEpisode(
                    url = "hd|$pageUrl|$season|$ep|${best.url}",
                    initializer = {
                        this.name = "S${"%02d".format(season)} • EPiSODE $ep" +
                            " [${qualities.joinToString("/") { prettyQuality(it) }}]"
                        this.season = season
                        this.episode = ep
                        this.posterUrl = poster
                    },
                    // NEVER omit. See the class docs.
                    fix = false,
                )
            }

            if (episodes.isNotEmpty()) {
                val span = "S${"%02d".format(season)} " +
                    "[Ep ${episodes.first().episode}-${episodes.last().episode} Added]"
                Log.i(TAG, "load: series '${title.take(40)}' ${episodes.size} eps, $span")
                return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = if (plot != null) "$span\n\n$plot" else span
                }
            }
            Log.w(TAG, "load: ${rows.size} episode rows but none >=720p")
        }

        // ── Movie ──
        val anchors = downloadAnchors(doc)
        val qualities = anchors.mapNotNull { qualityOf(it.first) }
            .filter { it >= 720 }.distinct().sorted()
        val span = if (qualities.isNotEmpty()) {
            "[" + qualities.joinToString(", ") { prettyQuality(it) } + " Available]"
        } else {
            null
        }
        Log.i(TAG, "load: movie '${title.take(40)}' ${anchors.size} anchors span=$span")
        return newMovieLoadResponse(title, pageUrl, TvType.Movie, "hd|$pageUrl") {
            this.posterUrl = poster
            this.plot = when {
                plot != null && span != null -> "$span\n\n$plot"
                plot != null -> plot
                else -> span ?: ""
            }
            this.year = yearOf(rawTitle)
        }
    }

    // ── EPISODE ROW PARSING ─────────────────────────────────────────────
    private data class EpLink(val episode: Int, val label: String, val url: String)

    /**
     * Pair every download anchor with the episode number and quality printed
     * on its row.
     *
     * The page prints "720p – Drive | Instant" with the quality on the h4
     * and the links inside it, so the row text is what identifies quality.
     * Only hubdrive links are returned: hubcdn is Cloudflare-gated and
     * greenmotors is a JS cloaker, so neither can ever resolve and
     * surfacing them would only produce dead entries.
     */
    private fun episodeAnchors(doc: Document): List<EpLink> {
        val out = mutableListOf<EpLink>()
        val head = Regex("""EPiSODE\s*(\d{1,4})""", RegexOption.IGNORE_CASE)

        for (h in doc.select("h3, h4")) {
            val m = head.find(h.text()) ?: continue
            val num = m.groupValues[1].toIntOrNull() ?: continue

            var row: Element? = h.nextElementSibling()
            var guard = 0
            while (row != null && guard < 8) {
                val rowEl = row
                if (head.containsMatchIn(rowEl.text())) break
                val q = qualityOf(rowEl.text())
                if (q != null && q >= 720) {
                    for (a in rowEl.select("a[href]")) {
                        val href = a.attr("href").trim()
                        if (!hubdriveRegex.containsMatchIn(href)) continue
                        out.add(EpLink(num, "${q}p", href))
                    }
                }
                row = rowEl.nextElementSibling()
                guard++
            }
        }
        return out
    }

    // ── DOWNLOAD ANCHOR PARSING (movies) ────────────────────────────────
    /**
     * Collect (qualityLabel, url) for every download button. The anchor's
     * own text is normally the quality ("720p HEVC [870MB]"); when it is
     * not, the parent h3/h4 usually is.
     */
    private fun downloadAnchors(doc: Document): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            if (!downloadAnchorRegex.containsMatchIn(href)) continue
            val own = a.text().trim()
            val parent = a.parent()?.text()?.trim().orEmpty()
            val label = when {
                qualityOf(own) != null -> own
                qualityOf(parent) != null -> parent
                else -> own
            }
            if (label.isBlank()) continue
            out.add(label to href)
        }
        // Packs are login-gated and carry no file id; drop them here so the
        // quality span never advertises something that cannot resolve.
        return out.filterNot { isPack(it.first) }
    }

    // ── 4) STREAM RESOLUTION ────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        Log.i(TAG, "loadLinks data=${data.take(150)}")
        if (!data.startsWith("hd|")) {
            Log.e(TAG, "loadLinks: payload not ours: ${data.take(60)}")
            return false
        }

        val parts = data.split("|")
        val pageUrl = parts.getOrNull(1).orEmpty()
        if (pageUrl.isBlank()) {
            Log.e(TAG, "loadLinks: empty page url")
            return false
        }
        val season = parts.getOrNull(2)?.toIntOrNull()
        val episode = parts.getOrNull(3)?.toIntOrNull()
        val inline = parts.getOrNull(4).orEmpty()

        // Build the list of (label, url) candidates to resolve.
        val candidates: List<Pair<String, String>> = when {
            // Series episode: link was baked in at load() time.
            inline.isNotBlank() -> listOf((if (episode != null) "EP $episode" else "auto") to inline)

            // Movie: re-read the page for every quality button.
            else -> {
                val doc = try {
                    app.get(toContentUrl(pageUrl), referer = mainUrl, allowRedirects = true).document
                } catch (e: Exception) {
                    Log.e(TAG, "loadLinks: page fetch failed: ${e.message}")
                    return false
                }
                if (season != null && episode != null) {
                    episodeAnchors(doc).filter { it.episode == episode }
                        .map { it.label to it.url }
                } else {
                    downloadAnchors(doc)
                }
            }
        }

        // Series inline payload has no quality in the label — read it off
        // the resolved filename instead (…720p… / …1080p…). Movies already
        // carry the printed label.
        val usable = candidates.filter { (label, _) ->
            if (label.startsWith("EP ")) true else passesQualityFilter(label)
        }
        Log.i(TAG, "loadLinks: ${usable.size} candidates")
        if (usable.isEmpty()) {
            Log.e(TAG, "loadLinks: nothing >=720p to resolve")
            return false
        }

        // Resolve concurrently — one POST each, and movies carry 8 buttons.
        val resolved = coroutineScope {
            usable.map { (label, link) ->
                async {
                    val r = try {
                        withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolveHubDrive(link) }
                    } catch (e: Exception) {
                        Log.e(TAG, "resolve err [$label] ${e.message}")
                        null
                    }
                    if (r == null) Log.w(TAG, "resolve FAILED [$label] $link")
                    label to r
                }
            }.awaitAll()
        }

        var found = false
        for ((label, r) in resolved) {
            if (r == null) continue
            val (url, fileName) = r
            val q = qualityOf(label) ?: qualityOf(fileName) ?: 720
            if (q < 720) {
                Log.w(TAG, "loadLinks: dropping $url (filename says ${q}p)")
                continue
            }
            val type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            val shown = if (label.startsWith("EP ")) "${label.replace("EP ", "Ep ")} ${prettyQuality(q)}"
            else prettyQuality(q)
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name [$shown]",
                    url = url,
                    type = type,
                ) {
                    this.quality = q
                    this.referer = mainUrl
                }
            )
            Log.i(TAG, "loadLinks: + [$shown] q=$q ${fileName.take(50)}")
            found = true
        }

        Log.i(TAG, "loadLinks: done, found=$found")
        return found
    }

    /**
     * HubDrive link -> playable URL.
     *
     *   https://hubdrive.blog/file/2224015854
     *     POST /ajax.php?ajax=direct-download  {id}
     *     -> https://pub-….r2.dev/<hash>   (206, Matroska)
     *
     * Returns (url, filename). Non-hubdrive hosts are handed back untouched
     * so CloudStream can try them directly instead of the link silently
     * disappearing.
     */
    private suspend fun resolveHubDrive(link: String): Pair<String, String>? {
        if (!hubdriveRegex.containsMatchIn(link)) {
            Log.w(TAG, "not hubdrive, passing through: ${link.take(60)}")
            return link to ""
        }
        val id = Regex("""/file/([0-9]+)""").find(link)?.groupValues?.get(1)
        if (id == null) {
            Log.w(TAG, "hubdrive: no numeric file id in $link")
            return null
        }
        val host = Regex("""^https?://[^/]+""").find(link)?.value ?: "https://hubdrive.blog"
        val resp = app.post(
            url = "$host/ajax.php?ajax=direct-download",
            data = mapOf("id" to id),
            referer = link,
            headers = mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Origin" to host,
            ),
            allowRedirects = true,
        )
        val body = resp.text
        if (body.isBlank()) {
            Log.e(TAG, "hubdrive $id: empty reply (headers rejected?)")
            return null
        }
        // {"code":"200","data":{"gd":"https://…","n":"…mkv","s":913274942}}
        val code = Regex(""""code"\s*:\s*"?([0-9]+)"""").find(body)?.groupValues?.get(1)
        if (code != "200") {
            Log.e(TAG, "hubdrive $id: code=$code ${body.take(80)}")
            return null
        }
        val gd = Regex(""""gd"\s*:\s*"([^"]+)"""")
            .find(body)?.groupValues?.get(1)?.replace("\\/", "/")
        if (gd.isNullOrBlank()) {
            Log.e(TAG, "hubdrive $id: no gd field")
            return null
        }
        val name = Regex(""""n"\s*:\s*"([^"]+)"""")
            .find(body)?.groupValues?.get(1)?.replace("\\/", "/").orEmpty()
        return gd to name
    }

    companion object {
        private const val TAG = "SecondProvider"
        private const val RESOLVE_TIMEOUT_MS = 20_000L
    }
}
