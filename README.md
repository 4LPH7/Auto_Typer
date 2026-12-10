# Auto Typer

A modern and customizable auto-typing application built with Python 3.15 and CustomTkinter. This tool automates typing tasks with configurable speed, word delay, caps modes, hotkeys, loops, and a human-like typing mode.

## Features
- **Customizable Typing Speed and Delay**: Set the typing speed (ms per character) and the extra pause at word boundaries.
- **Hotkey Support**: Assign any key combination as a global hotkey to trigger auto-typing.
- **Caps Mode**: `As Is`, `All Caps`, `Sentence Case`, and `Lower Case`.
- **Loop / Repeat**: Repeat the text N times or infinitely (0).
- **Start Delay**: A countdown before typing starts (0–30 s, in 0.1 s steps) so you can focus the target window. Switch it off to type the moment you trigger it.
- **Pause / Resume**: Pause an in-flight session and resume it later; `ESC` always stops.
- **Enabled / Standby**: The master switch in the header (and the tray) disarms every trigger — hotkeys, the Start button and the phone — without closing Auto Typer. Switching to Standby also stops typing in progress.
- **Kill Switch**: The red Kill button, the tray item, the phone, or `Ctrl+Alt+Backspace` (rebindable) stops typing at once — mid-word, mid-`{Sleep}` — releases any keys Auto Typer was holding, and puts it on Standby. Only the PC can switch it back on.
- **Progress Bar**: Live character progress (`x / N · %`) while typing.
- **Load Text from File**: Pick a `.txt` file instead of pasting.
- **Types Anything**: accents, symbols, emoji and non-Latin scripts (`café`, `—`, `你好`, `🙂`) arrive as written, not just US-keyboard characters.
- **Special Keys**: `{Enter}`, `{Tab}`, `{Space}`, `{Backspace}`, `{Delete}`, `{Esc}`, `{Up}`/`{Down}`/`{Left}`/`{Right}`, `{Home}`, `{End}`, `{PageUp}`, `{PageDown}`, `{Win}`, `{F1}`–`{F12}`. Unknown `{...}` sequences are typed literally.
- **Key Combinations**: `{Ctrl+A}`, `{Ctrl+Shift+S}`, `{Alt+F4}`, `{Win+R}` press the combination.
- **Pauses in the Text**: `{Sleep 500}` (also `Delay` / `Wait`) waits that many milliseconds before going on.
- **Pause if the Window Changes**: if another window takes focus mid-typing, Auto Typer pauses instead of typing into it. After a `{Sleep}` it follows whichever window is active, so text can open a window and type into it: `{Win+R}{Sleep 500}notepad{Enter}`.
- **Paste Mode**: put the text on the clipboard and press Ctrl+V instead of typing it — instant, for long texts into targets that allow pasting. Pasted text is kept out of the Windows clipboard history (Win+V) and cloud clipboard.
- **Clipboard Mode** ("Load copied text"): whatever you copy anywhere lands in Auto Typer's text box, ready to type with your hotkey or the phone; a small notice confirms it (a tray notification while the window is hidden). It skips Auto Typer's own pastes, text that password managers mark private, repeats, and anything over 256 KB, and it waits for a running session to finish before swapping the text. It is off on Standby.
- **Human Mode**: Randomized per-chunk speed jitter (±%) for realistic typing.
- **Saved Settings**: Speed, delay, hotkey, theme, and options persist across sessions (`%APPDATA%/AutoTyper/settings.json`).
- **Dark and Light Mode**: Light / Dark toggle in the header; preference is remembered.
- **Runs in the Background**: closing the window keeps Auto Typer in the system tray, so hotkeys and the phone remote keep working. Right-click the tray icon to show it, turn this off, start it with Windows, or quit. Launching it again brings back the running copy.
- **Polished UI**: Compact window with a pinned action bar (status, progress, Start / Pause / Stop), a live word, keystroke and time estimate for your text, keycap-style hotkey buttons, and a letter-case control labelled by its effect.
- **Fast Typing Engine**: Types in small chunks with no hidden per-call pauses — the requested speed is the speed you get, and Stop answers within one keystroke, even at the slowest speed.

