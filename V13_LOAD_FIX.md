# HDHub4u v13 — "Could not load Hdhub4u" fixed

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **13**
**Files:** `install/Hdhub4u.cs3` (649,582 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## What the error meant

CloudStream shows

    Could not load Hdhub4u-1856668966

from `PluginManager.loadPlugin()`'s catch block. The `-1856668966` is
`"Hdhub4u".hashCode()` — the sanitized plugin filename, **not** an error code.
The message says only "something threw while loading"; the real reason is in
logcat as `Failed to load … : <stacktrace>`.

## The actual cause

The v11 and v12 dex files **linked against classes that do not exist in
CloudStream**. I had compiled the plugin against a private test harness whose
stub files were named differently from the real CloudStream sources. Kotlin
names its file-level classes after the **source file**, so the mine-versus-real
mismatch went straight into the dex:

| Plugin called | Should have called | What it is |
|---|---|---|
| `cloudstream3.CsapiKt` | `cloudstream3.MainAPIKt` | `mainPageOf`, `newEpisode`, `newHome…` |
| `cloudstream3.utils.ExtractorKt` | `cloudstream3.utils.ExtractorApiKt` | `newExtractorLink` |
| `cloudstream3.NiceResponse` | `nicehttp.NiceResponse` | wrong package |
| `cloudstream3.app` | `cloudstream3.MainActivityKt.getApp()` | `app` lives in `MainActivity.kt` upstream |

Every one of those is a `ClassNotFoundException` (wrapped in
`NoClassDefFoundError`) inside `loadPlugin()` — hence "Could not load".
The v11 self-healing, the domains.json work, and all the live link tests were
fine; the plugin simply could never get far enough to run any of it.

**Proof:** the v10 build that loaded fine referenced
`MainAPIKt`, `ExtractorApiKt`, `MainActivityKt.getApp`, `nicehttp.Requests`,
`nicehttp.NiceResponse`. The v11/v12 builds referenced none of those.

## The fix

The stubs were rebuilt to mirror the real CloudStream layout exactly —
same package, same **file name**, same signatures:

```
library/.../cloudstream3/MainAPI.kt        -> MainAPIKt     (builders)
library/.../cloudstream3/utils/ExtractorApi.kt -> ExtractorApiKt
library/.../cloudstream3/MainActivity.kt   -> MainActivityKt (var app)
nicehttp/Requests.kt                       -> nicehttp.Requests
nicehttp/NiceResponse
```

`var app = Requests(...)` really is declared in `MainActivity.kt` upstream, so
Kotlin emits `MainActivityKt.getApp()` — that is why the fix had to keep the
file name, not just the package.

## Verification

Host symbols the final dex requires, compared against the v10 dex that loads:

```
OK  cloudstream3/MainAPIKt          mainPageOf, newEpisode, newHomePageResponse,
                                    newMovieLoadResponse, newMovieSearchResponse,
                                    newTvSeriesLoadResponse
OK  cloudstream3/MainActivityKt     getApp
OK  cloudstream3/utils/ExtractorApiKt  newExtractorLink$default
OK  nicehttp/Requests               get$default, post$default
OK  nicehttp/NiceResponse           getDocument, getText
OK  cloudstream3/Episode            getEpisode, setEpisode, setName, …
OK  cloudstream3/MainAPI            <init>
OK  cloudstream3/MainPageRequest    getData, getName
OK  cloudstream3/MovieLoadResponse  setPlot, setPosterUrl, setYear
OK  cloudstream3/MovieSearchResponse setPosterUrl
OK  cloudstream3/SubtitleFile       <init>
OK  cloudstream3/TvSeriesLoadResponse setPlot, setPosterUrl
OK  cloudstream3/plugins/Plugin     <init>
OK  cloudstream3/utils/ExtractorLink  setQuality, setReferer
OK  cloudstream3/utils/ExtractorLinkType hashCode

NEW host classes not in v10: 0
host symbols v10 used but v13 does not: none
```

Confirmed **absent** from the dex: `CsapiKt`, `ExtractorKt`,
`cloudstream3/NiceResponse`, `cloudstream3/app`.
`cloudstream3/HomePageResponse` appears only as the real return type of
`getMainPage` — the class itself is not bundled, the app supplies it.

Also run: a JVM class loader that mimics `PathClassLoader` with the
CloudStream classes as parent — all **38** plugin classes load, the plugin
class instantiates, and `getSuperclass()` resolves to
`com.lagradost.cloudstream3.plugins.Plugin`.

## Live tests

Re-run through the corrected stubs, so the network path is real:

| Post | Result |
|---|---|
| The Devil's Hour S03 E01–E05 | **6/6 links each** |
| Panchayat S05 E01–E08 | **6/6 links each** |
| 4 movies | 8–17 links each |
| Dhindora S2, Blade Runner 2099, Dexter Resurrection S2 | 4–10 links each |
| **Total** | **20/20 passed, 0 failed** |

Carried over unchanged: Drive/hubdrive links only, quality **and** size on
every entry, 720p → 1080p → 2160p, `load()` makes no probing requests,
`mainUrl` from `domains.json` (`"HDHUB4u"`), 3-pass self-healing.

## Build provenance

* dex 2,110,008 B · DEX 035 · header size and Adler-32 verified
* `.cs3` 649,582 B · sha256 `7dc04be353f8e08b1d1c6716c9c3c338eeb922e714a5f7e99a9c8402ba73120b`
* manifest `version: 13`
* 38 plugin classes, `com/lagradost/*` stripped from the bundled dir

## Installing

1. Remove the old **HDHub4u** entry (it is the broken v11/v12).
2. Refresh your repository, or re-add
   `https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/main/plugins.json`.
3. Install **HDHub4u v13** — the version must read **13**.
4. Fully close and restart CloudStream.

If it still fails, capture the real reason:

    adb logcat -s CloudStream:V | grep "Failed to load"

That line carries the stack trace the toast hides.
