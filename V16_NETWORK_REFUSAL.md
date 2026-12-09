# HDHub4u v16 — what "No links found" actually was

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **16**
**Files:** `install/Hdhub4u.cs3` (678,407 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## The device log settled it

Your logcat shows the plugin loading, running, parsing, and resolving — then:

```
I/Hdhub4u: load: series 'The Devil's Hour (Season 3)' 5/5 eps, S03
I/Hdhub4u: loadLinks: 9 candidate(s): [hubdrive.blog, hubcdn.club]
W/Hdhub4u: hubcdn (hubcdn.club): Cloudflare Turnstile challenge — not resolvable
E/Hdhub4u: hubdrive 2359260248: code=408 —
E/Hdhub4u: {"code":408,"title":"Direct Download Unavailable","file":"We couldn't generate…
… ×  all 9 candidates …
W/Hdhub4u: loadLinks: pass 1 resolved nothing usable
W/Hdhub4u: loadLinks: pass 2 — re-resolving the mirror
… same 408s …
E/Hdhub4u: loadLinks: NO PLAYABLE SOURCE — 9 candidate(s) all failed
I/Hdhub4u: loadLinks: done, found=false
```

So: **no verifier error, no missing class, no missing method.** v15's interface
fix worked. The plugin runs end to end. The site is saying no.

## What `code=408` really is

It is not an HTTP timeout. It arrives in ~600 ms. It is hubdrive declining to
mint a download link for *this client, right now*.

Proof: at the same minute your phone got `408` on all six ids, the **same six
ids answered `code:"200"` with working `.r2.dev` stream URLs** from a different
network. Same endpoint, same request body, same headers:

```
2359260248    code 200
2471195812    code 200
5104640268    code 200
3489850333    code 200
11557786542   code 200
27825627027   code 200
```

So the links are not broken and the files are not gone. The mirror is gating on
**who is asking** — your network, not the file.

Two things point at the same conclusion:

* Your egress is **Jio mobile IPv6** (`2409:40e4:…`). hubdrive has IPv6
  (`2405:200:1607:2820:41::36`) and your log shows the IP-literal dials timing
  out — `failed to connect to hdhub4u.navy … after 10000ms`.
* I reproduced the throttle from my own side after roughly 40 consecutive
  POSTs: replies went from `code:200` to **0 bytes** and stayed empty through
  +60 s. hubdrive stops answering a network that asks too much. A warm-up
  burst on app start (five home rows × 90 cards) plus nine parallel resolve
  POSTs is exactly the shape that trips it.

## What v16 changes

Honesty and durability, not a magic bypass:

1. **Every resolved link is cached for the session**
   (`driveCache`, id → stream). The `.r2.dev` URL hubdrive returns is
   **permanent** — the `t:` field in the reply is the issue time, not an
   expiry, and the `gd` value is a plain unsigned R2 path. So once an id has
   been resolved, a later refusal cannot take it away.
   Measured: repeat load of the same episode **2649 ms → 151 ms**, 6/6 links,
   zero network calls.
2. **The failure is named in logcat.** Empty reply, Turnstile challenge and
   unexpected body used to be one line; they are now three, and a 408 gets:
   `loadLinks: ROOT CAUSE — hubdrive:408 — the mirror is refusing link
   generation for this network`.
3. **No three-pass retry on a refusal.** A 408 cannot clear inside six
   seconds; retrying just spends the user's time and annoys the throttle
   further. v16 breaks out immediately on 408. Blank replies still retry.

## What this means for you, honestly

If hubdrive is refusing your Jio connection, **no plugin change can fetch a
link it will not hand over.** v16 makes the app fast and precise about it, and
keeps everything it has already resolved, but the 408 itself is theirs.

Three things that actually move it, in order of how likely they are to work:

1. **Switch networks once.** Turn Wi-Fi off and retry on mobile data, or the
   reverse. If the 408 clears, it was per-network and the new network is
   clean. This is the single highest-value test — it takes ten seconds.
2. **Use the cached links.** Any episode that resolved before the throttle bit
   keeps playing through v16.
3. **Turn on a VPN** for hubdrive only. Not a recommendation, just the
   mechanical fact: their gate is keyed on the address asking.

## Verification

| Check | Result |
|---|---|
| Host-call descriptors vs the v10 build that runs on device | **31 / 31 identical, 0 extra, 0 dropped** |
| NiceHttp `get$default` / `post$default` | unchanged, still identical to the 0.4.18 jar |
| Live: Devil's Hour S03 E01–E05 | 6/6 links each |
| Live: Panchayat S05 E01–E08 | 6/6 links each |
| Live: 4 movies | 8–20 links each |
| Live: Dhindora S2, Blade Runner, Dexter S2 | 4–10 links each |
| **Total** | **20/20 passed, 0 failed** |
| Session cache | 2649 ms → **151 ms**, 6/6 links, 0 requests |

## Build provenance

* dex 2,197,764 B · DEX 035 · header size and Adler-32 verified · 1,106 classes
* `.cs3` 678,407 B · sha256 `44b0218716b893d0254384e22c025138eebc6280f08ee5cd67b2b65b4cc213c8`
* manifest `version: 16`

## Installing

1. Remove the old **HDHub4u** entry.
2. Refresh the repository, or re-add
   `https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/main/plugins.json`.
3. Install **HDHub4u v16** — the version must read **16**.
4. Fully close and restart CloudStream.

Then, in order:

1. Open a title **once** while the network is working, and play it. That fills
   the cache for those ids.
2. If you then see "No links found" again, run:

       adb logcat -v time Hdhub4u:V '*:S' | grep -E "ROOT CAUSE|code=408|reusing"

   `reusing` means the cache is carrying you. `ROOT CAUSE … 408` means
   hubdrive is still refusing this network — switch Wi-Fi/data and retry.