## Requirements
- **Python 3.15 or higher**
- Windows (uses pynput global hooks and PyAutoGUI)

## Installation

1. Clone the repository:
   ```bash
   git clone https://github.com/4LPH7/Auto_Typer.git
   cd Auto_Typer
   ```

2. Create a virtual environment and install:
   ```bash
   py -3.15 -m venv .venv
   .venv\Scripts\pip install -e .
   ```

3. Run the application:
   ```bash
   .venv\Scripts\auto-typer
   # or
   .venv\Scripts\python -m auto_typer
   ```

## Usage

1. **Enter text**: type or paste it, or use *Load file…*. `{Enter}`, `{Ctrl+S}` and `{Sleep 500}` press keys and wait; see the feature list for all markers.
2. **Settings**: key delay, word pause, repeat, jitter and letter case. *Paste instead of typing* sends the whole text with one Ctrl+V. *Pause if the window changes* is on by default; switch it off for targets that open their own windows while you type.
3. **Hotkeys** (optional): click the Start, Pause or Stop key and press the keys you want. F8, F9 or Ctrl+Alt+letter work well; avoid bare letters and punctuation, which fire whenever you type them.
4. **Start typing**: click it or press your Start hotkey. After a 3 s countdown it types into the active window.
5. **Pause / Stop**: use the buttons or your hotkeys. `Esc` always stops. If the active window changed, Auto Typer is paused: press your Pause hotkey in the window you want, or click Resume and then click into that window within 3 seconds.
6. **Close the window** to keep Auto Typer in the tray. Right-click the tray icon for *Start with Windows*, which starts it hidden at sign-in.

## Bluetooth keyboard (Android, no PC app needed)

The Android app can type into any device that accepts a Bluetooth keyboard: a PC, a Mac, an Android or Google TV, another phone. Nothing is installed on that device. Needs Android 9 or later.

1. In the app, open **Connection** and tap **Allow Bluetooth**.
2. Tap **Make this phone visible to pair**, then pair "Auto Typer" from the other device's Bluetooth settings.
3. Back in the app, tap **Connect** next to that device.
4. On **Remote**, pick **Bluetooth device**, write text (or use a snippet), set the options and tap **Start typing**. The other device types into whichever field is active, after the countdown (or at once, with the countdown off). Pause, resume, stop and the **Kill switch** work from the app or the notification; Kill stops within a keystroke, releases every key and puts typing on Standby until you switch **Enabled** on.

The **Snippets** tab works with no PC at all: save templates with `{Enter}`, `{Sleep 500}` and friends, preview them in each letter case, and stage text from the clipboard (on tap) to use or save later. Snippets stay on the phone and are left out of Android backups.

Same text language as the desktop app: `{Enter}`, `{Tab}`, `{F1}`–`{F12}`, `{Win+R}`, `{Ctrl+A}` and `{Sleep 500}`. Limits: US keyboard layout (other layouts type different symbols), and characters outside it, such as emoji, are skipped. Some phones do not allow the keyboard role; the app says so.

## Phone remote (Android, over Wi-Fi)

Send text from your phone and let the PC type it. On **Remote**, pick **PC**; pair it under **Connection**.

