# HDHub4u v23 build verified locally

## Package

- Artifact: `install/Hdhub4u-v23.cs3`
- CloudStream manifest: `name=Hdhub4u`, `version=23`, plugin class `com.example.Hdhub4u.Hdhub4uPlugin`
- Package size: 91,682 bytes
- SHA-256: `3a7bbb060ba8b37d1f215914548d3e9a510478f92fe95e2a680237bb77946ecf`
- Contents validated: `manifest.json` and a valid `classes.dex` (DEX 035)
- Build task: `./gradlew :Hdhub4u:make`
- Result: `BUILD SUCCESSFUL` (10 actionable tasks; build completed locally)

## v23 changes

- Standalone provider module follows the requested CSX-style module layout and CloudStream plugin registration pattern.
- HubDrive/HubCloud remain first priority. If those routes do not yield playable links, `hdstream4u`, `hdplay4u`, and `vidaraa` page links are passed to CloudStream's extractor registry.
- Movie and episode page parsing retains the fallback URLs; returned extractor link metadata (including referer/headers) is preserved.
- Embed pages are not falsely presented as direct playable files. Existing quality filtering is retained.

## Scope and release status

This artifact and source are built and packaged locally. No changes were pushed to GitHub or published to the remote `builds` branch. Manifest files in this local project have been updated to reference v23. Real-site playback has not been live-tested because no failing movie/episode URLs were supplied; fallback activation depends on CloudStream having compatible extractors for those hosts.
