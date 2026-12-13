# Changelog

## 3.2.0 — 2026-12-11

### Added

- **App lock.** **Lock typing to one app** (a list of open apps, or type an exe name) sends keys only while that
  app is in front. If you switch away, typing waits and carries on by itself when you switch back, so you can work in
  other windows meanwhile. It replaces the focus guard while on. New setting `lock_app`.

## 3.1.0 — 2026-12-11

### Added

- Self-update. The Windows exe shows an **Update** button when a newer release exists, downloads it, verifies it
  against the release's `SHA256SUMS.txt`, swaps it in and restarts, leaving no old copy or temp files behind
  (setting `check_updates`).
- Android now comes in two builds: **github** (the release APK) installs its own updates through Android's
  package installer after the same checksum check; **play** (the store bundle) uses Google Play in-app updates.
- Releases publish `SHA256SUMS.txt`.

## 3.0.0 — 2026-12-10

### Changed
- **Phone remote protocol v2: encrypted, with paired phones.** The phone and PC now talk over one
  WebSocket, and everything after the handshake is AES-256-GCM encrypted with fresh keys each
  session (P-256 key exchange). Pair once with a 20-character code or QR code, approve the phone on
  the PC, and it reconnects by itself. Paired phones are listed in the Phone dialog, where you can
  unpair them; their keys are protected with Windows DPAPI on the PC and the Android Keystore on the
  phone. Status is pushed to the phone instead of polled. **Phones paired with an earlier version
  must pair again**; the old plain-HTTP protocol is gone.
- The phone remote can start with Auto Typer, so paired phones reconnect after a restart.

### Added
- **Phone → PC clipboard sync.** Send the phone's clipboard to the PC's clipboard, into Auto
  Typer's text box, or straight to typing: one tap on the Remote tab, a Quick Settings tile, Share
  → Auto Typer from any app, or (opt-in) automatically when you open the app after copying.
  Clips apps mark private are never sent automatically and ask first otherwise.
- **The phone finds the PC.** The PC announces itself on the Wi-Fi (mDNS) under a name you choose
  in the Phone dialog; the app lists PCs to pair with and follows a paired PC to its new address
  when the router gives it another one.
- **Android: Material 3 redesign.** Remote / Snippets / Connection tabs, Dynamic Color on Android
  12+, a live progress card, settings in a bottom sheet, and a Kill switch (also in the
  notification) that stops Bluetooth typing within a keystroke and releases every key.
- **Android: standalone snippets.** Templates with marker chips and a letter-case preview, plus
  clips staged from the clipboard, all stored on the phone (DataStore, excluded from backups).
- **Android: start delay and Enabled switch** for both the PC and the Bluetooth keyboard.
- **Clipboard Mode.** Switch on "Load copied text" (settings or tray) and every copy lands in the
  text box, with a short notice. Auto Typer's own pastes, private clips from password managers,
  repeats and text over 256 KB are skipped; a copy made while typing waits for the session to end.
- **Paste mode keeps text private.** What it puts on the clipboard is marked so the Windows
  clipboard history (Win+V), cloud clipboard and clipboard monitors leave it alone.
- **Kill switch.** A red Kill button, a tray item, the phone remote, or `Ctrl+Alt+Backspace`
  (rebindable) stops typing at once — mid-word, mid-countdown, mid-`{Sleep}` — releases any keys
  Auto Typer was holding, and puts it on Standby. Only the PC can switch it back on.
- **Enabled / Standby master switch** in the header and the tray: on Standby no hotkey, button or
  phone request starts typing, and Auto Typer keeps running.
- **Start delay you can set or switch off.** 0–30 s in 0.1 s steps (was a fixed 3 s countdown);
  older settings files keep their countdown. The phone remote can send it too.
- **Android: Bluetooth keyboard, no PC app needed.** The phone pairs with a PC, Mac, TV or another
  phone and types into it. Same text language (`{Enter}`, `{Win+R}`, `{Sleep 500}`), speed, jitter,
  repeat, letter case, countdown, pause/resume/stop (also from the notification), and saved snippets.
  The PC remote moved to a second mode. US layout only; characters outside it are skipped.
- Privacy policy (`docs/privacy-policy.md`) and an app bundle (`AutoTyper.aab`) in tagged releases,
  for the Play Store.

### Changed
- Android needs Android 9 (API 28) or later.
- **Rust core.** The tokenizer, typing engine, settings and phone-remote server run in a Rust
  extension (`auto_typer._core`); the Python app is a thin layer over it.

