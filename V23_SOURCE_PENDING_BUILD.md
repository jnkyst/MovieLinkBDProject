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

## CI and verification status

The workflow now uses current GitHub Actions for checkout, JDK and Android SDK setup, explicitly installs Android platform 35/build-tools 35.0.0, grants the publish job `contents: write`, and copies only generated build artifacts (not old `.cs3` files in `install/`) to the `builds` branch. The seed `repo.json` points to the generated `builds/plugins.json` manifest.

These workflow-file changes have only passed local static/YAML checks; they have not yet run on GitHub. The source and module metadata are version 23, but no v23 `.cs3` has been built or validated. The last installable artifact remains `install/Hdhub4u-v22.cs3` (verified separately in `V22_BUILD_VERIFIED.md`). The Android SDK and Gradle caches were removed during workspace cleanup, so rebuilding locally would restore several hundred MB of tools/dependencies. No specific movie/episode URLs were included, so live playback on the user's failing pages is also not confirmed.

Before treating v23 as released: push these changes, wait for the GitHub Action to succeed, confirm `builds/Hdhub4u.cs3` and `builds/plugins.json` show version 23, then test one movie and one episode URL that previously showed “No Links Found.”
