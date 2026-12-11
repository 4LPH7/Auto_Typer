<h1 align="center">Auto Typer</h1>

<p align="center">
  <a href="https://github.com/4LPH7/Auto_Typer/actions/workflows/build.yml"><img alt="Build status" src="https://github.com/4LPH7/Auto_Typer/actions/workflows/build.yml/badge.svg"></a>
  <a href="https://github.com/4LPH7/Auto_Typer/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/4LPH7/Auto_Typer"></a>
  <img alt="Platforms: Windows and Android" src="https://img.shields.io/badge/platform-Windows%20%7C%20Android-blue">
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-green"></a>
</p>

<p align="center">A customizable auto-typer for Windows, with hotkeys, loops, human-like timing and an Android remote.</p>

<p align="center">
  <a href="https://github.com/4LPH7/Auto_Typer/releases/latest">Download</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#text-markers">Text markers</a> ·
  <a href="#phone-remote">Phone remote</a> ·
  <a href="CHANGELOG.md">Changelog</a> ·
  <a href="https://github.com/4LPH7/Auto_Typer/issues">Issues</a>
</p>

Auto Typer types text into whichever window is active, at the speed you choose. It presses keys and
shortcuts written in the text (`{Enter}`, `{Ctrl+S}`, `{Win+R}`), waits where you tell it (`{Sleep 500}`),
and pauses by itself if another window takes focus. An Android app sends text to the PC over Wi-Fi, or
types into any device as a Bluetooth keyboard with no PC at all.

## Contents

