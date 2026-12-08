# HDHub4u v8 — the Hub link path

**Artifact:** `install/Hdhub4u.cs3` · **710,015 B** ·
sha256 `8d345bfbedbac2511ee95c2366ff5214614d410b5339d1e08d199103e706deb5` ·
manifest version **8**

---

## What you asked for

1. Follow the chain: HDHub4u post → `greenmotors.cc/homelander/` → `hblinks.lol/archives/<id>`
2. Inside that hblinks page, follow the drive in this order:
   **1. FSL Server → 2. FSLV2 Server → 3. Pixel Server**
3. Apply the same rule to every movie and series.

All three are now implemented and verified against the live site.

---

## The chain, decoded

Your links were the right map. Here is what each hop actually is:

### Hop 1 — the episode link on the post

Every episode row on an HDHub4u post points at a **greenmotors** door:

```
https://new17.hdhub4u.cl/dark-season-1-hindi-studio-dub-webrip-all-episodes/
   EPiSODE 1  ->  https://greenmotors.club/?id=cUk4cEpVbFU1NW8yUVR1ZVFUM3ph…
```

v7 threw this link away — the comment in the code literally said
*"The greenmotors anchor itself is not resolvable; skip it."*
That was the whole bug. It is the only link that leads to the Hub menu.

### Hop 2 — the greenmotors door

`greenmotors.club/?id=…` answers with a 1,457 B interstitial that sets a
token and then bounces to `greenmotors.cc/homelander/`:

```js
s('o','Y214WE0xWjNZbXRhVUdwMmIxQldObFo2ZFRCeFZVOXRRbmxxYVV0UU9XRndla2w1…',180*1000);
setTimeout(()=>window.location.href='https://greenmotors.cc/homelander/', 2000);
```

The `?id=` value itself is **encrypted server-side** (8 different episodes
produce the same `?id=` prefix and only diverge near the end), so it cannot be
decoded client-side. The token in the response can. It is a four-stage wrap:

```
1  base64decode              -> base64 again
2  base64decode              -> ROT13'd base64
3  ROT13                     -> base64          ("pen" in the page script)
4  base64decode              -> {"w":10,"l":"<door>","o":"<hblinks b64>"}
   then base64decode "o"     -> https://hblinks.lol/archives/123581
```

ROT13 is the whole cipher — the page defines a `String.prototype.pen` that
shifts each ASCII letter by 13.

**Verified for all 8 Dark episodes:**

