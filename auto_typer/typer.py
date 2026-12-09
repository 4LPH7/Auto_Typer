"""Typing engine: a thin wrapper over the Rust engine with a Python writer.

The engine (chunking, pause/stop, loops, jitter, paste mode, focus guard) runs in
the Rust core (``auto_typer._core.TypingEngine``). This module supplies the
OS-facing pieces that stay in Python: the pynput keystroke writer, the clipboard,
and the foreground window. Callbacks are looked up when they fire, so the GUI can
replace them after construction.
"""

from __future__ import annotations

import time
from collections.abc import Callable
from typing import Any, Protocol

from . import _core
from .config import Settings, settings_to_json
from .keys import KeyCombo, Pause, SpecialKey, Token, apply_caps_mode, is_word_gap, tokenize
from .system import copy_text, foreground_window

PASTE_KEY = "ctrl+v"
# The target reads the clipboard when it gets to the Ctrl+V, not when it's
# sent; wait this long before replacing the clipboard for the next paste.
PASTE_SETTLE_S = 0.2


class Writer(Protocol):
    """Something that can type a chunk of text, then press *keys*.

    Each key is a canonical special key name (``enter``, ``f5``) or a combo
    such as ``ctrl+shift+s``. *interval* is the pause after each keystroke.
    """

    def __call__(self, chunk: str, keys: list[str], interval: float) -> None: ...


class PynputWriter:
    """The default writer: pynput's controller, which sends Unicode input on
    Windows so accents, symbols and non-Latin scripts type correctly."""

    def __init__(self) -> None:
        self._controller: Any = None

    def __call__(self, chunk: str, keys: list[str], interval: float) -> None:
        from pynput.keyboard import Controller, Key, KeyCode

        if self._controller is None:
            self._controller = Controller()
        keyboard = self._controller
        named = _pynput_keys(Key)

        for char in chunk:
            if char == "\r":
                continue  # Windows line endings: the "\n" presses Enter
            keyboard.tap(named.get(char) or KeyCode.from_char(char))
            time.sleep(interval)
        for name in keys:
            *modifiers, last = name.split("+")
            key = named.get(last) or KeyCode.from_char(last)
            with keyboard.pressed(*(named[m] for m in modifiers)):
                keyboard.tap(key)
            time.sleep(interval)


_PYNPUT_NAMES = {
    "enter": "enter", "\n": "enter", "tab": "tab", "\t": "tab", "space": "space",
    "backspace": "backspace", "delete": "delete", "esc": "esc",
    "up": "up", "down": "down", "left": "left", "right": "right",
    "home": "home", "end": "end", "pageup": "page_up", "pagedown": "page_down",
    "win": "cmd", "ctrl": "ctrl", "alt": "alt", "shift": "shift",
    **{f"f{i}": f"f{i}" for i in range(1, 13)},
}


def _pynput_keys(key_enum: object) -> dict[str, object]:
    """Canonical key names (and newline / tab) mapped to pynput ``Key`` members."""
    return {name: getattr(key_enum, attr) for name, attr in _PYNPUT_NAMES.items()}


class TypingEngine:
    """Runs typing sessions on the Rust engine; see the module docstring."""

    def __init__(
        self,
        writer: Writer | None = None,
        *,
        clipboard: Callable[[str], None] = copy_text,
        foreground: Callable[[], object] = foreground_window,
        on_countdown: Callable[[int], None] | None = None,
        on_progress: Callable[[int, int], None] | None = None,
        on_complete: Callable[[float, int], None] | None = None,
        on_focus_lost: Callable[[], None] | None = None,
    ) -> None:
        """Callbacks receive: countdown seconds remaining, (chars done, total),
        (elapsed seconds, completed iterations), and nothing when the focus
        guard pauses the session."""
        self._writer: Writer = writer or PynputWriter()
        self._clipboard = clipboard
        self._foreground = foreground
        self._on_countdown = on_countdown
        self._on_progress = on_progress
        self._on_complete = on_complete
        self._on_focus_lost = on_focus_lost
        self._core = _core.TypingEngine(
            self._type_chunk,
            self._set_clipboard,
            self._active_window,
            self._fire_countdown,
            self._fire_progress,
            self._fire_complete,
            self._fire_focus_lost,
        )

    # Rust-side callbacks: they read the current attributes when they fire.
    def _type_chunk(self, chunk: str, keys: list[str], interval: float) -> None:
        self._writer(chunk, keys, interval)

    def _set_clipboard(self, text: str) -> None:
        self._clipboard(text)

    def _active_window(self) -> object:
        return self._foreground()

    def _fire_countdown(self, remaining: int) -> None:
        if self._on_countdown:
            self._on_countdown(remaining)

    def _fire_progress(self, done: int, total: int) -> None:
        if self._on_progress:
            self._on_progress(done, total)

    def _fire_complete(self, elapsed: float, iterations: int) -> None:
        if self._on_complete:
            self._on_complete(elapsed, iterations)

    def _fire_focus_lost(self) -> None:
        if self._on_focus_lost:
            self._on_focus_lost()

    @property
    def running(self) -> bool:
        return self._core.running

    @property
    def elapsed(self) -> float:
        """Seconds since the current session started, or the last session's total."""
        return self._core.elapsed

    @property
    def paused(self) -> bool:
        return self._core.paused

    def start(self, text: str, settings: Settings) -> bool:
        """Begin a typing session. Returns False if one is already running."""
        return self._core.start(text, settings_to_json(settings))

    def stop(self) -> None:
        """Request the session to stop (interrupts countdown and pause)."""
        self._core.stop()

    def pause(self) -> None:
        self._core.pause()

    def resume(self, countdown_s: int = 0) -> None:
        """Continue typing into whichever window is active then, after counting
        down *countdown_s* seconds (time to click back into the target)."""
        self._core.resume(countdown_s)


__all__ = [
    "PASTE_KEY",
    "PASTE_SETTLE_S",
    "KeyCombo",
    "Pause",
    "PynputWriter",
    "SpecialKey",
    "Token",
    "TypingEngine",
    "Writer",
    "apply_caps_mode",
    "is_word_gap",
    "tokenize",
]
