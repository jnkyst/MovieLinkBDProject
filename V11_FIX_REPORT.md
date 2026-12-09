# HDHub4u v11 — "No links found" self-healing fix

**Date:** 2026-12-09  
**Plugin:** HDHub4u `.cs3` — version **11** (was 10)  
**Files:** `install/Hdhub4u.cs3` (648,950 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## What was wrong

Both posts you reported —

* `the-devils-hour-season-3-hindi-webrip-all-episodes`
* `panchayat-season-5-hindi-webrip-all-episodes`

— were re-tested straight against the live site and **they work**. The page
serves fine, the `hubdrive` POST returns `200` with an r2.dev link, and the
file downloads on every user agent I tried (desktop Chrome, Android Chrome,
Dalvik, okhttp, and no UA at all). There is no site-side breakage.

That means the copy of the plugin on your device was handing back an **empty
result from one bad pass**. Two things can do that, both transient:

1. `hubdrive` occasionally answers **200 with an empty body** instead of the
   JSON — a rate-limiter, not an error. v10 only retried twice.
2. The mirror host rotates (`hdhub4u.hot` → `.ms` → `.cl`). If the host the
   plugin resolved at first contact has moved, every episode candidate on the
   page fails at once, and the old code had no second attempt.

The old code answered "no links found" on the first empty pass. That is the
bug.

## What v11 changes

1. **Full retry passes.** `loadLinks` now makes up to **3 complete passes**.
   Before each retry it force-refreshes the mirror base and **re-reads the
   post page**, so a moved host or a stale page is picked up instead of
   re-used. Links are emitted in 720p → 1080p → 2160p order on the pass that
   succeeds; the first pass still runs exactly as before, so nothing gets
   slower when the network is healthy.
2. **`hubdrive` attempts 2 → 3** with a `700 ms × attempt` backoff between
   blank replies, so a rate limiter has a moment to forget us.
3. **Bounded worst case.** A completely dead page gives up in **~2.9 s**
   rather than hanging; verified in a standalone harness.

Nothing else changed. Still **Drive / hubdrive links only** — no
hdstream4u, hdplay4u or vidaraa. Every entry still carries quality **and**
file size, sourced from the filename. Order is still 720p → 1080p → 2160p.
`load()` still makes no probing requests.

## Verification (live, this build)

| Check | Result |
|---|---|
| The Devil's Hour S03 E01–E05 | **6/6 links each** |
| Panchayat S05 E01–E08 | **6/6 links each** |
| 5 movies (418, Daayra, Dalimb, Evil Hunter, April X) | 8–16 links each |
| 4 other series (Dhindora S2, Blade Runner 2099, Bigg Boss S20, Dexter Res. S2) | 4–10 links each |
| Forced-failure simulation (first pass poisoned) | recovers on retry ✓ |
| Dead page worst case | gives up in 2,856 ms ✓ |

Sample output, Devil's Hour S3 E01:

```
720p   · 549.1 MB
720p   · 2.16 GB
1080p  · 1.20 GB
1080p  · 5.03 GB
1080p  · 17.89 GB
4K     · 34.07 GB
```

## Why the version number changed

CloudStream will not re-fetch a plugin whose version equals what you already
have, even if the file bytes differ. Bumping to **11** is what guarantees your
device actually picks this up.

## How to install

1. In CloudStream, remove the old **HDHub4u** plugin entry (long-press →
   remove). This avoids the cached copy winning.
2. Settings → Extensions → Add repository
   `https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/main/plugins.json`
   — or just refresh your existing repo.
3. Install **HDHub4u v11**. The version shown must read **11**.
4. **Restart CloudStream** (fully close it, not just back).
5. Open either post again.

If it still says *No links found*, restart once more after clearing the app
cache — that clears the old dex from memory.

## Build provenance

* `Hdhub4u.kt` sha256 `568fe148bd2f55f8679f73f028a0da40a34780bf50800f402def10bfdcd0d87d`
* dex 2,106,896 B (DEX 035), 1,064 classes; manifest `version: 11`
* `.cs3` 648,950 B, sha256 `792ffc018e50e8d17044585c83d700a185b9318d04577bea30973af2786ea143`
* Verified symbols: `refetchSources`, `LINK_ATTEMPTS`, `ensureBase`, `hubDriveFile`
* Verified absent: `hdstream4u`, `resolveHdStream`, `probeHlsQuality`
