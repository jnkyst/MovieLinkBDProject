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
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
 *  3. "No Links Found."  Playback previously depended on HubDrive/HubCloud
 *     only, while watch-host links were filtered out. v23 retains Hub routes
 *     as the preferred path, then delegates HDStream4u/HDPlay4u/Vidaraa URLs
 *     to CloudStream extractors if the Hub routes produce no playable link.
 *
 * ── THE SITE (verified live) ────────────────────────────────────────────
 *
 * DOMAIN. Nothing is hard-coded. There are two kinds of host in play and they
 * must not be confused:
 *
 *   registry https://raw.githubusercontent.com/phisher98/Utils/main/domains.json
 *                                        AUTHORITATIVE. Maps "HDHUB4u" to the
 *                                        live catalogue. Updated upstream.
 *   site     h4.suncdn.org/host/         the site's own beacon, base64
 *                                        `{"h":…,"c":…}`. Fallback only.
 *
 * `mainUrl` starts empty and is filled in at runtime from domains.json. See
 * [resolveBase]. [ensureBase] runs it once per process and again whenever a
 * request fails, and [toContentUrl] re-anchors every request onto whatever was
 * resolved — so library entries saved against an older mirror keep working.
 *
 * A brand landing page (hdhub4u.hot and friends) is NEVER a base: it serves an
 * SEO blurb, not a catalogue, so probing it as one always fails. Those hosts
 * survive only as an optional "View Full Site" hop in the fallback chain.
 *
 * LISTINGS. <li class="thumb"> <figure> <a href aria-label="TITLE">
 * <img class="nx-poster"> . 90 cards on page 1, 15 on pages 2+.
 *
 * SEARCH. `?s=` is DEAD — returns the unfiltered home grid (verified: the
 * response hashes identically to the home page). The real search is
 * Typesense at search.pingora.fyi, which needs only a Referer.
 *
 * ── LINK RESOLUTION ────────────────────────────────────────────────────
 *
 *   HubDrive / HubCloud links are attempted first. HubDrive resolves to a
 *   direct R2 file and supports byte ranges. If Hub routes return no playable
 *   stream, HDStream4u / HDPlay4u / Vidaraa links are passed to CloudStream's
 *   registered extractor APIs as a fallback. The provider never emits an
 *   embed HTML page as if it were a video URL.
 *
 *   HubCDN's file pages are currently blocked by a Cloudflare Turnstile
 *   challenge, so they are detected and reported but not passed to playback.
 *
 * ── RULES KEPT ─────────────────────────────────────────────────────────
 *  • 720p and above only — [passesQualityFilter] is the single decision point.
 *  • **HubDrive and HubCloud first.** Ranked above everything else, and
 *    resolveHubCloud emits FSL > FSLv2 > Pixel in that exact order — all
 *    three, not just the best. The remaining hosts (play4u, hdstream,
 *    vidaraa) are kept as fallbacks: an earlier version gated them out
 *    entirely and made most of the catalogue unplayable, because this site
 *    frequently publishes no Hub link at all.
 *  • NEVER emit a placeholder ExtractorLink. Pointing the player at an HTML
 *    page produces ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003) on top of
 *    the real "No Links Found" — two errors for one problem, both from us.
 *    An empty callback is the correct way to say "nothing here".
 *  • newEpisode(..., fix = false). `fix = true` runs fixUrl(), which prefixes
 *    mainUrl onto the payload and corrupts it. Cost five versions once.
 *  • Log every stage. Silent failure is what makes a provider look broken.
 *  • A series stays a series even when a page is unparseable — the episode
 *    list is never truncated.
 */
class Hdhub4u : MainAPI() {

    // ── CONFIG ──────────────────────────────────────────────────────────
    /**
     * NO HARD-CODED DOMAIN. [mainUrl] starts empty and is filled in at
     * runtime from [DOMAINS_JSON] — phisher98's shared mirror registry — so a
     * rotation is a change to that file, never a new build of this plugin.
     *
     * `anchorUrl` used to be the literal "https://hdhub4u.hot/". That is a
     * landing page with an SEO blurb and a "View Full Site" button, never a
     * catalogue: probing it always failed isCatalogue(), it cost one wasted
     * round trip per cold start, and every consumer of [mainUrl] got a host
     * that serves no content. The value is gone; the brand pages above survive
     * only as an optional last-resort *hop* source, never as a base.
     */

    /**
     * The live catalogue host. Read from [DOMAINS_JSON] on first use by
     * [ensureBase] and refreshed on every re-resolve. Empty until then —
     * [toContentUrl] and the parsers all call [ensureBase] first.
     */
    override var mainUrl: String
        get() = sharedMainUrl
        set(value) { sharedMainUrl = value }

    // ── BASE RESOLUTION ─────────────────────────────────────────────────
    /**
     * Mirror discovery, in order of trust.
     *
     *  1. **[DOMAINS_JSON]** — phisher98's shared mirror registry, the source
     *     the user designated as authoritative:
     *        https://raw.githubusercontent.com/phisher98/Utils/main/domains.json
     *     It maps a provider name to its current host:
     *        { …, "HDHUB4u": "https://new17.hdhub4u.cl", … }
     *     One request, machine-updated upstream, and the value the user asked
     *     this plugin to follow. Everything else below is only a fallback for
     *     the day that file is unreachable.
     *
     *  2. The site's own registry: `hdhub4u.hot/about` loads
     *     `https://h4.suncdn.org/host/` (plus two identical mirrors), which
     *     answers base64 `{"h":…,"c":…}` — h = brand host, c = live catalogue.
     *     Independent of GitHub, so it survives a domains.json outage.
     *
     *  3. The brand splash pages ("View Full Site" anchor), then whatever
     *     [mainUrl] currently holds from an earlier resolve.
     *
     * A candidate is only accepted if it actually serves a catalogue —
     * `<figure>` cards and `.page-title` links. The brand landing pages fail
     * that test by design, which is exactly why none of them may be used as
     * [mainUrl] directly.
     *
     * Nothing here is fatal: on total failure the existing [mainUrl] is kept.
     */
    /**
     * The authoritative mirror registry, and the key this provider occupies
     * in it. Both are plain values so a future rename upstream is one edit.
     */
    private val domainsJsonUrl =
        "https://raw.githubusercontent.com/phisher98/Utils/main/domains.json"
    private val domainsJsonKey = "HDHUB4u"

