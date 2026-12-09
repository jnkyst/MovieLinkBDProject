# HDHub4u v14 — "App or extension is outdated" fixed

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **14**
**Files:** `install/Hdhub4u.cs3` (650,783 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## The error on screen

```
App or extension is outdated, update the app or try pre-release.
No static method get$default(Lcom/lagradost/nicehttp/Requests;
  Ljava/lang/String;Ljava/util/Map;Ljava/lang/String;Ljava/util/Map;
  Ljava/util/Map;ZILjava/lang/Object;Lkotlin/coroutines/Continuation;
  ILjava/lang/Object;)Ljava/lang/Object;
  in class Lcom/lagradost/nicehttp/Requests;
```

Read it literally: the plugin asked for

    Requests.get$default(Requests, String, Map, String, Map, Map,
                         Z, I, Object, Continuation, I, Object)

and the app does not have that. The class was right — **the method was not**.

## Why v13 was not enough

v13 fixed the *class* names (`CsapiKt` → `MainAPIKt`, `ExtractorKt` →
`ExtractorApiKt`, wrong-package `NiceResponse`). That got the plugin past
class resolution and into method resolution, where it failed for two more
reasons:

### 1. The stub's `get()` / `post()` did not match NiceHttp 0.4.18

CloudStream pins **`com.github.Blatzar:NiceHttp:0.4.18`**
(`gradle/libs.versions.toml`). Its real signature, read with `javap`:

```
get(String, Map, String, Map, Map, boolean, int, TimeUnit, long,
    Interceptor, boolean, ResponseParser, Continuation)
```

My stub had a shorter list with no `TimeUnit`, `long`, `Interceptor` or
`ResponseParser`. Kotlin generates `$default` from the **full** parameter
list, so the two descriptors could never match.

### 2. The api builders are extension functions, not plain functions

Upstream these all take `MainAPI` as the receiver:

```kotlin
fun        MainAPI.newMovieSearchResponse(name, url, type, fix, initializer)
suspend fun MainAPI.newMovieLoadResponse(name, url, type, dataUrl, initializer)
fun        MainAPI.newEpisode(url, initializer, fix)
suspend fun MainAPI.newTvSeriesLoadResponse(name, url, type, episodes, initializer)
```

Kotlin puts the receiver in as parameter 0, which is why the working v10 dex
calls `MainAPIKt.newEpisode(MainAPI, String, Function1, Z)`. Declaring them as
plain functions produced
`MainAPIKt.newEpisode(String, Function1, Z)` — one argument short.

`newMovieLoadResponse` and `newTvSeriesLoadResponse` are also **suspend** with
a **suspend** initializer, and `newExtractorLink` takes
`type: ExtractorLinkType?` (nullable) with a suspend initializer. Every one of
those choices changes the descriptor.

## The fix

Both stubs were rewritten to be signature-faithful and then checked
mechanically, not by eye.

**NiceHttp 0.4.18** was downloaded from JitPack and the compilers compared:

```
$ javap -p -cp NiceHttp-0.4.18.jar com.lagradost.nicehttp.Requests
$ javap -p -cp stub-out            com.lagradost.nicehttp.Requests

get(   ...)  IDENTICAL
post(  ...)  IDENTICAL
get$default( ...)  *** IDENTICAL TO REAL NiceHttp 0.4.18 ***
post$default(...)  *** IDENTICAL TO REAL NiceHttp 0.4.18 ***
```

`okhttp3.Interceptor` and `okhttp3.RequestBody` are declared as empty
interfaces in the build classpath only, so the descriptors carry the right
types. They are **not** bundled — CloudStream supplies the real ones.

## Verification — the decisive check

Every `com/lagradost/**` method call in the final dex was extracted with its
full parameter list and diffed against the v10 dex **that actually runs on the
device**:

```
v10 host calls: 31    v14 host calls: 31
Calls the new dex makes that v10 does NOT (must be 0): 0
v10 calls the new dex drops (harmless):                0
```

The complete set, identical on both sides:

```
MainAPIKt.mainPageOf, newEpisode(MainAPI,…), newHomePageResponse(String,List,Boolean),
          newMovieLoadResponse(MainAPI,…), newMovieSearchResponse$default(MainAPI,…),
          newTvSeriesLoadResponse(MainAPI,…)
MainActivityKt.getApp
ExtractorApiKt.newExtractorLink(String,String,String,ExtractorLinkType,…)
nicehttp.Requests.get$default / post$default        ← the one that failed
nicehttp.NiceResponse.getDocument / getText
Episode / MainAPI / MainPageRequest / MovieLoadResponse / MovieSearchResponse /
SubtitleFile / TvSeriesLoadResponse / Plugin / ExtractorLink / ExtractorLinkType
```

## Live tests

Run through the corrected stubs, so the HTTP path is real:

| Check | Result |
|---|---|
| The Devil's Hour S03 E01–E05 | **6/6 links each** |
| Panchayat S05 E01–E08 | **6/6 links each** |
| 4 movies | 8–20 links each |
| Dhindora S2, Blade Runner 2099, Dexter Resurrection S2 | 4–10 links each |
| **Total** | **20/20 passed, 0 failed** |
| `search("panchayat")` | **5 results** |
| `getMainPage` | **90 cards** |
| `load()` on a series URL | **5/5 episodes** |

Unchanged behaviour: Drive/hubdrive links only, quality **and** size on every
entry, 720p → 1080p → 2160p, `load()` makes no probing requests, `mainUrl`
read from `domains.json` (`"HDHUB4u"`), 3-pass self-healing.

## Build provenance

* dex 2,114,428 B · DEX 035 · header size and Adler-32 verified · 1,065 classes
* `.cs3` 650,783 B · sha256 `3a27ed1e6540cab3eceb948124827f183f669cae28851517e0bdef2aa297b80d`
* manifest `version: 14`
* `com/lagradost/*` and `okhttp3/*` stripped from the bundled dir

## Installing

1. Remove the old **HDHub4u** entry.
2. Refresh the repository, or re-add
   `https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/main/plugins.json`.
3. Install **HDHub4u v14** — the version must read **14**.
4. Fully close and restart CloudStream.

If anything still fails, the real reason is in logcat, not the toast:

    adb logcat -s CloudStream:V | grep -E "Failed to load|NoSuchMethod"
