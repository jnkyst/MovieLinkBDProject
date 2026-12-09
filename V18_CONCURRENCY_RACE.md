# HDHub4u v18 — the last burst, closed

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **18**
**Files:** `install/Hdhub4u.cs3` (678,958 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## v17 was right about the cause, wrong about the fix

Your v17 log:

```
12:00:52.550  resolveBase: accepted … (368304 b, catalogue)
12:00:52.552  resolveBase: accepted … (368304 b, catalogue)
12:00:52.552  resolveBase: accepted … (368304 b, catalogue)
12:00:52.555  resolveBase: accepted … (368304 b, catalogue)
12:00:52.556  resolveBase: accepted … (368304 b, catalogue)
```

Five homepage downloads in **six milliseconds**.

Moving the flag to the companion object was necessary but not sufficient,
and my test was the reason I missed it: I called five provider instances **one
after another**, so each saw the flag the previous one had set. CloudStream
does not do that. It fires every home row **at the same instant**.

That is a classic check-then-act race:

```
coroutine 1: if (baseResolved) …  false
coroutine 2: if (baseResolved) …  false     ← all five read before any writes
coroutine 3: if (baseResolved) …  false
…
coroutine 1: baseResolved = true
```

Reproduced in the harness with five *concurrent* rows: **5 homepage fetches**,
exactly matching your device log.

## v18

`ensureBase` now serialises resolution behind a mutex and **re-checks inside
the lock** — the first caller resolves, the other four wait and return without
a request.

```kotlin
baseLock.withLock {
    if (baseResolved && !force) return
    resolveBaseLocked(force)
}
```

Verified with the same five-concurrent-row harness:

```
homepage fetches: 1        (was 5)
all rows returned cards: 5 (nothing lost)
```

## Where this leaves the 408

| Round | Homepage GETs per screen | hubdrive POSTs per episode |
|---|---|---|
| v16 | 5+ | 9 simultaneous |
| v17 | 5 (race not fixed) | 9, spaced 250 ms |
| **v18** | **1** | 9, spaced 250 ms |

The request volume that plausibly earned the block is now about one index fetch
per session and nine well-spaced POSTs per episode — ordinary reader behaviour.

What I still cannot promise: your log shows the refusal surviving a **fresh
process** (PID 26008 → 26908) on the same network. That is consistent with an
IP-level gate that a clean client cannot argue with. v18 makes sure we are not
the ones provoking it; if 408s persist, the next log will tell us definitively
and the answer is then about the network, not the plugin.

## Verification

| Check | Result |
|---|---|
| Host-call descriptors vs the v10 build that runs on device | **31 / 31, 0 extra, 0 dropped** |
| 5 concurrent home rows → homepage fetches | **5 → 1** |
| 5 concurrent home rows → rows returned | **5 / 5** |
| Live: 3 × Devil's Hour S03 | 6 links each |
| Live: 4 × Panchayat S05 | 6 links each |
| Live: 2 movies | 12–20 links each |
| Live: Dhindora S2, Dexter S2 | 6–11 links each |
| **Total** | **11/11 passed, 0 failed** |

## What to watch in the next log

```
adb logcat -v time Hdhub4u:V '*:S' | grep -E "ROOT CAUSE|code=408|resolveBase: accepted"
```

* `resolveBase: accepted` **once** → the burst is gone. Good.
* It appears twice or more within the same millisecond → tell me; there is a
  second concurrent path I have not found.
* `code=408` with only one homepage fetch → the remaining refusal is theirs.
  At that point the honest test is the network: Wi-Fi ↔ mobile data.

## Build provenance

* dex 2,199,980 B · DEX 035 · header size and Adler-32 verified · 1,106 classes
* `.cs3` 678,958 B · sha256 `61ff84378131aafa3a5e70c878e05c18e445b5d4fae1d3c1cb112b4688a0672b`
* manifest `version: 18`
