# HDHub4u v21 source update (build not verified)

This source snapshot contains the v21 changes for broader episode and pack link discovery:

- Recognizes compact labels such as `E01`, `EP01`, `Episode 01`, `S01E01`, and `1x01`.
- Reads episode links embedded in the same heading as the episode label.
- Keeps direct HubDrive episode links and resolves applicable season-pack links for the selected episode.
- Extracts episode numbers from archive link labels and filters pack contents to the requested episode.
- Checks that an hblinks archive title matches the source content before accepting its links.
- Avoids probing source quality during the initial series load.

## Build status

The source and plugin metadata are version 21. The retained `install/Hdhub4u.cs3` is still the v20 artifact; it was intentionally not overwritten. A local Gradle build was attempted but the Java process crashed with SIGBUS, so this source has not yet been compiled or verified into a v21 `.cs3`. Do not treat the retained `.cs3` as the v21 fix.
