# HDHub4u v22 build verification

- Artifact: `install/Hdhub4u-v22.cs3`
- Manifest: `{"requiresResources":false,"version":22,"pluginClassName":"com.example.Hdhub4u.Hdhub4uPlugin","name":"Hdhub4u"}`
- Package size: 87,117 bytes
- SHA-256: `0130bad2f15683ef87d1bb6deaf7deb0dba619510bccee3a696d92d5cbf98f03`
- Verification: `:Hdhub4u:compileDebugKotlin` succeeded; `:Hdhub4u:make` succeeded; CS3 ZIP contains `manifest.json` and `classes.dex`; DEX header is version 035; inspected DEX contains the concurrent resolution markers (`resolutionGate`, `joinAll`) and the derived-stream URL logic.
- Note: D8 emitted a Kotlin metadata rewrite warning while packaging, but the Gradle task succeeded and a structurally valid package was produced.

## v22 changes

Provider-side resolution now performs bounded concurrent link resolution (up to four at once) and emits each resolved stream as soon as it's ready rather than waiting for every candidate. The resolver timeout was reduced from 25 seconds to 15 seconds, and link attempts from three to two.

These changes can reduce the wait before CloudStream shows playable links, but they cannot improve the underlying video host's bandwidth, server load, or playback/CDN buffering once a stream starts.
