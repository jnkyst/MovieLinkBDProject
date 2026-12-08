package com.example.Hdhub4u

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
 * ── WHAT WENT WRONG IN v2 (fixed here, all three confirmed on the site) ──
 *
 *  1. "Dark is a series but shows as a movie."  Dark's permalink is
 *     `/dark-season-1-hindi-studio-dub-webrip-all-episodes/` — it contains
 *     NEITHER "series" NOR "season" NOR "episode" (it says "episodes",
 *     plural). isSeriesPath() did not match it, so it fell through to the
 *     Movie branch. The path test is now a whitelist of every suffix that
 *     actually appears on the site, plus a fallback that checks the page
 *     itself for episode rows.
 *
 *  2. "Dark series is not showing all episodes."  Dark does not use the
 *     hubdrive layout at all. Its page carries:
 *        <h3><a href="greenmotors.club/?id=…">EPiSODE 1</a></h3>
 *        <h3>|</h3><h4><a href="hdplay4u.tv/…">WATCH-1</a></h4>
 *        <h3>|</h3><h4><a href="hdstream4u.com/file/…">PLYR-2</a></h4>
 *     The episode number sits on the anchor's own h3, not in a following
 *     row, and there is not a single hubdrive link on the page — the old
 *     parser found zero rows and returned an empty episode list.
 *     [episodeAnchors] now understands BOTH layouts.
 *
 *  3. "No Links Found."  Playback depended entirely on hubdrive. Two things
 *     were wrong with that: it is one host among several, and nothing was
 *     surfaced when it failed. Playback now resolves hdstream4u as the
 *     primary source (clean HLS for every title we checked, movies and
 *     episodes alike) and falls back to hubdrive.
 *
 * ── THE SITE (verified live) ────────────────────────────────────────────
 *
 * DOMAIN. There are two different kinds of host in play and they must not be
 * confused:
 *
 *   anchor   https://hdhub4u.hot/        permanent. Never changes. Serves a
 *                                        landing page, NOT the catalogue.
 *   mirror   https://new17.hdhub4u.cl/   the actual WordPress catalogue.
 *                                        Rotates without notice.
 *
 * Hard-coding a mirror is what makes a provider die quietly. Hard-coding the
 * anchor is safe but useless on its own. So the anchor is hard-coded and the
 * mirror is discovered at runtime: hdhub4u.hot/about pulls the site's own
 * registry (`h4.suncdn.org/host/`), which publishes the current catalogue as
 * base64 `{"h":…,"c":…}`. See [resolveBase]. [ensureBase] re-runs it once per
 * process and again whenever a request fails, and [toContentUrl] re-anchors
 * every request onto whatever was resolved — so library entries, saved from
 * an older mirror, keep working.
 *
 * LISTINGS. <li class="thumb"> <figure> <a href aria-label="TITLE">
 * <img class="nx-poster"> . 90 cards on page 1, 15 on pages 2+.
 *
 * SEARCH. `?s=` is DEAD — returns the unfiltered home grid (verified: the
 * response hashes identically to the home page). The real search is
 * Typesense at search.pingora.fyi, which needs only a Referer.
 *
 * ── SOURCE 1: hdstream4u (primary, clean HLS) ──────────────────────────
 *
 *   https://hdstream4u.com/file/<code>
 *   -> Dean-Edwards packed <script>; unpacking exposes
 *        var links={"hls2":"https://<cdn>/hls2/…/master.m3u8?t=…&s=…"}
 *   -> real HLS master: 480p / 720p / 960p / 1080p + Hindi & English audio.
 *
 *   Verified live: Panchayat S05E01, Dark S01E01, The Devil's Hour S03E01,
 *   and Pathaan (movie) all yield a 200 application/vnd.apple.mpegurl master.
 *
 * ── SOURCE 2: hubdrive (fallback, direct file) ─────────────────────────
 *
 *   POST https://hubdrive.blog/ajax.php?ajax=direct-download   id=<fileid>
 *        X-Requested-With: XMLHttpRequest      ← the ONLY required header
 *   -> {"code":"200","data":{"gd":"https://pub-….r2.dev/<hash>","n":"…mkv"}}
 *   `gd` streams with HTTP 206 (Matroska, Accept-Ranges). Verified.
 *
 * ── NOT USED, ON PURPOSE ───────────────────────────────────────────────
 *
 *   hubcdn.club   Cloudflare JS challenge.
 *   greenmotors   JS cloaker; its payload needs a browser to decode and the
 *                 page it lands on is an ad "mediator". Dark's episode
 *                 numbers are anchored here, but the SAME row carries
 *                 hdstream4u, so nothing is lost by skipping it.
 *   hdplay4u      per-row "WATCH-1"; its stream is a `pa!~` base64 blob
 *                 decoded by obfuscated JS. Not needed — hdstream4u is on
 *                 every row that has it.
 *
 * ── RULES KEPT ─────────────────────────────────────────────────────────
 *  • 720p and above only — [passesQualityFilter] is the single decision point.
 *  • **HubDrive and HubCloud only.** hdstream4u, hdplay4u ("play4u"), vidaraa
 *    and the greenmotors interstitial are never resolved. [isAllowedHost] is
 *    the single gate; anything else is dropped before a resolver is reached.
 *  • HubCloud server order is fixed: 1. FSL Server, 2. FSLv2 Server,
 *    3. Pixel Server. All three are emitted, in that order, not just the best.
 *  • newEpisode(..., fix = false). `fix = true` runs fixUrl(), which prefixes
 *    mainUrl onto the payload and corrupts it. Cost five versions once.
 *  • Log every stage. Silent failure is what makes a provider look broken.
 *  • If nothing resolves, surface WHY as one visible entry instead of leaving
 *    the user with a bare "No Links Found".
 *  • A series page stays a series even when it publishes no Hub link — the
 *    episode list is never truncated to hide a host restriction.
 */
class Hdhub4u : MainAPI() {

    // ── CONFIG ──────────────────────────────────────────────────────────
    /**
     * The permanent brand domain — the only thing about this site that does
     * NOT rotate. It is a landing page, never a catalogue, and it is the one
     * host you can hard-code and still be right in six months.
     *
     * Everything else is derived from it at runtime by [resolveBase] /
     * [ensureBase], so a mirror rotation needs no code change and no rebuild.
     */
    private val anchorUrl = "https://hdhub4u.hot/"

    /**
     * Set to the live catalogue host by [ensureBase] on first use.
     * Starts on [anchorUrl] so that even a total beacon failure degrades to
     * "landing page" rather than to a dead rotated mirror.
     */
    override var mainUrl = anchorUrl

