# Phone remote protocol (v2)

The contract between the PC app (Rust core: `rust/core/src/{crypto,protocol,pairing,server,remote}.rs`,
Python shim `auto_typer/remote.py`) and the Android app (`android/.../net/SecureChannel.kt`,
`net/PcLink.kt`). The PC types; the phone only sends text, settings and commands.

v2 replaces v1 (plain HTTP with an 8-character bearer code). v1 is gone: a v1 phone must pair again.

## Overview

- One WebSocket per phone: `ws://<pc>:<port>/v2` (default port 8765; only the `/v2` path upgrades).
- Two cleartext handshake messages (`hello`, `challenge`); everything after them is an encrypted
  binary frame.
- Keys come from a long-term secret (a paired device key, or the one-time pairing code) **and** a
  fresh P-256 ECDH exchange, so recorded sessions stay unreadable even if a key leaks later.
- The PC accepts only private/local addresses (including IPv4-mapped IPv6).

## Identifiers and codes

- `pc_id`: 16 random bytes, lowercase hex, made once and kept in `devices.json`.
- Pairing code: 20 characters of Crockford base32 (`0123456789ABCDEFGHJKMNPQRSTVWXYZ`, about 100 bits),
  shown as `XXXXX-XXXXX-XXXXX-XXXXX`. One code is open at a time, for 10 minutes.
- Canonical form (both sides): drop `-` and spaces, uppercase, `I`/`L` → `1`, `O` → `0`; it must then
  be 20 alphabet characters.
- `enroll_secret = HKDF-SHA256(ikm = ASCII(canonical code), salt = "autotyper-enroll-v2", info = "", L = 32)`.
- QR code: `autotyper://pair?v=2&host=<ip>&port=<port>&id=<pc_id>&code=<canonical>` (values URL-encoded).

## Handshake

1. Phone → PC, text:
   `{"v": 2, "mode": "device" | "enroll", "tag": "…", "cn": "<b64>", "cpub": "<b64>"}`
   - `cn`: 32 random bytes. `cpub`: an ephemeral P-256 public key, SEC1 uncompressed (65 bytes).
   - `tag`: `"enroll"` when pairing; otherwise `hex(HMAC-SHA256(device_key, cn)[0..16])`. It changes
     every session, so a listener can't link a phone's sessions. The PC checks it against every
     paired key in constant time.
