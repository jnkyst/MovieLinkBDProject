# HDHub4u v12 — `mainUrl` now comes from domains.json

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **12** (was 11)
**Files:** `install/Hdhub4u.cs3` (649,466 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## What you asked for

> Remove the value from `mainUrl=https://hdhub4u.hot/`
> … follow `domains.json` → `"HDHUB4u": "https://new17.hdhub4u.cl"`
> Add this to the mainUrl value fetched from the GitHub repo domains.json

Done. All three parts.

## 1. The hard-coded value is gone

```kotlin
// v11
private val anchorUrl = "https://hdhub4u.hot/"
override var mainUrl = anchorUrl

// v12
override var mainUrl = ""
```

`mainUrl` now starts **empty** and is filled in at runtime. `hdhub4u.hot`
appears in the compiled dex **zero times** (verified: `grep -c` → 0).
It was never a catalogue anyway — a landing page with an SEO blurb and a
"View Full Site" button — so probing it as a base always failed and cost one
wasted round trip per cold start.

## 2. The domain is read from your repo

```kotlin
private val domainsJsonUrl =
    "https://raw.githubusercontent.com/phisher98/Utils/main/domains.json"
private val domainsJsonKey = "HDHUB4u"
```

`fromDomainsJson()` fetches that file, finds the `"HDHUB4u"` key and returns
its value. Parsed with a regex, not `org.json`, for the same reason the
Typesense reply is: `org.json` is not on the CloudStream plugin compile
classpath.

Live output from the built plugin:

```
I/Hdhub4u: domains.json: HDHUB4u -> https://new17.hdhub4u.cl
I/Hdhub4u: resolveBase: accepted https://new17.hdhub4u.cl/ (367937 b, catalogue)
I/Hdhub4u: ensureBase:  -> https://new17.hdhub4u.cl/
```

That is the **whole** resolution on a healthy start — no beacon call, no
splash probe, one request.

## 3. Resolution order

| # | Source | Role |
|---|---|---|
| 1 | `phisher98/Utils/main/domains.json` → `HDHUB4u` | **Authoritative.** One request. |
| 2 | `h4.suncdn.org/host/` (+2 mirrors) | Fallback if GitHub is unreachable |
| 3 | Brand splash "View Full Site" | Fallback if both above fail |
| 4 | Last resolved value | Offline cold start |

Every candidate must pass `isCatalogue()` — `<figure>` cards and
`.page-title` — before it can become `mainUrl`. Brand landing pages are
rejected by that test by design, so they can lead *to* a base but never
*become* one.

The `hdhub4u.hot` entry was also dropped from the hop list, leaving `.ms`
first (the host the splash pages actually link to).

## Verification

| Check | Result |
|---|---|
| `mainUrl` tracks domains.json | **PASS** — reads `https://new17.hdhub4u.cl`, uses `https://new17.hdhub4u.cl/` |
| Upstream rotation picked up from file alone | **PASS** |
| Missing key → falls through to beacons | **PASS** |
| Tolerant of spaces / trailing slash | **PASS** |
| GitHub unreachable → beacon resolves | **PASS** (`registry … -> https://new17.hdhub4u.cl/`) |
| The Devil's Hour S03 E01–E05 | **6/6 links each** |
| Panchayat S05 E01–E08 | **6/6 links each** |
| 5 movies | 8–17 links each |
| 4 other series | 4–10 links each |
| **Total** | **22/22 passed, 0 failed** |

Nothing else changed. Still Drive/hubdrive links only, quality **and** size on
every entry, 720p → 1080p → 2160p, `load()` makes no probing requests.

## What happens when the domain rotates next time

Nothing. Upstream edits `domains.json`, your plugin reads the new value on the
next cold start. **No code change, no rebuild, no reinstall.**

The one domain literal left in source is `BUILT_IN_FALLBACK_HOST` — used only
if a cold start reaches neither GitHub nor any beacon. It is overwritten by the
first successful resolve.

## Build provenance

* `Hdhub4u.kt` sha256 `cf769707830df092859123156f765a0f080c79e7615dfa5af2ede2653d5d0d43`
* dex 2,109,420 B (DEX 035, checksum valid), 1,065 classes
* `.cs3` 649,466 B, sha256 `2f666ee39ddbed45c77363a8383400cfd9b9770bde1f65be1573cc29eaa2bd82`
* `hdhub4u.hot` literal in dex: **0**
* Symbols verified: `fromDomainsJson`, `domainsJsonKey`, `cachedDomainsHost`, `lastKnownGood`, `BUILT_IN_FALLBACK_HOST`, `refererFor`

## Installing

1. Remove the old **HDHub4u** entry in CloudStream.
2. Refresh your repository (or re-add
   `https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/main/plugins.json`).
3. Install **HDHub4u v12** — version must read **12**.
4. Fully close and restart CloudStream.

`v12` is a fresh version number so CloudStream cannot dedupe it against the
copy already on the device.
