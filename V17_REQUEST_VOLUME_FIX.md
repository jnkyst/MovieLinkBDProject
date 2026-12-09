# HDHub4u v17 — the 408s were partly self-inflicted

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **17**
**Files:** `install/Hdhub4u.cs3` (679,107 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## What your second log proved

```
12-09 11:44:30  E/Hdhub4u (26008): hubdrive 27825627027: code=408 …
12-09 11:44:31  E/Hdhub4u (26008): loadLinks: ROOT CAUSE — hubdrive:408 …
12-09 11:45:17  E/Hdhub4u (26908): hubdrive 3489850333: code=408 …
```

Two things in that:

1. **Every 408 had an empty body.** v16's `— ${body.take(100)}` printed nothing
   after the dash, where v15's log had the JSON. The refusal got harder: the
   mirror stopped even explaining itself.
2. **Two different PIDs (26008, 26908).** A brand-new process, 46 seconds later,
   was refused identically. So this is not stale in-memory state — it follows
   the **network**, not the app.

## But look at what the first log showed that I missed

```
11:21:09.188  resolveBase: accepted … (368304 b, catalogue)
11:21:09.191  resolveBase: accepted … (368304 b, catalogue)
11:21:09.192  resolveBase: accepted … (368304 b, catalogue)
11:21:09.193  resolveBase: accepted … (368304 b, catalogue)
11:21:09.193  resolveBase: accepted … (368304 b, catalogue)
```

That is **the entire 368 KB homepage downloaded once per home row**, milliseconds
apart. Then again for the second screen, and again. Each `load()` re-resolved the
mirror too.

Why: the guard was

```kotlin
@Volatile private var baseResolved = false   // instance field
```

CloudStream builds a **fresh provider object for most calls**, so that flag was
`false` every single time. `driveCache` and `lastRefusal` had the same problem —
the session cache added in v16 was being thrown away with each new instance.

So the app was hammering the site: dozens of homepage GETs per session, then
nine parallel `direct-download` POSTs per episode. On a shared Jio IP that is
exactly the traffic shape a limiter is built to punish — and when I reproduced
that volume from my own sandbox (about 40 POSTs in a burst), hubdrive started
returning **0-byte replies to me too**, and kept doing it for several minutes
before silently recovering.

## What v17 changes

1. **All cross-call state moved to the companion object.**
   `baseResolved`, `mainUrl`, `driveCache`, `lastRefusal` — one copy for the
   whole app process instead of one per provider instance.
   Measured: five separate provider instances now produce **one** homepage
   fetch, not five. `mainUrl` also survives, so later instances stop emitting
   `no protocol:` against an empty base.
2. **hubdrive POSTs are serialised and spaced 250 ms apart** behind a
   `Semaphore(1)`, instead of nine firing simultaneously.
3. **The session cache now actually works.** v16's link cache was being reset
   with every new provider object; it is now shared.
4. **Re-resolve is throttled** to at most once per 10 minutes, so a "recovering"
   pass cannot itself become the burst.

## Verification

| Check | Result |
|---|---|
| Host-call descriptors vs the v10 build that runs on device | **31 / 31, 0 extra, 0 dropped** |
| `Semaphore` bundled into the dex? | **no** — resolves from CloudStream's own coroutines |
| Five fresh provider instances → homepage fetches | **5 → 1** |
| Live: 3 × Devil's Hour S03 | 6 links each |
| Live: 4 × Panchayat S05 | 6 links each |
| Live: 3 movies | 8–20 links each |
| Live: Dhindora S2, Blade Runner, Dexter S2 | 6–11 links each |
| **Total** | **13/13 passed, 0 failed** |

## Honest scope

This removes the *self-inflicted* half of the 408 problem. It cannot prove the
other half is gone: hubdrive also refused a clean process on a clean network,
and the refusal survived a restart. If they are gating your Jio range as a
whole, a well-behaved client will still be refused.

What v17 buys you: **the app stops asking for permission to be blocked.** If
the 408s persist after this, it is decisively theirs, and the log will say so on
the first screen rather than the fifth.

## Test order

1. Install v17, force-stop CloudStream, reopen.
2. Open a title you have not opened before, and play one episode.
3. Watch:

       adb logcat -v time Hdhub4u:V '*:S' | grep -E "ROOT CAUSE|code=408|reusing|resolveBase: accepted"

   `resolveBase: accepted` should now appear **once**, not once per row.
4. If `code=408` still shows, switch Wi-Fi ↔ mobile data and repeat step 2.
   That single test separates "our volume" from "their gate".

## Build provenance

* dex 2,200,196 B · DEX 035 · header size and Adler-32 verified · 1,106 classes
* `.cs3` 679,107 B · sha256 `f28dec384daf568a64fd67893121fc7c744e8ce6d1382b2007c062c4a29485b1`
* manifest `version: 17`