2. PC → phone, text: `{"type": "challenge", "v": 2, "pc_id": "…", "sn": "<b64>", "spub": "<b64>"}`,
   or `{"type": "reject", "code": "…"}` followed by a close (see [Close codes](#close-codes)).
   The phone checks `pc_id` against the one it paired with (or the QR code's).
3. Both sides compute:
   - `ecdh` = P-256 ECDH(ephemeral keys), the x coordinate (32 bytes).
   - `th = SHA-256("at2" ‖ for each field: u16 BE length ‖ bytes)` over
     `[v as decimal text, mode, tag, cn, cpub, pc_id, sn, spub]` (raw bytes, strings as UTF-8, never JSON).
   - `secret` = the device key, or `enroll_secret`.
   - `k_c2s = HKDF-SHA256(ikm = secret ‖ ecdh, salt = cn ‖ sn, info = "at2 c2s" ‖ th, L = 32)`,
     `k_s2c` the same with `"at2 s2c"`. Direction labels stop reflection; `th` binds every cleartext
     field (no downgrade, no substitution).
4. Key confirmation before any text: phone frame 0 is `{"type": "auth", "device_name": "…"}`; PC frame 0 is
   `welcome` (device mode) or the enrollment answer. The phone sends nothing else before `welcome`.

## Frames

A binary WebSocket message: `counter (u64 BE) ‖ AES-256-GCM(k_dir, nonce = 0x00000000 ‖ counter,
aad = "at2" ‖ counter, UTF-8 JSON)`. Each direction counts from 0 and the receiver accepts **only**
the next counter; anything else (a replay, reorder, gap or bad tag) closes the connection.

Shared test vectors live in `rust/core/src/crypto.rs` (`shared_vectors_match_python_and_kotlin`),
`android/.../SecureChannelTest.kt` and come from the independent client `tests/v2_client.py`.

## Pairing (enrollment)

1. On the PC: **Phone → On → Pair a new phone** opens a code and shows it with the QR code.
2. The phone sends `hello` with `mode: "enroll"`, then a sealed `auth`. A wrong code fails the first
   frame (close 4401) and counts towards the lockout; the code itself is not used up.
3. The PC asks its user: *Allow "<device_name>" (<ip>) to control typing on this PC?* (up to 120 s;
   the phone waits up to 130 s, without WebSocket pings, since the PC doesn't read while it asks).
4. Allowed: the PC makes a `device_id` and a 32-byte device key, **saves** it (DPAPI-encrypted in
   `%APPDATA%/AutoTyper/devices.json`), then replies
   `{"type": "enrolled", "device_id": "…", "device_key": "<b64>", "pc_id": "…"}` and closes. A retry
   with the same code before the phone's first login gets the same key.
   Refused: `{"type": "denied", "reason": "denied" | "busy" | "save_failed"}`; a denial or a timeout
   closes the code.
5. The phone wraps the key with an Android Keystore AES-GCM key, saves it, then connects in device
   mode. The first login spends the code.

Unpairing on the PC removes the key and closes that phone's open session at once. Unpairing on the
phone only forgets the PC there.

## Messages (inside frames)

Phone → PC. Every command carries a `request_id` (any string); its `ack` has the same value in `ref`.

| Type | Fields | Notes |
| --- | --- | --- |
| `start` | `text`, `settings?` | text up to 256 KiB of UTF-8 |
| `pause`, `resume`, `stop` | | |
| `kill` | | runs on the PC at once, not queued behind its window |
| `arm` | `armed` (bool) | |
| `clipboard` | `text`, `mode` | the phone's clipboard; see [Clipboard sync](#clipboard-sync) |
| `ping` | | answered with `{"type": "pong"}`; send every 15 s |

PC → phone:

| Type | Fields |
| --- | --- |
| `welcome` | `armed`, `kill_lock`, `status` |
| `ack` | `ref`, `ok`, `error?`, `message?`, `duplicate?` |
| `status` | `status` (pushed on change, at most every 100 ms) |
| `pong` | |

Status object:

```json
{
  "version": 2,
  "phase": "typing",
  "title": "Typing",
  "detail": "58 of 149 keystrokes  ·  2.4 s  ·  Esc stops",
  "done": 58,
  "total": 149,
  "elapsed_s": 2.4,
  "armed": true,
  "kill_lock": false,
  "settings": {
    "speed_ms": 25, "delay_ms": 0, "loop_count": 1, "human_jitter_pct": 0, "caps_mode": "as_is",
    "paste_mode": false, "focus_guard": true, "start_delay_ms": 3000, "start_delay_enabled": true
  }
}
```

`phase` is one of `ready`, `empty`, `countdown`, `typing`, `paused`, `done`, `stopped`, `standby`,
`killed`. `caps_mode` is one of `as_is`, `uppercase`, `lowercase`, `sentence_case`.

### Start

- `settings` is optional, and so is each field in it; missing fields keep the PC's values. Values are
  clamped to the PC's limits (for example `speed_ms` to 0–10000, `start_delay_ms` to 0–30000).
- The PC remembers the last 16 `request_id`s per phone: a repeat isn't run again and its ack carries
  `"duplicate": true`. Reuse the id only to retry the same start.

### Clipboard sync

`{"type": "clipboard", "request_id": "…", "text": "…", "mode": "clipboard" | "load" | "type"}`:

- `clipboard` puts the text on the PC's clipboard, marked private (kept out of Windows clipboard
  history and cloud sync) and noted as Auto Typer's own write, so Clipboard Mode doesn't load it back.
- `load` puts it in Auto Typer's text box (refused with `running` while typing).
- `type` loads it and starts typing with the PC's settings; like `start`, it gets `standby` on Standby.

`clipboard` and `load` work on Standby. Text limits and `request_id` deduplication are as for `start`.
The phone reads its clipboard only when the user taps **Sync clipboard**, uses the Quick Settings
tile, shares text to Auto Typer, or (opt-in) opens the app after copying something new; Android 10+
allows no background reads. Clips another app marks private (Android 13+) are never auto-synced and
ask before a manual send.

### Master switch and kill switch

`armed` is the PC's master switch. On Standby, `start` and `resume` get `standby`, checked before the
duplicate shortcut. `pause`, `stop`, `kill` and `arm {"armed": false}` always work. `kill` stops at
once, releases held keys and puts the PC on Standby with `kill_lock: true`; then `arm {"armed": true}`
from a phone gets `rearm_at_pc`: only the PC re-arms after a kill.

## Errors (`ack.error`)

| Code | When |
| --- | --- |
| `invalid` | bad JSON, empty text, a wrong type, an unknown `caps_mode` |
| `too_long` | text over 256 KiB |
| `running` | `start` while typing |
| `standby` | `start`/`resume` on Standby |
| `rearm_at_pc` | `arm true` after a kill |
| `busy` | the PC app is busy or didn't answer in time |
| `unsupported` | an unknown message type |
| `error` | anything else (`message` says what) |

## Close codes

| Code | Meaning | Phone does |
| --- | --- | --- |
| 4401 + `reject unknown_device` | no paired device matches | stop retrying, show "Re-pair needed" |
| 4401 (no reject) | auth frame failed: wrong code, or a key the PC doesn't hold | enrolling: "wrong code"; device: re-pair |
| 4410 + `reject enroll_expired` | no open code, or it expired | ask for a new code |
| 4429 + `reject locked_out` | 5 auth failures from this address in 60 s | wait a minute |
| 4400 | bad hello, bad frame, unexpected message | reconnect |
| 4408 | handshake took over 5 s, or 45 s without an authenticated frame | reconnect |
| 1001 | the PC remote is switching off | reconnect with backoff |

## Discovery

While the remote is on, the PC advertises `_autotyper._tcp.local.` over mDNS: instance name = the
**PC name** set in the Phone dialog (default "Auto Typer PC"), host name `autotyper-<12 hex of
pc_id>.local.` (never the computer's name), TXT `v=2` and `id=<pc_id>` only, and the bound port. It
is not advertised on a loopback bind and is withdrawn when the remote stops.

The phone (Android `NsdManager`) matches answers by the TXT `id`, takes their IPv4 address, and
treats them as hints: when a paired PC can't be reached at its saved address and mDNS shows it
elsewhere, the phone tries there and saves the new address only after a verified `welcome`. The
pairing form lists unpaired PCs on the Wi-Fi to fill in the address; pairing still needs the code.

## Limits

5 s handshake deadline; at most 2 unauthenticated connections per address and 8 in total; one
session per device (a new login replaces the old one); messages up to 320 KiB; lockout after 5
failed authentications per address in 60 s (only real auth failures count, not dropped
connections or unknown devices).

## Security notes

The server is off by default; **Start the remote with Auto Typer** (`remote_enabled`) keeps it on so
paired phones reconnect. Only `hello` and `challenge` are readable on the network (random nonces,
ephemeral keys, a per-session tag and the PC id). Pressing Esc on the PC always stops typing, and the
kill hotkey (Ctrl+Alt+Backspace by default) works whatever the phone does.