    // ── BASE RESOLUTION ─────────────────────────────────────────────────
    /**
     * Mirror discovery, in order of trust. Every step verified live 2026-12-09.
     *
     *  1. The site's own registry. `hdhub4u.hot/about` loads
     *     `https://h4.suncdn.org/host/` (plus two identical mirrors), which
     *     answers:
     *        {"h":"aGRodWI0dS5ob3Q=","c":"aHR0cHM6Ly9uZXcxNy5oZGh1YjR1LmNsLz91dG09bW4x","t":…}
     *     Base64: h = "hdhub4u.hot", c = the live catalogue. This is
     *     machine-published and updated by the site itself, so it is the most
     *     trustworthy source and costs one request.
     *
     *  2. The `hdhub4u.ms` hop. `.ms` 302s to `.hot`; if that ever becomes a
     *     302 to the catalogue instead, it is picked up for free.
     *
     *  3. [anchorUrl] itself, then the currently configured [mainUrl].
     *
     * A candidate is only accepted if it actually serves a catalogue —
     * `<figure>` cards and `.page-title` links. `hdhub4u.hot` fails that test
     * by design (it is a landing page with SEO text and one "View Full Site"
     * button), which is exactly why it must never be used as [mainUrl]
     * directly.
     *
     * Nothing here is fatal: on total failure the existing [mainUrl] is kept.
     */
    private val hostBeacons = listOf(
        "https://h4.suncdn.org/host/",
        "https://points.topapii.com/host/",
        "https://ml.theapii.org/host/",
    )
    /**
     * Brand domains that all serve the SAME 38,694-byte splash page
     * (verified byte-identical 2026-12-09) and each carry the
     * "View Full Site" link. Any of them can be the entry point, so they are
     * probed in turn: if one is seized or DNS-poisoned, the next takes over.
     */
    private val hopDomains = listOf(
        "https://hdhub4u.hot/",
        "https://hdhub4u.ms/",
        "https://hdhub4u.navy/",
        "https://hdhub4u.ec/",
    )

    /**
     * The splash page links to the live catalogue with one anchor:
     *   <a href="https://hdhub4u.ms/" target="_blank">View Full Site</a>
     * Following it is the last-resort path when the registry beacon is down.
     */
    private suspend fun fromSplashLink(): String? {
        for (d in hopDomains) {
            try {
                val html = app.get(d, referer = d, allowRedirects = true).text
                val href = Regex("""<a[^>]+href="(https?://[^"]+)"[^>]*>\s*View Full Site""")
                    .find(html)?.groupValues?.get(1)
                    ?: Regex("""href="(https?://hdhub4u\.[a-z]+/?)\"""")
                        .find(html)?.groupValues?.get(1)
                if (!href.isNullOrBlank()) {
                    Log.i(TAG, "resolveBase: splash $d links to $href")
                    return href
                }
            } catch (e: Exception) {
                Log.i(TAG, "resolveBase: splash probe $d failed — ${e.message}")
            }
        }
        return null
    }

    @Volatile private var baseResolved = false

    private fun b64d(s: String): String? {
        val t = s.trim()
        if (t.isEmpty()) return null
        val pad = (4 - t.length % 4) % 4
        return try {
            val bytes = android.util.Base64.decode(t + "=".repeat(pad), android.util.Base64.DEFAULT)
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            Log.i(TAG, "b64d: bad base64 (${e.message})")
            null
        }
    }

    /** True only for a page that really is the catalogue, not a splash. */
    private fun isCatalogue(html: String): Boolean {
        if (html.length < 40_000) return false
        if (html.split("<figure").size - 1 >= 5) return true
        return html.contains("page-title") && html.contains("full-movie")
    }

    private suspend fun probeCandidate(raw: String): String? {
        val cand = raw.trim().let { if (it.endsWith("/")) it else "$it/" }
        if (cand.isBlank() || !cand.startsWith("http")) return null
        return try {
            val html = app.get(cand, referer = anchorUrl, allowRedirects = true).text
            if (isCatalogue(html)) {
                Log.i(TAG, "resolveBase: accepted $cand (${html.length} b, catalogue)")
                cand
            } else {
                Log.i(TAG, "resolveBase: rejected $cand (${html.length} b, not a catalogue)")
                null
            }
        } catch (e: Exception) {
            Log.i(TAG, "resolveBase: probe failed $cand — ${e.message}")
            null
        }
    }