### Fixed
- **Settings are written safely.** Saves go to a temporary file that replaces the old one, so a crash
  can't leave a half-written `settings.json`. A file that exists but can't be read now starts Auto
  Typer on Standby (other settings reset to defaults), so a lost kill lock never re-arms typing.
- **Hotkeys can't clash.** A combination already used by another hotkey is refused, the kill hotkey
  needs Ctrl, Alt, Win or a function key, and a hotkey keeps working while you record a new one.
- **Stop answers within one keystroke**, even at the slowest speed. It used to finish the current
  chunk of up to 8 keystrokes first, which at 10 s per key took over a minute.
- **Esc stops once.** It used to fire a stop for every hotkey listener (three times).
- **Hotkeys match either Ctrl/Alt/Shift/Win key.** A hotkey saved with the left Ctrl now also fires
  with the right one, and generic names (`ctrl`) match both sides.
- **Captured hotkeys are saved immediately**, not only when Auto Typer quits.
- **No freeze between the typing engine and the window.** Reading the engine's state while the focus
  guard compared windows could deadlock the app.
- CI runs `cargo fmt`, `cargo clippy` and the Rust tests, and checks that the built exe starts
  (`AutoTyper.exe --self-check`).

## 2.3.0 — 2026-11-17

### Added
- **Phone remote: paste mode and focus guard.** The Android app has switches for both, matching
  the desktop settings.
- **Phone remote: "Send to Auto Typer".** Share text from any app to the phone remote.
- **Phone remote: Back and Change PC.** The phone can open the connect screen again without
  forgetting the saved PC, and Back returns to the remote.

### Changed
- **Faster phone remote.** The PC server keeps HTTP connections open between the phone's polls
  (HTTP/1.1 keep-alive, `TCP_NODELAY`) and closes idle ones after 30 s.
- **Phone reconnects when Wi-Fi returns.** It polls at once instead of waiting for the next retry.
- **Phone rejects QR codes from other protocol versions.**

## 2.2.0 — 2026-11-05

### Added
- **Runs in the background.** Closing the window keeps Auto Typer in the system tray, so hotkeys
  and the phone remote keep working. A second launch shows the running copy instead of starting
  another one. The tray menu can turn this off, and can make Auto Typer **start with Windows**
  (hidden in the tray).
- **Pause if the window changes.** If another window takes focus while typing, Auto Typer pauses
  instead of typing into it. After a `{Sleep}` it follows whichever window is active, so text can
  open a window and type into it: `{Win+R}{Sleep 500}notepad{Enter}`. Resuming from Auto Typer's
  own window counts down 3 s first, so typing doesn't land in Auto Typer itself. On by default;
  switch it off in Settings for targets that open their own windows.
- **Paste instead of typing.** Puts the text on the clipboard and presses Ctrl+V. Instant, for
  long texts into targets that allow pasting; keys such as `{Tab}` still press in between, with
  0.2 s between pastes so each one lands before the clipboard changes.
- **Key combinations** in the text: `{Ctrl+A}`, `{Ctrl+Shift+S}`, `{Alt+F4}`, `{Win+R}`.
- **Pauses** in the text: `{Sleep 500}` (also `Delay`, `Wait`) waits that many milliseconds.
- The phone remote accepts and reports `paste_mode` and `focus_guard` (optional; older phones
  keep working).

### Fixed
- **Accents, symbols, emoji and non-Latin scripts now type.** The old engine dropped any character
  outside the US keyboard layout; the new one sends Unicode input, so `café`, `—`, `你好` and `🙂`
  arrive as written.
- Keys inside a word now happen in order: `abc{Left}X` used to type `abcX` and press Left after.
- Hotkeys with letters work: Windows reports Ctrl+T as a control character, which never matched.
  Hotkey labels read `Ctrl+T`, not `Ctrl_l+T`.
- Settings toggled from the tray are saved at once, not only on quit.

### Changed
- The window, taskbar, tray and exe share one icon.
- The exe is no longer UPX-packed, which was a common antivirus false positive.
- PyAutoGUI is no longer a dependency; typing goes through pynput.
- Development: `ruff` and `mypy` run in CI alongside the tests, which also run on pushes to `main`.
  Dependencies live in `pyproject.toml` only (`pip install -e .[dev]`).

## 2.1.0

- Phone remote: control typing from an Android phone over Wi-Fi, paired with a QR code.
- Hotkeys ignore the app's own keystrokes, so a typed `.` no longer fires a `.` hotkey.

## 2.0.0

- CustomTkinter interface with light and dark modes, a pinned action bar and live estimates.
- Chunked typing engine with pause / resume, loops, countdown, jitter and special keys.
- Settings persist in `%APPDATA%/AutoTyper/settings.json`.
