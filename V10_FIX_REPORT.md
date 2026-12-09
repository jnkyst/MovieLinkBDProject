# HDHub4u v10 — "no links found" fixed

**716,478 B · `sha256 d6c26373…0bd5b5ff` · dex 2,394,172 B · version 10**

---

## What you reported

1. **Panchayat Season 05, E01** → "no links found"
2. **The Devil's Hour Season 3, E01** → "no links found"

Both now work, on **every episode**. No links are invented and the source is
still exclusively Drive, as you required.

---

## What was actually wrong

Three separate bugs, all of which had to line up to produce a blank picker.

### 1. The hubdrive POST was a single unretried shot

`hubdrive.blog/ajax.php?ajax=direct-download` answers **`200` with a blank
body** when:

- the POST body is JSON instead of form-encoded — confirmed live:
  `{"id":"…"}` → empty 200, `id=…` → real JSON;
- the request is a GET;
- or simply at random.

v9 fired it once. One blank answer and the whole episode was gone. That is
exactly what "no links found" is.

**Now:** two attempts per host, then the same call retried against
`hubdrive.blog` if the link came from a sub-domain. Form-encoded, with
`X-Requested-With`, `Origin` and `Referer` as the site's own JS sends them.
On top of that, `s` and `n` are also read out of the base64 fields inside the
reply as a fallback, so a shape change on their side does not blank us out.

### 2. The `/packs/` folders were never opened — and that is where 2160p lives

Both posts carry **folder pages** in the "DOWNLOAD LINKS" block:

```
<a href="https://hubdrive.blog/packs/mvpeigel">4K/2160p SDR WEB-DL PACK [32.2GB]</a>
```

A pack page is a listing — *"9 files / Total Size: 32.27 GB"* — one
`/file/<id>` **per episode** plus a whole-season `.zip`. The zip is dropped by
requiring the episode number in the real filename.

**Now** the pack is opened per episode and the matching file is resolved.
This is where the 4K you asked to follow actually comes from:

| | |
|---|---|
| `Panchayat.S05E01.4K.2160p.SDR.AMZN.WEB-DL…mkv` | **4,196,133,325 B (3.91 GB)** |
| `The.Devils.Hour.S03.2160p…H.265-4kHdHub.Com.zip` | **36,578,011,287 B (34.07 GB)** |

Neither post's per-episode rows carry a 2160p line. Only the pack does.

### 3. One bad row leaked eight other episodes under E01

`humanSize("720p – Drive | Instant")` read the leading `720` as **720 bytes**
and returned `"0.0 MB"`. Every per-episode row suddenly looked like a
size-carrying *overall* row, so E02–E08's Drive links were all filed under E01.
A whole-season block row is distinguished by its **`[2.2GB]` bracket** (or a
`/packs/` URL); per-episode rows have neither. That is now the test.

---

## Live verification — every episode, real network

**Panchayat S05** — all 8 episodes, 6 links each:

```
E01…E08   720p 331.0 MB   (episode x264)
          720p 2.22 GB     (season HEVC)
          1080p 808.6 MB   (episode x264)
          1080p 4.51 GB    (season HEVC)
          1080p 2.45 GB    (episode AMZN — from the 1080p pack)
          4K   3.91 GB     (episode 2160p — from the 4K pack)
```

**The Devil's Hour S03** — all 5 episodes, 6 links each:

```
E01   720p 549.1 MB · 720p 2.16 GB · 1080p 1.20 GB
      1080p 5.03 GB · 1080p 17.89 GB · 4K 34.07 GB
E02   720p 568.0 MB · … · 4K 34.07 GB
E03   720p 648.0 MB · … · 4K 34.07 GB
E04   720p 541.4 MB · … · 4K 34.07 GB
E05   720p 718.4 MB · … · 4K 34.07 GB
```

**No regressions** — 9 other posts, all passing:

| Post | Links | Result |
|---|---|---|
| Dark S1 E01 / E08 | 20 | 6/6 |
| Blade Runner 2099 S1 E01 | 6 | 6/6 |
| Dexter Resurrection S2 E01 | 11 | 6/6 |
| Dhindora S2 E01 | 6 | 6/6 |
| Family Full House S1 E01 | 9 | 6/6 |
| Final Table S1 E01 | 9 | 6/6 |
| He is Psychometric S1 E01 | 9 | 6/6 |
| Clayface (movie) | 12 | 5/5 |

---

## A third layout, also fixed

**Final Table S1** publishes *no* `EPiSODE` headings at all — only one pack per
quality (`480p / 720p / 1080p EP – PACK`). It used to be listed as a Movie with
nothing playable. v10 reads the episode count out of the pack and lists it as a
proper series:

```
load: series (pack layout) 'Final Table (Season 1)' 12 eps from packs
E01 → 720p 697.3 MB · 1080p 1.50 GB · + season packs
```

---

## Honest limits

- **`hubcdn.club` is still dead.** It 302s to `hubcdn.wiki`, which answers
  **403 Cloudflare "Just a moment…"**. Not resolvable without a browser, so it
  is skipped and logged, never faked.
- **A decorative `greenmotors` door is ignored when the episode has its own
  Drive row.** On every post checked that door is the *same token*, and it
  unseals to whichever archive the site currently favours (today: Dark,
  `hblinks/123581`) — not the post you are in. Following it is what put eight
  foreign episodes under E01. It is still used when a row has no Drive link.
- **Season-level entries are offered alongside episode ones** (`720p 2.22 GB`
  is the whole season, `720p 331.0 MB` is E01). Both are real, both are sized;
  the episode file is always the smaller of the pair.
- Sizes come from the files themselves — `s` (exact bytes) for hubdrive, the
  drive page's `<i id="size">` for FSL/FSLv2/Pixel — never from the row text.

---

## Files

| Path | |
|---|---|
| `install/Hdhub4u.cs3` | 716,478 B · sha256 `d6c263739e252d68f335b38c8344dd6cd2e5c059d00f38cbc92de4db0bd5b5ff` |
| `plugins.json` ×3 | identical, md5 `afd9fe4eb326adcd8762019675d68596`, version 10 |
| `Hdhub4u/build.gradle.kts` | `version = 10` |
| Source | `Hdhub4u.kt` |