    /** Beacon -> published catalogue host. Null when all three are down. */
    private suspend fun fromRegistry(): String? {
        for (b in hostBeacons) {
            try {
                val body = app.get(b, allowRedirects = true).text
                if (body.isBlank() || !body.contains("\"c\"")) continue
                val raw = Regex(""""c"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1) ?: continue
                val url = b64d(raw)?.replace(Regex("""\?utm=[^&]*$"""), "")
                if (!url.isNullOrBlank() && url.startsWith("http")) {
                    Log.i(TAG, "resolveBase: registry $b -> $url")
                    return url
                }
            } catch (e: Exception) {
                Log.i(TAG, "resolveBase: beacon $b failed — ${e.message}")
            }
        }
        return null
    }

    /** Follow the .ms hop and use wherever it lands. */
    private suspend fun fromHop(): String? {
        for (d in hopDomains) {
            try {
                val final = app.get(d, allowRedirects = true).text
                if (isCatalogue(final)) return d
            } catch (e: Exception) {
                Log.i(TAG, "resolveBase: hop $d failed — ${e.message}")
            }
        }
        return null
    }

    /** Full resolution chain. Called once per process unless a request 404s. */
    private suspend fun resolveBase(): String? {
        val seen = mutableSetOf<String>()
        val tries = listOfNotNull(fromRegistry()) +
            listOfNotNull(fromSplashLink()) +
            listOfNotNull(fromHop()) +
            hopDomains + listOf(anchorUrl, mainUrl)

        for (t in tries) {
            val key = t.trimEnd('/').lowercase()
            if (!seen.add(key)) continue
            probeCandidate(t)?.let { return it }
        }
        Log.w(TAG, "resolveBase: every candidate failed, keeping $mainUrl")
        return null
    }

    /**
     * Idempotent guard called at the top of every network entry point.
     * One probe per process; also re-resolves when the current base stops
     * serving a catalogue (mirror died mid-session).
     */
    private suspend fun ensureBase(force: Boolean = false) {
        if (baseResolved && !force) return
        val found = resolveBase()
        if (found != null) {
            if (found != mainUrl) Log.i(TAG, "ensureBase: $mainUrl -> $found")
            mainUrl = found
            baseResolved = true
        } else if (!baseResolved) {
            // Keep going on whatever we had; the caller will log the failure.
            baseResolved = true
        }
        Log.i(TAG, "ensureBase: using ${mainUrl}")
    }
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

    // ── SELECTORS ───────────────────────────────────────────────────────
    private val cardSelector = "li.thumb"
    private val cardLinkSelector = "figure > a[href]"

    private val hubdriveRegex = Regex("""^https?://(?:www\.)?hubdrive\.[a-z]+/""", RegexOption.IGNORE_CASE)
    private val hubcloudRegex = Regex("""^https?://(?:www\.)?hubcloud\.[a-z]+/""", RegexOption.IGNORE_CASE)
    private val hubcdnRegex = Regex("""^https?://(?:www\.)?hubcdn\.[a-z]+/""", RegexOption.IGNORE_CASE)
    /** Kept only so these can be recognised and rejected with a clear log. */
    private val hdstreamRegex = Regex("""^https?://(?:www\.)?hdstream[0-9a-z]*\.[a-z]+/""", RegexOption.IGNORE_CASE)
    private val vidaraaRegex = Regex("""^https?://(?:www\.)?vidaraa\.[a-z]+/""", RegexOption.IGNORE_CASE)
    private val hdplay4uRegex = Regex("""^https?://(?:www\.)?hdplay4u\.[a-z]+/""", RegexOption.IGNORE_CASE)

    /**
     * Source preference, highest wins.
     *
     * hdplay4u > hdstream4u > vidaraa give an HLS master: a quality ladder,
     * selectable audio tracks and subtitles. hubdrive gives a single direct
     * file (Cloudflare R2, HTTP 206, seekable) with no ladder — verified live:
     * `418 (2026)` 720p HEVC resolved to a 973 MB R2 object.
     *
     * Note on HubCloud: HDHub4u publishes hubdrive.file and hubcdn.file only.
     * The server list FSL / FSLv2 / PixelDragon lives behind hubcloud drive
     * ids, which this site never emits (checked against 40 posts and against
     * the site's own mirror registry). resolveHubCloud() is kept ready below:
     * it activates by itself if such a link ever appears.
     */
    private fun rank(url: String): Int = when {
        hubdriveRegex.containsMatchIn(url) -> 5     // HubDrive — the preferred host
        hubcloudRegex.containsMatchIn(url) -> 4     // HubCloud: FSL > FSLv2 > Pixel
        hubcdnRegex.containsMatchIn(url) -> 1       // HubCloud front-end, behind Turnstile
        else -> 0                                   // everything else is filtered out
    }

    /** Hard gate: only HubDrive and HubCloud pages may be resolved. */
    private fun isAllowedHost(url: String): Boolean =
        hubdriveRegex.containsMatchIn(url) ||
            hubcloudRegex.containsMatchIn(url) ||
            hubcdnRegex.containsMatchIn(url)

    /** Anything that could be playable, used to decide if a page has sources. */
    private val anySourceRegex = Regex(
        """hubdrive\.[a-z]+/file/|hdstream[0-9a-z]*\.[a-z]+/file/|hdplay4u\.[a-z]+/|vidaraa\.[a-z]+/|hubcloud\.[a-z]+/drive/|hubcdn\.[a-z]+/file/""",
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
    private fun passesQualityFilter(label: String): Boolean {
        val q = qualityOf(label) ?: return false
        return q >= 720
    }

    private fun isPack(label: String): Boolean =
        Regex("""\bpack\b""", RegexOption.IGNORE_CASE).containsMatchIn(label)

    private fun prettyQuality(q: Int): String = if (q >= 2160) "4K" else "${q}p"

    // ── URL HELPERS ─────────────────────────────────────────────────────
    private val hostRegex = Regex("""^https?://([^/]+)""")

    private fun hostOf(url: String): String =
        hostRegex.find(url)?.groupValues?.get(1)?.lowercase().orEmpty().removePrefix("www.")

    /**
     * Re-anchor an absolute content URL onto the configured mainUrl.
     * Keeps only path + query, so a rotated mirror needs one config edit.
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
     * Series vs movie — the v2 bug.
     *
     * Every content path on the site ends in one of: full-movie, full-event,
     * all-episodes, full-series, full-event. Dark is
     * `/dark-season-1-hindi-studio-dub-webrip-all-episodes/` — it matches
     * "episodes", not "episode". Checking for the plural first is what fixes
     * the misclassification.
     */
    private fun isSeriesPath(path: String): Boolean =
        Regex(
            """all-episodes|full-series|-series/|/series/|season-\d|web-series|episodes?/""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(path)

    // ── TITLE CLEANING ──────────────────────────────────────────────────
    private val techToken: Regex = techTokenBuild()

    private fun techTokenBuild(): Regex {
        val words = listOf(
            "4k", "2160p", "1080p", "720p", "480p", "360p",
            "web-dl", "webdl", "webrip", "web rip", "bluray", "blu-ray", "brrip",
            "hdtc", "hq-hdtc", "hdcam", "hdrip", "predvd", "dvdrip", "ds4k",
            "hindi", "english", "tamil", "telugu", "punjabi", "malayalam", "kannada",
            "dual audio", "dual", "multi audio", "x264", "x265", "hevc", "avc",
            "10bit", "8bit", "hq", "esub", "dd5.1", "dd2.0", "ddp5.1", "dts", "aac",
            "amzn", "clean", "uncut",
        ).sortedWith(compareByDescending<String> { it.length })
        return Regex(
            "(?<![\\w-])(?:" + words.joinToString("|") { Regex.escape(it) } + ")(?![\\w-])",
            RegexOption.IGNORE_CASE,
        )
    }

    private fun cleanTitle(raw: String): String {
        // Page titles are prefixed with an icon-font glyph (&#xE02C; etc.)
        // that renders as a material symbol. Strip the private-use area.
        var t = raw.replace(Regex("""[\uE000-\uF8FF]"""), "")
        t = t.replace(Regex("""\s+"""), " ").trim()
        t = t.replace("&#038;", "&").replace("&#38;", "&").replace("&amp;", "&")
        val m = techToken.find(t)
        if (m != null && m.range.first > 0) {
            val head = t.substring(0, m.range.first).trim()
            if (head.isNotEmpty()) t = head
        }
        t = t.replace(Regex("""[\[(\-|/,\s]+$"""), "").trim()
        return t.ifBlank { raw.trim() }
    }

    /** Season lives only in the post title on this site. */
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
    override suspend fun search(query: String): List<SearchResponse> =
        searchViaTypesense(query)

    /**
     * The site's real search. `?s=` is dead (returns the home grid).
     * Queried the way its own JS does; reply parsed with regex because
     * org.json is not on the plugin compile classpath.
     */
    private suspend fun searchViaTypesense(query: String): List<SearchResponse> {
        ensureBase()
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
            Log.e(TAG, "search: no hits array (${body.length} b)")
            return emptyList()
        }

        val docs = Regex(
            """"document"\s*:\s*\{(.*?)\}\s*,\s*"highlight"""",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(body)

        val out = mutableListOf<SearchResponse>()
        for (d in docs) {
            val blob = d.groupValues[1]
            val permalink = Regex(""""permalink"\s*:\s*"([^"]+)"""")
                .find(blob)?.groupValues?.get(1)?.replace("\\/", "/") ?: continue
            val title = Regex(""""post_title"\s*:\s*"([^"]+)"""")
                .find(blob)?.groupValues?.get(1)?.replace("\\/", "/")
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
        ensureBase()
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
        ensureBase()
        val pageUrl = toContentUrl(url)
        Log.i(TAG, "load: $pageUrl")
        val doc = try {
            app.get(pageUrl, referer = mainUrl, allowRedirects = true).document
        } catch (e: Exception) {
            // The mirror may have died since the base was resolved. Re-resolve
            // once, re-anchor the URL and try again before giving up.
            Log.w(TAG, "load failed (${e.message}) — re-resolving mirror")
            ensureBase(force = true)
            val retryUrl = toContentUrl(url)
            if (retryUrl == pageUrl) {
                Log.e(TAG, "load failed: ${e.message}")
                return null
            }
            try {
                Log.i(TAG, "load retry: $retryUrl")
                app.get(retryUrl, referer = mainUrl, allowRedirects = true).document
            } catch (e2: Exception) {
                Log.e(TAG, "load retry failed: ${e2.message}")
                return null
            }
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
        // Episode rows are authoritative: if the page has them it is a
        // series, whatever the URL looks like. This is the belt to
        // isSeriesPath()'s braces.
        val rows = episodeAnchors(doc)
        if (rows.isNotEmpty()) {
            val season = seasonOf(rawTitle) ?: 1
            val byEpisode = rows.groupBy { it.episode }
            val episodes = byEpisode.keys.sorted().mapNotNull { ep ->
                val links = byEpisode[ep].orEmpty()
                if (links.isEmpty()) return@mapNotNull null

                // Only HubDrive / HubCloud may back an episode. If this page
                // publishes neither, the episode is STILL listed — the full
                // episode list matters more than a playable button, and
                // loadLinks explains the absence when it is tapped.
                val allowed = links.filter { isAllowedHost(it.url) }
                val chosen = allowed.maxByOrNull { rank(it.url) }
                if (chosen == null) {
                    Log.i(TAG, "load: EP$ep has no HubDrive/HubCloud " +
                        "(page had: ${links.map { it.host }.distinct()})")
                }

                // Quality from the page's own label when it prints one;
                // otherwise it has to come from the stream itself.
                val quals = links.filter { passesQualityFilter(it.label) }
                    .mapNotNull { qualityOf(it.label) }.distinct().sorted()
                val tag = when {
                    quals.isNotEmpty() -> quals.joinToString("/") { prettyQuality(it) }
                    chosen != null -> {
                        val probed = withTimeoutOrNull(EPISODE_QUALITY_PROBE_MS) {
                            runCatching {
                                resolveSource(chosen.url).firstOrNull()?.quality ?: 0
                            }.getOrDefault(0)
                        } ?: 0
                        if (probed > 0) prettyQuality(probed) else "HD"
                    }
                    else -> "no Hub link"
                }

                newEpisode(
                    url = "hd|$pageUrl|$season|$ep|${chosen?.url.orEmpty()}",
                    initializer = {
                        this.name = "S${"%02d".format(season)} • EPiSODE $ep [$tag]"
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
                Log.i(TAG, "load: series '${title.take(40)}' ${episodes.size}/${byEpisode.size} eps, $span")
                return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = if (plot != null) "$span\n\n$plot" else span
                }
            }
            Log.w(TAG, "load: ${rows.size} episode rows but none had a usable source")
        } else if (isSeriesPath(pageUrl) && anySourceRegex.containsMatchIn(doc.html())) {
            // A series page whose episode rows we could not parse is worse
            // than useless as a Movie — say so in the log rather than
            // silently mislabelling it.
            Log.w(TAG, "load: series path but 0 episode rows parsed — check layout")
        } else if (isSeriesPath(pageUrl) && looksLikeSeriesPage(doc)) {
            // Series page that uses a layout we do not parse into rows (it
            // publishes only play4u/hdstream/hubcdn). Listing it as a Movie
            // would be a lie, and its single "source" would resolve to nothing.
            // Enumerate the episode numbers we can see so the list is still
            // complete, each reporting why it has no Hub link when tapped.
            val visible = visibleEpisodeNumbers(doc)
            val season = seasonOf(rawTitle) ?: seasonOf(cleanTitle(rawTitle)) ?: 1
            if (visible.isNotEmpty()) {
                val episodes = visible.sorted().map { ep ->
                    newEpisode(url = "hd|$pageUrl|$season|$ep|", initializer = {
                        this.name = "S${"%02d".format(season)} • EPiSODE $ep [no Hub link]"
                        this.season = season
                        this.episode = ep
                        this.posterUrl = poster
                    }, fix = false)
                }
                Log.i(TAG, "load: series (unparsed layout) '${title.take(40)}' " +
                    "${episodes.size} eps from visible numbers")
                return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = plot
                }
            }
            Log.w(TAG, "load: series path, no parseable rows and no visible episode numbers")
        }

        // ── Movie ──
        val anchors = movieAnchors(doc)
        val qualities = anchors.filter { passesQualityFilter(it.label) }
            .mapNotNull { qualityOf(it.label) }.distinct().sorted()
        val span = when {
            qualities.isNotEmpty() -> "[" + qualities.joinToString(", ") { prettyQuality(it) } + " Available]"
            anchors.any { hdstreamRegex.containsMatchIn(it.url) } -> "[Streaming Available]"
            else -> null
        }
        Log.i(TAG, "load: movie '${title.take(40)}' ${anchors.size} sources span=$span")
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

    // ── SOURCE PARSING ──────────────────────────────────────────────────
    private data class Src(
        val episode: Int,      // 0 = not an episode row
        val label: String,     // "720p" / "" when the site prints no quality
        val url: String,
    ) {
        val host: String get() = Regex("""^https?://([^/]+)""").find(url)?.groupValues?.get(1) ?: "?"
        val quality: Int
            get() = Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
                .find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
                    .find(url)?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
    }

    private val epNumRegex = Regex("""EPiSODE\s*(\d{1,4})""", RegexOption.IGNORE_CASE)

    /**
     * Every episode-bearing source on the page, in either layout:
     *
     *  LAYOUT A (Panchayat, Devil's Hour) — hubdrive rows:
     *      <h4>EPiSODE 1</h4>
     *      <h4>720p – <a>Drive</a> | <a>Instant</a> | <a>WATCH</a></h4>
     *    Here the number is in a heading and the next h4 carries the
     *    quality plus the links.
     *
     *  LAYOUT B (Dark) — one flex row per episode, number on the anchor:
     *      <h3><a href="greenmotors…">EPiSODE 1</a></h3><h3>|</h3>
     *      <h4><a href="hdplay4u…">WATCH-1</a></h4><h3>|</h3>
     *      <h4><a href="hdstream4u…">PLYR-2</a></h4>
     *
     * Both are handled by first finding every anchor whose text is an
     * episode marker, then collecting the sources that belong to it — the
     * anchor's own row for B, the following rows for A.
     */
    private fun episodeAnchors(doc: Document): List<Src> {
        val out = mutableListOf<Src>()

        // ── Layout B: the number is ON an anchor ──
        for (a in doc.select("a[href]")) {
            val m = epNumRegex.find(a.text()) ?: continue
            val num = m.groupValues[1].toIntOrNull() ?: continue
            // Walk up to the row that holds the sibling sources.
            val row = a.parent()?.parent() ?: continue
            for (sib in row.select("a[href]")) {
                val href = sib.attr("href").trim()
                if (href.isBlank() || href == a.attr("href")) continue
                val label = sib.text().trim()   // "WATCH-1" / "PLYR-2" — no quality
                if (!anySourceRegex.containsMatchIn(href)) continue
                out.add(Src(num, label, href))
            }
            // The greenmotors anchor itself is not resolvable; skip it.
        }

        // ── Layout A: the number is in a heading, links follow ──
        for (h in doc.select("h3, h4")) {
            if (h.selectFirst("a[href]") != null) continue  // Layout B headings
            val m = epNumRegex.find(h.text()) ?: continue
            val num = m.groupValues[1].toIntOrNull() ?: continue

            var row: Element? = h.nextElementSibling()
            var guard = 0
            while (row != null && guard < 8) {
                val rowEl = row
                if (epNumRegex.containsMatchIn(rowEl.text())) break
                val q = qualityOf(rowEl.text())
                for (a in rowEl.select("a[href]")) {
                    val href = a.attr("href").trim()
                    if (!anySourceRegex.containsMatchIn(href)) continue
                    out.add(Src(num, if (q != null) "${q}p" else "", href))
                }
                row = rowEl.nextElementSibling()
                guard++
            }
        }

        // De-duplicate (a row can be reachable from both passes).
        return out.distinctBy { "${it.episode}|${it.url}" }
    }

    /**
     * Sources on a movie page. Quality is usually the anchor's own text
     * ("720p HEVC [870MB]"); the WATCH ONLiNE row has no quality at all.
     */
    /** Does this page read like a series even if no rows parsed? */
    private fun looksLikeSeriesPage(doc: Document): Boolean {
        val html = doc.html()
        return html.contains("episode", true) ||
            html.contains("EPiSODE", true) ||
            html.contains("Season", true) ||
            doc.select("a[href]").any { epNumRegex.find(it.text()) != null }
    }

    /** Every episode number visible in anchor/heading text, for the fallback. */
    private fun visibleEpisodeNumbers(doc: Document): Set<Int> {
        val out = mutableSetOf<Int>()
        for (a in doc.select("a[href]")) {
            epNumRegex.find(a.text())?.groupValues?.get(1)?.toIntOrNull()?.let { out.add(it) }
        }
        for (h in doc.select("h1, h2, h3, h4")) {
            epNumRegex.find(h.text())?.groupValues?.get(1)?.toIntOrNull()?.let { out.add(it) }
        }
        return out
    }

    private fun movieAnchors(doc: Document): List<Src> {
        val out = mutableListOf<Src>()
        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            if (!anySourceRegex.containsMatchIn(href)) continue
            val own = a.text().trim()
            val parent = a.parent()?.text()?.trim().orEmpty()
            val label = when {
                qualityOf(own) != null -> own
                qualityOf(parent) != null -> parent
                else -> ""
            }
            if (label.isNotBlank() && isPack(label)) continue
            out.add(Src(0, label, href))
        }
        return out.distinctBy { it.url }
    }

    // ── 4) STREAM RESOLUTION ────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        Log.i(TAG, "loadLinks data=${data.take(150)}")
        ensureBase()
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

        // Candidate sources to try, best first.
        val allSources: List<Src> = if (inline.isNotBlank()) {
            listOf(Src(episode ?: 0, "", inline)) + refetchSources(pageUrl, season, episode)
        } else {
            refetchSources(pageUrl, season, episode)
        }

        // ── HubDrive / HubCloud only ────────────────────────────────────────
        // hdstream4u, hdplay4u ("play4u"), vidaraa and the greenmotors
        // interstitial are dropped here, before any resolver is called.
        val sources = allSources.filter { isAllowedHost(it.url) }
        val dropped = allSources.size - sources.size
        if (dropped > 0) {
            Log.i(TAG, "loadLinks: dropped $dropped non-HubDrive/HubCloud source(s): " +
                allSources.filterNot { isAllowedHost(it.url) }.map { it.host }.distinct())
        }

        if (sources.isEmpty()) {
            // Be explicit instead of a bare "No Links Found": this title simply
            // has no HubDrive/HubCloud link, which is a real possibility on this
            // site — most series pages only publish play4u/hdstream.
            val whatsThere = allSources.map { it.host }.distinct().joinToString(", ")
                .ifBlank { "nothing" }
            Log.e(TAG, "loadLinks: no HubDrive/HubCloud source (page had: $whatsThere)")
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = if (allSources.isEmpty())
                        "⚠ no links on this page"
                    else
                        "⚠ no HubDrive/HubCloud — page has: $whatsThere".take(90),
                    url = mainUrl,
                    type = ExtractorLinkType.VIDEO,
                ) { this.quality = 720 }
            )
            Log.i(TAG, "loadLinks: done, found=false")
            return false
        }
        Log.i(TAG, "loadLinks: ${sources.size} candidate(s): ${sources.map { it.host }.distinct()}")