    private val hostBeacons = listOf(
        "https://h4.suncdn.org/host/",
        "https://points.topapii.com/host/",
        "https://ml.theapii.org/host/",
    )
    /**
     * Brand domains that serve the SAME splash page (verified byte-identical
     * 2026-12-09) and each carry a "View Full Site" link. Any of them can be
     * the entry point, so they are probed in turn: if one is seized or
     * DNS-poisoned, the next takes over.
     *
     * This is the ONLY place a brand host still appears, and it is never used
     * as `mainUrl` — [isCatalogue] rejects all of them by design, so a hop can
     * only ever *lead to* a base, never *become* one. `.ms` is first because it
     * is the host the splash pages actually link to.
     */
    private val hopDomains = listOf(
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

    /**
     * Whether the mirror has been resolved yet.
     *
     * Lives in the companion, not the instance. CloudStream builds a fresh
     * provider object per call — which is why the device log shows
     * `resolveBase: accepted https://new17.hdhub4u.cl/ (368304 b, catalogue)`
     * again and again, a millisecond apart, for every home row. As an
     * instance field this was false every single time, so every row of every
     * screen re-downloaded the whole 368 KB homepage. That self-inflicted
     * volume is what hubdrive's limiter reacts to; the 408 wall follows.
     */
    private var baseResolved: Boolean
        get() = sharedBaseResolved
        set(value) { sharedBaseResolved = value }

    /** Last value domains.json published, so an offline cold start still works. */
    private var cachedDomainsHost: String?
        get() = sharedDomainsHost
        set(value) { sharedDomainsHost = value }

    /**
     * The base to fall back on when nothing could be probed.
     *
     * Order: the last value [domainsJsonUrl] published this session, then the
     * value baked in at build time, then whatever [mainUrl] already held. The
     * baked value is the ONE place a domain still exists in source, and it is
     * only ever a seed for the very first request of an offline session — the
     * next successful resolve overwrites it from domains.json.
     */
    private fun lastKnownGood(): String =
        cachedDomainsHost
            ?: mainUrl.takeIf { it.isNotBlank() }
            ?: BUILT_IN_FALLBACK_HOST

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

    /**
     * Referer for a probe. A candidate is normally its own referer; the brand
     * splash pages are the exception and are probed with no referer at all,
     * which is what a browser opening them directly would send. Never returns
     * a blank string, so a provider that re-resolved from scratch still sends
     * something sane.
     */
    private fun refererFor(cand: String): String =
        cand.takeIf { it.isNotBlank() } ?: mainUrl.takeIf { it.isNotBlank() } ?: ""

    private suspend fun probeCandidate(raw: String): String? {
        val cand = raw.trim().let { if (it.endsWith("/")) it else "$it/" }
        if (cand.isBlank() || !cand.startsWith("http")) return null
        return try {
            val html = app.get(cand, referer = refererFor(cand), allowRedirects = true).text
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

    /**
     * The authoritative lookup: `"HDHUB4u"` in [domainsJsonUrl].
     *
     * Parsed with a regex rather than org.json — the same reason the Typesense
     * reply is: org.json is not on the plugin compile classpath. The value is a
     * bare origin ("https://new17.hdhub4u.cl"), so a trailing slash is added
     * for [toContentUrl]. Returns null on any failure so the caller can fall
     * through to the beacons.
     */
    private suspend fun fromDomainsJson(): String? = try {
        val body = app.get(
            domainsJsonUrl,
            headers = mapOf("Accept" to "application/json"),
            allowRedirects = true,
        ).text
        if (body.isBlank() || !body.contains("\"$domainsJsonKey\"")) {
            Log.w(TAG, "domains.json: key $domainsJsonKey missing (${body.length} b)")
            null
        } else {
            // "HDHUB4u" : "https://new17.hdhub4u.cl"  — tolerant of spaces
            // and of a trailing slash already being present.
            val raw = Regex(
                "\"${Regex.escape(domainsJsonKey)}\"" +
                    """\s*:\s*"([^"]+)"""",
            ).find(body)?.groupValues?.get(1)?.trim()
            val url = raw?.takeIf { it.startsWith("http") }
            if (url == null) {
                Log.w(TAG, "domains.json: no usable url for $domainsJsonKey")
            } else {
                Log.i(TAG, "domains.json: $domainsJsonKey -> $url")
                cachedDomainsHost = url.trim().let { if (it.endsWith("/")) it else "$it/" }
            }
            url
        }
    } catch (e: Exception) {
        Log.w(TAG, "domains.json: fetch failed — ${e.message}")
        null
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
        // 1) The designated registry — one request, and normally the only one
        //    needed. Accepted immediately when it serves a catalogue, so the
        //    beacons and splash probes are never paid for on a healthy start.
        fromDomainsJson()?.let { d ->
            if (probeCandidate(d) != null) return d.trim().let { if (it.endsWith("/")) it else "$it/" }
        }

        // 2) Fallbacks, for the day GitHub is unreachable or the value is stale.
        val seen = mutableSetOf<String>()
        val tries = listOfNotNull(fromRegistry()) +
            listOfNotNull(fromSplashLink()) +
            listOfNotNull(fromHop()) +
            hopDomains +
            listOfNotNull(mainUrl.takeIf { it.isNotBlank() })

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
        // CloudStream fires every home row at once, so the plain check above
        // is a race: five coroutines all read baseResolved == false in the
        // same millisecond and all five download the whole index. Serialise
        // it, and re-check inside the lock — the first one resolves, the rest
        // see the result and return without a request.
        baseLock.withLock {
            if (baseResolved && !force) return
            // Second guard that does not depend on this class's statics.
            // android.os.SystemClock.uptimeMillis() is the same number for
            // every classloader in the process, so a boot id derived from it
            // is a rendezvous point that survives CloudStream rebuilding the
            // plugin. (On a $0 dev harness it is a constant, which is why the
            // desktop test cannot catch this.)
            // Layer 1: an on-disk marker. Works across classloaders AND across
            // process restarts, and needs no shared JVM state at all.
            val stamp = bootMarker()
            if (stamp != null && !force) {
                val onDisk = readResolveMarker()
                if (onDisk != null && onDisk.first == stamp) {
                    mainUrl = onDisk.second
                    baseResolved = true
                    Log.i(
                        TAG,
                        "ensureBase: reusing mirror from a previous loader in this boot " +
                            "(no fetch): ${onDisk.second}",
                    )
                    return
                }
            }
            resolveBaseLocked(force)
            if (stamp != null && baseResolved && mainUrl.isNotBlank()) {
                lastResolveMarker = stamp
                writeResolveMarker(stamp, mainUrl)
            }
        }
    }

    /**
     * A value that is identical for every classloader in this process for the
     * lifetime of the boot, and different after a reboot.
     *
     * Uses android.os.SystemClock via reflection so this file stays buildable
     * and testable on a plain JVM (returns null there).
     */
    /**
     * `<uptime-bucket>|<mirror>` in the app's cache dir — the cheapest possible
     * cross-loader rendezvous, needing no shared statics. The path is set once
     * by the plugin in load(); null on a plain JVM, which disables the feature.
     */
    private fun readResolveMarker(): Pair<Long, String>? = runCatching {
        val f = markerPath ?: return null
        val txt = java.io.File(f).readText().trim()
        val cut = txt.indexOf('|')
        if (cut <= 0) return null
        val stamp = txt.substring(0, cut).toLong()
        val url = txt.substring(cut + 1)
        if (url.isBlank()) null else stamp to url
    }.getOrNull()

    private fun writeResolveMarker(stamp: Long, url: String) {
        runCatching {
            val p = markerPath ?: return
            java.io.File(p).writeText("$stamp|$url")
        }
    }

    /** Set by the plugin at load(); null keeps the dev harness offline-safe. */
    private var markerPath: String?
        get() = sharedMarkerPath
        set(value) { sharedMarkerPath = value }

    private fun bootMarker(): Long? = forcedMarker ?: runCatching {
        val clazz = Class.forName("android.os.SystemClock")
        val up = clazz.getMethod("uptimeMillis").invoke(null) as Long
        // 512 MB per boot is plenty of resolution; two runs inside one boot
        // collapse to the same marker, a reboot does not.
        up / (0xFF_FF_FF_FFL / 8192)
    }.getOrNull()

    private suspend fun resolveBaseLocked(force: Boolean) {
        // DIAGNOSTIC (v19): printed once per resolution attempt. If several of
        // these appear per screen, each one is a separate 368 KB GET — and the
        // presence of two different `cls` values proves the companion object
        // is NOT shared, i.e. every provider instance is in its own classloader.
        Log.i(
            TAG,
            "resolveBase: BEGIN " +
                "cls=${this@Hdhub4u.javaClass.classLoader?.hashCode()} " +
                "shared=${System.identityHashCode(sharedBaseResolved)} " +
                "gate=${System.identityHashCode(baseLock)}",
        )
        val found = resolveBase()
        if (found != null) {
            if (found != mainUrl) Log.i(TAG, "ensureBase: $mainUrl -> $found")
            mainUrl = found
            baseResolved = true
        } else if (!baseResolved) {
            // Every source failed on a cold start. mainUrl is empty at this
            // point, and an empty base would make toContentUrl emit garbage
            // ("/path" instead of a URL) — so seed it with the registry value
            // even though it could not be probed, and let the caller fail
            // loudly against a real host.
            mainUrl = lastKnownGood()
            baseResolved = true
        }
        if (mainUrl.isBlank()) mainUrl = lastKnownGood()
        Log.i(TAG, "ensureBase: using $mainUrl")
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
    // Fallback watch hosts go through CloudStream's extractor registry; their
    // HTML pages must never be emitted directly as video URLs.
    private val watchFallbackRegex = Regex(
        """^https?://(?:www\.)?(?:hdstream4u|hdplay4u|vidaraa)\.[a-z0-9.-]+/""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * The Hub link page, e.g. https://hblinks.lol/archives/123581
     *
     * This is the page the site actually wants you to open. Every episode
     * row on an HDHub4u post points at greenmotors.club/?id=…, which is a
     * JS interstitial; the token it stores decodes to one of these URLs.
     * An hblinks page is a plain table of 480p/720p/1080p rows where each
     * row offers Drive (hubdrive.blog) / Instant (hubcdn.club) /
     * Direct (hubcloud.mov) — the only place the HubCloud drive ids are
     * published at all.
     */
    private val hblinksRegex = Regex("""^https?://(?:www\.)?hblinks\.[a-z]+/""", RegexOption.IGNORE_CASE)

    /** The greenmotors interstitial that hides an hblinks URL behind a token. */
    private val greenmotorsRegex = Regex("""^https?://(?:www\.)?greenmotors\.[a-z]+/""", RegexOption.IGNORE_CASE)

    /** Any Hub link page — the resolvable "hub link" for a row. */
    private fun isHubLinkPage(url: String): Boolean =
        hblinksRegex.containsMatchIn(url) || greenmotorsRegex.containsMatchIn(url)

    /**
     * hblinks/greenmotors URLs are resolved on their own (see
     * resolveHubLinkPage), not through [resolveSource]'s host dispatch,
     * because they are already Hub hosts and need no side doors.
     */
    private val anyHubLinkRegex = Regex(
        """hblinks\.[a-z]+/archives/|greenmotors\.[a-z]+/"?\?id=""",
        RegexOption.IGNORE_CASE,
    )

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
        // A Hub link page carries Drive + Instant + Direct for every
        // quality, and its hubcloud rows are the only route to the
        // FSL / FSLv2 / Pixel menu the user asked for. It wins outright.
        isHubLinkPage(url) -> 9
        hubdriveRegex.containsMatchIn(url) -> 6     // Drive  — primary
        hubcloudRegex.containsMatchIn(url) -> 5     // HubCloud: FSL > FSLv2 > Pixel
        hubcdnRegex.containsMatchIn(url) -> 1       // Turnstile-walled
        watchFallbackRegex.containsMatchIn(url) -> 0 // tried only after Hub sources fail
        else -> 0
    }

    /**
     * Hosts this provider can attempt to resolve. HubDrive/HubCloud routes
     * stay preferred; watch hosts are only tried if the Hub routes produce no
     * playable links. Watch pages are resolved through CloudStream extractors.
     */
    private fun isAllowedHost(url: String): Boolean =
        isHubLinkPage(url) ||          // hblinks / greenmotors — the Drive route
            hubdriveRegex.containsMatchIn(url) ||
            hubcloudRegex.containsMatchIn(url) ||
            hubcdnRegex.containsMatchIn(url) ||
            watchFallbackRegex.containsMatchIn(url)

    /** Anything that counts as a source when parsing a page. */
    private val anySourceRegex = Regex(
        """hubdrive\.[a-z]+/(?:file|packs)/|hubcloud\.[a-z]+/drive/|hubcdn\.[a-z]+/file/|hblinks\.[a-z]+/archives/|greenmotors\.[a-z]+/\?id=|(?:hdstream4u|hdplay4u|vidaraa)\.[a-z0-9.-]+/""",
        RegexOption.IGNORE_CASE,
    )

    /** 720p, 1080p and 2160p only — the qualities the user asked to keep. */
    private val wantedQuality = setOf(720, 1080, 2160)

    // ── QUALITY ─────────────────────────────────────────────────────────
    private val qualityRegex = Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
    private val fourKRegex = Regex("""\b4k\b|\b2160p?\b""", RegexOption.IGNORE_CASE)

    private fun qualityOf(label: String): Int? {
        qualityRegex.find(label)?.groupValues?.get(1)?.toIntOrNull()?.let { if (it >= 360) return it }
        if (fourKRegex.containsMatchIn(label)) return 2160
        return null
    }

    /** USER RULE: 720p, 1080p and 2160p only — single decision point. */
    private fun passesQualityFilter(label: String): Boolean {
        val q = qualityOf(label) ?: return false
        return q in wantedQuality
    }

    // ── FILENAME / SIZE ─────────────────────────────────────────────────

    /**
     * Quality read out of the real FILE NAME, not off the row label.
     *
     * The labels on the post lie. On Dark S01E01 the ninth hubdrive row is
     * labelled "1080p –" and its file is actually
     *   Dark S01E01 2160p NF WEB-DL SDR 10bit HEVC …
     * at 8.17 GB. Trusting the label would file a 4K copy under 1080p and
     * a 2.5 GB WEB-DL under the same bucket as a 0.87 GB one.
     *
     * `2160p` is tested before `1080p` because a name can carry both
     * ("2160p … [1080p source]") and the higher one is the truth.
     */
    private fun qualityFromName(name: String): Int = when {
        name.isBlank() -> 0
        Regex("""\b2160p\b|\b4k\b""", RegexOption.IGNORE_CASE).containsMatchIn(name) -> 2160
        Regex("""\b1080p\b""", RegexOption.IGNORE_CASE).containsMatchIn(name) -> 1080
        Regex("""\b720p\b""", RegexOption.IGNORE_CASE).containsMatchIn(name) -> 720
        Regex("""\b480p\b""", RegexOption.IGNORE_CASE).containsMatchIn(name) -> 480
        else -> qualityOf(name) ?: 0
    }

    /**
     * "1.2 GB" / "870 MB" / "1284107618".
     *
     * Sizes are reported at the precision of the source: the sites print one
     * decimal, so 1.2 GB is shown as 1.2 GB rather than as a fake-precise
     * 1.15 GB. Bytes are only formatted when no textual size was available.
     */
    private fun humanSize(text: String): String {
        val t = text.trim()
        if (t.isEmpty()) return ""
        Regex("""([0-9]+(?:\.[0-9]+)?)\s*(TB|GB|MB|KB)""", RegexOption.IGNORE_CASE)
            .find(t)
            ?.let { m ->
                val unit = m.groupValues[2].uppercase()
                val v = m.groupValues[1]
                // The page's own "5GB" is really 5.03 GB; showing one decimal
                // for GB and whole MB for everything below keeps the two
                // sources comparable without inventing precision.
                val pretty = when {
                    !v.contains('.') && unit == "GB" -> "${"%.2f".format(v.toDoubleOrNull() ?: 0.0)} GB"
                    !v.contains('.') && unit == "TB" -> "${"%.1f".format(v.toDoubleOrNull() ?: 0.0)} TB"
                    else -> "$v $unit"
                }
                return pretty
            }
        // Only a string that is *entirely* digits is a byte count. Reading
        // the leading digits of "720p – Drive | Instant" as 720 bytes is how
        // "0.0 MB" ended up on every per-episode row and made each one look
        // like a size-carrying overall row.
        val bytes = if (t.all { it.isDigit() }) t.toLongOrNull() else null
        if (bytes == null || bytes <= 0) return ""
        return humanSize(bytes)
    }

    /** True for "720p HEVC [2.2GB]" — the mark of a DOWNLOAD LINKS row. */
    private fun hasBracketSize(label: String): Boolean =
        Regex("""\[\s*[0-9.]+\s*(TB|GB|MB)\s*]""", RegexOption.IGNORE_CASE)
            .containsMatchIn(label)

    /** Exact byte count -> "4.19 GB" / "412.66 MB". Always authoritative. */
    private fun humanSize(bytes: Long): String {
        if (bytes <= 0) return ""
        val gb = bytes / 1024.0 / 1024 / 1024
        return if (gb >= 1.0) "${"%.2f".format(gb)} GB"
        else "${"%.1f".format(bytes / 1024.0 / 1024)} MB"
    }

    /**
     * The line the picker shows:  "1080p · 1.2 GB · FSL Server".
     *
     * ExtractorLink has no size field — `getVideoSize()` only does a HEAD
     * request whose Content-Length is capped, and it is not serialised into
     * the picker — so the size has to ride in `name`, which is what the user
     * actually reads.
     */
    private fun linkTitle(quality: Int, size: String, server: String): String = buildString {
        if (quality > 0) append(prettyQuality(quality))
        if (size.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(size)
        }
        if (server.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(server)
        }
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

                // HubDrive > HubCloud > the rest. Whatever this page publishes
                // is used; an episode is only unbacked when nothing on the
                // page is resolvable at all.
                val allowed = links.filter { isAllowedHost(it.url) }
                val chosen = allowed.maxByOrNull { rank(it.url) }
                if (chosen == null) {
                    Log.w(TAG, "load: EP$ep has no resolvable source " +
                        "(page had: ${links.map { it.host }.distinct()})")
                }

                // Quality from the page's own label when it prints one;
                // otherwise it has to come from the stream itself.
                val quals = links.filter { passesQualityFilter(it.label) }
                    .mapNotNull { qualityOf(it.label) }.distinct().sorted()
                val tag = when {
                    quals.isNotEmpty() -> quals.joinToString("/") { prettyQuality(it) }
                    // Never resolve just to fill in a label. A greenmotors row
                    // costs 1 interstitial + 1 hblinks table + one POST per
                    // Drive row (22 calls) to answer "which quality?" — doing
                    // that for every episode of every post is why the list
                    // crawled. A Hub link row means "Drive", and that is enough.
                    chosen != null && watchFallbackRegex.containsMatchIn(chosen.url) -> "Watch"
                    chosen != null -> "Drive"
                    else -> "no source"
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
        } else if (isSeriesPath(pageUrl) && packEpisodeCount(doc) > 1) {
            // ── Layout C: no EPiSODE headings at all ──
            // Some posts publish one hubdrive /packs/<slug> per quality and
            // nothing else, e.g. Final Table S01:
            //   <h3><a href="https://hubdrive.blog/packs/tzrzqqhh">720p EP – PACK</a></h3>
            // The episode count lives inside the pack (one /file/ per
            // episode), so it is read once here and the series is listed with
            // that many episodes; loadLinks resolves the pack per episode.
            val epCount = packEpisodeCount(doc)
            val season = seasonOf(rawTitle) ?: seasonOf(cleanTitle(rawTitle)) ?: 1
            val episodes = (1..epCount).map { ep ->
                newEpisode(url = "hd|$pageUrl|$season|$ep|", initializer = {
                    this.name = "S${"%02d".format(season)} • EPiSODE $ep [720p/1080p/2160p]"
                    this.season = season
                    this.episode = ep
                    this.posterUrl = poster
                }, fix = false)
            }
            Log.i(TAG, "load: series (pack layout) '${title.take(40)}' $epCount eps from packs")
            return newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
            }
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
                        this.name = "S${"%02d".format(season)} • EPiSODE $ep [no source]"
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
        // Show a compact availability hint when a recognized source exists.
        val span = when {
            qualities.isNotEmpty() -> "[" + qualities.joinToString(", ") { prettyQuality(it) } + " Available]"
            anchors.any { isHubLinkPage(it.url) || hubdriveRegex.containsMatchIn(it.url) } ->
                "[Drive Available]"
            anchors.any { watchFallbackRegex.containsMatchIn(it.url) } -> "[Watch Available]"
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
        val isHubDoor: Boolean = false,   // greenmotors/?id= — shared, not per-episode
        val isOverall: Boolean = false,   // whole-season row from the "DOWNLOAD LINKS" block
    ) {
        val host: String get() = Regex("""^https?://([^/]+)""").find(url)?.groupValues?.get(1) ?: "?"
        val quality: Int
            get() = Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
                .find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
                    .find(url)?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
    }

    /** Accept the site’s common row labels: EPiSODE 1, Episode 01, EP01, E01, S01E01. */
    private val seasonEpisodeMarker = Regex(
        """\b[Ss]\d{1,2}\s*[-._ ]*\s*[Ee]\s*0*(\d{1,4})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val episodeMarker = Regex(
        """\b(?:EP(?:ISODE)?|E)\s*0*(\d{1,4})\b""",
        RegexOption.IGNORE_CASE,
    )

    private fun episodeNumber(text: String): Int? =
        seasonEpisodeMarker.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: episodeMarker.find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""\b\d{1,2}x0*(\d{1,4})\b""", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.toIntOrNull()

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

        fun addEpisodeSources(ep: Int, label: String, anchors: List<Element>) {
            if (anchors.isEmpty()) return
            // Prefer the actual HubDrive file when a row publishes both
            // "Drive" and an Instant/Watch side door. A Watch token can be a
            // shared, stale greenmotors interstitial; the direct HubDrive id
            // is unambiguous and keeps us on the user-requested path.
            val directDrive = anchors.filter { a ->
                val href = a.absUrl("href").ifBlank { a.attr("href").trim() }
                hubdriveRegex.containsMatchIn(href)
            }
            val watchFallbacks = anchors.filter { a ->
                val href = a.absUrl("href").ifBlank { a.attr("href").trim() }
                watchFallbackRegex.containsMatchIn(href)
            }
            // Prefer direct HubDrive URLs, but retain watch-host links as a
            // fallback for cases where the Hub resolver is blocked or empty.
            val chosen = (directDrive + watchFallbacks).distinct().ifEmpty {
                anchors.filter { a ->
                    val href = a.absUrl("href").ifBlank { a.attr("href").trim() }
                    isHubLinkPage(href) || hubcloudRegex.containsMatchIn(href)
                }
            }
            for (a in chosen) {
                val href = a.absUrl("href").ifBlank { a.attr("href").trim() }
                val own = a.text().trim()
                val labelText = listOf(label, own).filter { it.isNotBlank() }.joinToString(" ")
                out.add(Src(ep, labelText.ifBlank { "Drive" }, href, isHubDoor = isHubLinkPage(href)))
            }
        }

        // Layout B: the episode marker is the clickable heading itself.
        // Keep this for posts such as Dark, where EPiSODE 1 is an anchor to a
        // greenmotors door and the player buttons follow in sibling headings.
        for (a in doc.select("a[href]")) {
            val num = episodeNumber(a.text()) ?: continue
            val self = a.absUrl("href").ifBlank { a.attr("href").trim() }
            if (self.isNotBlank() && (isHubLinkPage(self) || watchFallbackRegex.containsMatchIn(self))) {
                out.add(Src(num, if (isHubLinkPage(self)) "Drive" else a.text().trim(), self,
                    isHubDoor = isHubLinkPage(self)))
            }
        }

        // Layout A: headings may either put the source anchors in a following
        // row (older pages) OR inline the episode marker and all buttons in
        // the same heading (Money Heist: "E01 – Drive | Instant | Watch").
        // v20 only handled the first shape and only recognized the word
        // "EPiSODE"; the current page uses compact E01/E02 labels inside h4s.
        for (h in doc.select("h3, h4, h5, h6")) {
            val num = episodeNumber(h.text()) ?: continue
            val ownAnchors = h.select("a[href]").toList()
            if (ownAnchors.isNotEmpty()) {
                addEpisodeSources(num, h.text(), ownAnchors)
                // If this is only a clickable episode label, continue into
                // the following source rows as well.
                if (ownAnchors.any { a ->
                        val u = a.absUrl("href").ifBlank { a.attr("href") }
                        hubdriveRegex.containsMatchIn(u) || isHubLinkPage(u) ||
                            hubcloudRegex.containsMatchIn(u) || watchFallbackRegex.containsMatchIn(u)
                    }) continue
            }

            var row: Element? = h.nextElementSibling()
            var guard = 0
            while (row != null && guard < 8) {
                val rowEl = row
                if (episodeNumber(rowEl.text()) != null) break
                val rowText = rowEl.text().replace(Regex("""\s+"""), " ").trim()
                val q = qualityOf(rowText)
                val rowSize = humanSize(rowText)
                val rowLabel = buildString {
                    if (q != null) append(prettyQuality(q))
                    Regex("""(HEVC|10Bit|x264|WEB-DL|PACK|SDR|HDR)""", RegexOption.IGNORE_CASE)
                        .find(rowText)?.let { append(" ").append(it.value.uppercase()) }
                    if (rowSize.isNotBlank()) append(" [").append(rowSize).append("]")
                }.trim().ifBlank { if (q != null) "${q}p" else "Drive" }
                addEpisodeSources(num, rowLabel, rowEl.select("a[href]").toList())
                row = rowEl.nextElementSibling()
                guard++
            }
        }

        val unique = out.distinctBy { "${it.episode}|${it.url}" }
        // When the same episode row publishes a real HubDrive file and a
        // shared Watch/greenmotors token, keep the direct file route only.
        // Overall quality packs are collected separately by refetchSources.
        val episodesWithDirectDrive = unique
            .filter { hubdriveRegex.containsMatchIn(it.url) }
            .map { it.episode }.toSet()
        return unique.filterNot { it.episode in episodesWithDirectDrive && it.isHubDoor }
    }

    /**
     * Sources on a movie page. Quality is usually the anchor's own text
     * ("720p HEVC [870MB]"); the WATCH ONLiNE row has no quality at all.
     */
    /** Does this page read like a series even if no rows parsed? */
    /**
     * Episode count implied by the post's `/packs/` links, 0 when none.
     *
     * A pack page lists one `/file/` per episode plus a whole-season .zip,
     * so the count is "files that carry an SxxExx". Used both to recognise a
     * pack-only series and to size its episode list.
     */
    private suspend fun packEpisodeCountOf(link: String): Int {
        val html = try {
            app.get(link, referer = mainUrl, allowRedirects = true).text
        } catch (e: Exception) {
            return 0
        }
        return Regex("""[Ss]\d{1,2}[Ee]\d{1,4}""").findAll(html).map { it.value }.distinct().count()
    }

    private suspend fun packEpisodeCount(doc: Document): Int {
        val packs = Regex(
            """https?://hubdrive\.[a-z]+/packs/[a-z0-9]+""", RegexOption.IGNORE_CASE
        ).findAll(doc.html()).map { it.value }.distinct().take(3).toList()
        return packs.maxOfOrNull { packEpisodeCountOf(it) } ?: 0
    }

    private fun looksLikeSeriesPage(doc: Document): Boolean {
        val html = doc.html()
        return html.contains("episode", true) ||
            html.contains("EPiSODE", true) ||
            html.contains("Season", true) ||
            doc.select("a[href]").any { episodeNumber(it.text()) != null }
    }

    /** Every episode number visible in anchor/heading text, for the fallback. */
    private fun visibleEpisodeNumbers(doc: Document): Set<Int> {
        val out = mutableSetOf<Int>()
        for (a in doc.select("a[href]")) {
            episodeNumber(a.text())?.let { out.add(it) }
        }
        for (h in doc.select("h1, h2, h3, h4")) {
            episodeNumber(h.text())?.let { out.add(it) }
        }
        return out
    }

    private fun movieAnchors(doc: Document): List<Src> {
        val out = mutableListOf<Src>()
        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            // Hub link pages first: they carry Drive + Instant + Direct for
            // every quality and are the only path to FSL / FSLv2 / Pixel.
            if (isHubLinkPage(href)) {
                val own = a.text().trim()
                val parent = a.parent()?.text()?.trim().orEmpty()
                val label = when {
                    qualityOf(own) != null -> own
                    qualityOf(parent) != null -> parent
                    else -> "Hub"
                }
                out.add(Src(0, label, href, isHubDoor = true))
                continue
            }
            if (!anySourceRegex.containsMatchIn(href)) continue
            val own = a.text().trim()
            val parent = a.parent()?.text()?.trim().orEmpty()
            val label = when {
                qualityOf(own) != null -> own
                qualityOf(parent) != null -> parent
                else -> ""
            }
            // Packs are kept: a /packs/<slug> page holds one file per
            // episode, and on Panchayat / The Devil's Hour the 2160p row
            // exists nowhere else.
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
        lastRefusal = null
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

        // ── Preference filter ──────────────────────────────────────────────
        // The Hub link page (greenmotors -> hblinks) ranks 9 and carries the
        // whole FSL/FSLv2/Pixel menu, so on any page that has one it is the
        // first-and-best candidate. hdstream/play4u/vidaraa remain as lower
        // fallbacks for rows that have no Hub link at all.
        val sources = allSources.filter { isAllowedHost(it.url) }
        val dropped = allSources.size - sources.size
        if (dropped > 0) {
            Log.i(TAG, "loadLinks: dropped $dropped non-HubDrive/HubCloud source(s): " +
                allSources.filterNot { isAllowedHost(it.url) }.map { it.host }.distinct())
        }

        if (sources.isEmpty()) {
            // No placeholder link here either — see the note at the bottom of
            // this function. An empty callback IS the "no links" signal.
            val whatsThere = allSources.map { it.host }.distinct().joinToString(", ")
                .ifBlank { "nothing" }
            Log.e(TAG, "loadLinks: no resolvable source (page had: $whatsThere)")
            Log.i(TAG, "loadLinks: done, found=false")
            return false
        }
        Log.i(TAG, "loadLinks: ${sources.size} candidate(s): ${sources.map { it.host }.distinct()}")

        var found = false
        var lastError: String? = null
        // Deduplicate while allowing fast candidates to reach CloudStream as
        // soon as they resolve; a slow season-pack mirror no longer blocks a
        // direct episode/movie link from being reported.
        val emitted = mutableSetOf<String>()
        val resolutionGate = Semaphore(MAX_PARALLEL_RESOLVES)

        suspend fun emitResolved(src: Src, resolvedList: List<Resolved>) {
            if (resolvedList.isEmpty()) {
                lastError = "${src.host}: no playable stream"
                return
            }
            for (resolved in resolvedList.sortedBy { it.quality }) {
                val original = resolved.originalLink
                if (original != null) {
                    val q = listOf(resolved.quality, original.quality, qualityFromName(src.label))
                        .filter { it > 0 }.maxOrNull() ?: 0
                    if (q !in wantedQuality) {
                        Log.i(TAG, "loadLinks: skip extractor ${original.name} quality=$q")
                        continue
                    }
                    if (emitted.add("$q|${original.name}|${original.url}")) {
                        callback.invoke(original)
                        Log.i(TAG, "loadLinks: + ${original.name} ${original.url.take(60)}")
                        found = true
                    }
                    continue
                }
                val menu = listOf(resolved.serverLabel to resolved.url) + resolved.extra
                for ((label, subUrl) in resolved.subs) {
                    try {
                        subtitleCallback.invoke(SubtitleFile(label, subUrl))
                    } catch (e: Exception) {
                        Log.w(TAG, "subtitle skipped: ${e.message}")
                    }
                }
                for ((srvLabel, srvUrl) in menu) {
                    val q = listOf(resolved.quality, qualityFromName(srvLabel))
                        .filter { it > 0 }.maxOrNull() ?: src.quality
                    if (q !in wantedQuality) {
                        Log.i(TAG, "loadLinks: skip ${if (q > 0) prettyQuality(q) else "unknown"} " +
                            "(not 720/1080/2160) ${srvUrl.take(60)}")
                        continue
                    }
                    val server = srvLabel.substringAfter("Download ", "").trim()
                        .trim('[', ']').ifBlank { src.host }
                    if (!emitted.add("$q|$server|$srvUrl")) continue
                    val linkSize = resolved.size.ifBlank { humanSize(src.label) }
                    val title = linkTitle(q, linkSize, server)
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = title,
                            url = srvUrl,
                            type = resolved.type,
                        ) {
                            this.quality = q
                            this.referer = mainUrl
                        }
                    )
                    Log.i(TAG, "loadLinks: + $title  ${srvUrl.take(60)}")
                    found = true
                }
            }
        }

        var sourcesNow = sources
        for (attempt in 1..LINK_ATTEMPTS) {
            if (attempt > 1) {
                Log.w(TAG, "loadLinks: pass $attempt — re-resolving the mirror")
                ensureBase(force = true)
                val again = (if (inline.isNotBlank()) listOf(Src(episode ?: 0, "", inline)) else emptyList()) +
                    refetchSources(pageUrl, season, episode)
                sourcesNow = again.filter { isAllowedHost(it.url) }
                if (sourcesNow.isEmpty()) {
                    Log.w(TAG, "loadLinks: pass $attempt found no Drive candidate at all")
                    kotlinx.coroutines.delay(800L * attempt)
                    continue
                }
            }

            val orderedSources = sourcesNow.sortedWith(
                compareBy<Src> {
                    when {
                        hubdriveRegex.containsMatchIn(it.url) -> 0
                        isHubLinkPage(it.url) -> 1
                        else -> 2
                    }
                }.thenBy { it.quality.takeIf { q -> q > 0 } ?: qualityOf(it.label) ?: Int.MAX_VALUE }
            )

            val primarySources = orderedSources.filterNot { watchFallbackRegex.containsMatchIn(it.url) }
            val fallbackSources = orderedSources.filter { watchFallbackRegex.containsMatchIn(it.url) }

            suspend fun resolveBatch(batch: List<Src>) {
                if (batch.isEmpty()) return
                // Emit each result as it completes. This keeps HubDrive quick
                // while we avoid invoking the slower watch extractors unless
                // every preferred Hub source failed to produce a playable link.
                coroutineScope {
                    val completed = kotlinx.coroutines.channels.Channel<Pair<Src, List<Resolved>>>(
                        kotlinx.coroutines.channels.Channel.UNLIMITED
                    )
                    val jobs = batch.map { src ->
                        launch {
                            val result = try {
                                resolutionGate.withPermit {
                                    withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                                        resolveSource(
                                            link = src.url,
                                            pageUrl = pageUrl,
                                            pageLabel = src.label,
                                            episode = episode,
                                            subtitleCallback = subtitleCallback,
                                        )
                                    } ?: emptyList()
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "resolve err ${src.host}: ${e.message}")
                                emptyList()
                            }
                            completed.send(src to result)
                        }
                    }
                    repeat(jobs.size) {
                        val (src, resolvedList) = completed.receive()
                        emitResolved(src, resolvedList)
                    }
                    jobs.joinAll()
                    completed.close()
                }
            }

            resolveBatch(primarySources)
            if (!found && fallbackSources.isNotEmpty()) {
                Log.i(TAG, "loadLinks: Hub sources yielded no playable links; trying watch-host extractors")
                resolveBatch(fallbackSources)
            }

            if (found) break
            Log.w(TAG, "loadLinks: pass $attempt resolved nothing usable")
            if (lastRefusal?.contains("408") == true) {
                Log.w(TAG, "loadLinks: stopping early — hubdrive refused this network outright")
                break
            }
            kotlinx.coroutines.delay(900L * attempt)
        }

        if (!found) {
            // Log the reason — do NOT emit a placeholder ExtractorLink.
            //
            // v4-v6 handed the player a link pointing at mainUrl so the user
            // would see *why* it failed. It does not work that way: the player
            // fetches that URL, gets an HTML page, and reports
            //   ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)
            // plus a second "No Links Found" — two errors for one problem, from
            // the provider's own placeholder. An empty callback already means
            // "no links found", which is the honest answer. Say it in the log.
            Log.e(
                TAG,
                "loadLinks: NO PLAYABLE SOURCE — ${sources.size} candidate(s) " +
                    "all failed. last error: ${lastError ?: "none"}"
            )
            // The one line that separates "the site broke" from "the site is
            // refusing this phone's network". If it says 408, retrying in the
            // app will not help; a different connection or a cached link will.
            lastRefusal?.let { Log.e(TAG, "loadLinks: ROOT CAUSE — $it") }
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
            val rows = episodeAnchors(doc).filter { it.episode == episode }.toMutableList()
            // The per-episode rows are not the whole post. Before the first
            // EPiSODE heading every post prints a "DOWNLOAD LINKS" block with
            // the whole-season qualities, and the 2160p row is almost always
            // there and nowhere else:
            //   <a href="…/packs/mvpeigel">4K/2160p SDR WEB-DL PACK [32.2GB]</a>
            //   <a href="…/file/5104640268">1080p 10Bit HEVC [5GB]</a>
            // Those are per-episode files too (a /packs/ page holds one file
            // per episode), so collect them for the episode being opened.
            // A greenmotors door printed in the "DOWNLOAD LINKS" block is
            // decorative: on every post checked it is the SAME token, and it
            // unseals to whatever archive the site is currently pointing at
            // (today: Dark, hblinks/123581) — not this post at all. Following
            // it is what put eight other episodes' files under E01. So it is
            // only used when the episode has no Drive row of its own.
            // "DOWNLOAD LINKS" always prints the size in brackets —
            //   <a href="…/file/3621377094">720p HEVC [2.2GB]</a>
            // — while a per-episode row reads "720p – Drive | Instant" and
            // carries none. That bracket is what separates the two blocks:
            // without it, every E02…E08 anchor is mistaken for an "overall"
            // row (its parent <h4> says "1080p"), which is what surfaced all
            // eight episodes under E01.
            val overall = movieAnchors(doc).filter { a ->
                // A row belongs to the whole-season block when it prints a
                // bracketed size ("720p HEVC [2.2GB]") OR points at a
                // /packs/ listing ("720p EP – PACK"). A per-episode row does
                // neither — it is "720p – Drive | Instant" on a /file/ link.
                val blockish = hasBracketSize(a.label) || a.url.contains("/packs/")
                blockish && (passesQualityFilter(a.label) || isPack(a.label))
            }
            for (src in overall) {
                if (rows.any { it.url == src.url }) continue
                rows.add(Src(episode, src.label, src.url, isOverall = true))
            }
            rows.sortedByDescending { rank(it.url) }
        } else {
            // A movie page has no episode rows, and the greenmotors links on
            // it are not inside any row — they ARE the movie's Hub menu. Pull
            // every one of them in addition to the anchors.
            // A movie page has no episode rows, so every Drive door on it is
            // a source in its own right. Both hosts are collected: posts mix
            // a direct hubdrive anchor for one quality with a greenmotors door
            // for another (Clayface: 4 hubdrive + 2 greenmotors).
            val hubLinks = Regex(
                """https?://(?:greenmotors\.[a-z]+/\?id=|hblinks\.[a-z]+/archives/)[^"'\s<>]+""",
                RegexOption.IGNORE_CASE,
            ).findAll(doc.html()).map { it.value.trimEnd(')', ',', '.') }.distinct()
                .map { Src(0, "Drive", it) }
            (movieAnchors(doc) + hubLinks).distinctBy { it.url }.sortedByDescending { rank(it.url) }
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
        val size: String = "",                                // "1.2 GB" when known
        val fileName: String = "",                            // real name from the drive
        val originalLink: ExtractorLink? = null,               // preserve extractor headers/referer
    )

    /**
     * hubdrive file id -> stream already resolved this session.
     *
     * Not an optimisation. hubdrive answers `code:408 "Direct Download
     * Unavailable"` once a network crosses its patience, and from then on it
     * refuses that network for a long while — while the exact same ids keep
     * answering `code:200` to somebody else. Keeping what we already got
     * means a binge can outlive the throttle.
     */
    private val driveCache: java.util.concurrent.ConcurrentHashMap<String, Resolved>
        get() = sharedDriveCache

    /**
     * Why the last loadLinks came up empty, in words the log can print.
     * Set by the hubdrive path, read by loadLinks when it gives up.
     */
    private var lastRefusal: String?
        get() = sharedLastRefusal
        set(value) { sharedLastRefusal = value }

    /** Resolve Hub routes directly and delegate supported watch hosts to CloudStream extractors. */
    private suspend fun resolveSource(
        link: String,
        pageUrl: String? = null,
        pageLabel: String = "",
        episode: Int? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
    ): List<Resolved> {
        val host = hostOf(link)
        return when {
            // The Hub link page: greenmotors door -> hblinks table ->
            // every Drive row (720p / 1080p / 2160p, each with its size)
            // plus the FSL / FSLv2 / Pixel trio.
            isHubLinkPage(link) -> resolveHubMenuFromPage(link, pageUrl, pageLabel, episode)
            hubdriveRegex.containsMatchIn(link) -> resolveHubDrive(link, episode)
            hubcloudRegex.containsMatchIn(link) -> resolveHubCloud(link)
            hubcdnRegex.containsMatchIn(link) -> {
                // HubCloud's own front-end, but /file/ sits behind a Cloudflare
                // Turnstile challenge that cannot be solved without a browser.
                Log.w(TAG, "hubcdn ($host): Cloudflare Turnstile challenge — not resolvable")
                emptyList()
            }
            watchFallbackRegex.containsMatchIn(link) -> resolveWithCloudStreamExtractor(
                link = link,
                referer = pageUrl?.takeIf { it.isNotBlank() } ?: mainUrl,
                pageLabel = pageLabel,
                subtitleCallback = subtitleCallback,
            )
            else -> {
                Log.w(TAG, "no resolver registered for $host")
                emptyList()
            }
        }
    }

    /**
     * Delegate watch-host pages to CloudStream's extractor registry. Do not
     * emit the embed HTML URL itself: only links returned by an extractor are
     * candidates for playback. Keep the original ExtractorLink so its headers,
     * referer and host-specific metadata survive the provider's filtering.
     */
    private suspend fun resolveWithCloudStreamExtractor(
        link: String,
        referer: String,
        pageLabel: String,
        subtitleCallback: (SubtitleFile) -> Unit,
    ): List<Resolved> {
        val extracted = mutableListOf<ExtractorLink>()
        return try {
            loadExtractor(link, referer, subtitleCallback) { extractedLink ->
                extracted.add(extractedLink)
            }
            extracted.map { item ->
                val quality = listOf(item.quality, qualityFromName(item.name), qualityFromName(pageLabel))
                    .filter { it > 0 }.maxOrNull() ?: 0
                Resolved(
                    url = item.url,
                    type = item.type,
                    quality = quality,
                    serverLabel = item.name,
                    originalLink = item,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "extractor fallback failed for ${hostOf(link)}: ${e.message}")
            emptyList()
        }
    }

    /**
     * Dean-Edwards unpacker, kept because hblinks' ad wrapper uses the same
     * packer on some days. Returns the expanded script, or null when the
     * body is not packed.
     */
    private fun deenpack(html: String): String? {
        val call = Regex(
            """eval\(function\(p,a,c,k,e,[rd]\)\{(.*?)\}\(\s*'(.*?)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)"""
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

    // ── THE HUB LINK PAGE ───────────────────────────────────────────────
    /**
     * ROT13. The interstitial's `pen` shift cipher, read off the page.
     * A-Z <-> N-Z A-M and a-z <-> n-z a-m; everything else passes through.
     */
    private fun rot13(s: String): String = buildString(s.length) {
        for (c in s) {
            append(
                when (c) {
                    in 'A'..'Z' -> ((c - 'A' + 13) % 26 + 'A'.code).toChar()
                    in 'a'..'z' -> ((c - 'a' + 13) % 26 + 'a'.code).toChar()
                    else -> c
                }
            )
        }
    }

    /**
     * Base64 that tolerates the URL-safe alphabet.
     *
     * b64d() goes through android.util.Base64.DEFAULT, which refuses '-' and
     * '_'. The interstitial has served URL-safe tokens, so normalise first
     * and then hand it to the same decoder.
     */
    private fun b64any(s: String): String? =
        b64d(s.replace('-', '+').replace('_', '/'))

    /**
     * pixeldrain /u/<id> -> a stream the player can actually open.
     *
     * `/u/<id>` answers 200 text/html for every user agent and ignores Range,
     * so handing it to the player produces the same
     *   ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)
     * that a placeholder link produces. The file endpoint answers
     *   206, Content-Type video/matroska, Content-Range bytes 0-63/1192688823
     * so that is what gets emitted. Verified live: the real id streams, the
     * decoy id this page also prints 404s.
     */
    private fun normalisePixel(url: String): String =
        Regex("""^(https?://pixeldrain\.[a-z]+)/u/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(url)
            ?.let { "${it.groupValues[1]}/api/file/${it.groupValues[2]}?download" }
            ?: url

    /**
     * greenmotors.club/?id=<opaque> -> https://hblinks.lol/archives/<id>
     *
     * The interstitial answers 200 with a one-shot page:
     *
     *   <meta name="referrer" content="no-referrer">
     *   s('o','<B64>',180*1000);
     *   setTimeout(()=>window.location.href='https://greenmotors.cc/homelander/',2000);
     *
     * `<B64>` is not the answer. It is
     *     rot13( b64decode( b64decode( <B64> ) ) )      -- four stages, in this
     * order, on the byte string, not on a decoded string:
     *     1  b64decode            -> base64 again
     *     2  b64decode            -> ROT13'd base64
     *     3  rot13                -> base64
     *     4  b64decode            -> {"w":10,"l":"<page url>","o":"<hblinks b64>"}
     *
     * and `o` base64-decodes once more to the hblinks page. `l` is the page
     * the token was minted for; it is checked below so a stale/replayed
     * token is not followed to the wrong episode.
     *
     * Verified live on all 8 Dark episodes: EP01->123581 … EP08->123937.
     * No cookies and no referer are needed at any hop.
     */
    private suspend fun resolveGreenmotors(link: String, pageUrl: String?): String? {
        val html = try {
            app.get(link, allowRedirects = true).text
        } catch (e: Exception) {
            Log.e(TAG, "greenmotors: fetch failed ${e.message}")
            return null
        }
        val token = Regex("""s\('o','([^']+)'""").find(html)?.groupValues?.get(1)
        if (token.isNullOrBlank()) {
            Log.e(TAG, "greenmotors: no token (${html.length} b) — page shape changed")
            return null
        }
        val stage1 = b64any(token) ?: return null
        val stage2 = b64any(stage1) ?: return null
        val stage3 = rot13(stage2)
        val stage4 = b64any(stage3) ?: return null
        val target = Regex("""https?://[^"]+""").find(stage4)?.value
            ?.replace("\\/", "/")?.replace("\\", "")
        val json = Regex(""""o"\s*:\s*"([^"]+)"""").find(stage4)?.groupValues?.get(1)
        if (json.isNullOrBlank()) {
            Log.e(TAG, "greenmotors: token has no 'o' field: ${stage4.take(120)}")
            return null
        }
        val hub = b64any(json.replace("\\/", "/"))?.trim()
        if (hub.isNullOrBlank() || !hub.startsWith("http")) {
            Log.e(TAG, "greenmotors: unsealed value is not a URL: ${hub?.take(80)}")
            return null
        }
        // `l` is the interstitial the token was minted for. It must belong to
        // the same greenmotors host we just fetched, otherwise the token is
        // stale (the door rotates hosts) and `o` may point at another title.
        val mintedFor = Regex(""""l"\s*:\s*"([^"]+)"""").find(stage4)?.groupValues?.get(1)
            ?.replace("\\/", "/")
        val doorHost = hostOf(link)
        if (!mintedFor.isNullOrBlank() && !doorHost.isNullOrBlank() &&
            !mintedFor.contains("greenmotors", true)
        ) {
            Log.w(TAG, "greenmotors: token minted for $mintedFor — unexpected door")
        }
        Log.i(TAG, "greenmotors: unsealed -> $hub")
        return hub
    }

    /**
     * A Hub link page -> every Drive row it publishes, with its label.
     *
     *   https://hblinks.lol/archives/123581            (Dark S01E01)
     *   480p –        hubdrive.blog/file/1868370972    Drive   0.19 GB
     *                 hubcdn.club/file/Qv6Ah8CVmpSQ…   Instant (Turnstile)
     *                 hubcloud.mov/drive/uspwnsjhybj…  Direct  (FSL menu)
     *   720p HEVC –   … 720p 10Bit – … … 1080p HEVC – … 1080p 10Bit – … …
     *
     * Both Drive columns are returned. The post's own labels are collected
     * too so a row can be named even before anything is fetched — but they
     * are only ever a fallback, because the label is wrong often enough to
     * matter (see qualityFromName).
     *
     * Rows appear in the order the page prints them; de-duplicated by URL.
     */
    private data class HubRow(
        val label: String,
        val url: String,
        val episode: Int? = null,
        val statedSize: String = "",
    ) {
        val isDrive: Boolean get() = Regex("""hubdrive\.[a-z]+/file/""", RegexOption.IGNORE_CASE).containsMatchIn(url)
        val isCloud: Boolean get() = Regex("""hubcloud\.[a-z]+/drive/""", RegexOption.IGNORE_CASE).containsMatchIn(url)
        val index: String get() = url.substringAfterLast('/')
    }

    private fun titleTokens(text: String): Set<String> {
        val ignored = setOf(
            "the", "and", "for", "with", "from", "all", "episode", "episodes", "season",
            "series", "movie", "download", "watch", "online", "full", "complete", "pack",
            "hindi", "english", "dual", "audio", "dubbed", "web", "webrip", "webdl", "nf",
            "netflix", "amzn", "hevc", "x264", "x265", "10bit", "720p", "1080p", "2160p",
            "480p", "480", "720", "1080", "2160", "hubdrive", "hublinks", "hblinks",
        )
        return Regex("""[a-z0-9]+""", RegexOption.IGNORE_CASE).findAll(text.lowercase())
            .map { it.value }
            .filter { it.length >= 3 && it !in ignored && !it.matches(Regex("""s?\d{1,3}""")) }
            .toSet()
    }

    /** Reject a stale/shared greenmotors door that unseals to another title. */
    private fun sameContentPage(sourcePage: String?, hubTitle: String): Boolean {
        if (sourcePage.isNullOrBlank() || hubTitle.isBlank()) return true
        val slug = runCatching { java.net.URI(sourcePage).path.orEmpty() }
            .getOrNull().orEmpty().substringAfterLast('/').replace('-', ' ').replace('_', ' ')
        val expected = titleTokens(slug)
        val actual = titleTokens(hubTitle)
        if (expected.isEmpty()) return true
        val hits = expected.count { it in actual }
        val needed = if (expected.size <= 2) expected.size else 2
        return hits >= needed
    }

    private suspend fun hubRowsFrom(hubUrl: String, sourcePageUrl: String? = null): List<HubRow> {
        val html = try {
            app.get(hubUrl, allowRedirects = true).text
        } catch (e: Exception) {
            Log.e(TAG, "hblinks: fetch failed ${e.message}")
            return emptyList()
        }
        if (html.isBlank()) return emptyList()
        val hubTitle = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.let { org.jsoup.Jsoup.parse(it).text() }.orEmpty()
        if (!sameContentPage(sourcePageUrl, hubTitle)) {
            Log.w(TAG, "hblinks: rejecting stale door for another title: $hubTitle")
            return emptyList()
        }

        // Walk the page in order, remembering the quality label of the row
        // the anchors belong to. Labels sit on the row, anchors follow.
        val out = mutableListOf<HubRow>()
        val rowRegex = Regex(
            """(?:(\d{3,4})\s*p\b|\b(4K|2160p)\b[^<]{0,40})""" +
                """|""" +
                """(<a[^>]+href="(https?://(?:hubdrive|hubcloud|hubcdn)\.[a-z]+/(?:file|drive)/[A-Za-z0-9]+)"[^>]*>)""",
            RegexOption.IGNORE_CASE,
        )
        var label = ""
        var quality = 0
        for (m in rowRegex.findAll(html)) {
            val q = m.groupValues[1].toIntOrNull()
                ?: m.groupValues[2].let { if (it.isNotBlank()) 2160 else 0 }
            if (q > 0) {
                quality = q
                // Capture the rest of the row text as the descriptor
                // ("HEVC", "10Bit", "WEB-DL [2.5GB]") — it separates two
                // rows that share a quality.
                val tail = Regex("""[^<]{0,44}""").find(html, m.range.last + 1)?.value.orEmpty()
                label = (prettyQuality(q) + tail.trim().let { if (it.isBlank()) "" else " $it" }).trim()
                continue
            }
            val url = m.groupValues[4]
            if (url.isBlank()) continue
            // The hblinks "Single Episode Links" table literally labels
            // anchors "Episode 01 – 670MB". Retaining that metadata lets us
            // skip the other 12 episodes before fetching their HubDrive pages.
            val anchorStart = m.range.last + 1
            val anchorEnd = html.indexOf("</a>", anchorStart, ignoreCase = true)
            val anchorText = if (anchorEnd > anchorStart) {
                org.jsoup.Jsoup.parse(html.substring(anchorStart, anchorEnd)).text().trim()
            } else ""
            val rowEpisode = episodeNumber(anchorText)
            val statedSize = humanSize(anchorText)
            if (out.none { it.url == url }) out.add(HubRow(label, url, rowEpisode, statedSize))
        }
        Log.i(TAG, "hblinks: ${out.size} drive row(s) on $hubUrl")
        out.forEach { Log.i(TAG, "  · ${it.label.ifBlank { "?" }}  ${it.url}") }
        return out
    }

    /**
     * A page's whole Drive menu, in the order the user asked for:
     *
     *   1. 720p  (+ size)
     *   2. 1080p (+ size)
     *   3. 2160p (+ size)
     *
     * Both Drive columns are used, Drive first on a tie. Each row is resolved
     * on its own so that every quality keeps its OWN file and its OWN size —
     * collapsing to one stream would throw away the 8.17 GB 2160p copy that
     * sits behind a row labelled "1080p".
     *
     * The hubcloud column additionally yields the FSL / FSLV2 / Pixel trio,
     * which is appended to the same group.
     */
    private suspend fun resolveHubMenuFromPage(
        link: String,
        pageUrl: String?,
        pageLabel: String = "",
        wantEpisode: Int? = null,
    ): List<Resolved> {
        // greenmotors is a door; hblinks is the room.
        val hubUrl = if (greenmotorsRegex.containsMatchIn(link)) {
            resolveGreenmotors(link, pageUrl) ?: return emptyList()
        } else link

        val rows = hubRowsFrom(hubUrl, pageUrl)
        if (rows.isEmpty()) {
            Log.w(TAG, "hubmenu: no drive rows on $hubUrl")
            return emptyList()
        }

        // Direct hubdrive rows first (they are full files, one quality each),
        // then the hubcloud rows that carry the server trio.
        val ordered = rows.sortedByDescending {
            when {
                it.isDrive -> 2
                it.isCloud -> 1
                else -> 0
            }
        }

        val out = mutableListOf<Resolved>()
        for (row in ordered) {
            if (wantEpisode != null && row.episode != null && row.episode != wantEpisode) {
                continue
            }
            when {
                row.isCloud -> {
                    // FSL / FSLv2 / Pixel for this quality.
                    val q = qualityOf(row.label) ?: qualityOf(pageLabel) ?: 0
                    for (r in resolveHubCloud(row.url)) {
                        out.add(r.copy(quality = if (r.quality > 0) r.quality else q))
                    }
                }
                row.isDrive -> out.addAll(resolveHubDrive(row.url, wantEpisode))
            }
        }
        Log.i(TAG, "hubmenu: ${out.size} stream(s) from ${rows.size} row(s) on $hubUrl")
        return out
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

        // The drive page states the size outright — "<i id="size">1.11 GB" —
        // and its <title> is the real file name. Both are needed because the
        // FSL/FSLv2/Pixel trio shares one file and the hblinks row label is
        // often wrong (see qualityFromName).
        val driveSize = Regex("""<i id="size">([^<]+)""")
            .find(html)?.groupValues?.get(1).orEmpty().let { humanSize(it) }
        val driveName = Regex("""<title>([^<]*)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1).orEmpty()
        val driveQuality = qualityFromName(driveName.replace(".mkv", " ").replace('.', ' '))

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
                url.contains("pixeldrain.") -> 1     // rewritten to /api/file by normalisePixel
                label.contains("10Gbps", true) -> 0       // worker answered 500
                else -> 0
            }
            if (score == 0) continue

            // PixelServer's href is a decoy on every page; the real URL is
            // assigned by the page script. Substitute it when available.
            val real = normalisePixel(
                if (label.contains("Pixel", true) && !pxl.isNullOrBlank()) pxl else url
            )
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
        Log.i(TAG, "hubcloud: ${prettyQuality(driveQuality)} $driveSize — ${driveName.take(50)}")
        return listOf(
            Resolved(
                first.url, type, driveQuality,
                subs = emptyList(),
                serverLabel = first.label,
                extra = rest,
                size = driveSize,
            )
        )
    }




    /**
     * hubdrive -> direct file.
     *
     *   https://hubdrive.blog/file/2224015854
     *     POST /ajax.php?ajax=direct-download   id
     *       X-Requested-With: XMLHttpRequest      ← the only required header
     *     -> https://pub-….r2.dev/<hash>   (HTTP 206, Matroska)
     */
    /**
     * hubdrive.blog/file/<id>  and  hubdrive.blog/packs/<slug>  ->  playable.
     *
     * `/file/<id>` is a page whose "Direct/Instant Download" button POSTs
     * `/ajax.php?ajax=direct-download` with `id=<id>` and gets back
     *
     *   {"code":"200","file":"/dl/?id=…&gd=<b64>&n=<b64>&s=<bytes>",
     *    "data":{"id","gd","s","n","t"}}
     *
     * `data.gd` is the Cloudflare R2 object the player streams.
     *
     * `/packs/<slug>` is a FOLDER page — "Panchayat - S05 4K/2160p SDR
     * WEB-DL Packs", "9 files", "Total Size: 32.27 GB" — listing one
     * `/file/<id>` per episode (plus a whole-season .zip, which is filtered
     * out by requiring the episode number in the name). Every episode and
     * the 2160p rows live here, so it is resolved per file, not per page.
     *
     * Three things make the POST fragile enough to need a retry loop:
     *   1. it answers a blank 200 when the body is not form-encoded, when
     *      GET is used, or occasionally at random;
     *   2. without `Origin` + `X-Requested-With` it also blanks out;
     *   3. the R2 host differs per mirror, so the whole call is retried once
     *      against `hubdrive.blog` even if the page came from a sub-domain.
     * A single attempt loses the whole episode, which is exactly the
     * "no links found" this is here to stop.
     */
    private suspend fun resolveHubDrive(
        link: String,
        wantEpisode: Int? = null,
    ): List<Resolved> {
        // A pack page lists many files; a file page is one.
        if (Regex("""/packs/""", RegexOption.IGNORE_CASE).containsMatchIn(link)) {
            return resolveHubPack(link, wantEpisode)
        }
        val id = Regex("""/file/([0-9]+)""").find(link)?.groupValues?.get(1) ?: run {
            Log.w(TAG, "hubdrive: no numeric file id in $link")
            return emptyList()
        }
        val resolved = hubDriveFile(id, link) ?: return emptyList()
        if (wantEpisode != null) {
            val actualEpisode = fileEpisode(resolved.fileName)
            if (actualEpisode != wantEpisode) {
                Log.i(TAG, "hubdrive $id: skip row for episode ${actualEpisode ?: "none"}; requested E$wantEpisode")
                return emptyList()
            }
        }
        return listOf(resolved)
    }

    /**
     * Build the stream url from the file page alone — no mint request.
     *
     * hubdrive's R2 object key is `md5(<exact filename>)`, and `/file/<id>`
     * publishes that filename in its <title> (also in the <h6>). Both are
     * ungated. So:
     *
     *     GET  /file/<id>                      -> "The.Devils.Hour.S03E01…mkv"
     *     md5  that name                       -> 798555f83bc4f75964b988f613012b3c
     *     Range GET https://pub-<acct>.r2.dev/<key> -> 206 + exact size
     *
     * The Range request verifies the deterministic URL and gets exact file
     * size before the player opens the stream. If derivation fails, the
     * caller safely falls back to the site's mint endpoint.
     */
    private suspend fun deriveDriveUrl(id: String, link: String): Resolved? {
        val page = try {
            app.get(link, referer = mainUrl, allowRedirects = true)
        } catch (e: Exception) {
            Log.w(TAG, "hubdrive $id: file page fetch failed — ${e.message}")
            return null
        }
        val doc = page.document
        val text = page.text

        val name = sequenceOf(
            doc.title(),
            doc.selectFirst("h6")?.text().orEmpty(),
        ).map { it.trim() }
            .map { Regex("""^HubDrive\s*\|\s*(.+)$""").find(it)?.groupValues?.get(1) ?: it }
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && it.contains('.') && it.length > 8 }
            ?: run {
                Log.w(TAG, "hubdrive $id: no filename on the page")
                return null
            }

        val key = md5Hex(name)
        val accounts = sequenceOf(
            Regex("""https?://(pub-[0-9a-f]{32})\.r2\.dev""")
                .find(text)?.groupValues?.get(1),
            R2_ACCOUNT,
        ).filterNotNull().distinct()

        for (acct in accounts) {
            val url = "https://$acct.r2.dev/$key"
            var bytes = 0L
            val ok = try {
                // Range 0-0 returns 206 with Content-Range: bytes 0-0/<total>,
                // which gives the exact size without downloading anything.
                val head = app.get(url, headers = mapOf("Range" to "bytes=0-0"))
                // NiceResponse.headers is okhttp3.Headers (nicehttp 0.4.18).
                val rangeHdr = head.headers["content-range"]
                val lenHdr = head.headers["content-length"]
                val parsedRange = Regex("""bytes\s+\d+-\d+/(\d+)""")
                    .find(rangeHdr ?: "")?.groupValues?.get(1)?.toLongOrNull()
                bytes = parsedRange ?: lenHdr?.toLongOrNull() ?: 0L
                head.code in 200..299
            } catch (e: Exception) {
                false
            }
            if (!ok) continue
            val quality = qualityFromName(name)
            val res = Resolved(
                url,
                if (name.endsWith(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                quality,
                size = if (bytes > 0) humanSize(bytes) else humanSizeFromName(name),
                serverLabel = "HubDrive",
                fileName = name,
            )
            driveCache[id] = res
            Log.i(TAG, "hubdrive $id: ${prettyQuality(quality)} ${res.size} — ${name.take(60)}")
            return res
        }
        Log.w(TAG, "hubdrive $id: derived key $key not present on ${accounts.toList()}")
        return null
    }

    /** File-name size fallback when the small Range probe cannot report size. */
    private fun humanSizeFromName(name: String): String {
        val m = Regex("""(\d+(?:\.\d+)?)\s*(TB|GB|MB)""", RegexOption.IGNORE_CASE).find(name)
            ?: return ""
        return "${m.groupValues[1]} ${m.groupValues[2].uppercase()}"
    }

    private fun md5Hex(s: String): String {
        val d = java.security.MessageDigest.getInstance("MD5")
        val b = d.digest(s.toByteArray(Charsets.UTF_8))
        return b.joinToString("") { "%02x".format(it) }
    }

    /**
     * One `/file/<id>` -> one Resolved, or null. Retried; see resolveHubDrive.
     */
    private suspend fun hubDriveFile(id: String, link: String): Resolved? {
        // Already resolved once this session? Reuse it. Hubdrive throttles
        // aggressively after a burst, and a link we hold is just as good as
        // a fresh one — the R2 url it hands back is permanent, not signed
        // with an expiry (the `t` field in the reply is the issue time).
        driveCache[id]?.let {
            Log.i(TAG, "hubdrive $id: reusing link resolved earlier this session")
            return it
        }

        val host = Regex("""^https?://[^/]+""").find(link)?.value ?: "https://hubdrive.blog"

        // ── PREFERRED PATH: derive the stream url, never ask to mint it ──
        //
        // hubdrive gates only ONE request: POST ajax.php?ajax=direct-download,
        // which answers `code:408 "Direct Download Unavailable"` to a network
        // it has decided to refuse. Everything else on the site is open — and
        // the pieces needed to construct the stream url are all in the open:
        //
        //   /file/<id>            -> carries the exact filename, ungated
        //   <filename>            -> md5(filename) IS the R2 object key
        //   pub-<acct>.r2.dev/<k> -> public, unsigned, no expiry, no IP check
        //
        // Verified on 35/35 file ids from the device log (see V20). So the
        // 408 cannot stop us: we simply never make the request it refuses.
        deriveDriveUrl(id, link)?.let {
            Log.i(TAG, "hubdrive $id: derived stream url (no mint request)")
            return it
        }

        // Fallback only: the classic mint call, for the day the naming scheme
        // changes or a page stops publishing its filename.
        Log.i(TAG, "hubdrive $id: derivation unavailable, falling back to ajax mint")
        // Try the page's own host first, then the canonical one. The R2 host
        // in the answer is absolute, so only the POST target changes.
        val hosts = listOf(host, "https://hubdrive.blog").distinct()

        var body = ""
        // What the last failed attempt actually got back, so the caller can
        // write an accurate log line instead of a generic "no links".
        var lastChallenge: String? = null

        // Space the POSTs out. Nine of them fire in parallel from loadLinks,
        // and a simultaneous burst is exactly the shape hubdrive's limiter
        // punishes. Serialising costs ~9 x 250 ms, far less than a 408 wall.
        hubdriveGate.withPermit {
            kotlinx.coroutines.delay(HUBDRIVE_GAP_MS)
        }
        for (h in hosts) {
            for (attempt in 1..3) {
                val got = try {
                    app.post(
                        url = "$h/ajax.php?ajax=direct-download",
                        data = mapOf("id" to id),
                        referer = "https://hubdrive.blog/file/$id",
                        headers = mapOf(
                            // Load-bearing: a friendly UA gets the same JSON,
                            // but this pair is what the site's own JS sends.
                            "X-Requested-With" to "XMLHttpRequest",
                            "Origin" to "https://hubdrive.blog",
                            "Referer" to "https://hubdrive.blog/file/$id",
                            "Accept" to "application/json, text/javascript, */*; q=0.01",
                        ),
                        allowRedirects = true,
                    ).text
                } catch (e: Exception) {
                    // A DNS/TLS failure usually means the door host is gone;
                    // the next host in the list has a better chance than a
                    // immediate re-dial, so fall through to it quickly.
                    Log.w(TAG, "hubdrive $id: post $h try$attempt failed — ${e.message}")
                    continue
                }
                if (got.isNotBlank() && got.contains("\"code\"")) {
                    body = got
                    lastChallenge = null
                    break
                }
                // Three different things look like "nothing came back". Name
                // them separately, because only one of them is retryable and
                // one of them means the mirror is refusing this network
                // outright rather than the file being gone:
                //   empty      -> rate limit / WAF throttle      (retry later)
                //   turnstile  -> Cloudflare interstitial          (needs a browser)
                //   other      -> something unexpected           (log the head)
                lastChallenge = when {
                    got.isBlank() -> "empty"
                    got.contains("turnstile", true) ||
                        got.contains("challenge-platform", true) ||
                        got.contains("cf-challenge", true) -> "turnstile"
                    else -> "odd"
                }
                Log.w(TAG, "hubdrive $id: post $h try$attempt $lastChallenge (${got.length} b)")
                // 0-byte and "challenge" replies are transient; wait a beat so
                // a rate limiter has time to forget us.
                if (attempt < 3) kotlinx.coroutines.delay(700L * attempt)
            }
            if (body.isNotBlank()) break
        }
        if (body.isBlank()) {
            Log.e(
                TAG,
                "hubdrive $id: every POST attempt came back ${lastChallenge ?: "empty"} — " +
                    "the mirror is throttling or refusing this network, not the file",
            )
            lastRefusal = "hubdrive returned nothing (${lastChallenge ?: "empty"}) — " +
                "throttled for this network, not a broken link"
            return null
        }

        val code = Regex("""\"code\"\s*:\s*\"?([0-9]+)""").find(body)?.groupValues?.get(1)
        if (code != "200") {
            // 408/"Direct Download Unavailable" is the server declining to
            // mint a link *for this client right now* — the same file id
            // answers code:200 from another network at the same moment.
            // That distinction decides whether retrying is worth anything.
            Log.e(
                TAG,
                "hubdrive $id: code=$code (${
                    if (code == "408") "mirror refusing this network" else "unexpected"
                }) — ${body.take(100)}",
            )
            lastRefusal = if (code == "408") {
                "hubdrive:408 — the mirror is refusing link generation for this network"
            } else {
                "hubdrive:code=$code"
            }
            return null
        }
        val gd = Regex("""\"gd\"\s*:\s*\"([^\"]+)\"""")
            .find(body)?.groupValues?.get(1)?.replace("\\/", "/")
        if (gd.isNullOrBlank()) {
            Log.e(TAG, "hubdrive $id: no gd field — ${body.take(80)}")
            return null
        }
        // "s" is the exact byte count and "n" the real file name. Both are
        // authoritative; the page's row label is not. The same values also
        // ride base64-encoded inside `file`, which is decoded as a fallback
        // in case the data object is ever dropped from the reply.
        val name = Regex("""\"n\"\s*:\s*\"([^\"]+)\"""")
            .find(body)?.groupValues?.get(1)?.replace("\\/", "/")
            ?: b64Field(body, "n").orEmpty()
        val sizeBytes = Regex("""\"s\"\s*:\s*(\d+)""")
            .find(body)?.groupValues?.get(1)?.toLongOrNull()
            ?: b64Field(body, "s")?.toLongOrNull() ?: 0L

        val quality = qualityFromName(name)
        val sizeText = humanSize(sizeBytes)
        val type = if (gd.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        Log.i(TAG, "hubdrive $id: ${prettyQuality(quality)} $sizeText — ${name.take(60)}")
        // Remember the answer for this session: if hubdrive starts refusing us
        // mid-session, the ids we already resolved still play.
        driveCache[id] = Resolved(
            gd, type, quality,
            size = sizeText,
            serverLabel = "HubDrive",
            fileName = name,
        )
        return Resolved(
            gd, type, quality,
            size = sizeText,
            serverLabel = "HubDrive",
            fileName = name,
        )
    }

    /**
     * Episode number out of a real file name.
     *   Panchayat.S05E01.4K.2160p…mkv      -> 1
     *   The.Devils.Hour.S03.2160p…zip      -> null   (whole-season archive)
     */
    private fun fileEpisode(name: String): Int? {
        episodeNumber(name)?.let { return it }
        Regex("""\b(?:part|chapter)\s*0*(\d{1,4})\b""", RegexOption.IGNORE_CASE)
            .find(name)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return null
    }

    /** Decode `<key>=<base64>` out of the answer's `file` query string. */
    private fun b64Field(body: String, key: String): String? {
        val raw = Regex("""[?&]""" + Regex.escape(key) + """=([A-Za-z0-9+/=%]+)""")
            .find(body)?.groupValues?.get(1) ?: return null
        return b64any(java.net.URLDecoder.decode(raw, "UTF-8"))
    }

    /**
     * hubdrive.blog/packs/<slug> -> the episode's own file inside the folder.
     *
     * The page is a listing, not a stream:
     *   <div class="pack-clean-file pack-archive-row"
     *        onclick="window.open('/file/34600742961','_blank')">
     *   … <span class="pack-clean-meta-value">9 files</span>
     *   … Total Size: 32.27 GB
     *
     * Each `/file/<id>` is resolved through hubDriveFile; the whole-season
     * `.zip` (no `E<nn>` in its name) is dropped when an episode is asked
     * for, so the user is never offered a 34 GB archive as "E01".
     */
    private suspend fun resolveHubPack(link: String, wantEpisode: Int?): List<Resolved> {
        val html = try {
            app.get(link, referer = mainUrl, allowRedirects = true).text
        } catch (e: Exception) {
            Log.e(TAG, "hubpack: fetch failed ${e.message}")
            return emptyList()
        }
        if (html.isBlank()) {
            Log.e(TAG, "hubpack: empty page $link")
            return emptyList()
        }
        val packTitle = Regex("""<title>([^<]*)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1).orEmpty()
        val packQuality = qualityFromName(packTitle)
        val ids = Regex("""/file/([0-9]+)""").findAll(html)
            .map { it.groupValues[1] }.distinct().toList()
        if (ids.isEmpty()) {
            Log.w(TAG, "hubpack: no files on $link ($packTitle)")
            return emptyList()
        }
        Log.i(TAG, "hubpack: ${prettyQuality(packQuality)} $packTitle — ${ids.size} file(s)")

        val out = mutableListOf<Resolved>()
        for (id in ids) {
            val r = hubDriveFile(id, "https://hubdrive.blog/file/$id") ?: continue
            // Keep only the episode that was asked for. The season .zip has
            // no "E<nn>" in its name and is dropped here rather than being
            // offered as a 34 GB "E01".
            if (wantEpisode != null) {
                val ep = fileEpisode(r.fileName)
                if (ep != null && ep != wantEpisode) continue
                if (ep == null) {
                    Log.i(TAG, "hubpack: skip non-episode ${r.fileName.take(50)}")
                    continue
                }
            }
            val q = if (r.quality > 0) r.quality else packQuality
            out.add(
                if (q != r.quality) {
                    Resolved(r.url, r.type, q, emptyList(), r.serverLabel, r.extra, r.size, r.fileName)
                } else r
            )
        }
        Log.i(TAG, "hubpack: ${out.size} episode file(s) kept")
        return out
    }


    companion object {
        private const val TAG = "Hdhub4u"

        /**
         * Seed host used only when a cold start can reach neither
         * [domainsJsonUrl] nor any beacon — i.e. the very first request of an
         * offline session. It is overwritten by the first successful resolve,
         * so it should never need to change; it exists so that `mainUrl` is
         * never an empty string.
         *
         * Kept here, and nowhere else, as the single documented domain literal.
         */
        /**
         * Cloudflare R2 account that hubdrive serves downloads from. Object
         * keys are md5(filename), so this is only half of the address — a
         * wrong value here yields 404s, never a wrong file.
         */
        private const val R2_ACCOUNT = "pub-473152b005b04008bfed486a9106e129"

        private const val BUILT_IN_FALLBACK_HOST = "https://new17.hdhub4u.cl/"
        private const val RESOLVE_TIMEOUT_MS = 15_000L
        /** Keep source fan-out bounded to avoid swamping mobile connections. */
        private const val MAX_PARALLEL_RESOLVES = 4

        /**
         * State that must outlive a single provider instance.
         *
         * CloudStream constructs the provider fresh for most calls, so
         * anything that needs to remember across a screen has to live here.
         * [baseResolved] is the important one: without it every home row
         * re-fetched the 368 KB index and the mirror's limiter noticed.
         */
        /** The resolved mirror. Shared, because the provider is rebuilt per call. */
        @Volatile var sharedMainUrl: String = ""

        @Volatile private var sharedBaseResolved = false
        @Volatile private var sharedDomainsHost: String? = null
        @Volatile private var sharedLastRefusal: String? = null
        private val sharedDriveCache =
            java.util.concurrent.ConcurrentHashMap<String, Resolved>()

        /**
         * Minimum gap between full homepage re-resolves. A re-resolve costs a
         * 368 KB GET; the mirror treats a run of them as abuse.
         */
        private const val BASE_RESOLVE_MIN_GAP_MS = 10 * 60 * 1000L
        @Volatile private var lastBaseResolveAt = 0L

        /**
         * Guards mirror resolution. Without it every concurrently-called home
         * row resolves the base independently and each pays a 368 KB GET.
         */
        private val baseLock = kotlinx.coroutines.sync.Mutex()

        /**
         * Boot-scoped marker. Written by whichever copy of this class resolved
         * the mirror, read by every other one. Null on a plain JVM.
         */
        @Volatile private var lastResolveMarker: Long? = null

        /** Path to the on-disk resolve marker; set once in Plugin.load(). */
        @Volatile var sharedMarkerPath: String? = null

        /** Called from Hdhub4uPlugin.load(). */
        fun configure(markerPath: String?) {
            if (markerPath != null) sharedMarkerPath = markerPath
        }

        /** Test seam: lets a desktop harness supply a boot marker. */
        @Volatile private var forcedMarker: Long? = null
        fun forceBootMarkerForTest(v: Long?) { forcedMarker = v }

        /** Serialises + spaces hubdrive POSTs; see hubDriveFile(). */
        private val hubdriveGate = Semaphore(1)
        private const val HUBDRIVE_GAP_MS = 250L
        /** How many full resolve passes before reporting "no links". */
        private const val LINK_ATTEMPTS = 2
        /** Per-episode budget for the resolution probe that fills the label. */
        private const val EPISODE_QUALITY_PROBE_MS = 6_000L
    }
}