1. Install `AutoTyper.apk` from the [latest release](https://github.com/4LPH7/Auto_Typer/releases/latest) on your phone (allow installs from your browser or file manager when Android asks).
2. On the PC, click **Phone**, switch it **On** and click **Pair a new phone**. Allow Auto Typer if Windows Firewall asks.
3. In the app, tap **Scan QR code**, or type the PC's address and the 20-character code. Then click **Yes** on the PC to allow the phone.
4. Write or paste text, set the options and tap **Start typing**. The PC types into its active window; pause, resume, stop or **Kill** from the phone, or press `Esc` on the PC. The phone can switch the PC to Standby and back, but after a kill only the PC can switch typing on again.

The phone and PC must be on the same Wi-Fi. Pair once: the phone reconnects by itself, and the remote stays on across restarts while its switch is on. Everything the phone sends is encrypted (AES-256-GCM with fresh keys each session), and only phones you approved can connect; unpair one from the same dialog. The protocol is in [docs/remote-protocol.md](docs/remote-protocol.md).

Phones paired before this version must pair again.

**Clipboard sync:** copy something on the phone, then tap **Sync clipboard** (it lands on the PC's clipboard) or **Load clipboard** (into Auto Typer's text box). The same works from the **Clipboard to PC** Quick Settings tile, and from **Share → Auto Typer** in any app, which also offers to type it at once. Switch on **Send my clipboard when I open Auto Typer** under Connection to do it automatically. The PC announces itself on the Wi-Fi under the **PC name** in its Phone dialog, so the app finds it and follows it to a new address.

## Rust core

The tokenizer, typing engine, settings and phone-remote server are written in Rust (`rust/core`) and exposed to Python as `auto_typer._core` (`rust/py`, built with [maturin](https://www.maturin.rs)). The Python code is a thin layer over it.

```bash
.venv\Scripts\pip install maturin
.venv\Scripts\maturin develop -m rust/py/Cargo.toml   # build and install into the venv
cargo test --manifest-path rust/Cargo.toml              # Rust unit and WebSocket tests
```

`pip install -e .` also builds the native module through maturin.

## Standalone Executable

Build a one-file Windows executable (no Python required to run it):

```bash
.venv\Scripts\pip install pyinstaller
build_exe.bat
# -> dist\AutoTyper.exe
```

## Updates

Both apps check the latest GitHub release at startup (turn off with `check_updates` in settings on the PC).

- **Windows:** an **Update to X** button appears. It downloads the new `AutoTyper.exe` next to the running one,
  checks it against the release's `SHA256SUMS.txt`, swaps it in and restarts. The old exe is deleted on the next
  start; nothing else is written.
- **Android (GitHub APK):** an update banner appears. **Update** streams the APK straight into Android's installer
  (no file is saved), checks the same checksum, and Android asks you to confirm. Your data is kept.
- **Android (Google Play):** Play's own in-app update screen.

## Development

Install the development tools, then run the checks CI runs:

```bash
.venv\Scripts\pip install -e .[dev]
.venv\Scripts\ruff check .
.venv\Scripts\mypy
.venv\Scripts\pytest
```

Pull requests and pushes to `main` build the exe and the APK; a `v*` tag publishes them as a release. See [CHANGELOG.md](CHANGELOG.md) for what changed in each version.

## Project Layout
```
auto_typer/
├── app.py         # GUI + controller (all Tk access on the main thread)
├── typer.py       # TypingEngine: chunked typing, pause/stop, loops, jitter, paste mode, focus guard
├── keys.py        # tokenizer: characters, {Keys}, {Ctrl+Combos}, {Sleep n}; caps modes
├── config.py      # Settings dataclass + JSON persistence
├── hotkeys.py     # pynput global hotkey listener
├── remote.py      # phone remote: encrypted WebSocket server shim (docs/remote-protocol.md)
├── devices.py     # paired phones (DPAPI-protected keys)
├── background.py  # tray icon, single instance, app icon
└── system.py      # Windows bits: clipboard, foreground window, start-with-Windows
android/          # Android remote app (Kotlin + Jetpack Compose)
```

## Contribution
- Contributions are welcome! Feel free to fork the repository and submit a pull request.

## License
- This project is licensed under the [MIT License](LICENSE).

## Disclaimer
 - Use this tool responsibly and avoid using it for malicious purposes.

### Show your support

Give a ⭐ if you like this project!

<a href="https://buymeacoffee.com/arulartadg" target="_blank"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-violet.png" alt="Buy Me A Coffee" height= "60px" width= "217px" ></a>