| Episode | hblinks page |
|---------|--------------|
| EP01 | /archives/**123581** |
| EP02 | /archives/123615 |
| EP03 | /archives/123616 |
| EP04 | /archives/123745 |
| EP05 | /archives/123805 |
| EP06 | /archives/123857 |
| EP07 | /archives/123921 |
| EP08 | /archives/**123937** ← the link you gave |

### Hop 3 — the hblinks page

This is the page that publishes the Hub links. Each quality row has three
columns, and the names map exactly to hosts:

| Column on page | Host | What it is |
|---|---|---|
| **Drive** | `hubdrive.blog/file/<id>` | v7 already resolved this |
| **Instant** | `hubcdn.club/file/<code>` | Cloudflare Turnstile wall — not resolvable |
| **Direct** | `hubcloud.mov/drive/<id>` | **← the Hub menu** |

Dark S01E01 publishes 5 `hubcloud.mov` rows (480p, 720p, 720p, 1080p, 1080p),
9 `hubdrive.blog` rows and 7 `hubcdn.club` rows.

### Hop 4 — the Hub menu

`hubcloud.mov/drive/<id>` carries a *Generate Direct Download Link* button:

```
https://gamerxyt.com/hubcloud.php?host=hubcloud&id=<id>&token=<b64>
```

Fetching that returns the server menu — and it is exactly your three:

```
Download [T3 Server]        (not requested — skipped)
Download [FSLv2 Server]     → c534fe7b….r2.cloudflarestorage.com/hub/Dark.S01E01…
Download [PixelServer : 2]  → pixeldrain.dev/u/zVE4nGL5   (href is a decoy)
Download [FSL Server]       → ea440757….r2.cloudflarestorage.com/hub/4f929844…
Download [Server : 10Gbps]  (worker answered 500 — skipped)
Download [Buzz Server]      (not requested — skipped)
```

The page prints FSLv2 first, but the required order is **FSL → FSLv2 → Pixel**,
so v8 sorts them rather than trusting the page order.

---

## What v8 changes

| Area | v7 | v8 |
|---|---|---|
| greenmotors anchor | discarded | followed (rank **9**, above everything) |
| hblinks page | unknown host | parsed, all `hubcloud.mov` rows collected |
| drive pick | — | highest quality row first |
| server order | FSL > FSLv2 > Pixel (correct, never reachable) | same, now actually reachable |
| Pixel server | decoy href emitted | real `var pxl` URL, rewritten to `/api/file` |
| movies | no Hub menu | every greenmotors link scanned as the movie's Hub menu |

`rank()` is now:

```
hblinks / greenmotors   9
hubdrive                6
hubcloud                5
hdplay4u                4
hdstream                3
vidaraa                 2
hubcdn                  1
greenmotors as a stream 0   (it is a door, not a file)
```

---

## Two traps found and fixed

### 1. PixelServer's href is a decoy

On **every** gamerxyt page the PixelServer anchor's `href` is a *different*
pixeldrain id from the one the page script assigns:

```
href  = https://pixeldrain.dev/u/negn6f      <- decoy, 404
script= var pxl = "https://pixeldrain.dev/u/zVE4nGL5"   <- real, 200
```

v7 already read `var pxl` but did not handle what came next.

### 2. `/u/<id>` is an HTML page — it would have thrown 3003 again

This is the same class of bug as the v6 placeholder. `pixeldrain.dev/u/<id>`
answers **`200 text/html`** for every user agent and ignores `Range`.
Handing that to the player produces exactly the
`ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)` you reported.

v8 rewrites it:

```
https://pixeldrain.dev/u/zVE4nGL5
  ->  https://pixeldrain.dev/api/file/zVE4nGL5?download
```

which answers `206 Partial Content`, `Content-Type: video/matroska`,
`Content-Range: bytes 0-63/1192688823`.

---

## Live proof — every hop, every server

### Dark S01 — all 8 episodes

```
EP01  123581  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
EP02  123615  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
EP03  123616  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
EP04  123745  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
EP05  123805  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
EP06  123857  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
EP07  123921  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
EP08  123937  hc:5 hd:9 | FSL=MKV-OK FSLv2=MKV-OK | pixel=y
────────────────────────────────────────────────────────────
8/8 episodes yield a working FSL and FSLv2 stream
```

"MKV-OK" means a ranged `GET` returned `1a 45 df a3` — the Matroska (EBML)
magic number. These are the real video files, not pages.

### Movies and other series (the rule applies to everything)

```
Clayface.2026 (movie)
  hblinks 123847  hubcloud=1 hubdrive=1  FSL/FSLv2 both MKV-OK
  hblinks 123848  hubcloud=1 hubdrive=1  FSL/FSLv2 both MKV-OK

Sacred Jewel S01 (series)
  hblinks 123877  hubcloud=3 hubdrive=4  FSL/FSLv2 both MKV-OK
  hblinks 123924  hubcloud=3 hubdrive=4  FSL/FSLv2 both MKV-OK
```

No cookies and no referer are required at any hop — verified by fetching each
one with a bare user agent.

---

## Code-level verification — 20/20

The v8 functions were compiled **on their own** (stripped of the CloudStream
base class, which cannot be linked outside the app) and run against the HTML
captured from the live site. These are the shipping functions, not a
re-implementation.

```
  PASS  rot13 involution
  PASS  rot13 A>N a>n
  PASS  8 episodes discovered
  PASS  every episode has a Hub link
  PASS  Hub link outranks hdplay4u
  PASS  Hub link outranks hdstream
  PASS  Hub link passes isAllowedHost
  PASS  greenmotors is not a stream host
  PASS  normalisePixel /u/ -> /api/file
  PASS  normalisePixel leaves /api/ alone
  PASS  greenmotors 4-stage unseal -> hblinks
  PASS  hblinks yields hubcloud drive rows
  PASS  rows carry quality
  PASS  menu is non-empty
  PASS  FSL Server present
  PASS  FSLv2 Server present
  PASS  Pixel Server present
  PASS  ORDER = FSL -> FSLv2 -> Pixel        (FSL@0 FSLv2@1 Pixel@2)
  PASS  every emitted url is playable-shaped
  PASS  pixeldrain url rewritten to /api/file
```

The order line is the one that matters:

```
ORDER: Download [FSL Server] -> Download [FSLv2 Server] -> Download [PixelServer : 2]
```

---

## What you will see on the phone

Open **Dark** → EPiSODE 1 → the link picker now lists:

```
HDHub4u · Download [FSL Server] · 1080p
HDHub4u · Download [FSLv2 Server] · 1080p
HDHub4u · Download [PixelServer : 2] · 1080p
```

FSL first, FSLv2 second, Pixel third — because that is the order you asked for.
The other qualities are also listed, grouped the same way.

Expected log lines:

```
greenmotors: unsealed -> https://hblinks.lol/archives/123581
hblinks: hubcloud rows=[480p→…, 720p→…, 1080p→…]
hubcloud: servers=[Download [FSL Server]=3, Download [FSLv2 Server]=2, Download [PixelServer : 2]=1]
loadLinks: + 1080p via Download [FSL Server] https://….r2.cloudflarestorage.com/hub/…
loadLinks: done, found=true
```

---

## Install

Push these 5 files to the repo, then on the phone:

1. **Remove** the repository
2. **Uninstall** HDHub4u
3. Re-add `…/main/plugins.json`
4. Install **HDHub4u v8**
5. Open Dark → EPiSODE 1

| File | Size |
|---|---|
| `Hdhub4u.kt` | 1,736 lines |
| `Hdhub4u/build.gradle.kts` | version = 8 |
| `install/Hdhub4u.cs3` | 710,015 B |
| `install/plugins.json` | v8 |
| `plugins.json` | v8 |
| `builds-seed/plugins.json` | v8 |

(6 files if you also push `builds-seed/plugins.json` separately.)

---

## Still open

- **hubcdn.club ("Instant")** remains behind a Cloudflare Turnstile challenge.
  It is the front-end for the same files FSL serves, so nothing is lost.
- **10Gbps** and **Buzz** servers exist on the menu but were not requested.
  10Gbps's worker answered 500 when probed, so it stays out.
- All of this is HTTP-verified, not device-verified. If an episode still
  refuses to play, send the log — the four stages are logged individually
  (`greenmotors: no token` / `token has no 'o' field` / `hblinks: no hubcloud
  row`) so the exact hop will be named.
