# Project layout — MovieLinkBDProject v9

A CloudStream plugin repository with **two** plugins. Everything needed to
build, publish and install is here.

```
MovieLinkBDProject-v9/
├── Hdhub4u/                    ← HDHub4u provider (v9) — the one worked on
│   ├── build.gradle.kts        version = 9
│   └── src/main/kotlin/com/example/Hdhub4u/
│       ├── Hdhub4u.kt          1,741 lines — the provider
│       └── Hdhub4uPlugin.kt    registers it with CloudStream
├── MovieLinkBDProvider/        ← second provider (v9), unchanged this round
│   └── src/main/kotlin/com/example/MovieLinkBD/
│       ├── MovieLinkBDProvider.kt
│       └── MovieLinkBDPlugin.kt
├── install/                    ← prebuilt, ready to install
│   ├── Hdhub4u.cs3             710,734 B
│   ├── MovieLinkBDProvider.cs3 706,819 B
│   └── plugins.json            repo index, both plugins v9
├── builds-seed/                ← files for the `builds` branch
│   ├── plugins.json            same as above
│   └── repo.json               repo manifest (add-repo URL)
├── plugins.json                ← repo index on `main`
├── build.gradle.kts            root build config
├── settings.gradle.kts         auto-includes every module dir
├── gradle/ gradlew gradlew.bat Gradle wrapper
├── .github/workflows/build.yml CI: builds + pushes to `builds`
├── README.md
└── .gitignore
```

## Install it right now (no build needed)

Point CloudStream at the repo:

```
https://raw.githubusercontent.com/jnkyst/MovieLinkBDProject/main/plugins.json
```

Or add `builds-seed/repo.json` as the repository URL. Both `plugins.json`
copies are identical (md5 `dd64abd15b21e22682546f6efe5ec2cf`) and both .cs3
files are prebuilt, so this works the moment it is pushed.

## Build from source

```bash
./gradlew make              # builds every module → build/*.cs3
./gradlew makePluginsJson   # regenerates plugins.json
```

Requires JDK 17 and the Android SDK. CI does exactly this on every push to
`main` and publishes to the `builds` branch.

## v9 checksums

| File | Bytes | sha256 |
|---|---|---|
| `install/Hdhub4u.cs3` | 710,734 | `8c6e2d9f0baaf40c9de82f3bd5005de89b32ea8afde105d877b454d9cb673e2b` |
| `install/MovieLinkBDProvider.cs3` | 706,819 | (unchanged from v9 round) |
| `Hdhub4u.kt` | 83,218 | `f78926b4db819d8416c7c5f7006f712df98e9c8e036e61c5815b5f3f68c824a7` |

## What changed in v9

- **Drive links only.** `hdstream4u`, `hdplay4u`, `vidaraa` deleted — resolvers,
  regexes and all. Verified absent from the shipped dex.
- **Every entry shows its size** — `720p · 412.66 MB · FSL Server`.
- **Order is fixed** 720p → 1080p → 2160p, sorted on emit.
- **Quality from the filename**, not the post label (Dark's "1080p" row is a
  8.17 GB 2160p file).
- **`load()` does no probing** — episode labels come from row text, so it no
  longer takes 68 s.
- **Parallel resolution** — candidates resolve concurrently, emit in order.

Live verification: Dark E01 20 links 6/6 · Devil's Hour EP1 2 links 6/6 ·
Clayface 12 links 5/5.

See `HDHUB4U_V9_DRIVE_ONLY.md` for the full report.
