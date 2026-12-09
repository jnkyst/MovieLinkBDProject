# HDHub4u v15 — "interface was expected" fixed

**Date:** 2026-12-09
**Plugin:** HDHub4u `.cs3` — version **15**
**Files:** `install/Hdhub4u.cs3` (678,040 B) · `plugins.json`, `install/plugins.json`, `builds-seed/plugins.json`

---

## The error on screen

```
Found class com.lagradost.cloudstream3.MainPageRequest,
but interface was expected

  Hdhub4u.kt:824
  APIRepository.kt:192
  ContinuationImpl.kt:34
  …
```

`Hdhub4u.kt:824` is `override suspend fun getMainPage(page: Int, request: MainPageRequest)`.
The verifier reached that override and found the parameter type was **not the
kind the bytecode expected**.

## Root cause

My build stubs described the wrong **kinds** — not the wrong names. Upstream:

```kotlin
data class MainPageRequest(          // MainAPI.kt:416 — a CLASS
    val name: String,
    val data: String,
    val horizontalImages: Boolean,
)

interface SearchResponse { … }       // MainAPI.kt:1404 — an INTERFACE
interface LoadResponse   { … }       // MainAPI.kt:1812 — an INTERFACE
```

My stubs had `MainPageRequest` as an **interface**, and `SearchResponse` /
`LoadResponse` as **classes** — all three inverted.

Why that breaks: Kotlin emits `invokeinterface` for interface members and
`invokevirtual` for class members, and `checkcast` carries the expected type.
If the host's `MainPageRequest` is a class while the plugin's bytecode assumes
an interface (or the reverse), the class verifier aborts the moment that method
is entered — `Found class X, but interface was expected`. It is not a
`NoSuchMethodError`; it is a *kind* mismatch.

The `SearchResponse` / `LoadResponse` inversions would have produced the
mirror-image failure (`Found interface …, but class was expected`) as soon as
`search()` or `load()` returned.

## Everything checked this time

All eleven API types the plugin touches, compared kind-by-kind against the real
CloudStream source:

| Type | upstream | now |
|---|---|---|
| `MainPageRequest` | data class | CLASS ✓ |
| `MainPageData` | data class | CLASS ✓ |
| `SearchResponse` | interface | INTERFACE ✓ |
| `LoadResponse` | interface | INTERFACE ✓ |
| `MovieSearchResponse` | data class | CLASS ✓ |
| `MovieLoadResponse` | data class | CLASS ✓ |
| `TvSeriesLoadResponse` | data class | CLASS ✓ |
| `Episode` | data class | CLASS ✓ |
| `SubtitleFile` | data class | CLASS ✓ |
| `HomePageList` | data class | CLASS ✓ |
| `HomePageResponse` | data class | CLASS ✓ |

Details that also had to match:

* `MainAPI.mainPage` is `List<MainPageData>`, and **`mainPageOf` returns
  `List<MainPageData>`** — the app converts to `MainPageRequest` internally
  before calling `getMainPage()`. Returning `List<MainPageRequest>` fails to
  compile as an override.
* `SearchResponse` declares `name`, `url`, `apiName` as `val` and `type`,
  `posterUrl` as `var` — `MovieSearchResponse` must implement exactly those.
* `ExtractorLink`'s constructor order is
  `(source, name, url, referer, quality, headers, extractorData, type, audioTracks)`
  with `quality` and `referer` as `var` inside it.
* `LoadResponse` is an interface with `var` members — `MovieLoadResponse` and
  `TvSeriesLoadResponse` `override` them.

## Verification

Every `com/lagradost/**` call in the shipped dex, with full parameter lists,
diffed against the v10 dex **that runs on the device**:

```
v10 host calls 31    v15 host calls 31
extra in v15 (must be 0): 0
dropped vs v10:           0
```

NiceHttp descriptors re-confirmed against the real
`com.github.Blatzar:NiceHttp:0.4.18` jar:

```
get$default   IDENTICAL
post$default  IDENTICAL
```

## Live tests

| Check | Result |
|---|---|
| **`getMainPage`** — the exact path that crashed | **90 cards** ✓ |
| `search("panchayat")` | **5 results** ✓ |
| The Devil's Hour S03 E01–E05 | **6/6 links each** |
| Panchayat S05 E01–E08 | **6/6 links each** |
| 4 movies | 8–20 links each |
| Dhindora S2, Blade Runner 2099, Dexter Resurrection S2 | 4–10 links each |
| **Total** | **20/20 passed, 0 failed** |

Ordering check also passes (`720 → 1080 → 2160`), every link carries a size.

Unchanged: Drive/hubdrive links only, `mainUrl` from `domains.json`
(`"HDHUB4u"`), 3-pass self-healing, no probing requests in `load()`.

## Build provenance

* dex 2,196,344 B · DEX 035 · header size and Adler-32 verified · 1,106 classes
* `.cs3` 678,040 B · sha256 `6fc588e66e5192828f5cfcea621550d8cbde635198db4737774ad5aee8a5f56e`
* manifest `version: 15`
* compiled with kotlinc 2.2.0; `com/lagradost/*` and `okhttp3/*` stripped from the bundle

## Installing

1. Remove the old **HDHub4u** entry.
2. Refresh the repository, or re-add
   `https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/main/plugins.json`.
3. Install **HDHub4u v15** — the version must read **15**.
4. Fully close and restart CloudStream.

If anything fails again:

    adb logcat -s CloudStream:V | grep -E "Failed to load|NoSuchMethod|but interface|but class"

That line carries the real verifier message; the toast does not.
