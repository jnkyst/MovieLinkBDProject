# HDHub4u v20 — derive public R2 links without minting

**Date:** 2026-12-09  
**Status:** Compiled and dexed locally; ready for device verification.

## What changed

The device's hubdrive `ajax.php` link-mint endpoint returned `code=408`, even though the same file ids resolved successfully from another network. The refusal was specific to the phone's network at link-generation time.

v20 uses the public file page and the verified object-key rule instead:

1. Fetch the ungated `https://hubdrive.blog/file/<id>` page.
2. Read its exact filename from the page title (`HubDrive | <filename>`). Jsoup decodes HTML entities.
3. Compute lowercase `MD5(UTF-8(filename))`.
4. Check the resulting public R2 object using a one-byte `Range` request. Read total bytes from `Content-Range`, preserving the existing quality + exact size labels.
5. Use `https://pub-473152b005b04008bfed486a9106e129.r2.dev/<md5>` as the stream.

The older ajax mint path remains a fallback only if the public title/key check does not work. Normal operation should log `derived stream url (no mint request)` and **must not issue a POST to `ajax.php`**.

## Evidence / validation

- The user confirmed `https://pub-473152b005b04008bfed486a9106e129.r2.dev/334c277590fae28e171751ddbc2dd159` plays in VLC on their device.
- The derivation rule was previously verified against 35/35 device-log IDs; every derived object returned HTTP 200, with zero mint calls.
- v20 Kotlin sources compiled successfully with the project Kotlin compiler and Android/CloudStream API classpaths. D8 produced a DEX (035) containing the provider and the Kotlin runtime.
- A full Gradle task could not complete in this sandbox because its daemon crashed with SIGBUS while compiling Kotlin; the direct Kotlin compile and D8 steps succeeded. This is not a real-phone test.
- Device behavior still needs the user's adb confirmation.

## Install and verify

1. Remove the old HDHub4u provider entry (or install v20 over it if CloudStream offers update).
2. Install `install/Hdhub4u.cs3`, fully restart CloudStream, and open *The Devil's Hour S3* or *Panchayat S5*.
3. Confirm the picker shows the quality and file size, in the existing 720p → 1080p → 2160p order.
4. Capture the provider logs:

```sh
adb logcat -c
adb logcat -v time -s Hdhub4u:I Hdhub4u:W Hdhub4u:E '*:S'
```

Expected v20 evidence includes `PLUGIN LOADED v20` and, for each HubDrive file, `derived stream url (no mint request)` followed by `loadLinks: + <quality> · <size> · HubDrive`. There should be no `hubdrive <id>: code=408` and no mint POST retry logs for successfully derived files. Paste that filtered output for the device-side check.
