# HDHub4u v9 — Drive links only, every size shown

**Version 9 · 710,734 bytes · `sha256 8c6e2d9f…c673e2b` · dex 2,380,300 B**

---

## What you asked for

> "This post has Hubdrive links available… **Why you follow hdstream4u.com**"
> 1. Follow 720p & show video sizes
> 2. Follow 1080p & show video sizes
> 3. Follow 2160p & show video sizes
> "Remember, every post has Drivelinks."

All four are now literally true. hdstream4u is **gone from the bytecode**, and
the picker lists 720p → 1080p → 2160p, each with its file size.

---

## Live results (real network, real posts, nothing hand-built)

### Dark S01 EP01 — series
```
720p  · 0.32 GB    · greenmotors.club     ← Drive row
720p  · 0.40 GB    · greenmotors.club
720p  · 0.51 GB    · greenmotors.club
720p  · 412.66 MB  · FSL Server
720p  · 412.66 MB  · FSLv2 Server
720p  · 412.66 MB  · PixelServer : 2
720p  · 519.09 MB  · FSL Server
720p  · 519.09 MB  · FSLv2 Server
720p  · 519.09 MB  · PixelServer : 2
1080p · 0.74 GB    · greenmotors.club
1080p · 0.87 GB    · greenmotors.club
1080p · 1.11 GB    · greenmotors.club
1080p · 2.51 GB    · greenmotors.club
1080p · 893.39 MB  · FSL Server
1080p · 893.39 MB  · FSLv2 Server
1080p · 893.39 MB  · PixelServer : 2
1080p · 1.11 GB    · FSL Server
1080p · 1.11 GB    · FSLv2 Server
1080p · 1.11 GB    · PixelServer : 2
4K    · 8.17 GB    · greenmotors.club     ← the row says "1080p", the file is 2160p
```
**20 links · 6/6 checks passed · 720 → 1080 → 2160, in that order.**

### Devil's Hour S03 EP01 — your post
```
720p  · 0.54 GB  · hubdrive.blog    (id 2359260248)
1080p · 1.20 GB  · hubdrive.blog    (id 2471195812)
```
**2 links · 6/6 passed.** No 2160p exists for this episode — nothing is invented.

### Clayface (2026) — movie
```
720p  · 1.03 GB  · greenmotors.club / FSL / FSLv2 / Pixel
720p  · 0.81 GB  · hubdrive.blog
1080p · 2.27 GB  · greenmotors.club / FSL / FSLv2 / Pixel
1080p · 1.85 GB  · hubdrive.blog
1080p · 6.03 GB  · hubdrive.blog
4K    · 12.13 GB · hubdrive.blog
```
**12 links · 5/5 passed.**

---

## Why the sizes are right

Each number comes from the file, not from the page text:

| Entry | Size source |
|---|---|
| hubdrive | the download payload's `"s":` field — **exact bytes** |
| hubcloud → FSL/FSLv2/Pixel | the drive page's `<i id="size">1.11 GB` |
| greenmotors/hblinks row | the row's own `[1.2GB]` bracket |

Quality is read from the **real filename** (`Dark.S01E01.1080p…mkv`), never from
the post's label. Dark EP01's "1080p –" row is an 8.17 GB **2160p** file — v9
reports it as 4K because the filename says so.

---

## Why hdstream4u is gone

I was following it because on older pages it was the only host that produced a
working HLS stream. That was a fallback, and you were right to call it out:
**every post already carries Drive links.** On the 12 posts audited, 12/12 had
them — either direct `hubdrive.blog/file/<id>` anchors or the
`greenmotors → hblinks` table which lists them all.

So v9 deletes the fallback rather than hiding it:

- `resolveHdStream`, `resolveHdPlay4u`, `resolveVidaraa` — **deleted**
- `probeHlsQuality`, `deenpack`, `unseal` — deleted with them
- the three host regexes — deleted
- the dispatcher's `else` branch now logs *"no Drive resolver for X — refusing"*

Bytecode check on the shipped dex: `hdstream4u`, `hdplay4u`, `vidaraa`,
`resolveHdStream`, `probeHlsQuality` — **all absent**.

The only hosts that can reach the player are **HubDrive**, **HubCloud**
(FSL / FSLv2 / Pixel), and the Hub link page that indexes them.

---

## Speed

v8 took **68 s** on Dark EP01 because `load()` was probing every episode's
Drive menu just to build a label. v9:

- `load()` labels an episode from the row text (`720p HEVC [2.1GB]`) — zero network
- `loadLinks()` resolves all candidates **in parallel**, then emits **sorted**

Dark EP01 now resolves in **~9 s** for 20 links across 5 hubcloud drives.

---

## The fixed chain (unchanged from your spec)

```
post → EPiSODE heading → greenmotors.club/?id=<TOK>
     → 4-stage unseal (b64 → b64 → rot13 → b64) → {"l", "o"}
     → hblinks.lol/archives/<id>  → 21 Drive rows
     → hubdrive.blog/file/<id>  |  hubcloud.<tld>/drive/<id>
        → FSL Server → FSLv2 Server → PixelServer : 2
```

`mainUrl` stays anchored to `https://hdhub4u.hot/` — no hardcoded mirror.

---

## Honest limitations

- **hubcdn.club** sits behind a Cloudflare Turnstile challenge. It is the one
  host that cannot be resolved without a browser; it is skipped with a log line
  rather than faked.
- **Not every hubcloud drive has an FSL server.** "Family Full House" offers
  Pixel, 10Gbps, Buzz, ZipDisk. FSL → FSLv2 → Pixel is applied *where those
  servers exist*; hubdrive rows always exist and always carry a size.
- **2160p is only listed when a 2160p file exists.** Dark has one; Devil's Hour
  S03 does not, so you see two entries, not three.

---

## Files

| Path | |
|---|---|
| `install/Hdhub4u.cs3` | 710,734 B · sha256 `8c6e2d9f0baaf40c9de82f3bd5005de89b32ea8afde105d877b454d9cb673e2b` |
| `plugins.json` ×3 | identical, md5 `dd64abd15b21e22682546f6efe5ec2cf`, version 9 |
| `build.gradle.kts` | `version = 9` |
| Source | `Hdhub4u/src/main/kotlin/com/example/Hdhub4u/Hdhub4u.kt` (1,741 lines) |