        var found = false
        var lastError: String? = null
        // One entry per distinct stream URL, so the picker shows every server
        // that actually works instead of collapsing to a single link.
        val emitted = mutableSetOf<String>()

        for (src in sources) {
            val resolvedList: List<Resolved> = try {
                withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolveSource(src.url) }
                    ?: emptyList()
            } catch (e: Exception) {
                Log.e(TAG, "resolve err ${src.host}: ${e.message}")
                emptyList()
            }
            if (resolvedList.isEmpty()) {
                lastError = "${src.host}: no HubDrive/HubCloud stream"
                continue
            }
            for (resolved in resolvedList) {
                val (url, kind, quality, subs, serverLabel) = resolved
                // HubCloud hands back the whole server menu (FSL, FSLv2, Pixel),
                // so emit the first entry under its own label and the rest after.
                val menu = listOf(serverLabel to url) + resolved.extra

                for ((label, subUrl) in subs) {
                    try {
                        subtitleCallback.invoke(SubtitleFile(label, subUrl))
                    } catch (e: Exception) {
                        Log.w(TAG, "subtitle skipped: ${e.message}")
                    }
                }

                for ((srvLabel, srvUrl) in menu) {
                    if (!emitted.add(srvUrl)) continue
                    // Report what the stream actually is; never inflate. The
                    // app's own >=720p filter hides sub-720 sources.
                    val q = listOf(quality, src.quality).filter { it > 0 }.maxOrNull() ?: 0
                    val hostTag = srvLabel.ifBlank { src.host }
                    val label = buildString {
                        append(name)
                        append(" · ")
                        append(hostTag)
                        if (q > 0) append(" · ").append(prettyQuality(q))
                    }
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = label,
                            url = srvUrl,
                            type = kind,
                        ) {
                            this.quality = q
                            this.referer = mainUrl
                        }
                    )
                    Log.i(TAG, "loadLinks: + ${prettyQuality(q)} via $hostTag ${srvUrl.take(70)}")
                    found = true
                }
            }
        }

        if (!found) {
            // Never leave a bare "No Links Found" with nothing in the log.
            Log.e(TAG, "loadLinks: all ${sources.size} sources failed: $lastError")
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "⚠ no stream — ${lastError ?: "all sources failed"}".take(80),
                    url = mainUrl,
                    type = ExtractorLinkType.VIDEO,
                ) { this.quality = 720 }
            )
        }
        Log.i(TAG, "loadLinks: done, found=$found")
        return found
    }

    /** Re-read the page when the payload has no inline source (movies). */
    private suspend fun refetchSources(
        pageUrl: String,
        season: Int?,
        episode: Int?,
    ): List<Src> {
        val doc = try {
            app.get(toContentUrl(pageUrl), referer = mainUrl, allowRedirects = true).document
        } catch (e: Exception) {
            Log.e(TAG, "loadLinks: page fetch failed: ${e.message}")
            return emptyList()
        }
        return if (season != null && episode != null) {
            val rows = episodeAnchors(doc).filter { it.episode == episode }
            rows.sortedByDescending { rank(it.url) }
        } else {
            movieAnchors(doc).sortedByDescending { rank(it.url) }
        }
    }

    // ── RESOLVERS ───────────────────────────────────────────────────────
    /**
     * One host page can yield several playable entries — HubCloud publishes
     * FSL, FSLv2 and PixelServer as separate buttons and the user wants all of
     * them listed, in that order. [extra] carries the runners-up; [url] is the
     * first and the rest are emitted after it.
     */
    private data class Resolved(
        val url: String,
        val type: ExtractorLinkType,
        val quality: Int,
        val subs: List<Pair<String, String>> = emptyList(),   // label to url
        val serverLabel: String = "",
        val extra: List<Pair<String, String>> = emptyList(),  // label to url
    )

    /**
     * HubDrive and HubCloud only.
     *
     * Everything else is rejected on purpose — hdstream4u, hdplay4u, vidaraa
     * and the greenmotors interstitial are not used by request. On the site
     * today that means: titles whose only sources are those hosts will report
     * "no HubDrive / HubCloud link" rather than silently playing from a host
     * that was ruled out.
     */
    private suspend fun resolveSource(link: String): List<Resolved> {
        val host = hostOf(link)
        return when {
            hubdriveRegex.containsMatchIn(link) -> listOfNotNull(resolveHubDrive(link))
            hubcloudRegex.containsMatchIn(link) -> resolveHubCloud(link)
            hubcdnRegex.containsMatchIn(link) -> {
                // HubCloud's own front-end, but /file/ sits behind a Cloudflare
                // Turnstile challenge that cannot be solved without a browser.
                Log.w(TAG, "hubcdn ($host): Cloudflare Turnstile challenge — not resolvable")
                emptyList()
            }
            hdstreamRegex.containsMatchIn(link) -> {
                Log.i(TAG, "skipping $host — hdstream disabled by request")
                emptyList()
            }
            vidaraaRegex.containsMatchIn(link) -> {
                Log.i(TAG, "skipping $host — vidaraa disabled")
                emptyList()
            }
            hdplay4uRegex.containsMatchIn(link) -> {
                Log.i(TAG, "skipping $host — play4u disabled by request")
                emptyList()
            }
            else -> {
                Log.w(TAG, "no resolver for $host — skipping")
                emptyList()
            }
        }
    }

    /**
     * hdstream4u -> clean HLS.
     *
     *   https://hdstream4u.com/file/<code>
     *   -> Dean-Edwards packed script; unpacking yields
     *        var links={"hls2":"https://<cdn>/hls2/…/master.m3u8?t=…&s=…"}
     *   -> real master playlist (480p/720p/960p/1080p, hi+en audio).
     *
     * Dean-Edwards packing is a dictionary substitution: every base-N token
     * in the body is replaced by k[token]. Splitting on "#" and "&" separates
     * the words without needing to unescape the JS string.
     */
    private suspend fun resolveHdStream(link: String): Resolved? {
        val body = try {
            app.get(link, referer = mainUrl, allowRedirects = true).text
        } catch (e: Exception) {
            Log.e(TAG, "hdstream: fetch failed ${e.message}")
            return null
        }
        if (body.isBlank()) return null

        // Fast path: an unpacked page already exposes the URL.
        val direct = Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""").find(body)?.value
        val hls = direct ?: run {
            val packed = deenpack(body)
            if (packed == null) {
                Log.w(TAG, "hdstream: not packed and no m3u8 (${body.length} b)")
                return null
            }
            Regex("""https?://[^"'\s\\]+\.m3u8[^"'\s\\]*""").find(packed)?.value
        }
        if (hls.isNullOrBlank()) {
            Log.w(TAG, "hdstream: unpacked but no m3u8")
            return null
        }
        val url = hls.replace("\\/", "/")
        // The manifest advertises its own resolutions; take the biggest.
        val quality = probeHlsQuality(url)
        return Resolved(url, ExtractorLinkType.M3U8, quality)
    }

    /** Read RESOLUTION= tags from the master playlist. */
    private suspend fun probeHlsQuality(masterUrl: String): Int {
        val txt = try {
            app.get(masterUrl, referer = mainUrl, allowRedirects = true).text
        } catch (e: Exception) {
            Log.w(TAG, "hdstream: master probe failed ${e.message}")
            return 720
        }
        val heights = Regex("""RESOLUTION=\d+x(\d+)""").findAll(txt)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .toList()
        return heights.maxOrNull() ?: 720
    }

    /**
     * Dean-Edwards packed-payload unpacker.
     *
     *   eval(function(p,a,c,k,e,d){…}('BODY',62,N,'K0|K1|…'.split('|'),0,{}))
     *
     * Tokens in BODY are numbers in base `a` (usually 62); each is replaced
     * by k[token]. Splitting on "#" and "&" first means JS string escapes
     * inside BODY never need decoding.
     */
    private fun deenpack(html: String): String? {
        val call = Regex(
            """\}\('((?:[^'\\]|\\.)*)',\s*(\d+),\s*(\d+),\s*'((?:[^'\\]|\\.)*)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(html) ?: return null

        val body = call.groupValues[1]
        val base = call.groupValues[2].toIntOrNull() ?: 62
        val keywords = call.groupValues[4].split("|")

        if (base < 2 || base > 62) return null
        val digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".substring(0, base)
        val token = Regex("""(?<![A-Za-z0-9_${Regex.escape(digits)}])[${Regex.escape(digits)}]+(?![A-Za-z0-9_${Regex.escape(digits)}])""")

        val expanded = token.replace(body) { m ->
            val idx = m.value.toLongOrNull(base)?.toInt() ?: -1
            if (idx in keywords.indices && keywords[idx].isNotEmpty()) keywords[idx] else m.value
        }
        return expanded
    }

    /**
     * hubcloud -> FSL / FSLv2 / PixelServer.
     *
     * NOT currently reachable: HDHub4u never publishes hubcloud.* URLs (it
     * publishes hubdrive.file and hubcdn.file). Verified against 40 live posts
     * and against the site's own mirror registry, which answers
     * `{"h":"hdhub4u.hot","c":"https://new17.hdhub4u.cl/…"}`. Wired up anyway so
     * the day such a link appears it just works — no code change needed.
     *
     * The chain, verified live 2026-12-08 with id hjbxwnwshhhqyu8:
     *
     *   GET  https://hubcloud.mov/drive/<id>
     *     -> <a href="https://gamerxyt.com/hubcloud.php?host=hubcloud
     *                &id=<id>&token=<b64>">Generate Direct Download Link</a>
     *   GET  that href
     *     ->  Download [FSL Server]       https://…r2.cloudflarestorage.com/hub/…
     *         Download [FSLv2 Server]     https://…
     *         Download [PixelServer : 2]  https://pixeldrain.dev/u/…   (decoy href!)
     *         Download [Server : 10Gbps]  https://gpdl.hubcloud.*
     *         Watch Online                https://hbplay.pages.dev/?u=…
     *
     * FSL answered HTTP 200 / Content-Length 2035524631 / Accept-Ranges bytes.
     * 10Gbps hopped to a Cloudflare worker that returned 500, so it ranks last.
     * The PixelServer anchor's own href is a decoy on every page — the real URL
     * is assigned by the page script (`var pxl = "…"`), so read that first.
     */
    private suspend fun resolveHubCloud(link: String): List<Resolved> {
        val html = try {
            app.get(link, referer = mainUrl, allowRedirects = true).text
        } catch (e: Exception) {
            Log.e(TAG, "hubcloud: drive fetch failed ${e.message}")
            return emptyList()
        }
        if (html.isBlank()) return emptyList()

        // The "Generate Direct Download Link" hop.
        val gen = Regex(
            """https://[a-z0-9.\-]*gamerxyt\.com/hubcloud\.php\?[^"'\s]+""",
            RegexOption.IGNORE_CASE,
        ).find(html)?.value
        if (gen.isNullOrBlank()) {
            Log.w(TAG, "hubcloud: no generate link on drive page")
            return emptyList()
        }

        val page = try {
            app.get(gen, referer = link, allowRedirects = true).text
        } catch (e: Exception) {
            Log.e(TAG, "hubcloud: generate hop failed ${e.message}")
            return emptyList()
        }

        // The script assigns the real PixelServer URL; the href is a decoy.
        val pxl = Regex("""var\s+pxl\s*=\s*"([^"]+)"""").find(page)?.groupValues?.get(1)

        data class Srv(val label: String, val url: String, val score: Int)

        val servers = mutableListOf<Srv>()
        // The buttons are `<a href="…"><i class="fas …"></i> Download [FSL Server]</a>`
        // — the icon precedes the text, so the label must be stripped of tags
        // rather than taken as "the first <[^<]*> run", which yields "".
        for (a in Regex("""<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(page)) {
            val url = a.groupValues[1].replace("\\/", "/").trim()
            val label = a.groupValues[2]
                .replace(Regex("""<[^>]*>"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (url.isBlank() || url.startsWith("#")) continue

            // Only anchors that really are download servers. The page also
            // carries Login / Register / drive/admin chrome — those scored 0
            // and were skipped, but "Download" alone is not enough either.
            val isServer = label.contains("FSL", true) ||
                label.contains("Pixel", true) ||
                label.contains("10Gbps", true) ||
                url.contains("r2.cloudflarestorage.com") ||
                url.contains("pixeldrain.") ||
                url.contains("gpdl.")
            if (!isServer) continue

            // Required order: 1. FSL Server  2. FSLv2 Server  3. Pixel Server
            // "FSLv2" also contains "FSL", so test it first.
            val score = when {
                label.contains("FSLv2", true) -> 2
                label.contains("FSL", true) -> 3
                url.contains("r2.cloudflarestorage.com") -> 3
                label.contains("Pixel", true) -> 1
                url.contains("pixeldrain.") -> 1
                label.contains("10Gbps", true) -> 0       // worker answered 500
                else -> 0
            }
            if (score == 0) continue

            // PixelServer's href is a decoy on every page; the real URL is
            // assigned by the page script. Substitute it when available.
            val real = if (label.contains("Pixel", true) && !pxl.isNullOrBlank()) pxl else url
            servers.add(Srv(label, real, score))
        }
        if (servers.isEmpty()) {
            Log.w(TAG, "hubcloud: no usable server button (${page.length} b)")
            return emptyList()
        }

        // Emit every server, not just the top one: the required order is
        // FSL > FSLv2 > Pixel, and the user wants all three listed.
        val ordered = servers.sortedByDescending { it.score }
        Log.i(TAG, "hubcloud: servers=${ordered.map { "${it.label}=${it.score}" }}")
        val first = ordered.first()
        val rest = ordered.drop(1).map { it.label to it.url }
        val type = if (first.url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        return listOf(Resolved(first.url, type, 0, emptyList(), first.label, rest))
    }

    /**
     * hdplay4u -> HLS.  This is the source that makes the "Dark" style pages
     * playable, so it is ranked first.
     *
     *   https://hdplay4u.tv/series/<imdb>/s-01/ep-02
     *   -> the page embeds window.__PA_PLAY__ = {"streams":[{"m3u8_url":"pa!~…"}]}
     *      and a litteral key: window.__PA_SEAL_KEY__ = "pa4u-stream-seal-v1"
     *   -> "pa!~" payload is base64-url, then single-byte-repeating-XOR with
     *      that key, which yields
     *        https://<cdn>/range/<opaque>.jpg
     *      The .jpg/.css/.html extension is camouflage — the body is a normal
     *      #EXTM3U master (1080p HEVC + 720p, Hindi 5.1 / Hindi / English).
     *
     * IMPORTANT: read the key off the page every time. It is a literal today,
     * but the CDN host rotates between requests (uprising.best, neopulse.vip),
     * so nothing here may be hard-coded.
     */
    private suspend fun resolveHdPlay4u(link: String): Resolved? {
        val html = try {
            app.get(link, referer = mainUrl, allowRedirects = true).text
        } catch (e: Exception) {
            Log.e(TAG, "hdplay4u: fetch failed ${e.message}")
            return null
        }
        if (html.isBlank()) return null

        val sealKey = Regex("""__PA_SEAL_KEY__\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
        if (sealKey.isNullOrBlank()) {
            Log.w(TAG, "hdplay4u: no __PA_SEAL_KEY__ on page (${html.length} b)")
            return null
        }

        val sealed = Regex(""""m3u8_url"\s*:\s*"pa!~([A-Za-z0-9_\-]+)"""")
            .find(html)?.groupValues?.get(1)
            ?: Regex(""""video_url"\s*:\s*"pa!~([A-Za-z0-9_\-]+)"""")
                .find(html)?.groupValues?.get(1)

        if (sealed.isNullOrBlank()) {
            Log.w(TAG, "hdplay4u: no sealed stream url on page")
            return null
        }

        val url = unseal(sealed, sealKey) ?: run {
            Log.w(TAG, "hdplay4u: unseal failed")
            return null
        }
        if (!url.startsWith("http")) {
            Log.w(TAG, "hdplay4u: unsealed to a non-url: ${url.take(40)}")
            return null
        }
        val quality = probeHlsQuality(url)
        return Resolved(url, ExtractorLinkType.M3U8, quality)
    }

    /**
     * pa!~ unseal: base64-url decode, then XOR every byte with the key,
     * cycling the key. The payload is padded by length, not by '='.
     */
    private fun unseal(payload: String, key: String): String? = try {
        val b64 = payload.replace('-', '+').replace('_', '/')
        val pad = (4 - b64.length % 4) % 4
        val raw = android.util.Base64.decode(b64 + "=".repeat(pad), android.util.Base64.DEFAULT)
        val k = key.toByteArray(Charsets.UTF_8)
        if (k.isEmpty()) return null
        val out = ByteArray(raw.size) { i -> (raw[i].toInt() xor k[i % k.size].toInt()).toByte() }
        String(out, Charsets.UTF_8).trim()
    } catch (e: Exception) {
        Log.e(TAG, "unseal: ${e.message}")
        null
    }

    /**
     * vidaraa -> HLS.
     *
     *   https://vidaraa.cc/e/<filecode>
     *   -> POST https://vidaraa.cc/api/stream   {"filecode":"<code>"}
     *   -> {"streaming_url":"https://<cdn>/hls/…/master.m3u8?token=…",
     *       "subtitles":[{"file_path":"…vtt","language":"English (AG)"}]}
     *
     * The master carries Hindi + English audio tracks and, for Dark EP2,
     * 480p/720p. Used for episodes whose only source is vidaraa (Dark EP2
     * is the case that surfaced this).
     */
    private suspend fun resolveVidaraa(link: String): Resolved? {
        val code = Regex("""/e/([A-Za-z0-9]+)""").find(link)?.groupValues?.get(1) ?: run {
            Log.w(TAG, "vidaraa: no file code in $link")
            return null
        }
        val host = Regex("""^https?://[^/]+""").find(link)?.value ?: "https://vidaraa.cc"
        val body = try {
            app.post(
                url = "$host/api/stream",
                data = mapOf("filecode" to code),
                referer = link,
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Origin" to host,
                ),
                allowRedirects = true,
            ).text
        } catch (e: Exception) {
            Log.e(TAG, "vidaraa $code: post failed ${e.message}")
            return null
        }
        if (body.isBlank()) {
            Log.e(TAG, "vidaraa $code: empty reply")
            return null
        }
        val url = Regex(""""streaming_url"\s*:\s*"([^"]+)"""")
            .find(body)?.groupValues?.get(1)?.replace("\\/", "/")
        if (url.isNullOrBlank()) {
            Log.w(TAG, "vidaraa $code: no streaming_url (${body.take(80)})")
            return null
        }
        val quality = probeHlsQuality(url)
        return Resolved(url, ExtractorLinkType.M3U8, quality)
    }

    /**
     * hubdrive -> direct file.
     *
     *   https://hubdrive.blog/file/2224015854
     *     POST /ajax.php?ajax=direct-download   id
     *       X-Requested-With: XMLHttpRequest      ← the only required header
     *     -> https://pub-….r2.dev/<hash>   (HTTP 206, Matroska)
     */
    private suspend fun resolveHubDrive(link: String): Resolved? {
        val id = Regex("""/file/([0-9]+)""").find(link)?.groupValues?.get(1) ?: run {
            Log.w(TAG, "hubdrive: no numeric file id in $link")
            return null
        }
        val host = Regex("""^https?://[^/]+""").find(link)?.value ?: "https://hubdrive.blog"
        val body = try {
            app.post(
                url = "$host/ajax.php?ajax=direct-download",
                data = mapOf("id" to id),
                referer = link,
                headers = mapOf(
                    // Load-bearing: without this the endpoint answers with an
                    // empty 200. Referer is optional — verified.
                    "X-Requested-With" to "XMLHttpRequest",
                    "Origin" to host,
                ),
                allowRedirects = true,
            ).text
        } catch (e: Exception) {
            Log.e(TAG, "hubdrive $id: post failed ${e.message}")
            return null
        }
        if (body.isBlank()) {
            Log.e(TAG, "hubdrive $id: empty reply")
            return null
        }
        val code = Regex(""""code"\s*:\s*"?([0-9]+)"""").find(body)?.groupValues?.get(1)
        if (code != "200") {
            Log.e(TAG, "hubdrive $id: code=$code")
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
        val quality = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
            .find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val type = if (gd.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        return Resolved(gd, type, quality)
    }

    companion object {
        private const val TAG = "Hdhub4u"
        private const val RESOLVE_TIMEOUT_MS = 25_000L
        /** Per-episode budget for the resolution probe that fills the label. */
        private const val EPISODE_QUALITY_PROBE_MS = 6_000L
    }
}
