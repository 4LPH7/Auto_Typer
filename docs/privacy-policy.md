# Auto Typer for Android: privacy policy

Last updated: 2026-11-17

Auto Typer for Android types the text you write into another device, either as a Bluetooth keyboard or by
sending it to the Auto Typer desktop app on your own Wi-Fi network.

## What the app collects

Nothing. The app has no account, no analytics, no ads and no server of ours. It does not send data to the developer
or to any third party.

## What stays on your phone

- The text you type into the app, your snippets, your typing options and your paired PCs (address and a device
  key) are stored on your phone, in the app's private storage. Device keys are encrypted with a key held in the
  Android Keystore, which never leaves the phone. This storage is excluded from Android backups. Uninstalling the
  app removes all of it.

## What the app sends, and where

- **Bluetooth keyboard:** the keys you ask it to type go to the Bluetooth device you chose, and nowhere else.
- **PC remote:** your text and options go over your local Wi-Fi network to the Auto Typer desktop app on your PC.
  Every message is encrypted (AES-256-GCM, with fresh keys each session) and only a PC you paired with, and
  approved on that PC, can read it. Connections are limited to private network addresses.

## Permissions

- **Bluetooth (connect, advertise):** to pair with and type into your devices, and to make the phone visible while you pair.
- **Notifications and foreground service:** to keep a typing session running with the screen off and to show
  Pause and Stop buttons.
- **Internet and network state:** to reach the desktop app on your Wi-Fi and to reconnect when Wi-Fi returns.
- **Camera (only when you tap "Scan QR code"):** to read the pairing code shown by the desktop app. Images are not stored or sent.

## Children

The app is not directed at children and collects no personal information from anyone.

## Contact

Questions: open an issue at https://github.com/4LPH7/Auto_Typer/issues
