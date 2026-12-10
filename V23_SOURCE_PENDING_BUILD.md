# HDHub4u v23 source update — build pending

## CSX-style module structure

The HDHub4u module follows the reference project's one-provider-per-module layout:

```text
Hdhub4u/
├── build.gradle.kts
└── src/main/
    ├── AndroidManifest.xml
    └── kotlin/com/example/Hdhub4u/
        ├── Hdhub4u.kt
        └── Hdhub4uPlugin.kt
```

The reference repository does not contain an HDHub4u provider module, so its site-specific selectors/link rules cannot be copied directly. This update follows its standalone module and plugin registration pattern and adopts CloudStream's `loadExtractor` delegation for alternate watch hosts.

## Link handling changes

- HubDrive/HubCloud routes remain first priority.
- If Hub routes return no playable link, `hdstream4u`, `hdplay4u`, and `vidaraa` page links are sent to CloudStream's extractor registry.
- Source parsing now retains these fallback URLs for movie and episode rows.
- Returned `ExtractorLink` objects are passed through intact so extractor-provided referer/header metadata is not lost.
- HTML embed pages are never emitted as if they were video files; CloudStream only receives a fallback link when an extractor returns a playable link.
- The provider still applies its existing 720p/1080p/2160p quality filter.

## Verification status

The source and module metadata are now version 23, but no v23 `.cs3` has been built or validated. The last installable artifact remains `install/Hdhub4u-v22.cs3` (verified separately in `V22_BUILD_VERIFIED.md`). The Android SDK and Gradle caches were removed during workspace cleanup, so rebuilding would restore several hundred MB of tools/dependencies. No specific movie/episode URLs were included, so live playback on the user's failing pages is also not confirmed.

Before publishing v23: build `:Hdhub4u:make`, inspect the package manifest for version 23, then test one movie and one episode URL that previously showed “No Links Found.”
