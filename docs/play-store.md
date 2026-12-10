# Publishing Auto Typer to the Play Store

Checklist for the first release. Items marked *verify* depend on Play Console wording that changes; confirm them
there before submitting.

## Build
- Tagged releases attach `AutoTyper.aab` (signed with the upload key from the CI secrets). Upload that file to
  a Play Console **internal testing** track first.
- Turn on **Play App Signing** at the first upload. Keep the upload keystore backed up: it is needed for every later release.
- `versionCode` must rise with every upload (`android/app/build.gradle.kts`).
- `targetSdk` is 36. *Verify* Play's current minimum target level for new apps before each release.

## Store listing
- Name: Auto Typer. Short description: "Type text on your PC, TV or phone from your phone, over Bluetooth."
- Say plainly what it does: it acts as a Bluetooth keyboard and types text you wrote into a device you chose.
  Do not claim anything about gaming, bypassing limits or automating other people's apps.
- Screenshots: Bluetooth keyboard screen connected, snippet list, PC remote screen.
- Privacy policy URL: publish `docs/privacy-policy.md` (for example with GitHub Pages) and paste the link.

## App content forms
- **Data safety:** no data collected or shared; data is not sent off the device except to the Bluetooth device or
  the PC the person picks. *Verify* how Play wants "sent to a user-chosen device" answered.
- **Foreground service declaration:** type `connectedDevice`. Reason: keeps an active Bluetooth typing session
  running with the screen off, started by the person tapping Start, with Pause and Stop in the notification.
  *Verify* the form and any video requirement in Play Console.
- **Permissions:** Bluetooth connect/advertise (pair and type), notifications (session controls), camera only for
  the QR scan in PC remote (requested by the scanner library when used).
- **Content rating and target audience:** utility app, no user-generated content, not for children.
- **Cleartext traffic:** only the optional PC remote uses `ws://` on the local network, and every message inside it
  is AES-256-GCM encrypted (docs/remote-protocol.md). Data safety form: data is encrypted in transit; device keys stay
  on the phone (Android Keystore) and are excluded from backups.

## Before each release
1. `gradlew test` passes (CI runs it on every pull request).
2. Pair with a Windows PC, a Mac, an Android/Google TV and another phone; type text with `{Enter}`, `{Tab}`,
   `{Win+R}`, `{Sleep 500}`; pause, resume and stop from the app and the notification; lock the screen mid-run.
3. Check the PC remote still works against the desktop app.
4. Read the Play pre-launch report.

## Known limits (also in the README)
- US layout only; other host layouts type different symbols for the same keys.
- Characters outside the keymap (emoji, many non-Latin scripts) are skipped, and the app says how many.
- Some phones do not allow the Bluetooth keyboard role; the app shows a message.
