# HDHub4u v21 source update and build verification

This project includes the v21 changes for broader episode and pack link discovery:

- Recognizes compact labels such as `E01`, `EP01`, `Episode 01`, `S01E01`, and `1x01`.
- Reads episode links embedded in the same heading as the episode label.
- Keeps direct HubDrive episode links and resolves applicable season-pack links for the selected episode.
- Extracts episode numbers from archive link labels and filters pack contents to the requested episode.
- Checks that an hblinks archive title matches the source content before accepting its links.
- Avoids probing source quality during the initial series load.

## Build verification

- Kotlin compilation passed: `:Hdhub4u:compileDebugKotlin`.
- CloudStream packaging passed: `:Hdhub4u:make`.
- The generated DEX was parsed successfully as DEX 035, and was confirmed to contain the v21 episode parser and archive-title guard.
- D8 printed a non-fatal Kotlin metadata rewrite warning; the packaging task still completed successfully.

The new installable artifact is `install/Hdhub4u-v21.cs3` (SHA-256: `60d62de5cf38d6887537539bda3f3acc0ebab2eb057a1138270c8616165ab4e9`). The prior `install/Hdhub4u.cs3` v20 artifact remains intact (SHA-256: `876a0adb532d6bf81f12f1648d2d9c5c05169238012502d6a090b366c615709b`). The project manifests point to the versioned v21 artifact so the old release is preserved.