- [Highlights](#highlights)
- [Quick start](#quick-start)
- [Usage](#usage)
- [Text markers](#text-markers)
- [Phone remote](#phone-remote)
- [Bluetooth keyboard](#bluetooth-keyboard)
- [Updates](#updates)
- [Settings](#settings)
- [Building from source](#building-from-source)
- [How it works](#how-it-works)
- [Contributing](#contributing)
- [License](#license)

## Highlights

- **Types anything.** Accents, symbols, emoji and non-Latin scripts (`café`, `—`, `你好`) arrive as written, not only US-keyboard characters.
- **Exact speed.** Types in small chunks with no hidden per-call pauses, so the speed you set is the speed you get. Stop answers within one keystroke, even at the slowest speed.
- **Human mode.** Random per-chunk speed jitter (±%) for realistic typing.
- **Focus guard.** If another window takes focus mid-typing, Auto Typer pauses instead of typing into it.
- **App lock.** Pick one app under **Lock typing to one app** and keys go only to it. Switch to another window and typing waits ("Waiting for your app"); switch back and it carries on by itself, with no Resume click. The lock replaces the focus guard while it is on.
- **Paste mode.** Puts the text on the clipboard and presses Ctrl+V, for long texts into targets that allow pasting. Pasted text stays out of Windows clipboard history (Win+V) and cloud clipboard.
- **Kill switch.** The Kill button, the tray, the phone or `Ctrl+Alt+Backspace` (rebindable) stops typing mid-word, releases every held key and puts Auto Typer on Standby. Only the PC can switch it back on.
- **Clipboard mode.** Text you copy anywhere lands in Auto Typer's text box, ready for your hotkey or the phone.
- **Runs in the tray.** Closing the window keeps hotkeys and the phone remote working; it can start with Windows.
- **Android remote.** Send text over encrypted Wi-Fi, or type into any device as a Bluetooth keyboard.

## Quick start

**Recommended:** download `AutoTyper.exe` from the [latest release](https://github.com/4LPH7/Auto_Typer/releases/latest) and run it. No Python needed. The release also has `AutoTyper.apk` for the Android app; releases after 3.0.0 add `SHA256SUMS.txt` to check both.

**From source** (Windows, Python 3.15 or later):

```powershell
git clone https://github.com/4LPH7/Auto_Typer.git
```

```powershell
cd Auto_Typer
py -3.15 -m venv .venv
.venv\Scripts\pip install -e .
```

```powershell
.venv\Scripts\auto-typer
```

`pip install -e .` builds the Rust core through maturin, so it needs a Rust toolchain ([rustup](https://rustup.rs)).

## Usage

1. **Enter text.** Type or paste it, or use **Load file…** for a `.txt` file. See [Text markers](#text-markers) for keys and pauses.
2. **Set options.** Key delay (ms per character), word pause, repeat count (`0` repeats until you stop), jitter and letter case (`As Is`, `All Caps`, `Sentence Case`, `Lower Case`).
3. **Set hotkeys** (optional). Click the Start, Pause or Stop key and press a combination. `F8`, `F9` or `Ctrl+Alt+<letter>` work well; avoid bare letters, which fire whenever you type them.
4. **Start.** Click **Start** or press your hotkey. After the countdown (3 s by default, 0–30 s, or off) it types into the active window, with live progress.
5. **Pause or stop.** Use the buttons or your hotkeys. `Esc` always stops. If the active window changed, Auto Typer is paused: press your Pause hotkey in the window you want, or click **Resume** and then click into that window within 3 seconds.
6. **Close the window** to keep Auto Typer in the tray. Right-click the tray icon to show it, start it with Windows, or quit.

The **Enabled / Standby** switch in the header (and the tray) disarms every trigger, including hotkeys, the Start button and the phone, without closing the app. Switching to Standby also stops typing in progress.

## Text markers

Markers in braces press keys or wait. Unknown `{...}` sequences are typed literally.

| Marker | Effect |
|---|---|
| `{Enter}` `{Tab}` `{Space}` `{Backspace}` `{Delete}` `{Esc}` | Press that key |
| `{Up}` `{Down}` `{Left}` `{Right}` `{Home}` `{End}` `{PageUp}` `{PageDown}` | Navigation keys |
| `{Win}` `{F1}`–`{F12}` | Windows key and function keys |
| `{Ctrl+A}` `{Ctrl+Shift+S}` `{Alt+F4}` `{Win+R}` | Press the combination |
| `{Sleep 500}` (also `Delay`, `Wait`) | Wait that many milliseconds |

After a `{Sleep}`, Auto Typer follows whichever window is active, so text can open a window and type into it:

```text
{Win+R}{Sleep 500}notepad{Enter}{Sleep 1000}Hello from Auto Typer{Enter}
```

Switch off **Pause if the window changes** for targets that open their own windows while you type.

The app lock matches the program's exe name (`notepad.exe`), so every window of that program counts. Windows Store apps share one host exe (`applicationframehost.exe`), so a lock on it matches all of them. Windows only sends keys to the window in front, so typing waits while you work elsewhere; it does not type into a background window.

## Phone remote

Send text from your phone and let the PC type it. The phone and PC must be on the same Wi-Fi.

1. Install `AutoTyper.apk` from the [latest release](https://github.com/4LPH7/Auto_Typer/releases/latest) (allow installs from your browser or file manager when Android asks).
2. On the PC, click **Phone**, switch it **On** and click **Pair a new phone**. Allow Auto Typer if Windows Firewall asks.
3. In the app, tap **Scan QR code**, or type the PC's address and the 20-character code. Click **Yes** on the PC to allow the phone.
4. On **Remote**, pick **PC**, write or paste text, set the options and tap **Start typing**. Pause, resume, stop or kill from the phone, or press `Esc` on the PC.

Pair once: the phone reconnects by itself and follows the PC to a new address. Traffic is encrypted with AES-256-GCM and fresh keys each session, and only phones you approved can connect; unpair one from the same dialog. The phone can switch the PC to Standby and back, but after a kill only the PC can switch typing on again. Protocol details: [docs/remote-protocol.md](docs/remote-protocol.md).

> [!NOTE]
> Phones paired before 3.0 must pair again.

**Clipboard sync.** Copy something on the phone, then tap **Sync clipboard** (to the PC's clipboard) or **Load clipboard** (into Auto Typer's text box). The same works from the **Clipboard to PC** Quick Settings tile and from **Share → Auto Typer** in any app. Switch on **Send my clipboard when I open Auto Typer** under Connection to do it automatically.

**Snippets.** Save templates with markers, preview them in each letter case, and stage text from the clipboard. Snippets stay on the phone and are left out of Android backups.

## Bluetooth keyboard

The Android app can type into any device that accepts a Bluetooth keyboard: a PC, a Mac, an Android or Google TV, another phone. Nothing is installed on that device. Needs Android 9 or later.

1. In the app, open **Connection** and tap **Allow Bluetooth**.
2. Tap **Make this phone visible to pair**, then pair "Auto Typer" from the other device's Bluetooth settings.
3. Tap **Connect** next to that device.
4. On **Remote**, pick **Bluetooth device**, write text, set the options and tap **Start typing**.

Pause, resume, stop and kill work from the app or the notification. Markers work as on the desktop. Limits: US keyboard layout only (other layouts type different symbols), and characters outside it, such as emoji, are skipped. Some phones do not allow the keyboard role; the app says so.

## Updates

Both apps check the latest GitHub release at startup.

- **Windows:** an **Update to X** button appears. It downloads the new `AutoTyper.exe` next to the running one, checks it against the release's `SHA256SUMS.txt`, swaps it in and restarts.
- **Android (GitHub APK):** an update banner streams the APK into Android's installer, checks the same checksum, and Android asks you to confirm. Your data is kept.
- **Android (Google Play):** Play's own in-app update screen.

## Settings

The desktop app saves its settings to `%APPDATA%\AutoTyper\settings.json`. Most are set in the window; `check_updates` (default `true`) turns the update check off.

## Building from source

Standalone exe (written to `dist\AutoTyper.exe`):

```powershell
.venv\Scripts\pip install -e .[dev]
build_exe.bat
```

Rebuild the Rust core after changing it, and run its tests:

```powershell
.venv\Scripts\maturin develop -m rust/py/Cargo.toml
cargo test --manifest-path rust/Cargo.toml
```

Checks CI runs:

```powershell
.venv\Scripts\ruff check .
.venv\Scripts\mypy
.venv\Scripts\pytest
```

Pull requests and pushes to `main` build the exe and the APK; a `v*` tag publishes them as a release.

## How it works

The tokenizer, typing engine, settings and phone-remote server are written in Rust (`rust/core`) and exposed to Python as `auto_typer._core` (`rust/py`, built with [maturin](https://www.maturin.rs)). The Python layer is the CustomTkinter GUI and the Windows glue.

```text
auto_typer/
├── app.py         GUI and controller (all Tk access on the main thread)
├── typer.py       typing engine: chunks, pause/stop, loops, jitter, paste mode, focus guard
├── keys.py        tokenizer: characters, {Keys}, {Ctrl+Combos}, {Sleep n}; letter case
├── config.py      settings and JSON persistence
├── hotkeys.py     global hotkey listener (pynput)
├── clipboard.py   clipboard mode
├── remote.py      phone remote: encrypted WebSocket server
├── devices.py     paired phones (keys protected with DPAPI)
├── updater.py     self-update from GitHub releases
├── background.py  tray icon, single instance, app icon
└── system.py      Windows clipboard, foreground window, start with Windows
rust/              Rust core and Python bindings
android/           Android app (Kotlin, Jetpack Compose)
docs/              remote protocol, privacy policy, Play Store listing
```

## Contributing

Pull requests are welcome. For larger changes, open an [issue](https://github.com/4LPH7/Auto_Typer/issues) first to discuss them. Run the [checks CI runs](#building-from-source) before you push, and see [CHANGELOG.md](CHANGELOG.md) for what changed in each version.

Use Auto Typer responsibly, and only where automated input is allowed.

If you find it useful, a star helps, or you can [buy me a coffee](https://buymeacoffee.com/arulartadg).

## License

[MIT](LICENSE) © 2024 ARUL G
