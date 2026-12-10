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
import android.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * MovieLinkBD provider for CloudStream.
 *
 * ── How this site works (verified live on 2026-12-05) ────────────────────
 * 1. `https://movielinkbd.com/` is a static info/landing hub. The real
 *    catalogue lives on a ROTATING generated subdomain
 *    (`<random>.movielinkbd.de`). Landing pages link out to the current
 *    host, and every content page declares its own canonical/og:url, so
 *    [resolveHost] re-anchors `mainUrl` from any page fetched. Old hosts
 *    302 to the live one, so a stale, host self-heals.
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
        // NOTE: the absolute hub URL is NOT usable here — movielinkbd.com is a
        // landing page and never contains div.movie-card. Row 1 must be a
        // relative path so it is resolved against the live content host.
        "/new" to "Latest Releases",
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

    /**
     * `movielinkbd.com` is the landing hub: it serves the catalogue UI but
     * NEVER a listing grid and NEVER a /file/ chooser. Verified 2026-12-06:
     *   GET movielinkbd.com/file/<valid token>  ->  HTTP 200, redirects to "/",
     *   i.e. it hands back the hub page with no download link at all.
     * Anchoring anything to it silently produces zero links.
     */
    private fun isApexHub(url: String): Boolean {
        val h = hostOf(url)
        return h == "movielinkbd.com" || h == "movielinkbd.de" ||
                h == "movielinkbd.app" || h == "movielinkbd.tv"
    }

    /** A host that actually serves the catalogue and /file/ choosers. */
    private fun isContentHost(host: String): Boolean =
        isSiteHost(host) && !isApexHub("https://$host/")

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
        // Absolute URLs pointing at the apex hub (or any site host while we are
        // anchored elsewhere) are re-based onto the live content host: the hub
        // serves no chooser, so such a URL can only ever yield zero links.
        if (p.startsWith("http") && isSiteHost(hostOf(p))) {
            val host = hostOf(p)
            if (isApexHub(p) || host != hostOf(mainUrl)) {
                val live = hostOf(mainUrl)
                if (isContentHost(live)) {
                    return "https://$live" + p.substringAfter(host)
                }
            }
            return p
        }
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
     * Verified behaviour (2026-12-06):
     *  - `movielinkbd.com` is a thin landing hub. It NEVER contains
     *    `div.movie-card` — only `a.mlbd-cat-card` tiles — so it can never be
     *    used to build home rows. Fetching `/bollywood` on the hub returns
     *    200 with zero cards.
     *  - The catalogue lives on generated subdomains (`<random>.movielinkbd.de`).
     *    Retired ones 302 to the current live host, e.g.
     *    xjhzbr / 3dfgy8 / qf48yd all redirect to 8yf5fw today.
     *  - Therefore we resolve a candidate and then VERIFY it actually serves
     *    listings before committing to it. If the hub is unreachable or
     *    unparseable we fall back to a list of known subdomains, which
     *    self-heal through the 302 chain.
     */
    // Seeded content subdomains. Retired hosts 302 to the live one, so a stale
    // seed still self-heals — keep the most recently observed ones in front.
    private val knownHosts =
        listOf("n4ptum", "8yf5fw", "qf48yd", "3dfgy8", "xjhzbr")

    /** Cheap liveness probe: does this base really serve a listing grid? */
    private suspend fun servesListing(base: String): Boolean {
        return try {
            val doc = app.get("${base.trimEnd('/')}/new", allowRedirects = true).document
            noteHost(app.get("${base.trimEnd('/')}/new").url.toString())
            doc.select("div.movie-card").size > 0
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun contentBase(): String {
        // The apex hub never serves listings nor /file/ choosers — pinning to it
        // makes every download link resolve into the landing page and yields
        // "No Links Found" with no error. Treat it as unresolved.
        if (isApexHub(mainUrl)) mainUrl = "https://movielinkbd.com/"

        val current = hostOf(mainUrl)
        // Already a generated subdomain (>= 2 dots) — trust it; getDoc self-heals.
        if (current.count { it == '.' } >= 2 && isSiteHost(current)) return mainUrl

        // 1) Ask the hub which content subdomain it links to.
        val candidates = mutableListOf<String>()
        try {
            val resp = app.get(mainUrl, allowRedirects = true)
            noteHost(resp.url.toString())
            val body = resp.text
            candidates += Regex(
                """href=["']https://([a-z0-9-]+\.movielinkbd\.[a-z.]+)/[a-z0-9-]+/[^"']*["']""",
                RegexOption.IGNORE_CASE
            ).findAll(body)
                .map { it.groupValues[1].lowercase().removePrefix("www.") }
                .filter { it.count { c -> c == '.' } >= 2 && isSiteHost(it) }
                .groupingBy { it }.eachCount()
                .entries.sortedByDescending { it.value }
                .map { it.key }
        } catch (e: Exception) {
            // hub unreachable — fall through to the seeded hosts
        }

        // 2) Seeded subdomains (they 302 to the live host).
        candidates += knownHosts.map { "$it.movielinkbd.de" }

        // 3) Pick the first candidate that actually serves listings.
        for (host in candidates.distinct()) {
            val base = "https://$host"
            if (servesListing(base)) {
                mainUrl = "$base/"
                return mainUrl
            }
        }
        return mainUrl
    }

    /**
     * Guarantees `mainUrl` points at a host that serves /file/ choosers.
     * Cheap no-op when we are already on a generated content subdomain.
     */
    private suspend fun ensureContentHost() {
        if (isContentHost(hostOf(mainUrl))) return
        contentBase()
    }

    /**
     * Host discovery that CANNOT be short-circuited by `mainUrl` already being
     * "valid". Used when we know the current anchor is the apex hub.
     *
     * Order: live hosts advertised by the hub -> seeded subdomains (they 302 to
     * the live one) -> null.
     */
    private suspend fun forcedContentBase(): String? {
        val candidates = mutableListOf<String>()

        try {
            val resp = app.get("https://movielinkbd.com/", allowRedirects = true)
            val body = resp.text
            candidates += Regex(
                """href=["']https://([a-z0-9-]+\.movielinkbd\.[a-z.]+)/[a-z0-9-]+/[^"']*["']""",
                RegexOption.IGNORE_CASE
            ).findAll(body)
                .map { it.groupValues[1].lowercase().removePrefix("www.") }
                .filter { isContentHost(it) }
                .groupingBy { it }.eachCount()
                .entries.sortedByDescending { it.value }
                .map { it.key }
        } catch (e: Exception) {
            // hub unreachable — fall through to the seeds
        }

        candidates += knownHosts.map { "$it.movielinkbd.de" }

        for (host in candidates.distinct()) {
            val base = "https://$host"
            if (servesListing(base)) {
                mainUrl = "$base/"
                return mainUrl
            }
        }
        return null
    }

    /** GET with host self-heal: any redirect to another movielinkbd host re-anchors. */
    private suspend fun getDoc(url: String): Document {
        val target = absUrl(url)
        val resp = app.get(target, allowRedirects = true)
        absorbCookies(resp.headers.values("set-cookie"))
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

    // ── Session cookies ──────────────────────────────────────────────────
    //
    // The site issues `mlbd_v76_*` cookies when a content page loads, and the
    // /file/<token> download chooser REJECTS tokens presented without them:
    //   "⚠️ This link is invalid or expired"
    // That was the cause of "No Links Found" at playback time.
    //
    // NiceHttp exposes a shared defaultCookies map, so we mirror every
    // Set-Cookie the site sends into it and the chooser requests carry them.

    private val cookieJar = ConcurrentHashMap<String, String>()

    private fun absorbCookies(setCookieHeaders: List<String>?) {
        setCookieHeaders?.forEach { raw ->
            val pair = raw.substringBefore(';')
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=', "").trim()
            if (name.isNotEmpty()) cookieJar[name] = value
        }
        if (cookieJar.isNotEmpty()) {
            app.defaultCookies = HashMap(cookieJar)
        }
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
            ?: card.selectFirst("h3, h2, .title, .movie-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: a.text().trim().takeIf { it.isNotBlank() }
            ?: return null

        // mlbd-cat-card alt text carries a "— Movie" suffix; strip it.
        val cleanTitle = title.substringBefore(" — Movie").substringBefore(" — TV").trim()
        val poster = card.selectFirst("img")?.let { img ->
            img.attr("data-src").takeIf { it.isNotBlank() } ?: img.attr("src")
        }?.takeIf { it.startsWith("http") }

        val isSeries = href.contains("/drama/") || href.contains("/anime/") ||
                Regex("""\bS\d{1,2}\b|\b(ep|episode)s?\b""", RegexOption.IGNORE_CASE).containsMatchIn(cleanTitle)

        return newMovieSearchResponse(cleanTitle, href, if (isSeries) TvType.TvSeries else TvType.Movie) {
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
        val base = contentBase().trimEnd('/')
        val path = request.data

        // Every row is a relative content path on the live host. If a row ever
        // points at the bare hub, retarget it to /new — the hub has no cards.
        val resolved = when {
            path.isBlank() || path == "/" || path.contains("movielinkbd.com") -> "$base/new"
            path.startsWith("http") -> path
            else -> base + path
        }
        val pagedUrl = if (page <= 1) resolved else resolved.trimEnd('/') + "/page/$page"

        var items = listingScope(getDoc(pagedUrl)).mapNotNull { cardToSearch(it) }

        // Self-heal: an empty row normally means the host rotated mid-session.
        if (items.isEmpty()) {
            mainUrl = "https://movielinkbd.com/"       // force a re-resolve
            val fresh = contentBase().trimEnd('/')
            val retry = if (page <= 1) fresh + (if (path.startsWith("/")) path else "/new")
                        else fresh + (if (path.startsWith("/")) path else "/new") + "/page/$page"
            items = listingScope(getDoc(retry)).mapNotNull { cardToSearch(it) }
        }

        return newHomePageResponse(request.name, items, items.isNotEmpty())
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
     * Walks `/file/<token>` chooser hops until a hop exposes the direct CDN link.
     *
     * Two hard-won facts (verified 2026-12-06):
     *  - The chooser returns "This link is invalid or expired" unless the
     *    session cookies set by the series/movie page are sent with it.
     *  - For COMPLETED seasons every anchor resolves to a **season-pack .zip**
     *    (e.g. `Panchayat.S05.Ep[1-8].720p...zip`, 4.27 GB, application/zip).
     *    ExoPlayer cannot play a zip, so those links must be discarded —
     *    otherwise the player shows "No Links Found".
     */
    private val cdnHostRegex =
        Regex("""(workers\.dev|movielinkbdcdn|cloudfront|r2\.dev|b-cdn)""", RegexOption.IGNORE_CASE)
    private val mediaExtRegex =
        Regex("""\.(mp4|mkv|m4v|webm|m3u8|avi)($|\?)""", RegexOption.IGNORE_CASE)
    private val zipRegex = Regex("""\.zip($|\?)""", RegexOption.IGNORE_CASE)

    private data class Resolved(val url: String, val fileName: String, val isZip: Boolean)

    private suspend fun resolveFile(startPath: String): Resolved? {
        // The stored token is a host-relative path. Re-resolve the live content
        // host FIRST: after an app restart `mainUrl` can still be the apex hub,
        // and movielinkbd.com/file/<token> answers 200 with the landing page,
        // which looks like a valid but link-less chooser.
        ensureContentHost()
        var hop = absUrl(startPath)
        repeat(6) {
            val resp = try { app.get(hop, allowRedirects = true) } catch (e: Exception) { return null }
            absorbCookies(resp.headers.values("set-cookie"))
            noteHost(resp.url.toString())

            val doc = resp.document
            val html = resp.text

            // Expired/invalid token page — nothing to salvage.
            if (html.contains("invalid or expired", ignoreCase = true)) return null

            // Landed on the hub (host rotation / apex redirect): re-resolve and
            // retry the same path once on the fresh host.
            if (isApexHub(resp.url.toString())) {
                val live = forcedContentBase() ?: return null
                hop = live.trimEnd('/') + (if (startPath.startsWith("/")) startPath else "/" + startPath)
                return@repeat
            }

            // Filename is printed on the final chooser page; use it to detect packs.
            val fileName = Regex("""MovieLinkBD\.com - ([^<"\n]+)""")
                .find(html)?.groupValues?.get(1)?.trim()
                ?: ""

            val cdnLink = doc.select("a[href]")
                .map { absUrl(it.attr("href")) }
                .firstOrNull { it.startsWith("http") && cdnHostRegex.containsMatchIn(it) }

            if (cdnLink != null) {
                val isZip = zipRegex.containsMatchIn(cdnLink) ||
                        zipRegex.containsMatchIn(fileName) ||
                        fileName.contains(".zip", ignoreCase = true)
                return Resolved(cdnLink, fileName, isZip)
            }

            val next = doc.select("a[href*=/file/]")
                .map { absUrl(it.attr("href")) }
                .firstOrNull { it.contains("/file/") && it != hop }
                ?: return null
            hop = next
        }
        return null
    }

    /**
     * USER RULE: only 720p and 1080p-and-above are offered.
     * Filters out 480p, 360p, cam rips, and anything without an explicit
     * resolution >= 720.
     */
    private fun qualityOf(label: String): Int? =
        Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
            .find(label)?.groupValues?.get(1)?.toIntOrNull()

    private fun passesQualityFilter(label: String): Boolean {
        val q = qualityOf(label) ?: return false
        return q >= 720
    }

    // ── 3) Details page ──────────────────────────────────────────────────

    /**
     * "S02 [Ep 01-79 Added]" — describes what the post contains.
     * Gaps are reported rather than hidden: the site simply has no such episode.
     */
    private fun episodeSpan(ranges: List<Pair<Int, Int>>): String {
        if (ranges.isEmpty()) return ""
        val nums = ranges.flatMap { (lo, hi) -> (lo..hi).toList() }.distinct().sorted()
        val lo = nums.first()
        val hi = nums.last()
        val missing = (lo..hi).filter { it !in nums }
        val span = if (hi > lo) "[Ep %02d-%02d Added]".format(lo, hi)
                   else "[Ep %02d Added]".format(lo)
        return if (missing.isEmpty()) span
               else "$span (Ep ${missing.joinToString(", ")} not on site)"
    }

    private fun parseYear(text: String): Int? =
        Regex("""\((19|20)\d{2}\)""").find(text)?.value?.trim('(', ')')?.toIntOrNull()
            ?: Regex("""\b(19|20)\d{2}\b""").find(text)?.value?.toIntOrNull()

    private fun meta(html: String, prop: String): String? =
        Regex("""<meta[^>]*(?:property|name)=["']$prop["'][^>]*content=["']([^"']*)""")
            .find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() && it != "\u200B" }

    override suspend fun load(url: String): LoadResponse? {
        val doc = try { getDoc(url) } catch (e: Exception) { return null }
        val html = doc.outerHtml()

        // USER RULE: clean title only, e.g. "Indian Game Show (2026)".
        // <h1> is already the clean form; og:title carries " Hindi Download |
        // MovieLinkBD" and is only a fallback with that suffix stripped.
        val h1 = doc.selectFirst("h1")?.text()?.trim()
        val ogTitle = meta(html, "og:title")
            ?.substringBefore(" Download")
            ?.replace(Regex("""\s+Full HD\s*""", RegexOption.IGNORE_CASE), " ")
            ?.trim()
        val title = h1?.takeIf { it.isNotBlank() }
            ?: ogTitle?.takeIf { it.isNotBlank() }
            ?: return null
        Log.i(TAG, "load: title=$title")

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

        // ── Series: episode card grid ────────────────────────────────
        val episodeCards = doc.select("div.ep-card[data-episode-number]")
        if (episodeCards.isNotEmpty()) {
            // The site renders ONE card per quality-set and packs multi-episode
            // ranges into a single card, e.g.
            //   data-episode-number="22" data-range-start="22" data-range-end="24"
            // means that one card holds episodes 22, 23 AND 24. Emitting only
            // the first number silently hides 23 and 24. Also, episodes are
            // listed newest-first on the page, and some cards carry no
            // data-season-number at all.
            //
            // Some series pages leave data-season-number empty on every card.
            // The season is still present in the page title ("… S02 Hindi
            // Download"), so parse it and use it as the fallback.
            val titleSeason = Regex("""\bS(\d{1,2})\b""")
                .find(html)?.groupValues?.get(1)?.toIntOrNull()

            data class Ep(val season: Int, val lo: Int, val hi: Int, val card: Element)

            // USER RULE: do NOT invent episode numbers the site doesn't have.
            // A card covering 22..24 is ONE file containing three episodes, so
            // it stays a single entry labelled "EP[22-24] Combine".
            val found = mutableListOf<Ep>()
            val seenNumbers = mutableSetOf<Int>()

            episodeCards.forEach { card ->
                val attrSeason = card.attr("data-season-number").toIntOrNull()
                val startNo = card.attr("data-episode-number").toIntOrNull()
                    ?: card.attr("data-range-start").toIntOrNull()
                    ?: return@forEach
                val endNo = card.attr("data-range-end").toIntOrNull() ?: startNo
                val lo = minOf(startNo, endNo)
                val hi = maxOf(startNo, endNo)

                val season = attrSeason ?: titleSeason ?: 1

                // Two cards describing the same episode are the same episode.
                if (!seenNumbers.add(lo * 10_000 + hi)) return@forEach

                found.add(Ep(season, lo, hi, card))
            }

            val episodes = found
                .sortedWith(compareBy({ it.season }, { it.lo }))   // ASCENDING
                .map { ep ->
                    // "EP[22-24] Combine" for a packed card, otherwise "Episode 7"
                    val label = if (ep.hi > ep.lo) {
                        "EP[${ep.lo}-${ep.hi}] Combine"
                    } else {
                        "Episode ${ep.lo}"
                    }
                    newEpisode(
                        url = "mlbd|$url|${ep.season}|${ep.lo}",
                        initializer = {
                            this.name = label
                            this.season = ep.season
                            this.episode = ep.lo
                            this.posterUrl = poster
                        },
                        // MUST be false: otherwise fixUrl() prefixes mainUrl and the
                        // payload becomes "https://host//mlbd|..." at playback.
                        fix = false
                    )
                }

            if (episodes.isNotEmpty()) {
                // USER RULE: the landing page states which episodes the post has,
                // e.g. "S02 [Ep 01-79 Added]". It goes first in the description.
                val span = episodeSpan(found.map { it.lo to it.hi })
                val seasonNo = found.minOf { it.season }
                val header = "S%02d %s".format(seasonNo, span)
                val desc = if (plot.isNullOrBlank()) header else "$header\n\n$plot"

                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = desc
                    this.year = year
                    this.addScore(rating)
                }
            }
        }

        // ── Movie: same policy — store the page url, re-resolve at play time ──
        // USER RULE (movies): state what the post contains, same idea as series.
        val movieQualities = downloadAnchors
            .map { it.text().trim() }
            .filter { passesQualityFilter(it) }
            .mapNotNull { Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE).find(it)?.value }
            .distinct()
            .sortedBy { it.removeSuffix("p").trim().toIntOrNull() ?: 0 }
        val movieHeader = if (movieQualities.isNotEmpty())
            "[${movieQualities.joinToString(", ")} Available]"
        else ""
        val movieDesc = if (plot.isNullOrBlank()) movieHeader
                        else if (movieHeader.isBlank()) plot
                        else "$movieHeader\n\n$plot"

        return newMovieLoadResponse(title, url, TvType.Movie, "mlbd|movie|$url") {
            this.posterUrl = poster
            this.plot = movieDesc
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
        Log.i(TAG, "loadLinks data=${data.take(120)}")

        // Defensive: if the payload was ever prefixed by fixUrl (older builds
        // stored it that way), recover the part we care about.
        val payload = data.substringAfter("mlbd|", "").let {
            if (it.isBlank()) "" else "mlbd|$it"
        }

        if (!data.contains("mlbd|")) {
            Log.e(TAG, "loadLinks: payload not ours: ${data.take(80)}")
            return false
        }

        // Playback happens later than load(); the host rotates and every stored
        // /file/ token becomes worthless. So resolve the LIVE page now and
        // decode fresh anchors instead of trusting the payload.
        ensureContentHost()
        Log.i(TAG, "loadLinks: host=${hostOf(mainUrl)}")

        val parts = (if (payload.isNotBlank()) payload else data).split("|")
        val isMovie = parts.getOrNull(1) == "movie"

        // Which anchors to play
        val fresh = if (isMovie) {
            val pageUrl = parts.getOrNull(2).orEmpty()
            if (pageUrl.isBlank()) return false
            anchorsFrom(pageUrl, season = null, episode = null)
        } else {
            val seriesUrl = parts.getOrNull(1).orEmpty()
            val season = parts.getOrNull(2)?.toIntOrNull() ?: 1
            val episode = parts.getOrNull(3)?.toIntOrNull()
            if (seriesUrl.isBlank() || episode == null) {
                Log.e(TAG, "loadLinks: bad episode payload")
                return false
            }
            anchorsFrom(seriesUrl, season, episode)
        }

        if (fresh.isEmpty()) {
            Log.e(TAG, "loadLinks: 0 fresh anchors (>=720p) for this title")
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "⚠ no >=720p anchors on page (host=${hostOf(mainUrl)})",
                    url = "https://movielinkbd.com/",
                    type = ExtractorLinkType.VIDEO,
                ) { this.quality = 720 }
            )
            return false
        }
        Log.i(TAG, "loadLinks: ${fresh.size} fresh anchors")

        val diagnostics = mutableListOf<String>()
        diagnostics.add("host=${hostOf(mainUrl)}")
        diagnostics.add("anchors=${fresh.size}")

        // Resolve all anchors CONCURRENTLY. Sequential chooser hops were the
        // main cause of the long "waiting for links" delay: each link needs up
        // to 3 HTTP round-trips, and 5 qualities in series = 15 requests.
        var found = false
        val results = kotlinx.coroutines.coroutineScope {
            fresh.map { (label, path) ->
                async {
                    val r = try {
                        withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolveFile(path) }
                    } catch (e: Exception) {
                        Log.e(TAG, "loadLinks: timeout/err [$label] ${e.message}")
                        null
                    }
                    label to r
                }
            }.awaitAll()
        }

        for ((label, resolved) in results) {
            if (resolved == null) {
                Log.e(TAG, "loadLinks: resolve FAILED [$label]")
                diagnostics.add("fail:$label")
                continue
            }
            if (resolved.isZip) {
                Log.w(TAG, "loadLinks: zip pack, skipping ${resolved.fileName}")
                continue
            }
            val quality = qualityOf(label) ?: 720
            val kind = if (resolved.url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name [$label]",
                    url = resolved.url,
                    type = kind,
                ) {
                    this.referer = "${mainUrl.trimEnd('/')}/"
                    this.quality = quality
                    this.headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to "${mainUrl.trimEnd('/')}/",
                    )
                }
            )
            Log.i(TAG, "loadLinks: + ${label} q=$quality ${resolved.fileName.take(48)}")
            found = true
        }

        Log.i(TAG, "loadLinks: done, found=$found")

        // If nothing resolved, surface WHY on screen instead of the opaque
        // "No Links Found". A diagnostics entry is reported as a link so the
        // reason is readable on the device.
        if (!found) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "⚠ ${diagnostics.joinToString(" | ").take(90)}",
                    url = "https://movielinkbd.com/",
                    type = ExtractorLinkType.VIDEO,
                ) { this.quality = 720 }
            )
        }
        return found
    }

    /**
     * Re-fetches a title page and returns its LIVE (label, /file/ path) anchors,
     * already filtered to >=720p. Season/episode of null means "whole page".
     */
    private suspend fun anchorsFrom(
        pageUrl: String,
        season: Int?,
        episode: Int?,
    ): List<Pair<String, String>> {
        val doc = try { getDoc(pageUrl) } catch (e: Exception) {
            Log.e(TAG, "anchorsFrom: fetch failed ${e.message}")
            return emptyList()
        }

        // Locate the scope: one episode card, or the whole page for a movie.
        val scopes: List<Element> = if (episode != null) {
            val cards = doc.select("div.ep-card[data-episode-number]")

            // A card may cover a RANGE of episodes (e.g. 22..24). The stored
            // payload holds the individual episode number, so match on the
            // range rather than on data-episode-number alone.
            fun covers(card: Element, ep: Int): Boolean {
                val start = card.attr("data-episode-number").toIntOrNull()
                    ?: card.attr("data-range-start").toIntOrNull() ?: return false
                val end = card.attr("data-range-end").toIntOrNull() ?: start
                val lo = minOf(start, end)
                val hi = maxOf(start, end)
                return ep in lo..hi
            }

            val want = cards.filter { card ->
                val s = card.attr("data-season-number").toIntOrNull() ?: 1
                (s == season) && covers(card, episode)
            }
            if (want.isNotEmpty()) want
            else cards.filter { covers(it, episode) }   // season attribute missing
        } else {
            listOf(doc)
        }

        if (scopes.isEmpty()) {
            Log.e(TAG, "anchorsFrom: episode S$season E$episode not on page")
            return emptyList()
        }

        val out = mutableListOf<Pair<String, String>>()
        for (scope in scopes) {
            scope.select("a[data-dl]").forEach { a ->
                val label = a.text().trim()
                if (!passesQualityFilter(label)) return@forEach
                val path = decodeAnchor(a)
                if (path.isNotBlank()) out.add(label to path)
            }
        }
        return out
    }

    companion object {
        private const val TAG = "MovieLinkBD"

        /** Cap on one link's chooser walk, so a dead CDN can't stall the list. */
        private const val RESOLVE_TIMEOUT_MS = 12_000L

        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
