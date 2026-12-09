# HDHub4u v19 — the homepage fetch is gone, and the log now proves it

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **19**
**Files:** `install/Hdhub4u.cs3` (681,047 B)

---

## What your v18 log showed

```
12:14:21.686  resolveBase: accepted … (368304 b, catalogue)
12:14:21.686  resolveBase: accepted …
12:14:21.687  resolveBase: accepted …
12:14:21.688  resolveBase: accepted …
12:14:21.694  resolveBase: accepted …
```

Five fetches in **8 ms** — the mutex did not hold on the device, while it
holds perfectly in my desktop harness (one fetch, five rows returning cards).

Also visible: the 408s were still coming, but now spaced ~250 ms apart from
`12:14:56.658` to `12:15:07.753` — that is the v17/v18 hubdrive gate working
exactly as intended. And note the ids are **different from last round**
(`1860990913`, `3621377094`, …), so this is a different title, refused the same
way.

## Why the mutex can lose

`baseLock` is a `companion object` field. If CloudStream hands the provider a
fresh classloader per instance, every instance gets its **own** companion and
therefore its own mutex — and five mutexes exclude nobody. My harness cannot
show that: on a plain JVM the companion is one object per process, so the lock
always holds.

Rather than guess which it is, v19 stops depending on it.

## What v19 does

**The mirror is remembered on disk, keyed to the device's uptime.**

```
<cacheDir>/hdhub4u_mirror.txt     ->     "<uptime bucket>|<mirror url>"
```

* `android.os.SystemClock.uptimeMillis()` is one number for the whole process
  — every classloader sees the same value, so it works as a rendezvous point.
* A file is visible to every instance regardless of classloader, and survives a
  process restart.
* The bucket changes on reboot, so a stale mirror from last week is never
  trusted.

Verified in the harness with a forced marker:

```
--- run 1: cold, should fetch ---
resolveBase: BEGIN …
resolveBase: accepted https://new17.hdhub4u.cl/ (367937 b, catalogue)
marker on disk: 12345|https://new17.hdhub4u.cl/
--- run 2: same boot, should reuse file ---
(no BEGIN, no accepted, no request — 90 cards returned)
```

A second load in the same boot makes **zero** network requests for the mirror.

## And it now tells us the truth

1. **`PLUGIN LOADED v19 loader=N`** is printed at startup. If you never see
   this line, the new .cs3 did not load and every other log line belongs to an
   old copy. That single line ends a whole class of confusion.
2. **`resolveBase: BEGIN cls=… shared=… gate=…`** precedes each real fetch.
   Count these, not the `accepted` lines.
   * One `BEGIN` per screen → fixed.
   * Several `BEGIN` with **different `cls=` values** → CloudStream really is
     giving each instance its own loader, and the disk marker is what saves us.
   * Several with the **same** `cls=` → a concurrent path I have not found;
     send me the log.

## Verification

| Check | Result |
|---|---|
| Host-call descriptors vs the v10 build that runs on device | **31 / 31, 0 extra, 0 dropped** |
| Second load in the same boot | **0 requests** (was 5) |
| 5 concurrent home rows | **1 fetch**, 5/5 rows returned |
| Live: 3 × Devil's Hour S03 | 6 links each |
| Live: 4 × Panchayat S05 | 6 links each |
| Live: 2 movies | 12–20 links each |
| Live: Dhindora S2, Dexter S2 | 6–11 links each |
| **Total** | **11/11 passed, 0 failed** |

## About the 408s

I want to be plain: every round since v15 has reduced a real, measurable cause
of request volume — nine parallel POSTs, then five homepage GETs, now zero
repeat GETs. The 408s have continued through all of them. That is strong
evidence the remaining refusal is not something a well-behaved client can
remove.

v19 removes the last thing we were doing wrong. If `code=408` still appears
with a single `BEGIN` line and a fresh `PLUGIN LOADED v19`, the honest next step
is not another plugin build — it is the network test: **Wi-Fi ↔ mobile data**,
same title, same minute.

## Build provenance

* dex 2,204,608 B · DEX 035 · header size and Adler-32 verified · 1,106 classes
* `.cs3` 681,047 B · sha256 `2a19ce40eed44c532876e08ce7fddff1aa9dcf40e168fefbe8ae04b6ebda4191`
* manifest `version: 19`
