"""Application settings with JSON persistence.

Settings are stored in ``%APPDATA%/AutoTyper/settings.json`` on Windows
(falling back to the user's home directory elsewhere) and survive restarts.
The file format and validation are implemented in the Rust core.
"""

from __future__ import annotations

import json
from dataclasses import asdict, dataclass, field, fields
from pathlib import Path

from . import _core
from .keys import CapsMode


def settings_path() -> Path:
    """Return the platform-appropriate settings file path."""
    return Path(_core.settings_path())


@dataclass(slots=True)
class Settings:
    """User-adjustable application settings."""

    speed_ms: int = 25  # delay between characters
    delay_ms: int = 0  # extra pause at word boundaries
    caps_mode: CapsMode = CapsMode.AS_IS
    hotkey: list[str] = field(default_factory=list)  # pynput key names, empty = disabled
    dark_mode: bool = True
    loop_count: int = 1  # 0 = infinite
    human_jitter_pct: int = 0  # ±% random speed variation, 0 = off
    start_countdown_s: int = 3  # countdown before typing begins
    start_hotkey: list[str] = field(default_factory=list)  # pynput key names, empty = disabled
    pause_hotkey: list[str] = field(default_factory=list)  # pynput key names, empty = disabled
    stop_hotkey: list[str] = field(default_factory=list)  # pynput key names, empty = disabled
    run_in_background: bool = True  # closing the window hides it to the tray
    paste_mode: bool = False  # put the text on the clipboard and press Ctrl+V instead of typing
    focus_guard: bool = True  # pause if the active window changes while typing

    def validated(self) -> Settings:
        """Return a copy with out-of-range values clamped to safe defaults."""
        return settings_from_json(_core.validate_settings_json(settings_to_json(self)))


def settings_to_json(settings: Settings) -> str:
    """The JSON form the Rust core reads."""
    payload = asdict(settings)
    payload["caps_mode"] = settings.caps_mode.value
    return json.dumps(payload)


def settings_from_dict(data: dict) -> Settings:
    """Build settings from a dict, ignoring unknown keys."""
    known = {f.name for f in fields(Settings)}
    values = {k: v for k, v in data.items() if k in known}
    values["caps_mode"] = CapsMode(values.get("caps_mode", CapsMode.AS_IS))
    return Settings(**values)


def settings_from_json(text: str) -> Settings:
    return settings_from_dict(json.loads(text))


def load_settings(path: Path | None = None) -> Settings:
    """Load settings from *path*, tolerating missing or corrupt files."""
    return settings_from_json(_core.load_settings_json(str(path) if path else None))


def save_settings(settings: Settings, path: Path | None = None) -> bool:
    """Persist *settings* as JSON. Returns True on success."""
    return _core.save_settings_json(settings_to_json(settings), str(path) if path else None)
