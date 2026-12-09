# MovieLinkBD — CloudStream Plugin (complete, self-building project)

A working CloudStream provider for **MovieLinkBD** (`https://movielinkbd.com/`), written in Kotlin.

Last verified against the live site: **2026-12-09**.

> ### HDHub4u — v20 (2026-12-09) · **skip the refused mint endpoint**
> The phone's 408 was at hubdrive's link-mint step, not at the video object. v20
> reads the filename from the ungated `/file/<id>` page, computes `MD5(filename)`,
> and uses the matching public R2 URL directly. A range request verifies the object
> and gets its exact size; labels keep quality + size and the 720p → 1080p → 2160p
> order. Ajax mint remains a fallback if derivation is unavailable. Details: 
> [`V20_R2_KEY_DERIVATION.md`](V20_R2_KEY_DERIVATION.md).
>
> **Device check:** install `install/Hdhub4u.cs3`, restart CloudStream, then use
> `adb logcat -v time -s Hdhub4u:I Hdhub4u:W Hdhub4u:E '*:S'`. A successful file
> should log `derived stream url (no mint request)`; send that filtered output to
> confirm on-device behavior.

> ⚠️ **If you're reading this because `github.com/jnkyst/MovieLinkBDProject` shows 404:**
> the repo has not been created/pushed yet — see [Publish this repo](#publish-this-repo) below.
> The prebuilt `.cs3` in `install/` works right now, no GitHub needed.

---

## What's in here

```
MovieLinkBDProject/
├── .github/workflows/build.yml      ← CI: builds the .cs3 + plugins.json onto `builds`
├── install/
│   ├── Hdhub4u.cs3                  ← PREBUILT, INSTALLABLE (634 KB, self-contained)  ★ v12
│   ├── MovieLinkBDProvider.cs3      ← PREBUILT, INSTALLABLE (690 KB, self-contained)
│   └── plugins.json                 ← repository index entry (for hosting)
├── builds-seed/repo.json            ← file to put on the `builds` branch
├── MovieLinkBDProvider/             ← the plugin source
│   ├── build.gradle.kts
│   └── src/main/kotlin/com/example/MovieLinkBD/
│       ├── MovieLinkBDProvider.kt   ← search / home / load / loadLinks
│       └── MovieLinkBDPlugin.kt     ← @CloudstreamPlugin entry point
├── build.gradle.kts                 ← Kotlin 2.5.0 · AGP 8.13.2 · cloudstream gradle plugin
├── settings.gradle.kts              ← auto-includes any folder with a build.gradle.kts
├── gradle/wrapper/                  ← Gradle 8.14.8
└── README.md
```

---

## Install the plugin (no build, no GitHub)

1. Copy `install/MovieLinkBDProvider.cs3` to your phone.
2. Put it in `/storage/emulated/0/Cloudstream3/plugins/`
   *(or adb: `adb push install/MovieLinkBDProvider.cs3 /storage/emulated/0/Cloudstream3/plugins/`)*
3. CloudStream → **Settings → Extensions → Install from file** → pick the `.cs3`
4. Restart the app → **MovieLinkBD** shows up in the provider list.

The `.cs3` is a real plugin package (zip with `manifest.json` + `classes.dex`).
The Kotlin stdlib is bundled inside the dex, so it has **no external dependencies**.
Validated: `dex\n035` header, file-size field matches, `MovieLinkBDPlugin` and
`MovieLinkBDProvider` both present, linked against `com.lagradost.cloudstream3.plugins.Plugin`.

---

## Publish this repo

The repo is **not on GitHub yet**. To make it a proper installable repository:

```bash
cd MovieLinkBDProject
git init
git add .
git commit -m "MovieLinkBD CloudStream plugin: source + prebuilt .cs3"

# 1) default branch with the source
git branch -M main
git remote add origin https://github.com/jnkyst/MovieLinkBDProject.git
git push -u origin main

# 2) the `builds` branch (required by the workflow) seeded with repo.json
git checkout --orphan builds
git rm -rf --cached .
cp ../MovieLinkBDProject/builds-seed/repo.json repo.json
git add repo.json
git commit -m "chore: create builds branch"
git push origin builds
git checkout main
```

Then in **Settings → Actions → General**:
- ✅ *Allow all actions and reusable workflows*
- ✅ *Workflow permissions → Read and write permissions*

Without the second one the workflow can't push the built `.cs3` back to `builds`.

Once CI has run, the app can install straight from the repo:
```
https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/builds/repo.json
```
(add via **Settings → Extensions → Add repository**)

---

## Build locally

```bash
./gradlew make                 # -> MovieLinkBDProvider/build/MovieLinkBDProvider.cs3
./gradlew makePluginsJson      # -> build/plugins.json
./gradlew MovieLinkBDProvider:deployWithAdb   # push straight to a USB device
```

Needs JDK 17 + the Android SDK. Current versions required (all already set here):
**Kotlin 2.5.0**, **AGP 8.13.2**, **Gradle 8.14.8**, `compileSdk 35`, `minSdk 21`.

The current CloudStream stubs (`com.lagradost:cloudstream3:pre-release`) are compiled with
**Kotlin 2.4 metadata** — the template's original Kotlin 2.1.0 fails with
*"module was compiled with an incompatible version of Kotlin"*.

---

## How the provider works

MovieLinkBD is not a normal scraped site. Everything below was verified live:

| Site behaviour | How the provider handles it |
|---|---|
| `movielinkbd.com` is a **static info hub**; the catalogue lives on rotating generated subdomains (`<random>.movielinkbd.de`) | `contentBase()` reads the hub's `mlbd-cat-card` links and adopts that host |
| Apex mirrors (`movielinkbd.tv/.app/.one`) answer **HTTP 403 `cf-mitigated: challenge`** | explicitly excluded — only generated subdomains are adopted |
| Retired subdomains **302-redirect** to the live one | every response re-anchors `mainUrl`, so a stale host self-heals |
| Listings are `div.movie-card` inside `div.movie-cards-container` | Jsoup; pagination is `/path/page/N` (`?page=N` is ignored) |
| Search is `GET /search?q=<term>` | `search()` |
| Download links are **XOR-encrypted**: `data-dl` (base64) + `data-ds` (hex seed) + `data-dr` (LCG warm-up) | `decodeAnchor()` — port of the site's own `dec()`: LCG `x*1103515245+12345`, warm up `data-dr` times, XOR each byte with `(x>>>16)&0xff` |
| Downloads go `/file/<token>` → chooser hops → `*.workers.dev` CDN | `resolveFile()` walks up to 5 hops; final detection is **by destination**, not CSS class (the button class varies between `fsl-download` and `btn-fslturbo`) |
| `/file/` tokens **expire** | decoding happens in `load()`, but the chain is only resolved in `loadLinks()` (on play) |
| Series use `div.ep-card[data-episode-number]` grids with 2 quality anchors each | converted to CloudStream `Episode`s |

Ratings use the current **`Score`/`addScore`** API (`rating` is deprecated).

### Verified test results (live, 2026-12-05)

```
search("scene")                  → 3 results
getMainPage("Bollywood", 1)      → 30 items
load() movie                     → title, poster, score 8.7, 5 quality anchors
loadLinks() movie                → 5/5 streams resolved (480p → 4K)
  playback check                 → HTTP 206, video/x-matroska, Range supported
load() series                    → 8 episodes, 2 quality links each
```

---

## Known limitations

- **Sequential requests only** — the site answers 500 to bursts; the provider never parallelises.
- **Expiring tokens** — if a link sits in the player queue too long, replay may fail; press play again.
- **Mirror rotation** — if the whole `*.movielinkbd.de` family disappears, bump `mainUrl`.
- **4K / "Best Quality"** entries are 5–17 GB MKVs — they play, but buffering takes a while.

---

## Legal

The provider only wires up pages the site itself serves publicly. How you use it is your
responsibility — prefer content you're authorised to watch and respect local copyright law.
